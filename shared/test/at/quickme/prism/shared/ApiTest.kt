package at.quickme.prism.shared

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The API's objects, the client against a fake server, and push: for every
 *  platform's runner. [relayUrl] serves `/prism-events/json` (pushStreamLines),
 *  `/prism-events,gmessages-phone/json` (multiTopicLines) and refuses
 *  `/prism-events,refused/json` (403). */
suspend fun apiTests(relayUrl: String) {
    objectTests()
    clientTests()
    pushTests(relayUrl)
}

/** What the relay test server streams: a keepalive, two messages and junk. */
val pushStreamLines = listOf(
    """{"id":"k1","event":"keepalive","topic":"prism-events"}""",
    """{"id":"m1","event":"message","topic":"prism-events","message":"{\"v\":1,\"type\":\"alert.firing\",\"key\":\"alert.firing:42\",\"time\":100,\"title\":\"#42 brew-update\",\"severity\":\"warning\",\"alertId\":42}"}""",
    """not json""",
    """{"id":"m2","event":"message","topic":"prism-events","message":"{\"v\":1,\"type\":\"app.release\",\"key\":\"r\",\"package\":\"at.quickme.prism\",\"versionCode\":7}"}""",
)

/** The same subscription with an extra topic: its message goes to onOther, not to messages. */
val multiTopicLines = listOf(
    pushStreamLines[1],
    """{"id":"g1","event":"message","topic":"gmessages-phone","message":"{\"v\":1,\"type\":\"ping\",\"id\":\"p1\"}"}""",
    """{"id":"x1","event":"message","topic":"elsewhere","message":"not ours"}""",
    pushStreamLines[3],
)

