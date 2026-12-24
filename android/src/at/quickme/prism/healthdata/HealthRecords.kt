// The health data the owner can share, and what one Health Connect record
// becomes on its way to ClickHouse (docs/health-data.md): the row the worker
// checks and stores (worker/src/health_data.rs), with the record's own ID,
// app, device, time zone and time of change, and one fixed unit per type.
//
// Left out on purpose: titles and notes (free text), exercise routes, and
// every type that isn't in HealthKind.

package at.quickme.prism.healthdata

import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.reflect.KClass
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Health Connect's own total of a day, which counts what several apps recorded at once only once. */
internal class DayTotal<T : Any>(val metric: AggregateMetric<T>, val number: (T) -> Double)

/** One kind of data the owner switches on by itself; [key] and [unit] are the worker's (TYPES in health_data.rs). */
internal enum class HealthKind(
    val key: String,
    val unit: String,
    val label: String,
    val record: KClass<out Record>,
    val total: DayTotal<*>? = null,
    /** What to know before switching it on. */
    val note: String = "",
) {
    STEPS("steps", "count", "Steps", StepsRecord::class, DayTotal(StepsRecord.COUNT_TOTAL) { it.toDouble() }),
    DISTANCE("distance", "m", "Distance", DistanceRecord::class, DayTotal(DistanceRecord.DISTANCE_TOTAL, Length::inMeters)),
    FLOORS("floors", "count", "Floors", FloorsClimbedRecord::class, DayTotal(FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL) { it }),
    ELEVATION("elevation", "m", "Elevation gained", ElevationGainedRecord::class, DayTotal(ElevationGainedRecord.ELEVATION_GAINED_TOTAL, Length::inMeters)),
    TOTAL_ENERGY("total_energy", "kcal", "Total calories", TotalCaloriesBurnedRecord::class, DayTotal(TotalCaloriesBurnedRecord.ENERGY_TOTAL, Energy::inKilocalories)),
    ACTIVE_ENERGY("active_energy", "kcal", "Active calories", ActiveCaloriesBurnedRecord::class, DayTotal(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL, Energy::inKilocalories),
        "Google Health doesn't write these; other apps may"),
    EXERCISE("exercise", "", "Workouts", ExerciseSessionRecord::class, note = "Type and time, without routes, titles and notes"),
    VO2_MAX("vo2_max", "mL/kg/min", "VO₂ max", Vo2MaxRecord::class),
    HEART_RATE("heart_rate", "bpm", "Heart rate", HeartRateRecord::class, note = "Every sample: by far the most data"),
    RESTING_HEART_RATE("resting_heart_rate", "bpm", "Resting heart rate", RestingHeartRateRecord::class),
    HRV("hrv_rmssd", "ms", "Heart rate variability", HeartRateVariabilityRmssdRecord::class),
    RESPIRATORY_RATE("respiratory_rate", "breaths/min", "Breathing rate", RespiratoryRateRecord::class),
    OXYGEN_SATURATION("oxygen_saturation", "%", "Blood oxygen", OxygenSaturationRecord::class,
        note = "Google Health may not write it; other apps may"),
    SKIN_TEMPERATURE("skin_temperature", "degC", "Skin temperature", SkinTemperatureRecord::class, note = "Changes from your baseline"),
    BODY_TEMPERATURE("body_temperature", "degC", "Body temperature", BodyTemperatureRecord::class),
    SLEEP("sleep", "min", "Sleep", SleepSessionRecord::class, note = "Sessions and stages, without titles and notes"),
    WEIGHT("weight", "kg", "Weight", WeightRecord::class),
    BODY_FAT("body_fat", "%", "Body fat", BodyFatRecord::class),
    ;

    /** Health Connect's permission to read it. */
    val permission: String get() = HealthPermission.getReadPermission(record)
}

/** A row for the worker, and what the sync needs to know of it. */
internal class HealthRow(val day: LocalDate?, val start: Instant?, val json: JsonObject)

internal object HealthRecords {
    const val SOURCE = "health_connect"
    /** Totals that Health Connect computed, not records in it. */
    const val TOTALS_SOURCE = "health_connect_aggregate"

    /** What identifies a row: the same record again replaces it, a higher [version] wins. */
    private fun JsonObjectBuilder.identity(type: String, source: String, id: String, version: Long) {
        put("record_type", type)
        put("source", source)
        put("record_id", id)
        put("version", version)
    }

    /** A record that is gone: all Health Connect says of it is its ID. */
    fun deleted(kind: HealthKind, id: String, at: Instant): HealthRow =
        HealthRow(null, null, buildJsonObject {
            identity(kind.key, SOURCE, id, at.toEpochMilli())
            put("deleted", true)
        })

