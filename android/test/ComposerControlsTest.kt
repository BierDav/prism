// The assistant composer's trailing controls (core/ComposerControls.kt) on a plain JVM.

import at.quickme.prism.core.ComposerControls
import at.quickme.prism.core.ComposerControls.Action

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun composerControlsChecks() {
    failed = 0

    // --- Voice input visibility ---
    check(ComposerControls.showVoice(hasMic = true, sending = false, canStop = false, text = "", imeVisible = false), "idle: voice shown")
    check(ComposerControls.showVoice(hasMic = true, sending = true, canStop = true, text = "", imeVisible = false), "running, empty, no keyboard: voice shown")
    check(!ComposerControls.showVoice(hasMic = true, sending = false, canStop = false, text = "a", imeVisible = false), "any text hides voice")
    check(!ComposerControls.showVoice(hasMic = true, sending = false, canStop = false, text = " ", imeVisible = false), "whitespace text hides voice too")
    check(!ComposerControls.showVoice(hasMic = true, sending = false, canStop = false, text = "", imeVisible = true), "soft keyboard hides voice")
    check(!ComposerControls.showVoice(hasMic = true, sending = true, canStop = true, text = "wait", imeVisible = false), "steering text hides voice")
    check(!ComposerControls.showVoice(hasMic = true, sending = true, canStop = true, text = "", imeVisible = true), "soft keyboard while running hides voice")
    check(!ComposerControls.showVoice(hasMic = true, sending = true, canStop = false, text = "", imeVisible = false), "sending without stop hides voice")
    check(!ComposerControls.showVoice(hasMic = false, sending = false, canStop = false, text = "", imeVisible = false), "no mic callback: no voice")

    // --- Stop vs steer/send slot and circular highlight ---
    val stop = ComposerControls.action(sending = true, canStop = true, canSend = false)
    check(stop == Action.Stop, "running with nothing to send: stop")
    check(!ComposerControls.highlighted(stop), "stop has no circular highlight")

    val steer = ComposerControls.action(sending = true, canStop = true, canSend = true)
    check(steer == Action.Send, "running with text to send: steer")
    check(ComposerControls.highlighted(steer), "steer keeps the circular highlight")

    val send = ComposerControls.action(sending = false, canStop = false, canSend = true)
    check(send == Action.Send, "idle with text: send")
    check(ComposerControls.highlighted(send), "send keeps the circular highlight")

    val progress = ComposerControls.action(sending = true, canStop = false, canSend = false)
    check(progress == Action.Progress, "sending without stop: progress")
    check(!ComposerControls.highlighted(progress), "progress has no circular highlight")

    println(if (failed == 0) "all composer controls checks passed" else "$failed composer controls check(s) failed")
    kotlin.check(failed == 0) { "ComposerControls: $failed failed" }
}
