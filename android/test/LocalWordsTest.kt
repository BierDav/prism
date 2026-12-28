package at.quickme.prism.assistant.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalWordsTest {
    @Test
    fun theOwnerNamingT3GoesToAThreadWithoutTheRouter() {
        // Each of these went to Koog before (android/prompts/eval/router-cases.jsonl).
        for (said in listOf(
            "T3", "T3 thread", "T3 Thread.", "T3 thread test", "Exam t3", "T3 thread test of you got the original photo",
            "Hand to t3 thread and verify that you go the original in 30MB quality",
            "Ich starte einen T3-Thread, der das", "Launch a T3 thread that fixes the Claude dictation",
            "t 3", "T three", "Yes hand it off", "hand this over to an agent",
        )) {
            assertTrue(ExplicitThread.asks(said), said)
            val decision = JevProtocol.preRoute(said)
            assertEquals(RouteDecision.Fallback(JevProtocol.EXPLICIT_T3, needsAgent = true), decision, said)
        }
        for (said in listOf(
            "Ruf Mama an.", "What's the weather today?", "Timer 3 Minuten", "Es ist 3 Uhr", "at 3 pm", "MP3 abspielen",
            "Wie viel ist 3 mal 3?", "Was ist der Mindestlohn in Österreich?", "Handy lautlos", "Handbremse",
        )) {
            assertFalse(ExplicitThread.asks(said), said)
            assertNull(JevProtocol.preRoute(said), said)
        }
    }

    @Test
    fun showingOrHidingAThreadsStatusGoesToTheModelNotANewThread() {
        // A show/hide verb and "status": the model's, launch words or not (it starts a new thread with status itself).
        for (said in listOf(
            "Hide the T3 thread's status", "Stop showing the T3 status", "Show the status of my T3 thread",
            "Zeig den Status vom T3-Thread", "Blende den T3 Status aus", "Remove the t3 status page",
            "Hide the status of the T3 thread I just started", "Show the status of the T3 thread I asked you to spin up",
            "Hand it off to T3 and show its status", "Launch a T3 thread and show its status",
            "Kannst du mir den Status des T3-Threads anzeigen?", "Bitte den T3-Status nicht mehr anzeigen",
        )) {
            assertTrue(ExplicitThread.managesStatus(said), said)
            assertEquals(RouteDecision.Fallback(JevProtocol.THREAD_STATUS), JevProtocol.preRoute(said), said)
        }
        // No status to show or hide: still a new thread at once.
        for (said in listOf("T3", "T3 what's the status of the build", "Hand it off to T3", "T3, repariere die Status-Anzeige im Dashboard")) {
            assertFalse(ExplicitThread.managesStatus(said), said)
            assertEquals(RouteDecision.Fallback(JevProtocol.EXPLICIT_T3, needsAgent = true), JevProtocol.preRoute(said), said)
        }
    }

    @Test
    fun hearingOfTheThreadsThereAreIsLeftToTheRouter() {
        for (said in listOf(
            "Let me know out loud when one of my T3 threads is done", "Tell me when any T3 thread needs a decision",
            "Keep me up to date on T3 threads", "Watch all T3 threads", "Watch all T three threads", "Stop telling me about all T3 threads", "Sag mir, wenn einer meiner T3-Threads fertig ist",
        )) assertNull(JevProtocol.preRoute(said), said)
        // A new thread that is to report is still a new thread.
        for (said in listOf("Start a T3 thread that fixes the build and tell me when it's done", "Hand it to T3 and let me know")) {
            assertEquals(RouteDecision.Fallback(JevProtocol.EXPLICIT_T3, needsAgent = true), JevProtocol.preRoute(said), said)
        }
    }

    @Test
    fun aTimersLengthIsReadFromTheWords() {
        val cases = mapOf(
            "Timer 1 Stunde." to 3600,
            "Stell einen Timer auf 5 Minuten" to 300,
            "Set a timer for 10 minutes" to 600,
            "Timer für eine halbe Stunde" to 1800,
            "Timer zehn Minuten" to 600,
            "Stell mir einen Timer für 3 Minuten für die Eier" to 180,
            "Timer 1 Stunde 30 Minuten" to 5400,
            "Timer 1 Stunde und 30 Minuten" to 5400,
            "Timer forty-five minutes" to 2700,
            "Timer anderthalb Stunden" to 5400,
            "Timer eine Viertelstunde" to 900,
            "timer for an hour" to 3600,
            "a timer for 90 seconds" to 90,
            "Timer 1,5 Stunden" to 5400,
            "Timer 5min" to 300,
            "Timer 45 Sekunden" to 45,
        )
        for ((said, seconds) in cases) assertEquals(seconds, TimerLength.seconds(said), said)
        assertEquals(300, TimerLength.seconds("Stell einen fünf Minuten Timer"))
        // No length, one a timer can't run, or a number it can't add up ("twenty five"
        // is not read as its last word): Koog asks.
        for (said in listOf("Stell einen Timer", "Timer eins", "Timer 30 Stunden", "Timer 0 Minuten", "Set a timer for twenty five minutes", "Timer fünfundzwanzig Minuten",
            "Set a timer for one hundred five minutes", "Set a timer for one hundred and five minutes", "Timer twenty-five minutes and ten seconds", "Timer ein paar Minuten")) {
            assertNull(TimerLength.seconds(said), said)
        }
    }

    @Test
    fun withPhotosLevel1OnlyPicksAThreadOrKoog() {
        val local = RouteDecision.Local(listOf(LocalCapability.SMARTHOME))
        assertEquals(local, JevProtocol.withAttachments(local, 0))
        assertEquals(RouteDecision.Fallback(JevProtocol.WITH_ATTACHMENTS), JevProtocol.withAttachments(local, 1))
        val agent = RouteDecision.Fallback("route=agent", needsAgent = true)
        assertEquals(agent, JevProtocol.withAttachments(agent, 2))
        assertEquals(
            "Löse diese Prüfung\n\n(The owner sent a photo or file with this message.)",
            JevProtocol.state("Löse diese Prüfung", "", 1),
        )
        assertEquals(
            "Earlier in this conversation:\nOwner: Hi\n\nThe owner now says: Exam t3\n\n(The owner sent 2 photos or files with this message.)",
            JevProtocol.state("Exam t3", "Owner: Hi", 2),
        )
    }

    @Test
    fun theRouterCanPickATimer() {
        val response = JevResponse(mapOf(JevProtocol.ROUTE_ID to JevAnswer(JevProtocol.ROUTE_ID, probability = 0.98, choice = "timer")))
        assertEquals(RouteDecision.Local(listOf(LocalCapability.TIMER)), JevProtocol.route(response))
        val options = (JevProtocol.ROUTER_QUESTIONS.single() as JevQuestion.Choice).criteria.keys
        assertTrue("timer" in options, options.toString())
        assertTrue(JevProtocol.MULTI_QUESTIONS.any { it.id == LocalCapability.TIMER.id })
    }

    @Test
    fun theRouterTurnsLiveOnAndOff() {
        fun routed(choice: String, p: Double) =
            JevProtocol.route(JevResponse(mapOf(JevProtocol.ROUTE_ID to JevAnswer(JevProtocol.ROUTE_ID, probability = p, choice = choice))))
        assertEquals(RouteDecision.Local(listOf(LocalCapability.LIVE_ON)), routed("live_on", 0.99))
        assertEquals(RouteDecision.Local(listOf(LocalCapability.LIVE_OFF)), routed("live_off", 0.99))
        // Unsure, the microphone stays off: the assistant decides, with live_mode.
        assertTrue(routed("live_on", 0.4) is RouteDecision.Fallback)
    }

    @Test
    fun everyLocalActionIsAnOptionAndAQuestion() {
        val options = (JevProtocol.ROUTER_QUESTIONS.single() as JevQuestion.Choice).criteria.keys
        for (cap in LocalCapability.entries) {
            assertTrue(JevProtocol.routeOption(cap) in options, "$cap in $options")
            assertTrue(JevProtocol.MULTI_QUESTIONS.any { it.id == cap.id }, "$cap")
        }
    }
}
