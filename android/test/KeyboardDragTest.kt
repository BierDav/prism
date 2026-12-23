// The keyboard dragged down over the chat (assistant/core/KeyboardDrag.kt).
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.assistant.core.KeyboardDrag

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

fun keyboardDragChecks() {
    failed = 0
    fun at(pulled: Float) = KeyboardDrag(900f).also { it.by(pulled) }

    val k = KeyboardDrag(900f)
    check(k.by(-40f) == 0f && k.pulled == 0f, "up, it takes nothing: the chat scrolls")
    check(k.by(300f) == 300f && k.fraction == 300f / 900f, "down, it follows the finger")
    check(k.by(-100f) == -100f && k.pulled == 200f, "and back up")
    check(k.by(-500f) == -200f && k.pulled == 0f, "no further than it was; the rest is the chat's")
    check(k.by(1000f) == 900f && k.down, "no further than down; the rest is the chat's")

    check(at(200f).goes(0f, slack = 72f, fling = 900f), "let go on its way, it goes, however far it came")
    check(!at(40f).goes(0f, slack = 72f, fling = 900f), "hardly moved, it stays")
    check(at(40f).goes(2000f, slack = 72f, fling = 900f), "flung down, it goes")
    check(!at(700f).goes(-2000f, slack = 72f, fling = 900f), "flung back up, it stays")
    check(!at(0f).goes(2000f, slack = 72f, fling = 900f), "not moved, it stays")
    check(!KeyboardDrag(0f).down, "no keyboard is never down")

    if (failed > 0) throw AssertionError("$failed checks failed")
}
