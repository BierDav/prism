package at.quickme.prism.healthdata

import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Every record here is made up. */
class HealthDataTest {
    private val vienna = ZoneId.of("Europe/Vienna")
    private val plusOne = ZoneOffset.ofHours(1)
    private val now = Instant.parse("2026-01-05T20:00:00Z")
    private val written = Instant.parse("2026-01-05T19:00:00Z")

    /** The library gives IDs and times of change only to records Health Connect returned: its constructor is internal. */
    private fun meta(id: String, origin: String, device: Device?): Metadata =
        Metadata::class.java.constructors.first { it.parameterCount == 7 }.newInstance(
            Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED, id, DataOrigin(origin), written, "client-$id", 1L, device,
        ) as Metadata

    private val watch = Device(type = Device.TYPE_WATCH, manufacturer = "Test", model = "Test Watch")
    private val phone = Device(type = Device.TYPE_PHONE, manufacturer = "Test", model = "Test Phone")

    private fun at(text: String): Instant = Instant.parse("${text}Z").minusSeconds(3600)

    private val day: Map<HealthKind, List<Record>> = mapOf(
        HealthKind.STEPS to listOf(
            StepsRecord(at("2026-01-05T09:00:00"), plusOne, at("2026-01-05T10:00:00"), plusOne, 3200, meta("steps-watch", "test.watch", watch)),
            StepsRecord(at("2026-01-05T09:00:00"), null, at("2026-01-05T11:00:00"), null, 5000, meta("steps-phone", "test.phone", phone)),
        ),
        HealthKind.HEART_RATE to listOf(
            HeartRateRecord(
                at("2026-01-05T17:00:00"), plusOne, at("2026-01-05T17:02:00"), plusOne,
                listOf(0L, 30L).map { HeartRateRecord.Sample(at("2026-01-05T17:00:00").plusSeconds(it), 60) } +
                    (60L..110L step 10).map { HeartRateRecord.Sample(at("2026-01-05T17:00:00").plusSeconds(it), 120) },
                meta("heart-rate", "test.watch", watch),
            ),
        ),
        HealthKind.RESTING_HEART_RATE to listOf(
            RestingHeartRateRecord(at("2026-01-05T06:00:00"), plusOne, 57, meta("resting", "test.watch", watch)),
        ),
        HealthKind.SLEEP to listOf(
            SleepSessionRecord(
                at("2026-01-04T23:00:00"), plusOne, at("2026-01-05T07:00:00"), plusOne, meta("synthetic-sleep", "test.watch", watch),
                title = "a private title", notes = "a private note",
                stages = listOf(
                    stage("2026-01-04T23:00:00", "2026-01-05T01:00:00", SleepSessionRecord.STAGE_TYPE_LIGHT),
                    stage("2026-01-05T01:00:00", "2026-01-05T02:00:00", SleepSessionRecord.STAGE_TYPE_DEEP),
                    stage("2026-01-05T02:00:00", "2026-01-05T03:00:00", SleepSessionRecord.STAGE_TYPE_AWAKE),
                    stage("2026-01-05T03:00:00", "2026-01-05T07:00:00", SleepSessionRecord.STAGE_TYPE_REM),
                ),
            ),
        ),
        HealthKind.EXERCISE to listOf(
            ExerciseSessionRecord(
                startTime = at("2026-01-05T17:00:00"), startZoneOffset = plusOne, endTime = at("2026-01-05T17:30:00"), endZoneOffset = plusOne,
                metadata = meta("workout", "test.watch", watch), exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
                title = "a private title", notes = "a private note",
            ),
        ),
    )

    private fun stage(start: String, end: String, type: Int) = SleepSessionRecord.Stage(at(start), at(end), type)

