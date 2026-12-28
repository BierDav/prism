// Joining the phone's hotspot and leaving it for a reliable Wi-Fi network
// (docs/hotspot.md, "Joining" and "Leaving"). The networks come from
// WiFiNetworks, the decisions from WiFiPolicy.
//
// - Which network the Mac is on: the phone's hotspot is a network named in the
//   Wi-Fi tab, or one whose DHCP lease carries Android's vendor option 43,
//   "ANDROID_METERED" (such a network is added to the tab). A Wi-Fi that macOS
//   marks expensive counts as a hotspot to leave, but isn't the phone's.
// - Joining: while Hotspot asks the phone, this scans for the hotspot's names
//   every few seconds and joins the strongest. macOS's own auto-join is slow to
//   scan while offline and never leaves a network that it is on.
// - Working internet: on a Wi-Fi network that is not the phone's hotspot, a
//   captive probe on path changes and every 10 minutes updates the network's
//   time in the reliable list, or learns it there. Two failed probes in a row on
//   a reliable network or another hotspot ask the phone and join its hotspot.
// - Leaving: on a hotspot this scans every 60 s. A reliable network at -70 dBm or
//   better is joined, and probed 15 s later: "Success" keeps it and advertises a
//   release for 30 s, so that the phone switches its instant hotspot off at once;
//   anything else skips the network for 30 minutes and goes back. If macOS can't
//   join the network, the release alone does it: the phone switches its hotspot
//   off, and macOS joins the best network that it knows.
//
// CoreWLAN tells network names only with Location permission for Prism, which is
// asked for once when the hotspot is configured.

package at.quickme.prism.mac.wifi

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.mac.epochNow
import at.quickme.prism.mac.log
import at.quickme.prism.mac.mainScope
import at.quickme.prism.mac.text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreLocation.CLLocationManager
import platform.CoreLocation.CLLocationManagerDelegateProtocol
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedAlways
import platform.CoreLocation.kCLAuthorizationStatusNotDetermined
import platform.CoreLocation.kCLAuthorizationStatusRestricted
import platform.CoreWLAN.CWNetwork
import platform.darwin.NSObject

@Stable
class WiFiSwitch(val networks: WiFiNetworks, private val hotspot: Hotspot) {
    sealed interface Stage {
        /** Not on a hotspot. */
        data object Away : Stage

        /** Scanning for a reliable network. */
        data object OnHotspot : Stage

        data class Leaving(val ssid: String) : Stage

        /** A release is advertised, because macOS couldn't join the network itself. */
        data class Switching(val ssid: String) : Stage

        /** On the new network; the probe is due. */
        data class Checking(val ssid: String) : Stage
    }

    /** What the Mac is on, for the popout. */
    data class Current(val ssid: String? = null, val isOnWiFi: Boolean = false, val isPhoneHotspot: Boolean = false, val isHotspot: Boolean = false)

    var stage by mutableStateOf<Stage>(Stage.Away)
        private set

    /** Why it can't see network names. */
    var problem by mutableStateOf<String?>(null)
        private set

    /** Looking for the phone's hotspot to join it. */
    var isJoining by mutableStateOf(false)
        private set

    /** Why the last attempt to join the hotspot failed. */
    var joinError by mutableStateOf<String?>(null)
        private set
    var current by mutableStateOf(Current())
        private set

    /** The last scan for the Wi-Fi tab, with each network's RSSI. */
    var nearby by mutableStateOf<Map<String, Int>>(emptyMap())
        private set
    var isScanningNearby by mutableStateOf(false)
        private set

    /** Known names of a preview, which reads nothing from the system. */
    private var preview: List<String>? = null
    private var isExpensive = false
    private var location: Location? = null
    private var settling: Job? = null
    private var proving: Job? = null
    private var joining: Job? = null
    private var scanning: Job? = null
    private var isLeaving = false

    /** CoreWLAN does one thing at a time, and a blocked call outlives its coroutine. */
    private val radio = Mutex()

    /** The hotspot's own name, never a target. */
    private var hotspotName: String? = null

    /** Networks to leave alone until then. */
    private val skipped = mutableMapOf<String, Long>()
    private var releasesPausedUntil = 0L
    private var failures = 0
    private var failedOn: String? = null

    fun start() {
        if (location != null) return
        location = Location(::authorizationChanged)
        mainScope.launch {
            NetworkPath.changes(onlyWiFi = true).collect {
                isExpensive = it.isExpensive
                // Changes come in bursts, and configd's lease lags the link.
                settling?.cancel()
                settling = mainScope.launch {
                    delay(SETTLE)
                    evaluate()
                }
            }
        }
    }

