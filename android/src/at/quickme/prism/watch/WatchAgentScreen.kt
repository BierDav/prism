// One agent on the watch (WatchAgentActivity), opened from the agents on
// WatchActivity: its state and latest steps, as the phone's agent screen
// shows them (AssistConversation.kt), and what the owner can do there: reply
// into its thread (spoken, written down by the phone's dictation, or typed),
// answer its question, or stop it.
//
// The steps come from the phone (WatchSide.agent, PhoneHub), which reads
// them live from the agent's T3: when the screen opens, after a reply or a
// stop, and every few seconds while the agent works and the screen is on
// (it goes off as usual: only listening and sending keep it on).

package at.quickme.prism.watch

import android.Manifest
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.Text
import androidx.wear.input.RemoteInputIntentHelper
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** One agent: its latest steps, and reply, answer or stop. */
class WatchAgentActivity : ComponentActivity() {
    companion object {
        private const val EXTRA_ID = "agent"
        private const val REPLY = "reply"

        /** How often the steps of a working agent are fetched while the screen is on. */
        private const val REFRESH_MS = 5_000L

        fun intent(c: Context, id: String): Intent = Intent(c, WatchAgentActivity::class.java)
            .putExtra(EXTRA_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    private enum class Phase { IDLE, LISTENING, WRITING, SENDING }

    private var id = ""
    /** The agent as its steps last came, else as the list has it. */
    private var fetched by mutableStateOf<WatchAgent?>(null)
    private var steps by mutableStateOf<List<AgentStep>?>(null)
    /** Why the steps didn't come (the last fetch); [notice]: why a reply, a stop or the mic didn't. */
    private var problem by mutableStateOf<String?>(null)
    private var notice by mutableStateOf<String?>(null)
    private var phase by mutableStateOf(Phase.IDLE)
    /** What the phone wrote down of the owner's words, to send or not. */
    private var draft by mutableStateOf("")
    /** The text last sent and its request id: sent again, it reaches the agent once. */
    private var sent: Pair<String, String>? = null
    private var level by mutableIntStateOf(0)
    private var stopping by mutableStateOf(false)
    private var voice: WatchVoice? = null
    private var timeout: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WatchSide.start(this)
        id = intent.getStringExtra(EXTRA_ID).orEmpty()
        lifecycleScope.launch {
            WatchSide.voiceEvents.collect { e -> if (e.id == voice?.id) heard(e) }
        }
        follow(at = 0)
        // A follow-up from elsewhere wakes it: the list says so, and the steps follow again.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WatchSide.agents.map { list -> list.agents.firstOrNull { it.id == id } }.distinctUntilChanged().drop(1).collect { follow(at = 0) }
            }
        }
        setContent {
            // The screen stays on only while the mic records or a reply goes: the polling stops when it goes off.
            LaunchedEffect(phase) {
                if (phase == Phase.IDLE) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            val list by WatchSide.agents.collectAsState()
            val inbox by WatchSide.inbox.collectAsState()
            val agent = fetched ?: list.agents.firstOrNull { it.id == id }
            val question = inbox.questions.firstOrNull { it.agentId == id || it.threadId == id }
            val typed = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
                val text = r.data?.let { RemoteInput.getResultsFromIntent(it) }?.getCharSequence(REPLY)?.toString()?.trim()
                if (!text.isNullOrEmpty()) {
                    draft = text
                    send(text)
                }
            }
            WatchScreen(agent?.title ?: "Agent") {
                if (agent != null) item { Line(WatchAgents.label(agent, System.currentTimeMillis() / 1000), small = true) }
                val shown = steps
                when {
                    shown == null && problem == null -> item { CircularProgressIndicator() }
                    shown != null && shown.isEmpty() -> item { Line("No steps yet.", small = true) }
                }
                for ((i, s) in shown.orEmpty().withIndex()) item(key = "s:$i") { Step(s) }
                problem?.let { item { Line(it, small = true) } }
                notice?.let { item { Line(it, small = true) } }
                if (question != null) item {
                    Button(
                        onClick = { startActivity(WatchQuestionActivity.intent(this@WatchAgentActivity, question.id)) },
                        label = { Text("Answer its question") },
                        secondaryLabel = { Text(question.questions.firstOrNull()?.question.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                when (phase) {
                    Phase.LISTENING -> {
                        item { Line(draft.ifEmpty { if (level > 0) "Listening…" else "Starting the mic…" }) }
                        item {
                            FilledTonalButton(onClick = { voice?.stop() }, label = { Text("Done") }, modifier = Modifier.fillMaxWidth())
                        }
                        item {
                            OutlinedButton(onClick = { cancelVoice() }, label = { Text("Cancel") }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                    Phase.WRITING, Phase.SENDING -> {
                        if (draft.isNotEmpty()) item { Line(draft) }
                        item { CircularProgressIndicator() }
                    }
                    Phase.IDLE -> {
                        if (draft.isNotEmpty()) {
                            item { Line("“$draft”") }
                            item {
                                Button(onClick = { send(draft) }, label = { Text("Send") }, modifier = Modifier.fillMaxWidth())
                            }
                            item {
                                OutlinedButton(onClick = { draft = ""; listen() }, label = { Text("Say it again") }, modifier = Modifier.fillMaxWidth())
                            }
                            item {
                                OutlinedButton(onClick = { draft = "" }, label = { Text("Discard") }, modifier = Modifier.fillMaxWidth())
                            }
                        } else {
                            item {
                                Button(
                                    onClick = { listen() },
                                    label = { Text(if (agent?.active == true) "Tell it" else "Follow up") },
                                    secondaryLabel = { Text("Speak") },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            item {
                                FilledTonalButton(
                                    onClick = {
                                        val i = RemoteInputIntentHelper.createActionRemoteInputIntent()
                                        RemoteInputIntentHelper.putRemoteInputsExtra(i, listOf(RemoteInput.Builder(REPLY).setLabel("To the agent").build()))
                                        typed.launch(i)
                                    },
                                    label = { Text("Type") },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            if (agent?.active == true) item {
                                if (stopping) {
                                    CircularProgressIndicator()
                                } else {
                                    OutlinedButton(onClick = { stop() }, label = { Text("Stop it") }, modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // The screen went off or away: the mic doesn't stay on for it.
        if (phase == Phase.LISTENING) cancelVoice()
    }

    override fun onDestroy() {
        voice?.cancel()
        voice = null
        super.onDestroy()
    }

    private fun listed(): WatchAgent? = WatchSide.agents.value.agents.firstOrNull { it.id == id }

    /** The agent's steps from the phone; a failure keeps those shown and says why. */
    private suspend fun refresh() {
        val r = WatchSide.agent(this, id, "activity")
        problem = r.error
        steps(r)
    }

    /** The agent and its steps as a reply has them. */
    private fun steps(r: AgentReply) {
        r.agent?.let {
            fetched = it
            steps = r.steps
        }
    }

    /** Sends [text] into the agent's thread; it stays the draft until the phone says it went. */
    private fun send(text: String) {
        if (phase == Phase.SENDING) return
        phase = Phase.SENDING
        notice = null
        val request = sent?.takeIf { it.first == text }?.second ?: java.util.UUID.randomUUID().toString()
        sent = text to request
        lifecycleScope.launch {
            val r = WatchSide.agent(this@WatchAgentActivity, id, "send", text, id = request)
            phase = Phase.IDLE
            notice = r.error
            steps(r)
            // Refused for good: a retry is a new request.
            if (r.error != null && !r.retry) sent = null
            if (r.error == null) {
                draft = ""
                sent = null
                // A follow-up wakes it: the steps follow while it works.
                follow(at = REFRESH_MS)
            }
        }
    }

    private fun stop() {
        stopping = true
        notice = null
        lifecycleScope.launch {
            val r = WatchSide.agent(this@WatchAgentActivity, id, "stop")
            notice = r.error
            steps(r)
            stopping = false
        }
    }

    private var following: Job? = null

    /**
     * Fetches the steps after [at] ms, and again every few seconds while the
     * agent works; each time the screen comes back on, too.
     */
    private fun follow(at: Long) {
        following?.cancel()
        following = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                delay(at)
                while (true) {
                    refresh()
                    // After a failed fetch it goes on while either the last fetch or the list says it works.
                    val working = if (problem == null) {
                        (fetched ?: listed())?.active == true
                    } else {
                        fetched?.active == true || listed()?.active == true
                    }
                    if (!working) break
                    delay(REFRESH_MS)
                }
            }
        }
    }

    // --- Spoken replies, written down by the phone (WatchVoice) ---

    private fun listen() {
        cancelVoice()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            notice = "Prism needs the microphone."
            return
        }
        notice = null
        draft = ""
        level = 0
        phase = Phase.LISTENING
        val v = WatchVoice(this, object : WatchVoice.Listener {
            override fun ready() = Unit
            override fun level(level: Int) {
                this@WatchAgentActivity.level = maxOf(1, level)
            }
            override fun failed(message: String) {
                stopped(message)
            }
        })
        voice = v
        v.start()
        timeout = lifecycleScope.launch {
            delay(WatchVoice.MAX_MS + 30_000)
            if (voice === v) stopped("The phone hasn't answered.")
        }
    }

    /** The phone's dictation of the current listening (PhoneVoice). */
    private fun heard(e: VoiceEvent) {
        when (e.kind) {
            "writing" -> {
                voice?.stop()
                phase = Phase.WRITING
            }
            "heard" -> draft = e.text
            "text" -> {
                voice = null
                timeout?.cancel()
                if (e.text.isBlank()) stopped("I didn't hear anything.") else {
                    draft = e.text.trim()
                    phase = Phase.IDLE
                }
            }
            "nothing" -> stopped("I didn't hear anything.")
            "failed" -> stopped(e.text.ifEmpty { "The phone couldn't write it down." })
        }
    }

    /** Listening ended without the phone's text: [why]; words heard so far stay as the draft. */
    private fun stopped(why: String) {
        voice?.cancel()
        voice = null
        timeout?.cancel()
        phase = Phase.IDLE
        if (draft.isEmpty()) notice = why
    }

    private fun cancelVoice() {
        voice?.cancel()
        voice = null
        timeout?.cancel()
        draft = ""
        if (phase == Phase.LISTENING || phase == Phase.WRITING) phase = Phase.IDLE
    }
}

@androidx.compose.runtime.Composable
private fun Step(s: AgentStep) {
    val colors = MaterialTheme.colorScheme
    when (s.kind) {
        "user" -> Text(
            s.text,
            style = MaterialTheme.typography.bodySmall,
            color = colors.primary,
            textAlign = TextAlign.End,
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
        )
        "answer" -> Text(
            s.text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
        )
        else -> Text(
            (if (s.running) "… " else if (s.failed) "✕ " else "· ") + s.text,
            style = MaterialTheme.typography.labelSmall,
            color = if (s.failed) colors.error else colors.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 1.dp),
        )
    }
}