private fun objectTests() {
    val json = PrismClient.json
    // The contract's examples, with Go's nulls for empty lists and maps.
    val alert = json.decodeFromString(
        Alert.serializer(),
        """{"id":42,"kind":"machine_event","name":"brew-update","alertname":"HostCheckFailed","category":"Machines",
           "severity":"bogus","host":"david-mb","labels":null,"state":"open","startsAt":9999999,"createdAt":100,
           "agents":[{"id":"mcp:launch:9e47","title":"","alertId":42,"state":"running","questionPending":true,
                      "t3":{"environmentId":"65bb","threadId":"mcp:launch:9e47","host":"david-mb"}}],"new":1}""",
    )
    check(alert.title == "brew-update" && alert.level == Severity.WARNING && alert.labels.isEmpty()) { "alert: $alert" }
    check(alert.machineEvent && alert.since(now = 200) == 100L) { "a start in the future falls back to createdAt" }
    val agent = alert.agents.single()
    check(agent.status == "waiting" && agent.active && agent.displayTitle == "Agent") { "agent: $agent" }
    check(agent.link == "t3code://threads/65bb/mcp%3Alaunch%3A9e47") { "link: ${agent.link}" }
    // GET /v1/threads (rocky-prism-ffi's api.rs).
    val threads = json.decodeFromString(
        RunningThreadList.serializer(),
        """{"threads":[{"id":"t1","environmentId":"65bb","host":"david-mb","projectId":"repo:x/prism","project":"prism",
           "title":"Fix the build","status":"waiting","agentId":"","createdAt":100,"updatedAt":120,"seenAt":130,"future":1},
          {"id":"t2","status":"running","project":"prism","title":"  "}]}""",
    ).threads
    check(threads.size == 2 && threads[0].waiting && threads[0].label == "Fix the build") { "threads: $threads" }
    check(T3Links.app(threads[0].environmentId, threads[0].id) == "t3code://threads/65bb/t1") { "thread link" }
    check(!threads[1].waiting && threads[1].label == "prism" && threads[1].host.isEmpty()) { "thread: ${threads[1]}" }
    check(threads[1].projectLook == null) { "no project, no project icon" }
    val look = json.decodeFromString(
        RunningThread.serializer(),
        """{"id":"t3","projectId":"repo:x/prism","project":"prism","projectIcon":null,"projectFavicon":"rev-1"}""",
    ).projectLook
    check(look != null && look.usesFavicon && look.favicon == "rev-1") { "favicon look: $look" }
    val chosen = json.decodeFromString(
        RunningThread.serializer(),
        """{"id":"t4","projectId":"repo:x/prism","projectIcon":{"kind":"emoji","emoji":"🚀"},"projectFavicon":"rev-1"}""",
    ).projectLook
    check(chosen != null && !chosen.usesFavicon && chosen.icon?.emoji == "🚀") { "chosen icon wins: $chosen" }
    // GET /v1/publications' objects (rocky-prism-ffi's api.rs).
    val publication = json.decodeFromString(
        Publication.serializer(),
        """{"publicationId":"p-1","machine":"david-mm","name":"demo","code":"4821","url":"https://demo.quickme.at/",
           "shortUrl":"https://quickme.at/4821","target":"localhost:5173","title":"","authenticated":true,
           "state":"ended","endReason":"expired","createdAt":100,"expiresAt":220,"deadline":0,"verifiedAt":110,"endedAt":220}""",
    )
    check(publication.host == "demo.quickme.at" && publication.shortLink == "quickme.at/4821") { "links: $publication" }
    check(!publication.live && publication.about == "localhost:5173" && publication.authenticated) { "publication: $publication" }
    check(publication.endText == "Lost touch with david-mm") { "end: ${publication.endText}" }
    check(json.decodeFromString(Alert.serializer(), """{"id":1,"name":"","alertname":"X","agents":null}""").title == "X")

    val groups = groupAlerts(
        listOf(
            Alert(id = 1, category = "Storage", severity = "warning", createdAt = 10),
            Alert(id = 2, category = "Storage", severity = "critical", createdAt = 5),
            Alert(id = 3, category = "Nonsense", createdAt = 1),
            Alert(id = 4, category = "Machines", severity = "warning", createdAt = 20),
            Alert(id = 5, category = "Storage", severity = "warning", createdAt = 30),
        ),
        now = 100,
    )
    check(groups.map { g -> g.category to g.alerts.map { it.id } } ==
        listOf("Machines" to listOf(4L), "Storage" to listOf(2L, 5L, 1L), "Other" to listOf(3L))) { "groups: $groups" }

    val metrics = json.decodeFromString(
        HostMetricsList.serializer(),
        """{"time":5,"hosts":[{"name":"david-mb","online":true,"cpu":null,"cores":18,"load":null,
            "memory":{"used":1,"total":4},"swap":null,"disk":{"mount":"/","used":3,"total":4},
            "network":{"receive":1.5,"transmit":2},"battery":{"level":0.5,"charging":true},
            "history":{"start":1,"step":120,"cpu":[0.2,null],"memory":[]}}]}""",
    )
    val host = metrics.hosts.single()
    check(host.cpu == null && host.load.isEmpty() && host.memory?.share == 0.25 && host.disk?.usage?.share == 0.75) { "host: $host" }
    check(host.history?.cpu == listOf(0.2, null) && host.network?.transmit == 2.0) { "history: ${host.history}" }
    // An older server's `disk` alone still gets its bar.
    check(host.disks.map { it.mount } == listOf("/")) { "disks: ${host.disks}" }

    val model = json.decodeFromString(
        ModelSettings.serializer(),
        """{"model":{"instanceId":"codex","provider":"codex","model":"codex-david/gpt-6.1-sol"},
            "reasoning":{"current":"","default":"medium","levels":["low","medium"]},
            "models":[{"instanceId":"codex","model":"a/x"},{"instanceId":"claude","model":"y"},{"instanceId":"codex","model":"z"}]}""",
    )
    check(model.model.shortName == "gpt-6.1-sol" && model.reasoning?.label == "medium") { "model: $model" }
    check(model.grouped.map { g -> g.instance to g.models.map { it.model } } == listOf("codex" to listOf("a/x", "z"), "claude" to listOf("y")))

    val q = Question(
        id = "c0/b6", title = "Clean up",
        questions = listOf(
            QuestionItem(id = "colour", multiSelect = false, options = listOf(QuestionOption("Red"), QuestionOption("Blue"))),
            QuestionItem(id = "parts", multiSelect = true, options = listOf(QuestionOption("A"), QuestionOption("B"))),
            QuestionItem(id = "note"),
            QuestionItem(id = "free", multiSelect = true, options = listOf(QuestionOption("A"))),
        ),
    )
    val body = PrismClient.answerBody(q, mapOf("colour" to listOf("Blue"), "parts" to listOf("A", "B"), "note" to listOf(" hi "), "free" to listOf("mine")), "r1")
    check(body.toString() == """{"answers":{"colour":"Blue","parts":["A","B"],"note":"hi","free":"mine"},"requestId":"r1"}""") { "answer: $body" }

    check(T3Links.encode("mcp:launch/ä b~") == "mcp%3Alaunch%2F%C3%A4%20b~")
    check(T3Links.web("david-mb", "e", "t:1") == "https://david-mb.netbird.cloud:3774/e/t%3A1")
    check(T3Links.app("", "t") == null)
    val id = PrismClient.requestId()
    check(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}").matches(id) && id != PrismClient.requestId()) { "requestId: $id" }

    val pushed = PushMessage.parse("""{"v":1,"type":"agent.question","key":"q:1","threadId":"t","agentId":"","time":1000,"package":"p"}""")
    check(pushed != null && pushed.notificationTag == "agent-t" && pushed.packageName == "p" && pushed.fresh(1000 + 60) && !pushed.fresh(1000 + 3600)) { "push: $pushed" }
    check(PushMessage.parse("""{"v":2,"type":"x"}""") == null && PushMessage.parse("nope") == null)

    // A T3 profile picked as the launch's model: T3 resolves the id or label.
    check(ProfileChoice("review").model == ModelChoice("placement", "placement", "review")) { "profile launch: ${ProfileChoice("review").model}" }

    var kept: List<String> = emptyList()
    val seen = SeenKeys(listOf("a", "b"), limit = 3) { kept = it }
    check(!seen.firstTime("a") && seen.firstTime("c") && seen.firstTime("d") && kept == listOf("b", "c", "d")) { "seen: $kept" }
    check(seen.firstTime("a") && seen.firstTime("") && seen.firstTime("")) { "a dropped key and empty keys are new" }

    // The leader's outbox is at least once (worker/src/push.rs): a leader
    // that fails over after posting posts the same message again. The
    // phone (PrismPush.kt) handles a message only when seen.firstTime(its key).
    val posted = """{"type":"agent.finished","key":"agent.finished:thread-1","time":100,"title":"Agent finished: x","body":"done","agentId":"thread-1","threadId":"thread-1","v":1}"""
    val handled = ArrayList<PushMessage>()
    val phone = SeenKeys(emptyList(), limit = 300) {}
    repeat(2) {
        val m = PushMessage.parse(posted) ?: error("unparsed: $posted")
        if (phone.firstTime(m.key)) handled += m
    }
    check(handled.size == 1 && handled[0].key == "agent.finished:thread-1") { "posted twice, handled: $handled" }
}