    /** Health Connect with records by ID, each with its start; a change log; and pages of [size]. */
    private inner class FakeStore(private val size: Int = 3) : HealthStore {
        val records = sortedMapOf<String, HealthRow>()
        private val log = ArrayList<Pair<String, HealthRow?>>()
        var expired = false
        var totals = emptyMap<LocalDate, Double>()
        var oldestAsked: Instant = Instant.MAX
        var onRead: () -> Unit = {}

        fun put(id: String, row: HealthRow) {
            records[id] = row
            log += id to row
        }

        fun delete(id: String) {
            records.remove(id)
            log += id to null
        }

        override suspend fun changesToken(kind: HealthKind) = log.size.toString().also { expired = false }

        override suspend fun changes(kind: HealthKind, token: String): HealthChanges {
            if (expired) return HealthChanges(emptyList(), emptyList(), token, more = false, expired = true)
            val from = token.toInt()
            val some = log.drop(from).take(size)
            return HealthChanges(some.mapNotNull { it.second }, some.filter { it.second == null }.map { it.first },
                (from + some.size).toString(), from + some.size < log.size)
        }

        override suspend fun read(kind: HealthKind, from: Instant, before: Instant, page: String?): HealthPage {
            oldestAsked = minOf(oldestAsked, from)
            val all = records.values.filter { it.start!! in from..<before }.sortedByDescending { it.start }
            val skip = page?.toInt() ?: 0
            val some = all.drop(skip).take(size)
            onRead()
            return HealthPage(some, (skip + size).toString().takeIf { skip + size < all.size })
        }

        override suspend fun totals(kind: HealthKind, from: LocalDate, to: LocalDate) = totals.filterKeys { it in from..to }
    }

    /** What ClickHouse keeps: per identity the row with the highest version. */
    private class FakeServer(var fails: () -> Boolean = { false }) {
        val rows = HashMap<String, JsonObject>()
        val received = ArrayList<JsonObject>()

        suspend fun send(body: JsonObject) {
            if (fails()) throw IOException("HTTP 502")
            for (row in body["records"]!!.jsonArray.map { it.jsonObject }) {
                received += row
                val key = row["record_type"].toString() + row["record_id"]
                if ((rows[key]?.get("version")?.jsonPrimitive?.long ?: 0) <= row["version"]!!.jsonPrimitive.long) rows[key] = row
            }
            // The answer may get lost after the rows were stored.
            if (fails()) throw IOException("timeout")
        }

        fun live(type: String): Map<String, JsonObject> =
            rows.values.filter { it["record_type"]!!.jsonPrimitive.content == type && "deleted" !in it }
                .associateBy { it["record_id"]!!.jsonPrimitive.content }
    }

    private inner class Phone(val store: FakeStore, val server: FakeServer, var time: Instant = now) {
        var progress = HashMap<HealthKind, HealthProgress>()
        private val sync = HealthSync(store, server::send, { progress[it] ?: HealthProgress() }, { k, p -> progress[k] = p }, { time }, { vienna })
        fun run(kind: HealthKind, from: Instant = Instant.EPOCH, pages: Int = 100) = runBlocking { sync.run(kind, from, pages) }
    }

    private fun steps(id: String, start: Instant, version: Long = 1, count: Int = 100) =
        HealthRow(start.atZone(vienna).toLocalDate(), start, buildJsonObject {
            put("record_type", JsonPrimitive("steps"))
            put("record_id", JsonPrimitive(id))
            put("version", JsonPrimitive(version))
            put("value", JsonPrimitive(count))
        })

    @Test
    fun sendsWhatTheWorkersTestStores() {
        val server = FakeServer()
        for ((kind, records) in day) {
            val store = FakeStore()
            records.forEach { store.put(it.metadata.id, HealthRecords.row(kind, it, vienna)) }
            if (kind == HealthKind.STEPS) store.totals = mapOf(LocalDate.parse("2026-01-05") to 5200.0)
            assertTrue(Phone(store, server).run(kind))
        }
        val pretty = Json { prettyPrint = true }
        val batch = JsonObject(mapOf("records" to JsonArray(server.received)))
        val fixture = repoFile("worker/src/health_data/phone-batch.json")
        if (System.getenv("PRISM_WRITE_FIXTURES") == "1") fixture.writeText(pretty.encodeToString(JsonObject.serializer(), batch) + "\n")
        assertEquals(Json.parseToJsonElement(fixture.readText()), batch)
        assertFalse(batch.toString().contains("private"), "titles and notes stay on the phone")
    }

