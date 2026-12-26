// When the watch may scan for its wireless-debugging port (core/PortSearch.kt)
// on a plain JVM: however many ask, and however often.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.core.PortSearch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

/** A watch: its setting, adbd's port, a clock, and what a restarted process still knows. */
private class FakeWatch(var on: Boolean? = true, @Volatile var port: Int? = null) {
    var now = 1_000L
    var wifi: Long? = 101
    var told: Int? = null
    val probes = AtomicInteger()
    @Volatile var duringScan: () -> Unit = {}
    var kept = PortSearch.State(link = 101) // on this Wi-Fi for a while
    var search = process()

    fun process() = PortSearch(
        on = { on },
        link = { wifi },
        told = { told },
        answers = { probes.incrementAndGet(); it == port },
        scan = { skip -> duringScan(); port.takeIf { it != skip } },
        clock = { now },
        store = object : PortSearch.Store {
            override fun load() = kept
            override fun save(state: PortSearch.State) { kept = state }
        },
    )
}

private const val HOUR = 60 * 60_000L

internal fun portSearchChecks() {
    // The drain: a host that tries every 5 s for a day while wireless debugging is off.
    val off = FakeWatch(on = false)
    repeat(17_280) { off.search.find(); off.now += 5_000 }
    check(off.search.scans == 0L && off.probes.get() == 0, "off: a day of attempts scans and probes nothing")

    // On, but nothing listens (or the setting can't be read): a handful a day.
    for (on in listOf(true, null)) {
        val silent = FakeWatch(on = on)
        repeat(17_280) { silent.search.find(); silent.now += 5_000 }
        check(silent.search.scans in 1L..12L, "on=$on, nothing found: ${silent.search.scans} scans in a day of attempts")
    }

    // Found once: checked again with one connection, scanned no more.
    val found = FakeWatch(port = 40_001)
    repeat(1_000) { found.search.find(); found.now += 5_000 }
    check(found.search.scans == 1L && found.probes.get() == 999, "found: one scan, then one probe per attempt")

    // Android restarts the process: it remembers the port, and that nothing was found.
    found.search = found.process()
    check(found.search.find() == 40_001 && found.search.scans == 0L, "a new process knows the port")
    val missed = FakeWatch()
    missed.search.find()
    missed.search = missed.process()
    check(missed.search.find() == null && missed.search.scans == 0L, "a new process knows a scan just found nothing")

    // adbd moved to another port: one scan, at most a minute after the last.
    found.port = 40_002
    check(found.search.find() == 40_002 && found.search.scans == 1L, "a moved port is found")
    found.port = 40_003
    check(found.search.find() == null && found.search.scans == 1L, "moved again within the minute: not yet")
    found.now += PortSearch.MIN_WAIT_MS
    check(found.search.find() == 40_003 && found.search.scans == 2L, "a minute later it is found")

    // The shell server knows the port: no scan.
    found.port = 40_004
    found.told = 40_004
    check(found.search.find() == 40_004 && found.search.scans == 2L, "told the port: no scan")

    // Told it after long misses, then moved with nobody to tell: a minute, not the six hours those misses had earned.
    val told = FakeWatch()
    repeat(20) { told.search.find(); told.now += HOUR }
    told.port = 40_008
    told.told = 40_008
    told.search.find()
    told.told = null
    told.port = 40_009
    told.now += PortSearch.MIN_WAIT_MS
    check(told.search.find() == 40_009, "a told port ends the long wait")

    // Switched on after long misses: found at once, not in six hours.
    val late = FakeWatch()
    repeat(20) { late.search.find(); late.now += HOUR }
    late.search.changed()
    val before = late.search.scans
    check(late.search.find() == null && late.search.scans == before, "just switched on: a host that connects doesn't use up the scan")
    late.now += PortSearch.STARTS_MS
    late.port = 40_005
    check(late.search.find() == 40_005, "switched on: found once adbd listens")
    late.on = false
    check(late.search.find() == null && late.kept == PortSearch.State(), "switched off: the port is forgotten")

    // Left on without Wi-Fi, where adbd doesn't listen: nothing is tried, and the port is found once there is Wi-Fi.
    val away = FakeWatch()
    away.wifi = null
    repeat(1_000) { away.search.find(); away.now += 60_000 }
    check(away.search.scans == 0L && away.probes.get() == 0, "no Wi-Fi: scans and probes nothing")
    away.wifi = 102
    away.now += 1_000 // a host asks before adbd listens
    check(away.search.find() == null && away.search.scans == 0L, "Wi-Fi is back: a host that connects doesn't use up the scan")
    away.now += PortSearch.STARTS_MS
    away.port = 40_010
    check(away.search.find() == 40_010, "Wi-Fi is back: found once adbd listens")

    // Another Wi-Fi connection after long misses, though nobody asked in between and the process is a new one.
    val joined = FakeWatch()
    repeat(20) { joined.search.find(); joined.now += HOUR }
    joined.wifi = 103
    joined.port = 40_011
    joined.search = joined.process()
    joined.search.joined()
    joined.now += PortSearch.STARTS_MS
    check(joined.search.find() == 40_011, "another Wi-Fi connection: found once adbd listens, not in six hours")
    joined.port = null
    repeat(100) { joined.search.find(); joined.now += 1_000 }
    check(joined.search.scans == 2L, "the same connection: the waits go on")

    // The pairing port is never tried, and no scan runs while the owner pairs.
    val pairing = FakeWatch(port = 40_006)
    check(pairing.search.known() == null && pairing.search.scans == 0L, "known() never scans")
    check(pairing.search.find(skip = 40_006) == null, "the skipped port isn't found")

    // Twenty at once: one scan, and each gets its answer.
    val busy = FakeWatch(port = 40_007)
    val scanning = CountDownLatch(1)
    busy.duringScan = { scanning.countDown(); Thread.sleep(100) }
    val answers = AtomicInteger()
    val callers = List(20) { thread { if (busy.search.find() == 40_007) answers.incrementAndGet() } }
    scanning.await()
    callers.forEach { it.join() }
    check(busy.search.scans == 1L && answers.get() == 20, "20 at once share one scan")

    check(PortSearch.wait(0) == 60_000L && PortSearch.wait(1) == 120_000L && PortSearch.wait(99) == 6 * HOUR, "waits double up to six hours")

    println(if (failed == 0) "all port search checks passed" else "$failed port search check(s) failed")
    kotlin.check(failed == 0) { "Port search: $failed failed" }
}