    // --- What the Mac is on ---

    private fun read(): WiFiNow = WiFiRadio.now(networks.hotspots, isExpensive).also {
        current = Current(it.ssid, it.isOnWiFi, it.kind.isPhoneHotspot, it.kind.isHotspot)
    }

    fun refreshCurrent() {
        if (preview == null) read()
    }

    private fun evaluate() {
        val now = read()
        if (isLeaving) return
        if (now.kind.isHotspot) onHotspot(now) else offHotspot()
        // Another phone's hotspot can be broken too: everything but the phone's own is probed.
        proving?.cancel()
        proving = if (!now.isOnWiFi || now.kind.isPhoneHotspot) null else mainScope.launch { while (true) delay(prove()) }
    }

    private fun onHotspot(now: WiFiNow) {
        val ssid = now.ssid
        if (ssid != null) {
            if (now.kind.isPhoneHotspot) hotspotName = ssid
            networks.sawHotspot(ssid, now.isAndroidMetered)?.let { log("wifi: $ssid: $it") }
        }
        if (now.kind.isPhoneHotspot) stopJoining("on the phone's hotspot")
        if (stage != Stage.OnHotspot) {
            val kind = if (now.kind.isPhoneHotspot) "the phone's hotspot" else "a hotspot (metered Wi-Fi)"
            log("wifi: on $kind${if (ssid == null) "" else " ($ssid)"}")
            stage = Stage.OnHotspot
        }
        if (scanning != null) return
        scanning = mainScope.launch {
            delay(FIRST_SCAN)
            while (true) {
                lookForReliable()
                delay(SCAN_INTERVAL)
            }
        }
    }

    private fun offHotspot() {
        scanning?.cancel()
        scanning = null
        if (stage == Stage.OnHotspot) log("wifi: off the hotspot")
        stage = Stage.Away
    }

    // --- Working internet ---

    /**
     * Probes the current network. "Success" keeps or learns it as reliable. A failure skips a reliable
     * one, so that the Mac doesn't come back to it from the hotspot while it is broken, and the second
     * failure in a row asks the phone. Returns how long to wait for the next probe.
     */
    private suspend fun prove(): Long {
        val before = read()
        if (isLeaving || !before.isOnWiFi || before.kind.isPhoneHotspot) return PROVE_INTERVAL
        val works = hasInternetOverWiFi()
        val now = read()
        val ssid = now.ssid
        // A network that changed during the probe gets the next one.
        if (isLeaving || !now.isOnWiFi || now.kind.isPhoneHotspot || ssid == null || ssid != before.ssid) return PROVE_INTERVAL
        if (failedOn != ssid) {
            failedOn = ssid
            failures = 0
        }
        if (works) {
            failures = 0
            skipped -= ssid
            if (!now.kind.isHotspot && networks.worked(ssid)) log("wifi: learned reliable network $ssid (working internet)")
            return PROVE_INTERVAL
        }
        failures++
        if (ssid in networks.reliable && !isSkipped(ssid)) skip(ssid, "no working internet on it")
        if (isJoining || !WiFiPolicy.asksPhone(failures, ssid, networks.reliable.keys, now.kind)) return REPROVE_INTERVAL
        failures = 0
        log("wifi: still no working internet on $ssid; asking the phone for its hotspot")
        hotspot.ask()
        return PROVE_INTERVAL
    }

    private fun isSkipped(ssid: String): Boolean = (skipped[ssid] ?: 0) > epochNow()

    private fun skip(ssid: String, reason: String) {
        skipped[ssid] = epochNow() + SKIP_SECONDS
        log("wifi: skipping $ssid for 30 minutes ($reason)")
    }

    // --- Joining the phone's hotspot ---

    /** Hotspot asks the phone, or stopped asking. */
    fun setWantsHotspot(wants: Boolean) {
        if (wants == isJoining) return
        if (!wants) return stopJoining(null)
        isJoining = true
        joinError = null
        joining = mainScope.launch {
            delay(2000)
            join()
        }
    }

    /**
     * "Ask phone" in the popout: the network that the Mac is on is the one that the owner wants off, so
     * it isn't a target for a while.
     */
    fun askFromPopout() {
        val now = read()
        if (now.isOnWiFi && !now.kind.isPhoneHotspot && now.ssid != null) skip(now.ssid, "asked for the phone's hotspot from the menu")
        hotspot.ask()
    }

