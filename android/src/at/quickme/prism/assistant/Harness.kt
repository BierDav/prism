// The assistant overlay's on-device agent, built with JetBrains Koog: a
// Koog agent with a tool registry (the phone's tools: PhoneTools.kt,
// MatrixTools.kt, T3Tools.kt) and a functional strategy that runs the tool
// loop itself, so the overlay sees each step as it happens (Event: a line
// while a tool runs, its card when it ran, the answer).
//
// The model is behind the configured gateway (setting assistant_url,
// an OpenAI-compatible endpoint for chat completions with tools
// and image input), reached with Koog's OpenAI client on a custom base URL
// over Ktor and OkHttp. Every request names this phone in X-Fleet-Host, as
// fleet's agents name their host, so the gateway logs usage per device.
//
// A run continues the conversation it is given (the messages of earlier runs,
// tool calls and results included) and returns it with the new turn; the
// overlay keeps it for its resume window (AssistantSession). No Android in
// this file: it runs on a plain JVM too (the gateway check).

package at.quickme.prism.assistant

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.functionalStrategy
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.http.client.ktor.KtorKoogHttpClient
import ai.koog.prompt.dsl.RequestMessagePartsBuilder
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.ConnectionTimeoutConfig
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.executor.clients.retry.RetryConfig
import ai.koog.prompt.executor.clients.retry.RetryingLLMClient
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.AttachmentSource
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.streaming.toMessageResponse
import ai.koog.serialization.JSONElement
import ai.koog.serialization.JSONObject
import ai.koog.serialization.JSONPrimitive
import ai.koog.serialization.JSONSerializer
import ai.koog.serialization.kotlinx.toKotlinxJsonObject
import ai.koog.serialization.typeToken
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.Card
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.HandNotes
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.UiChange
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.head
import io.ktor.client.request.header
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Where the model is: the gateway's base URL, its key, the model, and this phone's name for X-Fleet-Host. */
data class Gateway(
    val url: String,
    val apiKey: String,
    val model: String,
    val host: String,
    /** The chat its requests are for ([CHAT_HEADER]). */
    val chat: String = "",
)

/** Names a model request's chat to the gateway, whose record of the request keeps it (docs/logs.md). */
const val CHAT_HEADER = "X-Conversation-Id"

fun chatHeader(chat: String?): Map<String, String> = if (chat.isNullOrEmpty()) emptyMap() else mapOf(CHAT_HEADER to chat)

/**
 * What a tool did: [text] for the model, a [card] for the transcript (shown
 * as an A2UI surface), an [image] the model should see, the surfaces show_ui
 * or a tool confirmation creates, changes or removes ([ui]), and whether a
 * `prism_run` batch must pause right after this step ([stopBatch], e.g. while
 * awaiting owner confirmation).
 */
data class ToolOutput(
    val text: String,
    val card: Card? = null,
    val image: AssistAttachment? = null,
    val ui: UiChange? = null,
    val stopBatch: Boolean = false,
)

/**
 * A tool of the assistant: its name, what it does (the model reads this),
 * its parameters, and what it does on this phone. A [ToolOutput]'s text is
 * the result the model gets; throw (ToolArgumentException for arguments)
 * and the model gets the message instead.
 */
abstract class AssistantTool(
    val name: String,
    val description: String,
    val required: List<ToolParameterDescriptor> = emptyList(),
    val optional: List<ToolParameterDescriptor> = emptyList(),
) {
    abstract suspend fun run(args: Args): ToolOutput
}

fun stringParam(name: String, description: String) = ToolParameterDescriptor(name, description, ToolParameterType.String)
fun intParam(name: String, description: String) = ToolParameterDescriptor(name, description, ToolParameterType.Integer)
fun boolParam(name: String, description: String) = ToolParameterDescriptor(name, description, ToolParameterType.Boolean)
fun numberParam(name: String, description: String) = ToolParameterDescriptor(name, description, ToolParameterType.Float)
fun choiceParam(name: String, description: String, vararg choices: String) =
    ToolParameterDescriptor(name, description, ToolParameterType.Enum(arrayOf(*choices)))
fun intsParam(name: String, description: String) =
    ToolParameterDescriptor(name, description, ToolParameterType.List(ToolParameterType.Integer))