    @Test
    fun keepsSourceUnitAndTimesAndSaysWhenTheTimeZoneIsMissing() {
        val (watchSteps, phoneSteps) = day.getValue(HealthKind.STEPS).map { HealthRecords.row(HealthKind.STEPS, it, vienna).json }
        fun JsonObject.text(key: String) = get(key)?.jsonPrimitive?.content
        assertEquals("test.watch", watchSteps.text("origin"))
        assertEquals("Test Watch", watchSteps.text("device_model"))
        assertEquals("count", watchSteps.text("unit"))
        assertEquals("3600", watchSteps.text("start_offset_s"))
        assertEquals(written.toEpochMilli().toString(), watchSteps.text("version"))
        assertNull(phoneSteps["start_offset_s"])
        assertEquals("3600", phoneSteps.text("local_offset_s"))
        // A night counts for the day it ended on.
        assertEquals("2026-01-05", HealthRecords.row(HealthKind.SLEEP, day.getValue(HealthKind.SLEEP).single(), vienna).json.text("day"))
    }

    @Test
    fun losesAndRepeatsNothingWhereverARunStops() {
        for (seed in 0 until 200) {
            val random = Random(seed)
            val store = FakeStore(size = 1 + random.nextInt(4))
            val server = FakeServer { random.nextInt(4) == 0 }
            val phone = Phone(store, server)
            // Some start at the same moment, across page borders.
            repeat(12) { store.put("old$it", steps("old$it", now.minusSeconds(86_400L * random.nextInt(6)))) }
            var version = 1L
            store.onRead = {
                // The watch syncs while the history is read.
                if (random.nextInt(3) == 0) store.put("late${version}", steps("late$version", now.minusSeconds(random.nextLong(900_000)), ++version))
            }
            repeat(60) {
                when (random.nextInt(6)) {
                    0 -> store.records.keys.randomOrNull(random)?.let(store::delete)
                    1 -> store.records.keys.randomOrNull(random)?.let { id -> store.put(id, steps(id, store.records[id]!!.start!!, ++version, random.nextInt(9000))) }
                }
                try {
                    phone.run(HealthKind.STEPS, pages = 1 + random.nextInt(3))
                } catch (e: IOException) {
                    // The next run goes on.
                }
            }
            server.fails = { false }
            store.onRead = {}
            // Deletions are stamped with the time they were seen: later than any change here.
            assertTrue(phone.run(HealthKind.STEPS), "seed $seed")
            assertEquals(store.records.mapValues { it.value.json }, server.live("steps"), "seed $seed")
        }
    }

    @Test
    fun readsNewestFirstAndAfterThatOnlyWhatChanged() {
        val store = FakeStore()
        repeat(7) { store.put("s$it", steps("s$it", now.minusSeconds(3600L * (it + 1)))) }
        val server = FakeServer()
        val phone = Phone(store, server)
        assertFalse(phone.run(HealthKind.STEPS, pages = 1))
        fun sent() = server.received.map { it["record_id"]!!.jsonPrimitive.content }.filter { it.startsWith("s") }
        assertEquals(listOf("s0", "s1", "s2"), sent())
        assertTrue(phone.run(HealthKind.STEPS))
        assertEquals(7, server.live("steps").size)
        server.received.clear()
        store.put("s9", steps("s9", now))
        assertTrue(phone.run(HealthKind.STEPS))
        assertEquals(listOf("s9"), sent())
    }