    private fun stopJoining(reason: String?) {
        if (!isJoining) return
        isJoining = false
        if (reason != null) log("wifi: stopped looking for the phone's hotspot ($reason)")
        joining?.cancel()
        joining = null
    }

    /** Scans for the phone's hotspot and joins it, until it is stopped. */
    private suspend fun join() {
        val startedAt = epochNow()
        val withoutPassword = mutableSetOf<String>()
        var lookedFor = emptyList<String>()
        while (true) {
            val names = networks.hotspots
            if (names != lookedFor) {
                lookedFor = names
                log("wifi: looking for the phone's hotspot (${names.joinToString()})")
            }
            var pause = if (epochNow() - startedAt > JOIN_SLOW_AFTER) JOIN_SLOW_INTERVAL else JOIN_INTERVAL
            if (!isLeaving && problem == null) {
                if (read().kind.isPhoneHotspot) return stopJoining("on the phone's hotspot")
                // Without a name, macOS has to join it.
                if (names.isNotEmpty()) pause = maxOf(pause, joinOnce(names, withoutPassword))
            }
            delay(pause)
        }
    }

    /** Returns how long to leave it to macOS. */
    private suspend fun joinOnce(names: List<String>, withoutPassword: MutableSet<String>): Long {
        val result = try {
            val context = currentCoroutineContext()
            radio.withLock { withContext(Dispatchers.IO) { WiFiRadio.joinHotspot(names) { context.ensureActive() } } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            joinError = e.text
            log("wifi: ${e.text}")
            return JOIN_PAUSE
        }
        when (result) {
            JoinResult.NotFound -> return 0
            is JoinResult.AlreadyOn -> {
                joinError = null
                stopJoining("already on ${result.ssid}")
                return 0
            }
            is JoinResult.NeedsPassword -> {
                joinError = "waiting for macOS to join ${result.ssid}; save its password in Prism's Wi-Fi tab to join directly"
                if (withoutPassword.add(result.ssid)) {
                    log("wifi: found ${result.ssid}, but no password is saved in Prism's Wi-Fi tab; leaving the join to macOS")
                }
                return JOIN_SLOW_INTERVAL
            }
            is JoinResult.Joined -> {
                joinError = null
                log("wifi: joined the phone's hotspot ${result.ssid}${if (result.hadPassword) " (with the password saved in Prism)" else ""}")
                // The path change does the rest.
                return JOIN_PAUSE
            }
        }
    }

    // --- Leaving a hotspot ---

    private suspend fun lookForReliable() {
        if (isLeaving || problem != null || epochNow() < releasesPausedUntil) return
        val found = try {
            radio.withLock { withContext(Dispatchers.IO) { WiFiRadio.scan() } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return log("wifi: scan failed: ${e.text}")
        }
        val now = read()
        if (isLeaving || !now.kind.isHotspot) return
        val hotspots = networks.hotspots + listOfNotNull(hotspotName)
        val ssid = WiFiPolicy.target(found.rssi, networks.reliable.keys, hotspots, now.ssid, skipped, epochNow(), MINIMUM_RSSI) ?: return
        log("wifi: reliable network $ssid in range at ${found.rssi[ssid]} dBm; joining it")
        isLeaving = true
        // On its own: leaving the hotspot ends the scanning that this was called from.
        mainScope.launch {
            leave(ssid, found.networks.getValue(ssid), now.kind.isPhoneHotspot)
        }
    }

    private suspend fun leave(ssid: String, network: CWNetwork, isPhoneHotspot: Boolean) {
        stage = Stage.Leaving(ssid)
        // The path drops while it switches: no request to the phone for that.
        hotspot.hold()
        val problem = try {
            radio.withLock { withContext(Dispatchers.IO) { WiFiRadio.join(network) } }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.text
        }
        if (problem == null) {
            log("wifi: joined $ssid; checking the internet in ${CHECK_DELAY / 1000} s")
        } else if (!isPhoneHotspot || !hotspot.release(ssid)) {
            skip(ssid, "couldn't join it: $problem")
            return stay()
        } else if (!isReleased(ssid, problem)) {
            return stay()
        }
        stage = Stage.Checking(ssid)
        delay(CHECK_DELAY)
        check(ssid, releases = isPhoneHotspot && problem == null)
    }

    /**
     * macOS couldn't join the network itself, but joins the best one that it knows once the phone has
     * switched its instant hotspot off. False if the phone didn't act on the release.
     */
    private suspend fun isReleased(ssid: String, problem: String): Boolean {
        log("wifi: couldn't join $ssid ($problem); releasing the phone's hotspot instead")
        stage = Stage.Switching(ssid)
        val hasLeft = withTimeoutOrNull(Hotspot.RELEASE_MILLIS) {
            while (read().kind.isPhoneHotspot) delay(2000)
            true
        }
        if (hasLeft == null) {
            log("wifi: still on the phone's hotspot after the release (normal mode, or the phone didn't see it); no release for 10 minutes")
            releasesPausedUntil = epochNow() + IGNORED_PAUSE_SECONDS
            return false
        }
        hotspot.endRelease("the Mac left the hotspot")
        log("wifi: left the phone's hotspot; checking the internet in ${CHECK_DELAY / 1000} s")
        return true
    }

    /** @param releases tell the phone that its hotspot is not needed any more */
    private suspend fun check(target: String, releases: Boolean) {
        val works = hasInternetOverWiFi()
        val now = read()
        if (works && now.isOnWiFi && !now.kind.isHotspot) {
            val ssid = now.ssid ?: target
            log("wifi: on $ssid with working internet")
            networks.worked(ssid)
            stay()
            if (releases) hotspot.releaseAfterLeaving(ssid)
            return
        }
        val reason = "no working internet ${CHECK_DELAY / 1000} s after leaving the hotspot"
        skip(target, reason)
        if (now.ssid != null && now.ssid != target && now.ssid != hotspotName && !now.kind.isHotspot) skip(now.ssid, reason)
        stay()
        // The path may be up on a broken network, where the offline request never comes.
        log("wifi: asking the phone for its hotspot again")
        hotspot.ask()
    }

    private fun stay() {
        isLeaving = false
        hotspot.endHold()
        stage = Stage.Away
        evaluate()
    }

    // --- The Wi-Fi tab ---

    /** Doesn't leave the network. */
    fun scanNearby() {
        if (isScanningNearby || preview != null) return
        isScanningNearby = true
        mainScope.launch {
            try {
                nearby = radio.withLock { withContext(Dispatchers.IO) { WiFiRadio.scan() } }.rssi
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("wifi: scan failed: ${e.text}")
            } finally {
                isScanningNearby = false
            }
        }
    }

    fun knownNetworks(): List<String> = preview ?: WiFiRadio.knownNetworks()

    /** Sample state for `prism preview`. */
    fun preview(current: Current, nearby: Map<String, Int>, known: List<String>) {
        this.current = current
        this.nearby = nearby
        preview = known
    }

    // --- Location ---

    private fun authorizationChanged(manager: CLLocationManager) {
        // 4, "when in use", is not in the Mac's headers.
        val text = when (manager.authorizationStatus) {
            kCLAuthorizationStatusAuthorizedAlways, 4 -> null
            kCLAuthorizationStatusNotDetermined -> {
                log("wifi: asking for Location permission (network names)")
                manager.requestWhenInUseAuthorization()
                "Waiting for Location permission (Wi-Fi names)."
            }
            kCLAuthorizationStatusRestricted -> "Location is restricted on this Mac; Prism can't see Wi-Fi names."
            else -> "Allow Location for Prism to switch to a known Wi-Fi (Privacy & Security → Location Services)."
        }
        if (text != null && text != problem) log("wifi: $text")
        problem = text
        evaluate()
    }

    private companion object {
        const val SETTLE = 2000L

        /** After the link has settled. */
        const val FIRST_SCAN = 10_000L
        const val SCAN_INTERVAL = 60_000L
        const val PROVE_INTERVAL = 600_000L

        /** Tells a blip from a broken network. */
        const val REPROVE_INTERVAL = 30_000L
        const val MINIMUM_RSSI = -70
        const val CHECK_DELAY = 15_000L
        const val SKIP_SECONDS = 1800

        const val JOIN_INTERVAL = 5000L
        const val JOIN_SLOW_INTERVAL = 30_000L

        /** In seconds. */
        const val JOIN_SLOW_AFTER = 180

        /** After macOS joined the hotspot, or refused to. */
        const val JOIN_PAUSE = 20_000L

        /** After a release that the phone didn't act on (normal mode, or out of range). */
        const val IGNORED_PAUSE_SECONDS = 600
    }
}

/** The status arrives through the delegate, also right after the start. */
private class Location(private val onChange: (CLLocationManager) -> Unit) : NSObject(), CLLocationManagerDelegateProtocol {
    private val manager = CLLocationManager()

    init {
        manager.delegate = this
    }

    override fun locationManagerDidChangeAuthorization(manager: CLLocationManager) = onChange(manager)
}
