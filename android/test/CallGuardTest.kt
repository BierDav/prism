// What the assistant may do during a call (assistant/core/CallGuard.kt), and
// what set_volume reports, and which media session media_control means
// (assistant/core/MediaPick.kt), on a plain JVM.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.assistant.core.CallGuard
import at.quickme.prism.assistant.core.CallGuard.Verdict
import at.quickme.prism.assistant.core.MediaPick
import at.quickme.prism.assistant.core.MediaSessionInfo
import at.quickme.prism.assistant.core.OwnerTap
import at.quickme.prism.assistant.core.SettingCard
import at.quickme.prism.assistant.core.Toggles
import at.quickme.prism.assistant.core.SystemPrompt
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.UiAction
import at.quickme.prism.assistant.core.Volume
import at.quickme.prism.assistant.core.texts
import at.quickme.prism.core.AudioOut
import at.quickme.prism.core.AudioState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun callGuardChecks() {
    val idle = AudioState()
    val onCall = AudioState(AudioState.Call.IN_CALL, where = AudioOut.EARPIECE)
    val ringing = AudioState(AudioState.Call.RINGING)
    val onMac = AudioState(AudioState.Call.ELSEWHERE)
    val call = mapOf("to" to "Anna")
    fun confirm(vararg context: Pair<String, String>) = OwnerTap(CallGuard.CONFIRM, mapOf(*context))

    // --- Calls ---
    check(CallGuard.check(Tools.CALL, call, idle, null) == Verdict.Free, "no call going on: call right away")
    val asked = CallGuard.check(Tools.CALL, call, onCall, null)
    check(asked is Verdict.Ask, "on a call, call_phone asks first")
    check(asked is Verdict.Ask && CallGuard.CONFIRM in asked.why && "show_ui" in asked.why && "\"to\": \"Anna\"" in asked.why, "the refusal tells the model how to ask")
    check(CallGuard.check(Tools.CALL, call, ringing, null) is Verdict.Ask, "while ringing too")
    check(CallGuard.check(Tools.CALL, call, onMac, null) is Verdict.Ask, "and with the call on the Mac")
    check(CallGuard.check(Tools.CALL, call, onCall, confirm("tool" to Tools.CALL, "to" to "anna ")) == Verdict.Confirmed, "the owner's tap for this call confirms it")
    check(CallGuard.check(Tools.CALL, call, onCall, confirm("tool" to Tools.CALL, "to" to "Max")) is Verdict.Ask, "a tap for someone else doesn't")
    check(CallGuard.check(Tools.CALL, call, onCall, confirm("tool" to Tools.MEDIA, "to" to "Anna")) is Verdict.Ask, "a tap for another tool doesn't")
    check(CallGuard.check(Tools.CALL, call, onCall, OwnerTap("pick_contact", mapOf("tool" to Tools.CALL, "to" to "Anna"))) is Verdict.Ask, "a tap on another event doesn't")
    check(CallGuard.check(Tools.CALL, call, onCall, confirm("tool" to Tools.CALL)) is Verdict.Ask, "a tap without the target doesn't")

    // --- Playback ---
    check(CallGuard.check(Tools.MEDIA, mapOf("action" to "pause"), onCall, null) == Verdict.Free, "pausing during a call needs nothing")
    check(CallGuard.check(Tools.MEDIA, mapOf("action" to "stop"), onCall, null) == Verdict.Free, "stopping neither")
    for (a in listOf("play", "next", "previous", "toggle")) {
        check(CallGuard.check(Tools.MEDIA, mapOf("action" to a), onCall, null) is Verdict.Ask, "$a during a call asks first")
    }
    check(CallGuard.check(Tools.MEDIA, mapOf("action" to "play"), idle, null) == Verdict.Free, "play with no call goes")
    val search = mapOf("action" to "play", "app" to "Spotify", "query" to "Song")
    check((CallGuard.check(Tools.MEDIA, search, onCall, null) as Verdict.Ask).why.contains("\"query\": \"Song\""), "what to play is part of what is confirmed")
    check(CallGuard.check(Tools.MEDIA, search, onCall, confirm("tool" to Tools.MEDIA, "action" to "play", "app" to "Spotify", "query" to "Song")) == Verdict.Confirmed, "a tap confirms playing it")
    check(CallGuard.check(Tools.MEDIA, search, onCall, confirm("tool" to Tools.MEDIA, "action" to "play", "app" to "Spotify")) is Verdict.Ask, "a tap for play doesn't confirm playing something else")
    check(CallGuard.check(Tools.MEDIA, mapOf("action" to "play"), onCall, confirm("tool" to Tools.MEDIA, "action" to "play")) == Verdict.Confirmed, "a tap for play confirms play")
    check(CallGuard.check(Tools.MEDIA, mapOf("action" to "next"), onCall, confirm("tool" to Tools.MEDIA, "action" to "play")) is Verdict.Ask, "a tap for play doesn't confirm next")
    check(
        CallGuard.check(Tools.MEDIA, mapOf("action" to "play", "app" to "Spotify"), onCall, confirm("tool" to Tools.MEDIA, "action" to "play", "app" to "YouTube Music")) is Verdict.Ask,
        "a tap for another app doesn't confirm",
    )
    check(
        CallGuard.check(Tools.MEDIA, mapOf("action" to "play", "app" to "Spotify"), onCall, confirm("tool" to Tools.MEDIA, "action" to "play", "app" to "spotify")) == Verdict.Confirmed,
        "a tap for that app confirms",
    )
    check(CallGuard.check(Tools.VOLUME, mapOf("stream" to "media"), onCall, null) == Verdict.Free, "other tools are free")

    // --- The tap comes from the owner's action, as the renderer sent it ---
    val action = UiAction(
        CallGuard.CONFIRM, "confirm", "yes",
        context = JsonObject(mapOf("tool" to JsonPrimitive(Tools.CALL), "to" to JsonPrimitive("Anna"), "n" to JsonObject(emptyMap()))),
    )
    check(OwnerTap.of(action) == confirm("tool" to Tools.CALL, "to" to "Anna"), "a tap keeps the event's plain values")

    // --- The volume ---
    check(CallGuard.volumeStream(null, onCall) == "call" && CallGuard.volumeStream(null, idle) == "media", "no stream named: the call's on a call, else media's")
    check(CallGuard.volumeStream(null, ringing) == "ring", "the ring's while ringing")
    check(CallGuard.volumeStream("alarm", onCall) == "alarm", "a named stream stays")
    check(Volume.percent(Volume.index(40, 0, 15), 0, 15) == 40 && Volume.percent(15, 0, 15) == 100 && Volume.percent(1, 1, 7) == 0, "levels and percents")
    check(Volume.said("media", 5, 10, 0, 15, target = 10) == "The media volume is at 67%.", "a level taken is reported as read back")
    val kept = Volume.said("media", 5, 5, 0, 15, target = 10)
    check(kept.startsWith("Android kept the media volume at 33%") && "asked for 67%" in kept, "a level Android ignored is reported as such")
    check("kept" in Volume.said("call", 3, 3, 1, 7, change = "up") && "kept" !in Volume.said("call", 7, 7, 1, 7, change = "up"), "a step up that didn't happen, unless at the top")

    // --- The system prompt ---
    val base = SystemPrompt.Context(now = "Sunday", timeZone = "Europe/Vienna", device = "pixel")
    check(CallGuard.CONFIRM !in SystemPrompt.build(base), "no call: the prompt doesn't mention one")
    val prompt = SystemPrompt.build(base.copy(call = onCall.describe()))
    check("on a phone call right now" in prompt && "ear" in prompt && "show_ui" in prompt, "on a call: the prompt says so, and where")

    // --- Media sessions ---
    val spotify = MediaSessionInfo("Spotify", "com.spotify.music", playing = false, title = "Song", artist = "Band")
    val youtube = MediaSessionInfo("YouTube Music", "com.google.android.apps.youtube.music", playing = true)
    val cast = MediaSessionInfo("YouTube", "com.google.android.youtube", playing = true, remote = true)
    val sessions = listOf(spotify, youtube, cast)
    check(MediaPick.pick(sessions, "Spotify") == spotify, "an app by its name, though paused")
    check(MediaPick.pick(sessions, "spotify ") == spotify, "names match whatever their case and spaces")
    check(MediaPick.pick(sessions, "com.spotify.music") == spotify, "an app by its package")
    check(MediaPick.pick(sessions, "YouTube") == cast, "a whole name beats a partial one")
    check(MediaPick.pick(sessions, "music") == youtube, "a partial name: the one that plays first")
    check(MediaPick.pick(sessions, null) == youtube, "no name: what plays")
    check(MediaPick.pick(sessions, null, remote = true) == cast, "the cast")
    check(MediaPick.pick(sessions, "Spotify", remote = true) == null, "a local app isn't a cast")
    check(MediaPick.pick(sessions, "Deezer") == null && MediaPick.pick(emptyList(), null) == null, "nothing to pick")
    val byName = linkedMapOf("YouTube Music" to "com.google.music", "YouTube" to "com.google.youtube", "Spotify" to "com.spotify.music")
    check(MediaPick.named(byName, " youtube") == "com.google.youtube", "a whole name beats a partial one here too")
    check(MediaPick.named(byName, "spot") == "com.spotify.music" && MediaPick.named(byName, "Deezer") == null, "part of a name; none that fits")
    check(MediaPick.describe(spotify) == "Spotify: \"Song\" by Band, paused", "a session described")
    check(MediaPick.describe(cast) == "YouTube, playing, cast to another device", "a cast described")
    check(MediaPick.list(emptyList()).startsWith("Nothing is playing"), "nothing plays")
    check(Toggles.call(SettingCard("media", "Spotify", "Paused", on = false), true)?.second?.texts() == mapOf("action" to "play", "app" to "Spotify"), "a named app's card switches that app")
    check(Toggles.call(SettingCard("media", "Media", "Paused", on = false), true)?.second?.texts() == mapOf("action" to "play"), "the plain media card names no app")

    println(if (failed == 0) "all passed" else "$failed failed")
    kotlin.check(failed == 0) { "CallGuard: $failed failed" }
}