    /** [kind]'s total of [day] computed at [at]; null when the day has none (any more). */
    fun total(kind: HealthKind, day: LocalDate, value: Double?, at: Instant, zone: ZoneId): HealthRow {
        val start = day.atStartOfDay(zone)
        return HealthRow(day, start.toInstant(), buildJsonObject {
            identity("${kind.key}_day", TOTALS_SOURCE, day.toString(), at.toEpochMilli())
            if (value == null) {
                put("deleted", true)
                return@buildJsonObject
            }
            put("start_ms", start.toInstant().toEpochMilli())
            put("end_ms", day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
            put("local_offset_s", start.offset.totalSeconds)
            put("day", day.toString())
            put("value", value)
            put("unit", kind.unit)
        })
    }

    /** [record] as a row; [zone] tells the local day of a record that has no time zone of its own. */
    fun row(kind: HealthKind, record: Record, zone: ZoneId): HealthRow = when (record) {
        is StepsRecord -> span(kind, record.metadata, record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset, zone) { value(record.count.toDouble()) }
        is DistanceRecord -> span(kind, record.metadata, record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset, zone) { value(record.distance.inMeters) }
        is FloorsClimbedRecord -> span(kind, record.metadata, record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset, zone) { value(record.floors) }
        is ElevationGainedRecord -> span(kind, record.metadata, record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset, zone) { value(record.elevation.inMeters) }
        is ActiveCaloriesBurnedRecord -> span(kind, record.metadata, record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset, zone) { value(record.energy.inKilocalories) }
        is TotalCaloriesBurnedRecord -> span(kind, record.metadata, record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset, zone) { value(record.energy.inKilocalories) }
        is ExerciseSessionRecord -> span(kind, record.metadata, record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset, zone) {
            put("label", EXERCISES[record.exerciseType] ?: "type_${record.exerciseType}")
        }
        is HeartRateRecord -> span(kind, record.metadata, record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset, zone) {
            samples(record.startTime, record.samples.map { it.time to it.beatsPerMinute.toDouble() })
        }
        is SkinTemperatureRecord -> span(kind, record.metadata, record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset, zone) {
            record.baseline?.let { value(it.inCelsius) }
            samples(record.startTime, record.deltas.map { it.time to it.delta.inCelsius })
        }
        is SleepSessionRecord -> span(kind, record.metadata, record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset, zone, dayOfEnd = true) {
            put("seg_start_ms", JsonArray(record.stages.map { JsonPrimitive(it.startTime.toEpochMilli() - record.startTime.toEpochMilli()) }))
            put("seg_end_ms", JsonArray(record.stages.map { JsonPrimitive(it.endTime.toEpochMilli() - record.startTime.toEpochMilli()) }))
            put("seg_label", JsonArray(record.stages.map { JsonPrimitive(STAGES[it.stage] ?: "unknown") }))
        }
        is Vo2MaxRecord -> instant(kind, record.metadata, record.time, record.zoneOffset, zone) { value(record.vo2MillilitersPerMinuteKilogram) }
        is RestingHeartRateRecord -> instant(kind, record.metadata, record.time, record.zoneOffset, zone) { value(record.beatsPerMinute.toDouble()) }
        is HeartRateVariabilityRmssdRecord -> instant(kind, record.metadata, record.time, record.zoneOffset, zone) { value(record.heartRateVariabilityMillis) }
        is RespiratoryRateRecord -> instant(kind, record.metadata, record.time, record.zoneOffset, zone) { value(record.rate) }
        is OxygenSaturationRecord -> instant(kind, record.metadata, record.time, record.zoneOffset, zone) { value(record.percentage.value) }
        is BodyTemperatureRecord -> instant(kind, record.metadata, record.time, record.zoneOffset, zone) { value(record.temperature.inCelsius) }
        is WeightRecord -> instant(kind, record.metadata, record.time, record.zoneOffset, zone) { value(record.weight.inKilograms) }
        is BodyFatRecord -> instant(kind, record.metadata, record.time, record.zoneOffset, zone) { value(record.percentage.value) }
        else -> throw IllegalArgumentException("no row for ${record::class.simpleName}")
    }

    private fun JsonObjectBuilder.value(v: Double) = put("value", v)

    /** Compact: a day of heart rate is thousands of samples. */
    private fun JsonObjectBuilder.samples(start: Instant, all: List<Pair<Instant, Double>>) {
        put("seg_start_ms", JsonArray(all.map { (time, _) -> JsonPrimitive(time.toEpochMilli() - start.toEpochMilli()) }))
        put("seg_value", JsonArray(all.map { (_, v) -> JsonPrimitive(v) }))
    }

    private fun instant(
        kind: HealthKind, meta: Metadata, time: Instant, offset: ZoneOffset?, zone: ZoneId, fields: JsonObjectBuilder.() -> Unit,
    ): HealthRow = span(kind, meta, time, offset, time, offset, zone, fields = fields)

    private fun span(
        kind: HealthKind, meta: Metadata, start: Instant, startOffset: ZoneOffset?, end: Instant, endOffset: ZoneOffset?,
        zone: ZoneId, dayOfEnd: Boolean = false, fields: JsonObjectBuilder.() -> Unit,
    ): HealthRow {
        val local = startOffset ?: zone.rules.getOffset(start)
        val day = if (dayOfEnd) end.atOffset(endOffset ?: startOffset ?: zone.rules.getOffset(end)).toLocalDate() else start.atOffset(local).toLocalDate()
        return HealthRow(day, start, buildJsonObject {
            identity(kind.key, SOURCE, meta.id, meta.lastModifiedTime.toEpochMilli())
            put("start_ms", start.toEpochMilli())
            put("end_ms", end.toEpochMilli())
            // As recorded; left out when the record has none, so that shows.
            startOffset?.let { put("start_offset_s", it.totalSeconds) }
            endOffset?.let { put("end_offset_s", it.totalSeconds) }
            put("local_offset_s", local.totalSeconds)
            put("day", day.toString())
            put("unit", kind.unit)
            fields()
            put("origin", meta.dataOrigin.packageName)
            put("recording_method", METHODS[meta.recordingMethod] ?: "unknown")
            meta.device?.let { device ->
                put("device_type", DEVICES[device.type] ?: "unknown")
                device.manufacturer?.let { put("device_manufacturer", it) }
                device.model?.let { put("device_model", it) }
            }
            meta.clientRecordId?.let { put("client_record_id", it) }
            put("client_record_version", meta.clientRecordVersion)
        })
    }

    private val METHODS = mapOf(
        Metadata.RECORDING_METHOD_ACTIVELY_RECORDED to "active",
        Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED to "automatic",
        Metadata.RECORDING_METHOD_MANUAL_ENTRY to "manual",
    )

    private val DEVICES = mapOf(
        Device.TYPE_WATCH to "watch",
        Device.TYPE_PHONE to "phone",
        Device.TYPE_SCALE to "scale",
        Device.TYPE_RING to "ring",
        Device.TYPE_HEAD_MOUNTED to "head_mounted",
        Device.TYPE_FITNESS_BAND to "fitness_band",
        Device.TYPE_CHEST_STRAP to "chest_strap",
        Device.TYPE_SMART_DISPLAY to "smart_display",
    )

    private val STAGES = mapOf(
        SleepSessionRecord.STAGE_TYPE_AWAKE to "awake",
        SleepSessionRecord.STAGE_TYPE_SLEEPING to "asleep",
        SleepSessionRecord.STAGE_TYPE_OUT_OF_BED to "out_of_bed",
        SleepSessionRecord.STAGE_TYPE_LIGHT to "light",
        SleepSessionRecord.STAGE_TYPE_DEEP to "deep",
        SleepSessionRecord.STAGE_TYPE_REM to "rem",
        SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED to "awake_in_bed",
    )

    /** The usual ones by name; any other as type_<Health Connect's number>. */
    private val EXERCISES = mapOf(
        ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT to "other",
        ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON to "badminton",
        ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL to "basketball",
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING to "biking",
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY to "biking_stationary",
        ExerciseSessionRecord.EXERCISE_TYPE_DANCING to "dancing",
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL to "elliptical",
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING to "hiit",
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING to "hiking",
        ExerciseSessionRecord.EXERCISE_TYPE_PILATES to "pilates",
        ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING to "rock_climbing",
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING to "rowing",
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE to "rowing_machine",
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING to "running",
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL to "running_treadmill",
        ExerciseSessionRecord.EXERCISE_TYPE_SKIING to "skiing",
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWBOARDING to "snowboarding",
        ExerciseSessionRecord.EXERCISE_TYPE_SOCCER to "soccer",
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING to "stair_climbing",
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING to "strength_training",
        ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING to "stretching",
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER to "swimming_open_water",
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL to "swimming_pool",
        ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS to "table_tennis",
        ExerciseSessionRecord.EXERCISE_TYPE_TENNIS to "tennis",
        ExerciseSessionRecord.EXERCISE_TYPE_VOLLEYBALL to "volleyball",
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING to "walking",
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING to "weightlifting",
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA to "yoga",
    )
}
