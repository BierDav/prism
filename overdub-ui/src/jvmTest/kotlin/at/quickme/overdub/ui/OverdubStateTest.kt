package at.quickme.overdub.ui

import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.dev.DevStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private object TestApp : OverdubHost() {
    override val hostId get() = "test-build"
    override val nFns get() = 0
    override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) = error("no functions")
    override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int) = error("no functions")
}

class OverdubStateTest {
    private val keys = newKeys()
    private val computer = "a".repeat(64)

    private fun newKeys() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun publicKey(): String {
        fun bytes(number: java.math.BigInteger) = number.toByteArray().let { it.takeLast(32).toByteArray().copyInto(ByteArray(32), 32 - minOf(32, it.size)) }
        val point = (keys.public as ECPublicKey).w
        return Base64.encode(byteArrayOf(4) + bytes(point.affineX) + bytes(point.affineY))
    }

    private fun update(number: Long, key: PrivateKey = keys.private): ByteArray {
        val payload = Overdub.nothing(TestApp.hostId)
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(SignedUpdate.signedPart(number, payload))
            sign()
        }
        return SignedUpdate(signature, number, payload).toByteArray()
    }

    private fun state(preferences: OverdubPreferences = TemporaryPreferences(), fetch: suspend () -> ByteArray? = { null }) =
        OverdubState(TestApp, publicKey(), "1.0", preferences, restart = {}, fetch = fetch)

    /** In one test, because Updates starts only once in a process. */
    @Test
    fun `an update is ready until the next start and wrong files say why`() = runBlocking {
        var file: suspend () -> ByteArray? = { null }
        val preferences = TemporaryPreferences()
        val state = state(preferences) { file() }
        state.start(Files.createTempDirectory("overdub").toString())
        assertNull(state.running)
        assertFalse(state.showsBar)

        assertFalse(state.check())
        assertIs<Check.Done>(state.check)

        file = { error("no network") }
        assertFalse(state.check())
        assertEquals("no network", assertIs<Check.Failed>(state.check).reason)
        assertFalse(state.showsBar, "a missing network needs no bar")

        file = { update(5, newKeys().private) }
        assertFalse(state.check())
        assertIs<Check.Failed>(state.check)

        file = { "not an update".encodeToByteArray() }
        assertFalse(state.check())
        assertIs<Check.Failed>(state.check)

        file = { update(1_000) }
        assertTrue(state.check())
        assertEquals(1_000, state.ready?.publishedAt)
        assertTrue(state.ready!!.changes.isEmpty)
        assertEquals("1000", preferences["next"])
        assertTrue(state.showsBar)
        assertTrue(state.check(), "the same file again leaves the update ready")
        assertEquals(1_000, state.ready?.publishedAt)

        // The settings page closes while a blocking download finishes.
        file = {
            currentCoroutineContext().cancel()
            update(2_000)
        }
        launch { state.check() }.join()
        assertEquals("2000", preferences["next"])
        assertEquals(2_000, state.ready?.publishedAt)
    }

    @Test
    fun `a build without updates never asks for one`() = runBlocking {
        val state = OverdubState(TestApp, publicKey(), "dev", TemporaryPreferences(), takesUpdates = false) { error("asked") }
        assertFalse(state.check())
        assertEquals(Check.None, state.check)
        assertEquals("Development build", state.summary.title)
    }

    @Test
    fun `idle restarts default to on and remember an opt out`() {
        val preferences = TemporaryPreferences()
        assertTrue(state(preferences).restartsItself)
        state(preferences).setRestartsItself(false)
        assertFalse(state(preferences).restartsItself)
        state(preferences).setRestartsItself(true)
        assertTrue(state(preferences).restartsItself)
    }

    @Test
    fun `automatic restarts wait for an update and an idle app outside live preview`() {
        var restarts = 0
        val state = OverdubState(TestApp, publicKey(), "1.0", TemporaryPreferences(), restart = { restarts++ }) { null }
        state.restartIfIdle { true }
        state.pretendReady(1_000, Changes(emptyList(), 0, emptyList()))
        state.restartIfIdle { false }
        assertTrue(state.registerDevServer(computer, "voice"))
        state.select(state.computers.single())
        state.restartIfIdle { true }
        state.select(Source.Installed)
        state.setRestartsItself(false)
        state.restartIfIdle { true }
        assertEquals(0, restarts)
        state.setRestartsItself(true)
        state.restartIfIdle { true }
        assertEquals(1, restarts)
    }

    @Test
    fun `the bar stays if the owner wants that`() {
        val preferences = TemporaryPreferences()
        state(preferences).pinBar(true)
        assertTrue(state(preferences).showsBar)
        state(preferences).pinBar(false)
        assertFalse(state(preferences).showsBar)
    }

    @Test
    fun `registration only accepts a public key and never a link`() {
        val state = state()
        for (text in listOf("", "overdub://dev/$computer", "https://example.org/$computer", "${computer}a", "g".repeat(64), " $computer")) {
            assertFalse(state.registerDevServer(text, "voice"), text)
        }
        assertTrue(state.computers.isEmpty())
        assertTrue(state.registerDevServer(computer, "voice"))
        assertEquals(Source.Installed, state.source)
    }

    @Test
    fun `only device registrations can be selected and forgetting revokes stale choices`() {
        val prefs = TemporaryPreferences()
        prefs["computers"] = computer // Old paste-a-link settings don't grant device access.
        val state = state(prefs)
        assertTrue(state.computers.isEmpty())
        val old = Source.Computer(computer)
        state.select(old)
        assertEquals(Source.Installed, state.source)
        assertTrue(state.registerDevServer(computer, "voice"))
        state.select(old)
        assertEquals(old, state.source)
        state.select(Source.Installed)
        state.forget(old)
        state.select(old)
        assertEquals(Source.Installed, state.source)
        assertTrue(state(prefs).computers.isEmpty())
    }

    @Test
    fun `snapshots need a live preview and only the last ones stay`() {
        val state = state()
        val module = { Overdub.parse(Overdub.nothing(TestApp.hostId), TestApp) }
        state.takeSnapshot(module())
        assertTrue(state.snapshots.isEmpty())

        assertTrue(state.registerDevServer(computer, "voice"))
        val source = state.computers.single()
        repeat(6) {
            state.select(source)
            assertFalse(state.canTakeSnapshot)
            state.onStatus(DevStatus.ACTIVE)
            state.takeSnapshot(module())
        }
        assertEquals(listOf(6, 5, 4, 3, 2), state.snapshots.map { it.number })
        assertEquals(state.snapshots.first(), state.source)
        assertFalse(state.canForget(source), "a snapshot of it is shown")

        state.select(Source.Installed)
        state.forget(source)
        assertTrue(state.computers.isEmpty())
        assertTrue(state.snapshots.isEmpty())
    }

    @Test
    fun `two checkouts are separate choices and registration never switches the preview`() {
        val prefs = TemporaryPreferences()
        val state = state(prefs)
        assertFalse(state.registerDevServer("not-a-key", "voice"))
        assertFalse(state.registerDevServer(computer, "invalid name"))
        assertTrue(state.registerDevServer(computer, "voice"))
        assertEquals(Source.Installed, state.source)
        val voice = state.computers.single()
        state.select(voice)
        state.onStatus(DevStatus.ACTIVE)
        assertTrue(state.registerDevServer("b".repeat(64), "focus"))
        assertTrue(state.registerDevServer(computer, "voice"))
        assertEquals(2, state.computers.size)
        assertEquals(voice, state.source)
        assertEquals("voice · connected", state.summary.bar)
        state.select(state.computers.last())
        assertEquals("focus · connecting…", state.summary.bar)
        assertTrue(state.registerDevServer("b".repeat(64), "focus-v2"))
        assertEquals("focus-v2 · connecting…", state.summary.bar)
        val reopened = state(prefs)
        assertEquals(state.computers, reopened.computers)
        assertEquals(Source.Installed, reopened.source)
        reopened.forget(voice)
        assertEquals("focus-v2", state(prefs).let { it.nameOf(it.computers.single()) })
    }

    @Test
    fun `only verified previews can replace the selected source and Main stays intact`() = runBlocking {
        var file: ByteArray? = null
        val prefs = TemporaryPreferences()
        val feed = TrackFeed({ listOf("pr-12", "pr-13") }, { file })
        val state = OverdubState(TestApp, publicKey(), "dev", prefs, tracks = feed) { null }
        state.refreshTracks()
        state.pretendReady(99, Changes(emptyList(), 0, emptyList()))
        state.preview("pr-12")
        assertIs<Source.Installed>(state.source)
        file = update(200)
        state.preview("pr-12")
        val first = assertIs<Source.Track>(state.source)
        assertEquals("PR #12", state.summary.title)
        file = update(300, newKeys().private)
        state.preview("pr-13")
        assertEquals(first, state.source)
        assertTrue(state.trackError.orEmpty().contains("signed"))
        file = update(199)
        state.preview("pr-12")
        assertEquals(first, state.source)
        assertTrue(state.trackError.orEmpty().contains("older"))
        state.preview("pr-13")
        assertEquals("PR #13", state.summary.title)
        state.select(Source.Installed)
        assertEquals(99, state.ready?.publishedAt)
        assertNull(prefs["next"])
    }

    @Test
    fun `a failed refresh leaves the previous list and selection available`() = runBlocking {
        var online = true
        val feed = TrackFeed({ if (online) listOf("beta") else error("offline") }, { update(100) })
        val state = OverdubState(TestApp, publicKey(), "dev", TemporaryPreferences(), tracks = feed) { null }
        state.refreshTracks()
        state.preview("beta")
        online = false
        state.refreshTracks()
        assertEquals(listOf("beta"), state.available)
        assertEquals("beta", state.summary.title)
        assertTrue(state.trackError.orEmpty().contains("offline"))
        assertFalse(state.listing)
    }

    @Test
    fun `a late GitHub download cannot take over a more recent selection`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val feed = TrackFeed({ listOf("pr-12") }, {
            started.complete(Unit)
            finish.await()
            update(300)
        })
        val state = OverdubState(TestApp, publicKey(), "dev", TemporaryPreferences(), tracks = feed) { null }
        state.refreshTracks()
        val pending = launch { state.preview("pr-12") }
        started.await()
        state.select(Source.Installed)
        finish.complete(Unit)
        pending.join()
        assertIs<Source.Installed>(state.source)
        assertNull(state.loading)
    }

    @Test
    fun `changes read well`() {
        assertEquals("nothing", Changes(emptyList(), 0, emptyList()).toString())
        assertEquals("1 function", Changes(listOf("a"), 0, emptyList()).toString())
        assertEquals("2 functions, 1 text and 1 file", Changes(listOf("a", "b"), 1, listOf("c")).toString())
        assertEquals("runApp", shortName("org.example/runApp(platform.AppKit.NSApplication?):kotlin.Unit"))
        assertEquals("App.start", shortName("update@org.example.App.start(kotlin.collections.List<*>):kotlin.Unit"))
        assertEquals("start", shortName("<anonymous>@<anonymous>@org.example/App.kt/start(kotlin.Int):kotlin.Unit"))
        assertEquals("touch", shortName("touch"))
        assertNull(shortName("org.example/org_example_App\$stableprop_getter():kotlin.Int"))
    }
}
