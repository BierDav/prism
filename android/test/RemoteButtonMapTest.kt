// The setting remote_buttons (RemoteButtonMap) on a plain JVM.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.core.RemoteButtonMap

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun remoteButtonMapChecks() {
    check(RemoteButtonMap.parse("").isEmpty() && RemoteButtonMap.parse("{}").isEmpty(), "unset or empty: no buttons")
    check(
        RemoteButtonMap.parse("""{"377": "io.github.bierdav.quay", "583": "com.example"}""") ==
            mapOf(377 to "io.github.bierdav.quay", 583 to "com.example"),
        "scan codes to packages",
    )
    // RemoteButtons.map catches exactly this, so a bad setting never crashes the key filter.
    for (bad in listOf("nope", "[]", """{"TV": "a.b"}""", """{"0": "a.b"}""", """{"377": ""}""", """{"377": null}""", """{"377": {}}""")) {
        check(runCatching { RemoteButtonMap.parse(bad) }.exceptionOrNull() is IllegalArgumentException, "refused: $bad")
    }

    if (failed > 0) error("$failed remote button check(s) failed")
}
