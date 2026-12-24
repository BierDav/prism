// The export of one kind of health data: first a Health Connect changes
// token, then the history, newest first, and from then on only what changed.
//
// The order is what makes it complete: whatever changes while the history is
// read is in the changes after it. And a cursor moves only once the worker
// answered that ClickHouse has the rows, so a run may stop anywhere: the next
// one sends a few again, which replace themselves there.
//
// No Android here, and nothing of a record is kept: only tokens, cursors,
// days and counts.

package at.quickme.prism.healthdata

import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

/** Where the records come from: Health Connect (HealthConnectStore.kt), or a test's. */
internal interface HealthStore {
    /** A token from which [changes] tells every change after now. */
    suspend fun changesToken(kind: HealthKind): String

    suspend fun changes(kind: HealthKind, token: String): HealthChanges

    /** Records that started in [from, before), newest first. */
    suspend fun read(kind: HealthKind, from: Instant, before: Instant, page: String?): HealthPage

    /** The store's totals of the days in [from, to] that have any. */
    suspend fun totals(kind: HealthKind, from: LocalDate, to: LocalDate): Map<LocalDate, Double>
}

internal class HealthPage(val rows: List<HealthRow>, val next: String?)

/** [expired]: the token was unused for 30 days, and what changed since is unknown. */
internal class HealthChanges(
    val rows: List<HealthRow>,
    val deleted: List<String>,
    val next: String,
    val more: Boolean,
    val expired: Boolean = false,
)

/** How far one kind's export is. */
@Serializable
internal data class HealthProgress(
    val token: String? = null,
    /** Unix ms: the history before this is still to be read. */
    val historyBefore: Long = 0,
    val historyDone: Boolean = false,
    /** How far back the history was asked for, so allowing more reads the rest. */
    val historyFrom: Long = 0,
    /** Days whose totals are to be computed again. */
    val days: Set<String> = emptySet(),
    val sent: Long = 0,
    val syncedAt: Long = 0,
    /** Why the last run stopped, in words that hold nothing of a record. */
    val problem: String? = null,
)

/** The worker refused the rows for good (400): sending them again won't help. */
internal class HealthRefused(message: String) : IOException(message)

internal class HealthSync(
    private val store: HealthStore,
    private val send: suspend (JsonObject) -> Unit,
    private val load: (HealthKind) -> HealthProgress,
    private val save: (HealthKind, HealthProgress) -> Unit,
    private val now: () -> Instant = Instant::now,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    /**
     * Brings [kind] up to date and reads up to [pages] pages of the history
     * since [from]. True when nothing is left to do.
     */
    suspend fun run(kind: HealthKind, from: Instant, pages: Int): Boolean {
        var p = load(kind)
        fun keep(next: HealthProgress) {
            p = next
            save(kind, next)
        }

        suspend fun restart() {
            val token = store.changesToken(kind)
            keep(p.copy(token = token, historyBefore = now().toEpochMilli() + 1, historyDone = false, historyFrom = from.toEpochMilli()))
        }

        if (p.token == null) restart()
        // The owner allowed older data since: read what is before the old limit.
        if (p.historyDone && from.toEpochMilli() < p.historyFrom - DAY_MS) {
            keep(p.copy(historyBefore = p.historyFrom + DAY_MS, historyDone = false, historyFrom = from.toEpochMilli()))
        }

        var restarted = false
        while (true) {
            val changes = store.changes(kind, p.token!!)
            if (changes.expired) {
                if (restarted) throw IOException("Health Connect's changes token expired at once")
                restarted = true
                restart()
                continue
            }
            val at = now()
            upload(changes.rows + changes.deleted.map { HealthRecords.deleted(kind, it, at) })
            // A deletion doesn't say its day, and what can still change is mostly recent.
            val recent = if (changes.deleted.isEmpty()) 1L else DELETION_DAYS
            keep(p.copy(token = changes.next, sent = p.sent + changes.rows.size, days = p.days + changes.rows.days() + lastDays(recent)))
            if (!changes.more) break
        }

        if (!p.historyDone) {
            val before = Instant.ofEpochMilli(p.historyBefore)
            var page: String? = null
            for (i in 0 until pages) {
                val read = store.read(kind, from, before, page)
                upload(read.rows)
                page = read.next
                // One past the oldest: others may have started at the same time.
                val oldest = read.rows.mapNotNull { it.start }.minOrNull()?.toEpochMilli()?.plus(1) ?: p.historyBefore
                keep(p.copy(historyBefore = minOf(p.historyBefore, oldest), historyDone = page == null,
                    historyFrom = minOf(p.historyFrom, from.toEpochMilli()),
                    sent = p.sent + read.rows.size, days = p.days + read.rows.days()))
                if (page == null) break
            }
        }

        totals(kind, from, p.days) { left -> keep(p.copy(days = left)) }
        keep(p.copy(days = emptySet(), syncedAt = now().toEpochMilli(), problem = null))
        return p.historyDone
    }

    /** Sends the totals of [days], a stretch of days at a time; [left] hears which remain. */
    private suspend fun totals(kind: HealthKind, from: Instant, days: Set<String>, left: (Set<String>) -> Unit) {
        if (kind.total == null) return
        // Only whole days: the first one may start before what may be read.
        val first = from.atZone(zone()).toLocalDate()
        var rest = days.map(LocalDate::parse).filter { it > first }.sortedDescending()
        while (rest.isNotEmpty()) {
            val stretch = rest.takeWhile { it > rest.first().minusDays(STRETCH_DAYS) }
            val at = now()
            val found = store.totals(kind, stretch.last(), stretch.first())
            upload(stretch.map { HealthRecords.total(kind, it, found[it], at, zone()) })
            rest = rest.drop(stretch.size)
            left(rest.mapTo(HashSet()) { it.toString() })
        }
    }

    private fun lastDays(n: Long): List<String> {
        val today = now().atZone(zone()).toLocalDate()
        return (0..n).map { today.minusDays(it).toString() }
    }

    private fun List<HealthRow>.days(): List<String> = mapNotNull { it.day?.toString() }.distinct()

    private suspend fun upload(rows: List<HealthRow>) {
        for (batch in batches(rows.map { it.json })) send(buildJsonObject { put("records", JsonArray(batch)) })
    }

    companion object {
        private const val DAY_MS = 86_400_000L
        private const val DELETION_DAYS = 30L
        private const val STRETCH_DAYS = 60L
        const val MAX_RECORDS = 500
        /** About a megabyte of JSON; the worker takes four. */
        const val MAX_NUMBERS = 100_000

        /** [rows] in order, cut by count and by how many samples they hold. */
        fun batches(rows: List<JsonObject>): List<List<JsonObject>> {
            val out = ArrayList<List<JsonObject>>()
            var batch = ArrayList<JsonObject>()
            var numbers = 0
            for (row in rows) {
                val size = row.values.sumOf { (it as? JsonArray)?.size ?: 1 }
                if (batch.isNotEmpty() && (batch.size >= MAX_RECORDS || numbers + size > MAX_NUMBERS)) {
                    out += batch
                    batch = ArrayList()
                    numbers = 0
                }
                batch += row
                numbers += size
            }
            if (batch.isNotEmpty()) out += batch
            return out
        }
    }
}
