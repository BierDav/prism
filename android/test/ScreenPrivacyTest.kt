package at.quickme.prism.assistant.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenPrivacyTest {
    @Test
    fun sessionGateBlocksWhenNoSession() {
        assertFalse(
            ScreenPrivacyRules.allowedForSession(
                locked = false,
                screenCaptureDisabled = false,
                sessionPresent = false,
                secure = null,
            ),
        )
        assertFalse(
            ScreenPrivacyRules.allowedForSession(
                locked = false,
                screenCaptureDisabled = false,
                sessionPresent = false,
                secure = false,
            ),
        )
    }

    @Test
    fun sessionGateBlocksWhenSecureIsNullOrTrue() {
        assertFalse(
            ScreenPrivacyRules.allowedForSession(
                locked = false,
                screenCaptureDisabled = false,
                sessionPresent = true,
                secure = null,
            ),
        )
        assertFalse(
            ScreenPrivacyRules.allowedForSession(
                locked = false,
                screenCaptureDisabled = false,
                sessionPresent = true,
                secure = true,
            ),
        )
    }

    @Test
    fun sessionGateBlocksWhenLockedOrDpmDisabledOrPackageExcluded() {
        assertFalse(
            ScreenPrivacyRules.allowedForSession(
                locked = true,
                screenCaptureDisabled = false,
                sessionPresent = true,
                secure = false,
            ),
        )
        assertFalse(
            ScreenPrivacyRules.allowedForSession(
                locked = false,
                screenCaptureDisabled = true,
                sessionPresent = true,
                secure = false,
            ),
        )
        assertFalse(
            ScreenPrivacyRules.allowedForSession(
                locked = false,
                screenCaptureDisabled = false,
                sessionPresent = true,
                secure = false,
                packageExcluded = true,
            ),
        )
    }

    @Test
    fun sessionGateAllowsOnlyUnlockedActiveNonSecureNonExcludedSession() {
        assertTrue(
            ScreenPrivacyRules.allowedForSession(
                locked = false,
                screenCaptureDisabled = false,
                sessionPresent = true,
                secure = false,
                packageExcluded = false,
            ),
        )
    }

    @Test
    fun postOverlayKoogGateEnforcesSessionWhenPresentAndStillBlocksLockAndPolicyWhenClosed() {
        // When overlay closed (no session), unlocked + no DPM ban allows Koog's separate path.
        assertTrue(
            ScreenPrivacyRules.allowedPostOverlay(
                locked = false,
                screenCaptureDisabled = false,
                sessionPresent = false,
                secure = null,
            ),
        )
        // Locked screen or DPM ban always blocks, even post-overlay.
        assertFalse(
            ScreenPrivacyRules.allowedPostOverlay(
                locked = true,
                screenCaptureDisabled = false,
                sessionPresent = false,
                secure = null,
            ),
        )
        assertFalse(
            ScreenPrivacyRules.allowedPostOverlay(
                locked = false,
                screenCaptureDisabled = true,
                sessionPresent = false,
                secure = null,
            ),
        )
        // While a session IS still active, secure != false or excluded package still blocks.
        assertFalse(
            ScreenPrivacyRules.allowedPostOverlay(
                locked = false,
                screenCaptureDisabled = false,
                sessionPresent = true,
                secure = null,
            ),
        )
        assertFalse(
            ScreenPrivacyRules.allowedPostOverlay(
                locked = false,
                screenCaptureDisabled = false,
                sessionPresent = true,
                secure = true,
            ),
        )
        assertFalse(
            ScreenPrivacyRules.allowedPostOverlay(
                locked = false,
                screenCaptureDisabled = false,
                sessionPresent = true,
                secure = false,
                packageExcluded = true,
            ),
        )
    }

    @Test
    fun defaultExclusionListSeedsPasswordManagersAndBankingApps() {
        assertTrue(ScreenExclusions.isExcluded("com.onepassword.android", ScreenExclusions.DEFAULT_PACKAGES))
        assertTrue(ScreenExclusions.isExcluded("com.x8bit.bitwarden", ScreenExclusions.DEFAULT_PACKAGES))
        assertTrue(ScreenExclusions.isExcluded("proton.android.pass", ScreenExclusions.DEFAULT_PACKAGES))
        assertTrue(ScreenExclusions.isExcluded("com.revolut.revolut", ScreenExclusions.DEFAULT_PACKAGES))
        assertTrue(ScreenExclusions.isExcluded("at.spardat.bcrmobile", ScreenExclusions.DEFAULT_PACKAGES))
        assertTrue(ScreenExclusions.isExcluded("COM.ONEPASSWORD.ANDROID", ScreenExclusions.DEFAULT_PACKAGES))
        assertFalse(ScreenExclusions.isExcluded("org.mozilla.firefox", ScreenExclusions.DEFAULT_PACKAGES))
        assertFalse(ScreenExclusions.isExcluded(null, ScreenExclusions.DEFAULT_PACKAGES))
    }

    @Test
    fun ownerEditsParseAndFormatNormalizedPackages() {
        val custom = ScreenExclusions.parse(" Com.Example.Bank,\ncom.custom.vault  \n\n ")
        assertEquals(setOf("com.example.bank", "com.custom.vault"), custom)
        assertTrue(ScreenExclusions.isExcluded("com.example.bank", custom))
        assertFalse(ScreenExclusions.isExcluded("com.onepassword.android", custom))
        assertEquals("com.custom.vault\ncom.example.bank", ScreenExclusions.format(custom))
    }

    @Test
    fun pickUnderlyingTaskBlocksExcludedTopmostTaskWithoutFallingThrough() {
        val overlay = ScreenExclusions.TaskCandidate(
            taskId = 1,
            topClass = "at.quickme.prism.AssistActivity",
            baseClass = "at.quickme.prism.AssistActivity",
            topPackage = "at.quickme.prism",
            basePackage = "at.quickme.prism",
        )
        val vault = ScreenExclusions.TaskCandidate(
            taskId = 2,
            topClass = "com.onepassword.android.VaultActivity",
            baseClass = "com.onepassword.android.MainActivity",
            topPackage = "com.onepassword.android",
            basePackage = "com.onepassword.android",
        )
        val browser = ScreenExclusions.TaskCandidate(
            taskId = 3,
            topClass = "org.mozilla.fenix.HomeActivity",
            baseClass = "org.mozilla.fenix.HomeActivity",
            topPackage = "org.mozilla.firefox",
            basePackage = "org.mozilla.firefox",
        )
        // Topmost task behind the overlay is excluded -> return null, do NOT fall through to browser.
        assertNull(
            ScreenExclusions.pickUnderlyingTask(
                listOf(overlay, vault, browser),
                excludeClass = "at.quickme.prism.AssistActivity",
                excludedPackages = ScreenExclusions.DEFAULT_PACKAGES,
            ),
        )
        // Base package excluded (e.g. an activity trampoline) also blocks capture.
        val trampoline = ScreenExclusions.TaskCandidate(
            taskId = 4,
            topClass = "androidx.biometric.AuthActivity",
            baseClass = "com.revolut.revolut.MainActivity",
            topPackage = "androidx.biometric",
            basePackage = "com.revolut.revolut",
        )
        assertNull(
            ScreenExclusions.pickUnderlyingTask(
                listOf(overlay, trampoline, browser),
                excludeClass = "at.quickme.prism.AssistActivity",
                excludedPackages = ScreenExclusions.DEFAULT_PACKAGES,
            ),
        )
        // Non-excluded topmost task is selected.
        assertEquals(
            3,
            ScreenExclusions.pickUnderlyingTask(
                listOf(overlay, browser),
                excludeClass = "at.quickme.prism.AssistActivity",
                excludedPackages = ScreenExclusions.DEFAULT_PACKAGES,
            ),
        )
    }

    private val own = "at.quickme.prism"

    @Test
    fun aSingleAllowedAppMakesTheFullScreenshotUsable() {
        val guard = FullScreenGuard()
        assertFalse(guard.allowsFullScreenshot, "nothing reported yet: fail closed")
        guard.onWindow(0, 1, "org.mozilla.firefox", assistBlocked = false, ScreenExclusions.DEFAULT_PACKAGES, own)
        assertTrue(guard.allowsFullScreenshot)
        guard.reset()
        assertFalse(guard.allowsFullScreenshot, "a new invocation starts closed")
    }

    @Test
    fun splitScreenWithABankAppDropsTheFullScreenshot() {
        val guard = FullScreenGuard()
        guard.onWindow(0, 2, "org.mozilla.firefox", assistBlocked = false, ScreenExclusions.DEFAULT_PACKAGES, own)
        guard.onWindow(1, 2, "com.erstegroup.george", assistBlocked = false, ScreenExclusions.DEFAULT_PACKAGES, own)
        assertFalse(guard.allowsFullScreenshot)
    }

    @Test
    fun aLateCallbackKeepsTheFullScreenshotUnusableUntilItArrives() {
        val guard = FullScreenGuard()
        // The focused app reports first; the one beside it hasn't yet.
        guard.onWindow(0, 2, "org.mozilla.firefox", assistBlocked = false, emptySet(), own)
        assertFalse(guard.allowsFullScreenshot, "usable before every app reported")
        guard.onWindow(1, 2, "com.example.notes", assistBlocked = false, emptySet(), own)
        assertTrue(guard.allowsFullScreenshot)
        // Arriving out of order changes nothing.
        val reversed = FullScreenGuard()
        reversed.onWindow(1, 2, own, assistBlocked = false, emptySet(), own)
        assertFalse(reversed.allowsFullScreenshot)
        reversed.onWindow(0, 2, "org.mozilla.firefox", assistBlocked = false, emptySet(), own)
        assertTrue(reversed.allowsFullScreenshot)
    }

    @Test
    fun aMissingCallbackKeepsTheFullScreenshotUnusable() {
        val guard = FullScreenGuard()
        // Android asked three activities; the request to one failed and never reported.
        guard.onWindow(0, 3, "org.mozilla.firefox", assistBlocked = false, emptySet(), own)
        guard.onWindow(2, 3, "com.example.notes", assistBlocked = false, emptySet(), own)
        assertFalse(guard.allowsFullScreenshot)
    }

    @Test
    fun splitScreenWithASecureOrSilentWindowDropsTheFullScreenshot() {
        val secure = FullScreenGuard()
        secure.onWindow(0, 2, "org.mozilla.firefox", assistBlocked = false, emptySet(), own)
        secure.onWindow(1, 2, "com.example.notes", assistBlocked = true, emptySet(), own)
        assertFalse(secure.allowsFullScreenshot)
        val silent = FullScreenGuard()
        silent.onWindow(0, 2, "org.mozilla.firefox", assistBlocked = false, emptySet(), own)
        silent.onWindow(1, 2, null, assistBlocked = true, emptySet(), own)
        assertFalse(silent.allowsFullScreenshot)
    }
}