    @Test
    fun readsAgainAfterAMonthAwayAndReadsOlderOnceAllowed() {
        val store = FakeStore()
        val old = now.minusSeconds(86_400L * 100)
        store.put("old", steps("old", old))
        store.put("new", steps("new", now.minusSeconds(3600)))
        val server = FakeServer()
        val phone = Phone(store, server)
        val month = now.minusSeconds(86_400L * 30)
        assertTrue(phone.run(HealthKind.STEPS, month))
        assertEquals(setOf("new"), server.live("steps").keys)
        assertEquals(month, store.oldestAsked)
        store.put("missed", steps("missed", now.minusSeconds(60)))
        store.expired = true
        assertTrue(phone.run(HealthKind.STEPS, month))
        assertEquals(setOf("new", "missed"), server.live("steps").keys)
        assertTrue(phone.run(HealthKind.STEPS, Instant.EPOCH))
        assertEquals(setOf("new", "missed", "old"), server.live("steps").keys)
    }

    @Test
    fun aDayWithoutATotalIsRemovedNotZero() {
        val store = FakeStore()
        val today = LocalDate.parse("2026-01-05")
        store.put("a", steps("a", now.minusSeconds(3600)))
        store.totals = mapOf(today to 100.0)
        val server = FakeServer()
        val phone = Phone(store, server)
        phone.run(HealthKind.STEPS)
        assertEquals(setOf("2026-01-05"), server.live("steps_day").keys)
        store.delete("a")
        store.totals = emptyMap()
        phone.time = now.plusSeconds(3600)
        phone.run(HealthKind.STEPS)
        assertTrue(server.live("steps_day").isEmpty() && server.live("steps").isEmpty())
    }

    @Test
    fun aRefusedBatchKeepsTheCursorWhereItWas() {
        val store = FakeStore()
        store.put("a", steps("a", now.minusSeconds(3600)))
        val progress = HashMap<HealthKind, HealthProgress>()
        val sync = HealthSync(store, { throw HealthRefused("no") }, { progress[it] ?: HealthProgress() }, { k, p -> progress[k] = p }, { now }, { vienna })
        assertFailsWith<HealthRefused> { runBlocking { sync.run(HealthKind.STEPS, Instant.EPOCH, 5) } }
        assertFalse(progress.getValue(HealthKind.STEPS).historyDone)
        assertEquals(0, progress.getValue(HealthKind.STEPS).sent)
    }

    @Test
    fun cutsBatchesByCountAndBySamples() {
        val small = List(1201) { steps("s$it", now).json }
        assertEquals(listOf(500, 500, 201), HealthSync.batches(small).map { it.size })
        val big = buildJsonObject { put("seg_value", JsonArray(List(60_000) { JsonPrimitive(1) })) }
        assertEquals(listOf(1, 1, 1), HealthSync.batches(listOf(big, big, big)).map { it.size })
        assertTrue(HealthSync.batches(emptyList()).isEmpty())
    }

    @Test
    fun asksOnlyToReadWhatCanBePickedAndNeverGrantsItself() {
        val manifest = repoFile("android/src/androidMain/AndroidManifest.xml").readText()
        val declared = Regex("""uses-permission android:name="(android\.permission\.health\.[A-Z0-9_]+)"""").findAll(manifest).map { it.groupValues[1] }.toSet()
        val extras = setOf("android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND", "android.permission.health.READ_HEALTH_DATA_HISTORY")
        assertEquals(HealthKind.entries.map { it.permission }.toSet() + extras, declared)
        assertTrue(declared.all { ".READ_" in it })
        val dpc = repoFile("android/src/at/quickme/prism/Dpc.kt").readText()
        assertTrue("if (ownersToGrant(permission)) continue" in dpc)
    }

    @Test
    fun namesEveryTypeAndUnitAsTheWorkerDoes() {
        val worker = repoFile("worker/src/health_data.rs").readText()
        for (kind in HealthKind.entries) {
            assertTrue("(\"${kind.key}\", \"${kind.unit}\"," in worker, kind.key)
            if (kind.total != null) assertTrue("(\"${kind.key}_day\", \"${kind.unit}\"," in worker, kind.key)
        }
    }
}

/** A file of the repository, wherever the tests run from. */
internal fun repoFile(path: String): File =
    generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, path) }.first { it.exists() }