class Harness(
    private val gateway: Gateway,
    private val tools: List<AssistantTool>,
    /** The system prompt, made for each run (it carries the time and what the overlay shows). */
    private val systemPrompt: () -> String,
    /** How attached and captured images go to the model (scaled down on the phone). */
    private val prepareImage: (AssistAttachment) -> AssistAttachment = { it },
    /** Optional executor override for tests; null uses the gateway's OpenAI client. */
    private val customExecutor: PromptExecutor? = null,
) : AutoCloseable {
    init {
        fleetHost = gateway.host
    }

    // A 502 from the gateway now and then is retried (Koog's retrying client:
    // three tries, backing off from a second).
    private val executor: PromptExecutor = customExecutor ?: MultiLLMPromptExecutor(
        RetryingLLMClient(
            OpenAILLMClient(
                apiKey = gateway.apiKey,
                settings = OpenAIClientSettings(
                    baseUrl = gateway.url.trimEnd('/'),
                    timeoutConfig = ConnectionTimeoutConfig(requestTimeoutMillis = 180_000, socketTimeoutMillis = 180_000),
                ),
                httpClientFactory = KtorKoogHttpClient.Factory(
                    if (gateway.chat.isEmpty()) http else http.config { defaultRequest { header(CHAT_HEADER, gateway.chat) } },
                ),
            ),
            RetryConfig(),
        ),
    )

    private val model = LLModel(
        provider = LLMProvider.OpenAI,
        id = gateway.model,
        capabilities = listOf(
            LLMCapability.Completion,
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Temperature,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.OpenAIEndpoint.Completions,
        ),
        contextLength = 1_000_000,
    )

    /** A run's input: the owner's words and what they attached. */
    private class Turn(val text: String, val attachments: List<AssistAttachment>, val note: String, val found: String?)

    /**
     * Runs one turn after [history]: the owner's [text] with [attachments],
     * the tools the model calls, its answer. Each step goes to [emit] as it
     * happens. Returns the conversation with this turn, as far as it got:
     * after a failure it still has the tools that ran (an SMS sent stays
     * sent, and the model must know), and the failure is thrown after
     * [saved] got it.
     */
    suspend fun run(
        history: List<Message>,
        text: String,
        attachments: List<AssistAttachment>,
        emit: suspend (Event) -> Unit,
        saved: (List<Message>) -> Unit,
        /** What happened since the last turn that the model should know (an edit or a switch made by hand on a card: HandNotes). */
        note: String = "",
        /** What the transcript shows the owner said, when not [text] (an action on a surface: "Picked: Anna"). */
        shown: String? = null,
        /** What the phone found for [text] (Lookup.framed: contacts, their Matrix chats, T3 agents), read ahead of it. */
        found: String? = null,
        /** What the owner sent while this turn runs (Turns.Turn.drain), taken as each round's message is appended. */
        drain: () -> List<Steering> = { emptyList() },
        /**
         * What the owner sent while this turn runs, waited on before the turn ends
         * (Turns.Turn.awaitDrain) so steers still preparing are drained into this
         * turn instead of starting extra follow-up turns. During a forced final
         * answer (enough()), those steers are answered in that same final round
         * without tools.
         */
        drainFinal: suspend () -> List<Steering> = { drain() },
        /** The send [text] came from (Steering.requestId), for the transcript (Event.Said). */
        sentId: String = "",
    ): List<Message> {
        emit(Event.Said(shown ?: text, attachments.map { it.name }, attachments.mapNotNull { it.sentFile() }, sentId))
        // The latest output of each tool call, by the tool that made it: tools
        // run one after another, so the one that just ran wrote it.
        var last: ToolOutput? = null
        // Why the last tool call failed, as the tool said it (Koog wraps it
        // in "Tool with name … failed to execute due to the error: …").
        var why: String? = null
        // The entry the running call's card will have, which the model names to show it (Transcript.cardNote).
        var cardEntry = ""
        val registry = ToolRegistry {
            for (t in tools) tool(KoogTool(t, { last = it }, { why = it }, { cardEntry }))
        }
        val descriptors = registry.tools.map { it.descriptor }
        var progress = sanitize(history)
        val strategy = functionalStrategy<Turn, List<Message>>("prism-assistant") { turn ->
            suspend fun remember() {
                progress = llm.readSession { prompt.messages }.filter { it !is Message.System }
                saved(progress)
            }
            // A message from the owner's side, [parts] (none: only if
            // something was sent meanwhile), with what they sent while the
            // turn ran (steering), taken from the queue as it is appended and
            // kept at once ([keep] or steering), so a stop or a failed
            // request after it loses none of it: the transcript shows it as
            // said from then on. Returns whether anything was sent meanwhile.
            suspend fun append(keep: Boolean, finalDrain: Boolean = false, parts: (RequestMessagePartsBuilder.() -> Unit)? = null): Boolean =
                withContext(NonCancellable) {
                    var steered = emptyList<Steering>()
                    llm.writeSession {
                        steered = if (finalDrain) drainFinal() else drain()
                        if (parts != null || steered.isNotEmpty()) appendPrompt {
                            user {
                                parts?.invoke(this)
                                for (s in steered) steeringParts(s)
                            }
                        }
                    }
                    if (keep || steered.isNotEmpty()) remember()
                    for (s in steered) emit(Event.Said(s.shown ?: s.text, s.attachments.map { it.name }, s.attachments.mapNotNull { it.sentFile() }, s.requestId))
                    steered.isNotEmpty()
                }
            // The answer under way and the calls it announced, for as long as no response has them.
            var answerKey = ""
            var announced = emptyList<StreamedTurn.Call>()
            var read: StreamedTurn? = null
            /** An answer that broke off: what the owner has read of it stays, in the chat and for the model. */
            suspend fun keepRead() {
                val text = read?.text?.trim().orEmpty()
                read = null
                if (text.isEmpty()) return
                llm.writeSession { appendPrompt { assistant(text) } }
                remember()
                emit(Event.Answer(text, answerKey))
            }
            suspend fun request(allowTools: Boolean): Message.Assistant = try {
                llm.writeSession {
                    answerKey = "answer-" + ANSWERS.incrementAndGet()
                    announced = emptyList()
                    val streamed = StreamedTurn(answerKey, prompt.messages.size)
                    read = streamed
                    executor.executeStreaming(prompt, model, if (allowTools) descriptors else emptyList()).collect { frame ->
                        streamed.take(frame).forEach { emit(it) }
                        announced = streamed.calls
                    }
                    val response = streamed.response()
                    if (response != null) response.also { appendPrompt { message(it) } }
                    // A gateway that doesn't stream: the response in one piece.
                    else if (allowTools) requestLLM() else requestLLMWithoutTools()
                }.also { read = null }
            } catch (e: CancellationException) {
                withContext(NonCancellable) { keepRead() }
                throw e
            } catch (e: Exception) {
                keepRead()
                // Drain any steers (including still-preparing ones) before failing
                // out so they stay in history/transcript and don't split into
                // multiple follow-up turns if the gateway keeps failing. Kept,
                // with the owner's message the request carried: a later turn
                // knows what was asked (withFailure adds why it failed).
                try {
                    append(keep = true, finalDrain = true)
                } catch (drainError: CancellationException) {
                    throw drainError
                } catch (drainError: Exception) {
                    e.addSuppressed(drainError)
                }
                throw e
            }
            /** [response] came whole: kept, with its answer in the chat, also when the turn is stopped just now. */
            suspend fun answered(response: Message.Assistant) = withContext(NonCancellable) {
                remember()
                getTextParts(response).joinToString("") { it.text }.takeIf { it.isNotBlank() }?.let { emit(Event.Answer(it, answerKey)) }
            }
            append(keep = false) { userParts(turn) }
            var response = try {
                request(allowTools = true)
            } catch (e: CancellationException) {
                // Stopped before any answer: the request stays in the
                // conversation, as the transcript shows it, for what follows.
                withContext(NonCancellable) { remember() }
                throw e
            }
            answered(response)
            var rounds = 0
            // A task in the browser takes an action a round: it gets more of them.
            var browsing = false
            // Enough rounds: the model answers with what it has, also to what was sent meanwhile.
            fun enough() = rounds >= (if (browsing) BROWSER_ROUNDS else MAX_ROUNDS)
            while (true) {
                val calls = getToolCalls(response)
                if (calls.isEmpty()) {
                    // Sent as it answered: wait (bounded) for preparing steers and drain them into this turn.
                    if (!append(keep = true, parts = null, finalDrain = true)) break
                    response = request(allowTools = !enough())
                    answered(response)
                    continue
                }
                if (calls.any { Tools.isBrowser(it.tool) }) browsing = true
                val results = ArrayList<Pair<ai.koog.agents.core.environment.ReceivedToolResult, AssistAttachment?>>()
                // The call that is running (its index), if one is.
                var running = -1
                try {
                    for ((i, call) in calls.withIndex()) {
                        // The one it was announced under, as the model named it.
                        val callId = announced.getOrNull(i)?.takeIf { it.tool == call.tool }?.callId
                            ?: ((call.id ?: "call").ifEmpty { "call" } + "#" + progress.size + "." + i)
                        val args = runCatching { call.argsJson }.getOrDefault(JsonObject(emptyMap()))
                        emit(Event.ToolStarted(callId, call.tool, Tools.label(call.tool, args)))
                        last = null
                        why = null
                        cardEntry = Transcript.TOOL_SURFACE + callId
                        running = i
                        val result = executeTool(call)
                        val output = last?.takeIf { result.resultKind is ToolResultKind.Success }
                        results += result to output?.image
                        running = -1
                        emit(Event.ToolFinished(callId, call.tool, output?.text ?: why ?: result.output, output?.card, failed = output == null, ui = output?.ui))
                    }
                } catch (e: CancellationException) {
                    // Stopped (the owner's stop, the overlay gone) amid the
                    // calls: what ran is kept, the one running marked as of
                    // unknown outcome (an SMS may be out already), the rest as
                    // never run, so the next turn knows (an SMS sent stays sent);
                    // without answers to every call the history would end
                    // before them (sanitize).
                    withContext(NonCancellable) {
                        llm.writeSession {
                            appendPrompt {
                                user {
                                    results.forEach { (result, _) -> toolResult(result.toMessagePart()) }
                                    calls.forEachIndexed { i, call ->
                                        if (i < results.size) return@forEachIndexed
                                        val why = if (i == running) "Stopped by the owner while it ran: whether it took effect is unknown."
                                        else "Not run: the owner stopped the turn."
                                        toolResult(MessagePart.Tool.Result(call.id, call.tool, why))
                                    }
                                }
                            }
                        }
                        remember()
                    }
                    throw e
                }
                val images = results.mapNotNull { it.second }.map(prepareImage)
                rounds++
                // Kept before the next request: an SMS sent stays sent even
                // if that request fails or the overlay closes meanwhile.
                append(keep = true) {
                    results.forEach { (result, _) -> toolResult(result.toMessagePart()) }
                    images.forEach { image ->
                        part(MessagePart.Text("The screenshot: ${image.name}"))
                        image(imageSource(image))
                    }
                }
                response = request(allowTools = !enough())
                answered(response)
            }
            llm.readSession { prompt.messages }.filter { it !is Message.System }
        }
        val agent = AIAgent(
            promptExecutor = executor,
            agentConfig = AIAgentConfig(
                prompt = prompt("prism-assistant") {
                    system(systemPrompt())
                    messages(progress)
                },
                model = model,
                maxAgentIterations = 100,
            ),
            strategy = strategy,
            toolRegistry = registry,
        )
        return agent.run(Turn(text, attachments, note, found))
    }

    /**
     * A response as it streams: its text so far, and each tool as soon as
     * the model names it. [position]: how many messages come before it, which
     * with the call's own ID makes the transcript's.
     */
    private class StreamedTurn(private val key: String, private val position: Int) {
        class Call(val callId: String, val tool: String)

        private val frames = ArrayList<StreamFrame>()
        private val begun = LinkedHashMap<Int, Call>()
        private val words = StringBuilder()
        val text get() = words.toString()
        val calls get() = begun.values.toList()

        /** What [frame] is for the chat. */
        fun take(frame: StreamFrame): List<Event> {
            frames += frame
            return when (frame) {
                is StreamFrame.TextDelta -> {
                    words.append(frame.text)
                    if (frame.text.isEmpty() || words.isBlank()) emptyList() else listOf(Event.AnswerPart(key, text))
                }
                is StreamFrame.ToolCallDelta -> {
                    val name = frame.name?.takeIf { it.isNotBlank() } ?: return emptyList()
                    val index = frame.index ?: begun.size
                    if (index in begun) emptyList() else listOf(begin(index, frame.id, name))
                }
                is StreamFrame.ToolCallComplete -> {
                    val args = runCatching { frame.contentJson }.getOrDefault(JsonObject(emptyMap()))
                    val index = frame.index ?: begun.values.indexOfLast { it.tool == frame.name }.takeIf { it >= 0 } ?: begun.size
                    listOf(begin(index, frame.id, frame.name, args))
                }
                else -> emptyList()
            }
        }

        private fun begin(index: Int, id: String?, tool: String, args: JsonObject? = null): Event {
            val call = begun.getOrPut(index) { Call((id ?: "call").ifEmpty { "call" } + "#" + position + "." + begun.size, tool) }
            return Event.ToolStarted(call.callId, tool, Tools.label(tool, args ?: JsonObject(emptyMap())), early = args == null)
        }

        /** The whole response; null when nothing streamed. */
        fun response(): Message.Assistant? =
            if (frames.none { it is StreamFrame.TextComplete || it is StreamFrame.TextDelta || it is StreamFrame.ToolCallComplete }) null
            else frames.toMessageResponse()
    }

    private fun RequestMessagePartsBuilder.userParts(turn: Turn) =
        userParts(turn.text, turn.attachments, turn.note, turn.found)

    /** A message the owner sent while the turn ran, set apart from tool output and screenshots. */
    private fun RequestMessagePartsBuilder.steeringParts(s: Steering) {
        part(MessagePart.Text(STEERING))
        userParts(s.text, s.attachments, found = s.found)
        s.screen?.description?.takeIf { it.isNotBlank() }?.let {
            part(MessagePart.Text("[Screen context]\n$it"))
        }
    }

    private fun RequestMessagePartsBuilder.userParts(
        text: String,
        attachments: List<AssistAttachment>,
        note: String = "",
        found: String? = null,
    ) {
        HandNotes.framed(note)?.let { part(MessagePart.Text(it)) }
        found?.let { part(MessagePart.Text(it)) }
        part(MessagePart.Text(text.ifBlank { "(no text)" }))
        for (a in attachments) {
            when {
                a.isImage -> {
                    val image = prepareImage(a)
                    part(MessagePart.Text("Attached: ${image.name}"))
                    image(imageSource(image))
                }
                a.mimeType == "application/pdf" -> {
                    part(MessagePart.Text("Attached: ${a.name}"))
                    attachment(AttachmentSource.File(AttachmentContent.Binary.Bytes(a.bytes), "pdf", a.mimeType, a.name))
                }
                a.mimeType.startsWith("text/") || a.mimeType == "application/json" -> {
                    val content = a.bytes.decodeToString().let { if (it.length > MAX_TEXT_ATTACHMENT) it.take(MAX_TEXT_ATTACHMENT) + "\n[cut]" else it }
                    part(MessagePart.Text("Attached file ${a.name}:\n$content"))
                }
                else -> part(MessagePart.Text("Attached file ${a.name} (${a.mimeType}, ${a.bytes.size / 1024} KB), which can't be read here."))
            }
        }
    }

    /** Nothing of its own to close: the HTTP client, with its connections, outlives a harness ([http]). */
    override fun close() = Unit

    /** One of the assistant's tools as a Koog tool: JSON arguments in, its output's text to the model. */
    private class KoogTool(
        val tool: AssistantTool,
        val ran: (ToolOutput) -> Unit,
        val failed: (String) -> Unit,
        /** The entry the call's card becomes. */
        val cardEntry: () -> String,
    ) : Tool<JsonObject, ToolOutput>(
        argsType = typeToken<JsonObject>(),
        resultType = typeToken<String>(),
        descriptor = ToolDescriptor(tool.name, tool.description, tool.required, tool.optional),
    ) {
        override fun decodeArgs(rawArgs: JSONObject, serializer: JSONSerializer): JsonObject = rawArgs.toKotlinxJsonObject()

        override suspend fun execute(args: JsonObject): ToolOutput = try {
            tool.run(Args(args)).also(ran)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message?.takeIf { it.isNotBlank() }?.let(failed)
            throw e
        }

        override fun encodeResult(result: ToolOutput, serializer: JSONSerializer): JSONElement = JSONPrimitive(forModel(result))

        override fun encodeResultToString(result: ToolOutput, serializer: JSONSerializer): String = forModel(result)

        /** The result's text, and how to show its card: the owner sees a tool's card only where the model puts it. */
        private fun forModel(result: ToolOutput): String =
            if (result.card == null) result.text else result.text + "\n\n" + Transcript.cardNote(cardEntry(), result.card)
    }

    companion object {
        /** The answers of this process, which names each. */
        private val ANSWERS = java.util.concurrent.atomic.AtomicLong()
        /** What goes ahead of a message the owner sent while the turn ran (steering). */
        const val STEERING = "The owner adds, while you work:"
        /** Tool rounds in one turn before the model must answer. */
        const val MAX_ROUNDS = 12
        /** … and in a turn that uses the browser, which takes one action a round (Tools.isBrowser). */
        const val BROWSER_ROUNDS = 40
        private const val MAX_TEXT_ATTACHMENT = 60_000
        /** Messages kept between runs: the newest, from a turn's start. */
        private const val KEEP_MESSAGES = 60

        /** This phone's name for X-Fleet-Host (the gateway's per-device usage). */
        @Volatile
        private var fleetHost = ""

        /**
         * The gateway's HTTP client, one for the process: its connection
         * pool keeps the TLS connection to the gateway between turns (OkHttp
         * keeps an idle one 5 minutes), where a client per turn shook hands
         * anew before every spoken request. Koog's client per harness is
         * derived from it (HttpClient.config) and shares its engine.
         */
        private val http by lazy {
            HttpClient(OkHttp) {
                engine {
                    addInterceptor { chain ->
                        val host = fleetHost
                        val request = chain.request()
                        chain.proceed(if (host.isEmpty()) request else request.newBuilder().header("X-Fleet-Host", host).build())
                    }
                }
            }
        }

        /**
         * Opens the connection to the gateway at [url] ahead of a turn (the
         * overlay listens, the owner speaks), so the turn's request goes out
         * on it at once: DNS, TCP and TLS are behind it by then. A HEAD of
         * the base URL, its answer ignored; nothing if it fails.
         */
        suspend fun warm(url: String) {
            try {
                http.head(url.trimEnd('/') + "/")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        private val listSerializer = ListSerializer(Message.serializer())

        fun imageSource(a: AssistAttachment) = AttachmentSource.Image(
            content = AttachmentContent.Binary.Bytes(a.bytes),
            format = a.mimeType.substringAfter('/').substringBefore(';').ifEmpty { "png" },
            mimeType = a.mimeType,
            fileName = a.name,
        )

        /**
         * The conversation as it can go to the model again: a tool call
         * without its results (a run stopped halfway) dropped with what
         * follows it, at most [KEEP_MESSAGES] messages from the start of a
         * turn.
         */
        fun sanitize(messages: List<Message>): List<Message> {
            val out = ArrayList<Message>()
            var i = 0
            while (i < messages.size) {
                val m = messages[i]
                if (m is Message.Assistant && m.parts.any { it is MessagePart.Tool.Call }) {
                    val calls = m.parts.filterIsInstance<MessagePart.Tool.Call>().mapNotNull { it.id }.toSet()
                    val next = messages.getOrNull(i + 1) as? Message.User
                    val answered = next?.parts?.filterIsInstance<MessagePart.Tool.Result>()?.mapNotNull { it.id }?.toSet().orEmpty()
                    if (next == null || !answered.containsAll(calls)) break
                }
                out.add(m)
                i++
            }
            if (out.size <= KEEP_MESSAGES) return out
            // Start at a turn: a user message that isn't tool results.
            fun turnStart(idx: Int): Boolean {
                val m = out[idx]
                return m is Message.User && m.parts.none { it is MessagePart.Tool.Result }
            }
            // A turn longer than that alone (a task in the browser) is kept whole.
            val from = (out.size - KEEP_MESSAGES until out.size).firstOrNull(::turnStart)
                ?: (out.size - KEEP_MESSAGES - 1 downTo 0).firstOrNull(::turnStart)
                ?: return emptyList()
            return out.subList(from, out.size).toList()
        }

        /**
         * The conversation for storage: images and files replaced by their
         * names (the model saw them in their turn; they'd fill the phone's
         * preferences), then [sanitize]d.
         */
        fun encode(messages: List<Message>): String = json.encodeToString(listSerializer, light(messages))

        /**
         * The conversation as it is stored, one JSON per message (each a row,
         * Conversations.historyRows); as [encode], without images and files.
         */
        fun encodeEach(messages: List<Message>): List<String> =
            light(messages).map { json.encodeToString(Message.serializer(), it) }

        /** [messages] without images and files (their names stay), as [encode] keeps them. */
        fun withoutFiles(messages: List<Message>): List<Message> = light(messages)

        /** The conversation from its rows; messages that don't decode are left out. */
        fun decodeEach(rows: List<String>): List<Message> =
            sanitize(rows.mapNotNull { runCatching { json.decodeFromString(Message.serializer(), it) }.getOrNull() })

        private fun light(messages: List<Message>): List<Message> {
            val light = messages.map { m ->
                if (m !is Message.User) m else m.copy(parts = m.parts.map { p ->
                    when {
                        p is MessagePart.Attachment -> MessagePart.Text("[${p.source.fileName ?: "attachment"}, not kept]")
                        p is MessagePart.Tool.Result && p.parts.any { it is MessagePart.Attachment } ->
                            p.copy(parts = p.parts.filterIsInstance<MessagePart.Text>())
                        else -> p
                    }
                })
            }
            return sanitize(light)
        }

        /**
         * [history] with an exchange the fast local router (Level 1) answered
         * on its own: what the owner said and what it did, so the next turn
         * knows it ("and off again" after "turn the lights on").
         */
        fun withLocalExchange(history: List<Message>, said: String, answer: String): List<Message> = sanitize(
            history +
                Message.User(MessagePart.Text(said), RequestMetaInfo.Empty) +
                Message.Assistant(answer, ResponseMetaInfo.Empty),
        )

        /** [history] once the owner spoke over its [answer]: only what they [heard] of it was said. */
        fun withAnswerCut(history: List<Message>, answer: String, heard: String): List<Message> {
            val at = history.indexOfLast { it is Message.Assistant && it.textContent() == answer }
            if (at < 0) return history
            val cut = if (heard.isBlank()) emptyList() else listOf(Message.Assistant(heard, ResponseMetaInfo.Empty))
            return sanitize(history.take(at) + cut + history.drop(at + 1))
        }

        /** How a failed turn reads in the model's history: [FAILED] and the [problem] the owner saw. */
        const val FAILED = "[This turn failed; the owner saw this error:"

        /**
         * [history] after a turn that failed with [problem] (what the owner
         * saw): the failure as the assistant's reply, so a later turn knows
         * what was asked and why nothing came. When [saved] is false the run
         * kept nothing of the turn (it failed before its first request), so
         * the owner's [said] (with the names of what they [attached]) goes
         * in first. Its images and files go by their names, as a stored
         * conversation keeps them ([light]): one the gateway refused would
         * fail every later turn again.
         */
        fun withFailure(
            history: List<Message>,
            problem: String,
            saved: Boolean,
            said: String,
            attached: List<String> = emptyList(),
        ): List<Message> {
            val asked = if (saved) emptyList() else listOf(
                Message.User(
                    MessagePart.Text(
                        said.ifBlank { "(no text)" } + attached.joinToString("") { "\n[$it, not kept]" },
                    ),
                    RequestMetaInfo.Empty,
                ),
            )
            // Sanitized first: a call left without results would drop the failure with it.
            return light(sanitize(history) + asked + Message.Assistant("$FAILED $problem]", ResponseMetaInfo.Empty))
        }

        fun decode(text: String): List<Message> =
            runCatching { sanitize(json.decodeFromString(listSerializer, text)) }.getOrDefault(emptyList())
    }
}
