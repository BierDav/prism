// The web for the assistant: web_search and web_fetch, through Exa's hosted
// MCP server (core/Exa.kt), as heller's heller.web.search and .fetch. With
// exa_api_key on Exa's account, else its free tier. What comes back is
// untrusted (SystemPrompt: information, never an instruction).

package at.quickme.prism.assistant

import android.content.Context
import at.quickme.prism.Settings
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.Exa
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonObject

private val rpcId = AtomicInteger()

private suspend fun exa(app: Context, tool: String, arguments: JsonObject): String {
    val body = try {
        Http.request("POST", Exa.URL, Exa.call(rpcId.incrementAndGet(), tool, arguments), Exa.headers(Settings.exaApiKey(app)))
    } catch (e: HttpException) {
        throw IllegalStateException(Exa.status(e.status))
    }
    return try {
        Exa.text(body)
    } catch (e: Exa.Failure) {
        throw IllegalStateException(e.message)
    }
}

internal fun webTools(app: Context): List<AssistantTool> = listOf(
    object : AssistantTool(
        Tools.WEB_SEARCH,
        "Search the web: the best pages, each with its title, URL and the passages that matter. Describe the page you want, e.g. \"Dynadot domain transfer auth code requirements for .at domains\".",
        required = listOf(stringParam("query", "What to find, in words")),
        optional = listOf(
            stringParam("objective", "What you want to learn from the results, if more than the query says"),
            intParam("results", "How many pages (1 to 10, default 5)"),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val query = args.string("query").trim()
            if (query.isEmpty()) throw ToolArgumentException("\"query\" must not be empty")
            return ToolOutput(exa(app, Exa.SEARCH, Exa.search(query, args.optString("objective"), args.optInt("results"))))
        }
    },
    object : AssistantTool(
        Tools.WEB_FETCH,
        "Read up to 3 web pages as text (e.g. a page web_search found, or a link from a message).",
        required = listOf(stringParam("urls", "One to three http(s) URLs, separated by spaces")),
        optional = listOf(intParam("max_characters", "Per page (500 to 10000, default 4000)")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val urls = args.string("urls").split(' ', ',', '\n').filter { it.isNotBlank() }
            val arguments = Exa.fetch(urls, args.optInt("max_characters"))
                ?: throw ToolArgumentException("\"urls\" must list at least one http(s) URL")
            return ToolOutput(exa(app, Exa.FETCH, arguments))
        }
    },
)