private suspend fun clientTests() {
    val sent = ArrayList<PrismRequest>()
    var answer = PrismResponse(200, "{}")
    var fail: Exception? = null
    var token: String? = "prism_t"
    val client = PrismClient("https://prism.example/v1/", { token }) { request ->
        sent += request
        fail?.let { throw it }
        answer
    }

    answer = PrismResponse(200, """{"alerts":[{"id":7,"name":"x"}],"more":true}""")
    check(client.alerts("open").single().id == 7L)
    check(sent.last().let { it.url == "https://prism.example/v1/alerts?state=open" && it.method == "GET" && it.token == "prism_t" && it.body == null }) { "GET: ${sent.last()}" }

    answer = PrismResponse(201, """{"agent":{"id":"a1","title":"Fix"}}""")
    check(client.fix(7, " look ", "r1").id == "a1")
    check(sent.last().body == """{"requestId":"r1","instruction":"look"}""") { "fix: ${sent.last()}" }
    client.startAgent("do", null, "update", "r2")
    check(sent.last().let { it.path == "/v1/agents" && it.body == """{"task":"do","request":"update","requestId":"r2"}""" }) { "start: ${sent.last()}" }

    answer = PrismResponse(200, """{"machine":"oracle","models":[{"instanceId":"codex","model":"a/b"}],
        "defaultModel":{"instanceId":"codex","model":"a/b"},"projects":[{"id":"","name":"Scratch folder"}],"defaultProject":""}""")
    val options = client.agentOptions("runner/oracle")
    check(sent.last().path == "/v1/agent-options?target=runner%2Foracle" && options.defaultProject == "")
    answer = PrismResponse(201, """{"agent":{"id":"a2"}}""")
    client.startAgent("do", "runner/oracle", "check", "r5", options.defaultModel, options.defaultProject)
    check(sent.last().body == """{"task":"do","target":"runner/oracle","request":"check","requestId":"r5","projectId":"","model":{"instanceId":"codex","model":"a/b"}}""") {
        "start with selections: ${sent.last()}"
    }

    answer = PrismResponse(200, """{"threads":[{"id":"t1","host":"david-tp","status":"running"}]}""")
    check(client.threads().single().host == "david-tp")
    check(sent.last().let { it.path == "/v1/threads" && it.method == "GET" }) { "threads: ${sent.last()}" }
    answer = PrismResponse(200, """{"projectId":"repo:x/prism","revision":"r","mime":"image/png","data":"AQID"}""")
    check(client.projectFavicon("repo:x/prism")?.bytes()?.toList() == listOf<Byte>(1, 2, 3))
    check(sent.last().path == "/v1/projects/repo%3Ax%2Fprism/favicon") { "favicon: ${sent.last()}" }
    answer = PrismResponse(404, """{"error":"Not found.","code":"not_found"}""")
    check(client.projectFavicon("repo:x/none") == null)

    answer = PrismResponse(409, """{"error":"#7 is no longer open. Give an instruction to work on it anyway.","code":"conflict"}""")
    val conflict = runCatching { client.fix(7, null, "r3") }.exceptionOrNull()
    check(conflict is PrismError && conflict.status == 409 && conflict.code == "conflict" && conflict.message == "#7 is no longer open. Give an instruction to work on it anyway.") { "409: $conflict" }

    answer = PrismResponse(502, "<html>bad gateway</html>")
    val gateway = runCatching { client.questions() }.exceptionOrNull()
    check(gateway is PrismError && gateway.message == "The Prism server answered HTTP 502.") { "502: $gateway" }

    answer = PrismResponse(200, "not json")
    check((runCatching { client.machines() }.exceptionOrNull() as? PrismError)?.code == "invalid")

    fail = IllegalStateException("no route")
    val unreachable = runCatching { client.hostMetrics() }.exceptionOrNull()
    check(unreachable is PrismError && unreachable.status == 0 && unreachable.message == "Prism is not reachable (no route).") { "down: $unreachable" }
    check(!client.healthy())
    fail = null

    token = null
    val before = sent.size
    val anonymous = runCatching { client.modelSettings() }.exceptionOrNull()
    check(anonymous is PrismError && anonymous.unauthorized && sent.size == before) { "no token, no request: $anonymous" }
    answer = PrismResponse(200, """{"ok":true}""")
    check(client.healthy())

    token = "prism_t"
    answer = PrismResponse(200, """{"model":{"model":"m"},"reasoning":null}""")
    check(client.setReasoning("default").reasoning == null && sent.last().let { it.method == "PUT" && it.body == """{"level":"default"}""" })
    answer = PrismResponse(200, """{"ok":true}""")
    client.answer(Question(id = "a:b/c"), emptyMap(), "r4")
    check(sent.last().path == "/v1/questions/a%3Ab%2Fc/answer") { "answer: ${sent.last()}" }

    answer = PrismResponse(200, """{"accounts":[]}""")
    client.saveMailSettings(listOf(
        MailAccount.world4you("world4you").copy(email = "me@example.com"),
        MailAccount.jmap("jmap").copy(email = "jmap@example.com"),
    ))
    val mailSave = sent.last()
    check(mailSave.method == "PUT" && mailSave.path == "/v1/settings/mail")
    val mailAccounts = PrismClient.json.parseToJsonElement(checkNotNull(mailSave.body)).jsonObject.getValue("accounts").jsonArray
    check(mailAccounts.map { it.jsonObject.getValue("protocol").jsonPrimitive.content } == listOf("imap_smtp", "jmap")) {
        "Mail settings must send the protocol even when it has its default"
    }
}

