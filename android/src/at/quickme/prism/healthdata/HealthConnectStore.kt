// Health Connect as the sync sees it (HealthSync.kt). Reads only.

package at.quickme.prism.healthdata

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId
import kotlin.reflect.KClass

internal class HealthConnectStore(private val client: HealthConnectClient) : HealthStore {
    // One token per kind: a permission taken back then stops that kind only, and
    // a deletion, which names just an ID, still has a kind.
    override suspend fun changesToken(kind: HealthKind): String =
        client.getChangesToken(ChangesTokenRequest(recordTypes = setOf(kind.record)))

    override suspend fun changes(kind: HealthKind, token: String): HealthChanges {
        val answer = client.getChanges(token)
        if (answer.changesTokenExpired) return HealthChanges(emptyList(), emptyList(), token, more = false, expired = true)
        val zone = ZoneId.systemDefault()
        return HealthChanges(
            answer.changes.filterIsInstance<UpsertionChange>().map { HealthRecords.row(kind, it.record, zone) },
            answer.changes.filterIsInstance<DeletionChange>().map { it.recordId },
            answer.nextChangesToken,
            answer.hasMore,
        )
    }

    override suspend fun read(kind: HealthKind, from: Instant, before: Instant, page: String?): HealthPage = read(kind, kind.record, from, before, page)

    private suspend fun <T : Record> read(kind: HealthKind, type: KClass<T>, from: Instant, before: Instant, page: String?): HealthPage {
        val answer = client.readRecords(
            ReadRecordsRequest(type, TimeRangeFilter.between(from, before), ascendingOrder = false, pageSize = PAGE, pageToken = page),
        )
        val zone = ZoneId.systemDefault()
        // Some versions end with "" instead of null.
        return HealthPage(answer.records.map { HealthRecords.row(kind, it, zone) }, answer.pageToken?.ifEmpty { null })
    }

    override suspend fun totals(kind: HealthKind, from: LocalDate, to: LocalDate): Map<LocalDate, Double> =
        kind.total?.let { totals(it, from, to) }.orEmpty()

    private suspend fun <T : Any> totals(total: DayTotal<T>, from: LocalDate, to: LocalDate): Map<LocalDate, Double> =
        client.aggregateGroupByPeriod(
            AggregateGroupByPeriodRequest(
                setOf(total.metric),
                TimeRangeFilter.between(from.atStartOfDay(), to.plusDays(1).atStartOfDay()),
                Period.ofDays(1),
            ),
        ).mapNotNull { day ->
            // Health Connect estimates calories for days no app recorded any; those have no origin.
            val value = day.result[total.metric]?.takeIf { day.result.dataOrigins.isNotEmpty() }
            value?.let { day.startTime.toLocalDate() to total.number(it) }
        }.toMap()

    private companion object {
        const val PAGE = 500
    }
}
