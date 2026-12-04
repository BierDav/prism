// Privacy rules for assistant screen capture and screen context (ScreenPrivacy.kt,
// PrismAssistantService.kt, shell/Hidden.kt): pure Kotlin so JVM tests exercise the
// exact same rules without Android stubs.

package at.quickme.prism.assistant.core

/**
 * Pure gate for when the assistant may capture or read the phone's screen.
 *
 * - [allowedForSession] requires an active assistant session whose window was
 *   confirmed not `FLAG_SECURE` (`secure == false`) and whose package is not on
 *   the exclusion list, plus an unlocked screen and no Device Policy ban. Every
 *   automatic send-time capture and anything that can reach T3 goes through this.
 * - [allowedPostOverlay] is only for Koog's explicit `take_screenshot` tool call
 *   after the overlay closed during a turn that began from an allowed session
 *   (and never feeds T3). While a session is still active it enforces the same
 *   session/secure/exclusion checks; once the overlay has closed it still blocks
 *   locked screens and Device Policy bans, while capture itself enforces the app
 *   exclusion list against the topmost visible task.
 */
internal object ScreenPrivacyRules {
    fun allowedForSession(
        locked: Boolean,
        screenCaptureDisabled: Boolean,
        sessionPresent: Boolean,
        secure: Boolean?,
        packageExcluded: Boolean = false,
    ): Boolean {
        if (locked || screenCaptureDisabled) return false
        if (!sessionPresent || secure != false) return false
        if (packageExcluded) return false
        return true
    }

    fun allowedPostOverlay(
        locked: Boolean,
        screenCaptureDisabled: Boolean,
        sessionPresent: Boolean,
        secure: Boolean?,
        packageExcluded: Boolean = false,
    ): Boolean {
        if (locked || screenCaptureDisabled) return false
        if (sessionPresent) return secure == false && !packageExcluded
        return true
    }
}

/**
 * Whether Android's invocation screenshot, which shows the whole display, may
 * be kept. In split screen or freeform the apps beside the focused one are on
 * it too: Android reports each through onHandleAssist (unfocused), and one
 * that is excluded, assist-blocked (FLAG_SECURE) or sends no structure drops
 * the full-screen picture. Only the focused app's description and the shell's
 * snapshot of its own task stay usable.
 */
internal class FullScreenGuard {
    @Volatile var blocked: Boolean = false
        private set

    /** A new invocation: nothing reported yet. */
    fun reset() {
        blocked = false
    }

    /**
     * Records one window Android reports for this invocation. [pkg] null means
     * it sent no assist structure. Returns [blocked].
     */
    fun onWindow(pkg: String?, assistBlocked: Boolean, excluded: Set<String>, ownPackage: String): Boolean {
        if (pkg == ownPackage) return blocked
        if (pkg == null || assistBlocked || ScreenExclusions.isExcluded(pkg, excluded)) blocked = true
        return blocked
    }
}

/**
 * Package denylist for assistant screen capture and screen context.
 *
 * A matching app is treated like a `FLAG_SECURE` window: neither its context
 * nor screenshots of its task are read or sent. Seeded with common password
 * managers, authenticators/wallets, and banking apps; the owner can edit the
 * list on the phone (Phone tab -> Screen privacy).
 */
internal object ScreenExclusions {
    /** A visible task candidate inspected before taking a shell snapshot. */
    data class TaskCandidate(
        val taskId: Int,
        val topClass: String?,
        val baseClass: String?,
        val topPackage: String?,
        val basePackage: String?,
        val onDefaultDisplay: Boolean = true,
        val visible: Boolean = true,
        val capturableType: Boolean = true,
    )

    val DEFAULT_PACKAGES: Set<String> = linkedSetOf(
        // Password managers
        "com.agilebits.onepassword",
        "com.onepassword.android",
        "com.x8bit.bitwarden",
        "com.kunzisoft.keepass.free",
        "com.kunzisoft.keepass.libre",
        "com.kunzisoft.keepass.pro",
        "keepass2android.keepass2android",
        "keepass2android.keepass2android_nonet",
        "proton.android.pass",
        "com.dashlane",
        "com.lastpass.lpandroid",
        "com.nordpass.android.app.password.manager",
        "io.enpass.app",
        "com.siber.roboform",
        // Authenticators and wallets
        "com.google.android.apps.authenticator2",
        "com.beemdevelopment.aegis",
        "com.twofasapp",
        "io.ente.auth",
        "com.authy.authy",
        "com.azure.authenticator",
        "com.google.android.apps.walletnfcrel",
        // Banking and payment apps
        "com.paypal.android.p2pmobile",
        "com.revolut.revolut",
        "de.number26.android",
        "com.transferwise.android",
        "at.spardat.bcrmobile",
        "com.erstegroup.george",
        "at.raiffeisen.elba",
        "at.raiffeisen.mein_elba",
        "at.bankaustria.android.olb",
        "at.bawagpsk.mobilebanking",
        "com.starfinanz.smob.android.sfinanzstatus",
        "com.starfinanz.mobile.android.pushtan",
        "com.dkbcodefactory.banking",
        "com.ing.diba.mbbr2",
        "com.chase.sig.android",
        "com.infonow.bofa",
        "com.wf.wellsfargomobile",
        "com.citi.citimobile",
        "co.uk.getmondo",
        "com.bunq.android",
    )

    /** Parses comma-, newline-, or whitespace-separated package names into a normalized set. */
    fun parse(raw: String): Set<String> =
        raw.split(',', '\n', '\r', ' ', '\t')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toCollection(LinkedHashSet())

    /** Formats [packages] as one sorted package name per line for editing. */
    fun format(packages: Set<String>): String =
        packages.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.sorted().joinToString("\n")

    /** Whether [pkg] matches [excluded] (case-insensitive exact package name). */
    fun isExcluded(pkg: String?, excluded: Set<String>): Boolean {
        val normalized = pkg?.trim()?.lowercase()
        return !normalized.isNullOrEmpty() && normalized in excluded
    }

    /**
     * Picks the task ID to snapshot underneath [excludeClass], or null when none is
     * eligible OR the topmost underlying task belongs to an excluded package.
     *
     * An excluded topmost task returns null instead of falling through to a lower
     * task: treat it identically to `FLAG_SECURE`.
     */
    fun pickUnderlyingTask(
        tasks: List<TaskCandidate>,
        excludeClass: String,
        excludedPackages: Set<String>,
    ): Int? {
        val target = tasks.firstOrNull { task ->
            val notPrism = excludeClass.isEmpty() || (task.topClass != excludeClass && task.baseClass != excludeClass)
            notPrism && task.onDefaultDisplay && task.visible && task.capturableType
        } ?: return null
        if (isExcluded(target.topPackage, excludedPackages) || isExcluded(target.basePackage, excludedPackages)) {
            return null
        }
        return target.taskId
    }
}