private suspend fun pushTests(relayUrl: String) {
    var since = ""
    val stream = RelayStream({ relayUrl }, { "relay-token" }, since = "") { since = it }
    val got = withTimeout(10_000) { stream.messages.take(2).toList() }
    check(got.map { it.type } == listOf("alert.firing", "app.release")) { "pushed: $got" }
    check(got[0].alertId == 42L && got[0].title == "#42 brew-update" && got[1].versionCode == 7L) { "pushed: $got" }
    check(since == "m1" || since == "m2") { "since: $since" }

    // Extra topics in one subscription: their messages go to onOther.
    val other = ArrayList<Pair<String, String>>()
    val multi = RelayStream({ relayUrl }, { "relay-token" }, since = "") {}
    multi.extraTopics = { listOf("gmessages-phone", "prism-events", " ") }
    multi.onOther = { topic, message -> other.add(topic to message) }
    val both = withTimeout(10_000) { multi.messages.take(2).toList() }
    check(both.map { it.type } == listOf("alert.firing", "app.release")) { "multi-topic pushed: $both" }
    check(other == listOf("gmessages-phone" to """{"v":1,"type":"ping","id":"p1"}""")) { "other topics: $other" }

    // A relay that refuses an extra topic: prism-events alone.
    val refused = RelayStream({ relayUrl }, { "relay-token" }, since = "") {}
    refused.extraTopics = { listOf("refused") }
    val alone = withTimeout(15_000) { refused.messages.take(1).toList() }
    check(alone.single().type == "alert.firing") { "after a refused extra topic: $alone" }

    val unconfigured = RelayStream({ relayUrl }, { null }, since = "1h") {}
    coroutineScope {
        val job = launch { unconfigured.messages.collect {} }
        withTimeout(5_000) { while (unconfigured.status.value.text == "not started") delay(10) }
        job.cancel()
    }
    check(!unconfigured.status.value.connected && unconfigured.status.value.text.startsWith("not configured")) { "status: ${unconfigured.status.value}" }
}
