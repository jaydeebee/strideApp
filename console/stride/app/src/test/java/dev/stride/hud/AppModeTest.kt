package dev.stride.hud

import dev.stride.hud.AppMode.Do
import dev.stride.hud.AppMode.State
import dev.stride.hud.FtmsCodec.Command
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The App-mode rules of protocol/BRIDGE.md, replayed with what Runna was seen
 * to send on 2026-12-20.
 */
class AppModeTest {

    private val m = AppMode({ 0.8 }, { 19.31 }, { -6.0 }, { 40.0 })

    /** The actions, as short strings, without the Control Point responses. */
    private fun acts(d: List<Do>) = d.filterNot {
        it is Do.Log || (it is Do.Notify && it.uuid == FtmsCodec.CONTROL_POINT)
    }.map {
        when (it) {
            is Do.Notify -> "${"%04X".format(it.uuid)}:${AppLink.hex(it.bytes)}"
            else -> it.toString()
        }
    }

    private fun cp(hex: String) = m.command(FtmsCodec.decode(AppLink.unhex(hex)!!))
    private fun response(d: List<Do>) =
        d.filterIsInstance<Do.Notify>().single { it.uuid == FtmsCodec.CONTROL_POINT }.bytes[2].toInt()

    /** Connected, and Runna's opening: Start, incline 0, 4.0 km/h. */
    private fun running() {
        m.link(true); m.appConnected()
        cp("07"); cp("030000"); cp("029001")
        m.observe(moving = true, ended = false, key = false, kph = 4.0, grade = 0.0)
    }

    @Test fun waitsForTheBridgeAndTheApp() {
        assertEquals("Bridge not connected", m.line())
        m.link(true)
        assertEquals("Start your training app", m.line())
        m.appConnected()
        assertEquals(State.READY, m.state)
    }

    @Test fun runnasStartStartsTheBelt() {
        m.link(true); m.appConnected()
        assertEquals(listOf("StartBelt(kph=0.8)", "2AD3:000D"), acts(cp("07")))
        assertEquals(listOf("Incline(grade=0.0)", "2ADA:060000"), acts(cp("030000")))
        assertEquals(listOf("Speed(kph=4.0)", "2ADA:059001"), acts(cp("029001")))
        assertEquals(State.RUNNING, m.state)
    }

    @Test fun aSpeedSentBeforeStartIsWhereItStarts() {
        m.link(true); m.appConnected()
        cp("029001")
        assertEquals(listOf("StartBelt(kph=4.0)", "2AD3:000D"), acts(cp("07")))
    }

    @Test fun answersEveryCommandAndRequestControlSucceeds() {
        m.link(true); m.appConnected()
        assertEquals(FtmsCodec.RESULT_SUCCESS, response(cp("00")))
        assertEquals(FtmsCodec.RESULT_NOT_SUPPORTED, response(cp("11")))
        assertEquals(FtmsCodec.RESULT_INVALID, response(cp("02")))
    }

    @Test fun clampsToTheBoard() {
        running()
        assertEquals(listOf("Speed(kph=19.31)", "2ADA:058B07"), acts(cp("02D007")))   // 20 km/h
        assertEquals(listOf("Incline(grade=-6.0)", "2ADA:06C4FF"), acts(cp("039CFF")))   // -10 %
    }

    @Test fun stopOnTheScreenHoldsAndTellsRunnaPaused() {
        running()
        val d = m.observe(moving = false, ended = false, key = false, kph = 0.0, grade = 0.0)
        assertEquals(listOf("2ADA:0202"), acts(d))
        assertEquals(State.HELD, m.state)
        assertEquals("Press START to resume", m.line())
    }

    @Test fun runnasPauseSpeedDoesNotMoveAHeldBelt() {
        running()
        m.observe(moving = false, ended = false, key = false, kph = 0.0, grade = 0.0)
        // OBSERVED: Runna answers 02 02 with 1.0 km/h.
        assertEquals(emptyList<String>(), acts(cp("026400")))
        // And its Start does not restart a belt the person stopped.
        assertEquals(FtmsCodec.RESULT_NOT_PERMITTED, response(cp("07")))
        assertEquals(State.HELD, m.state)
    }

    @Test fun startOnTheTreadmillResumesAndTellsRunna() {
        running()
        m.observe(moving = false, ended = false, key = false, kph = 0.0, grade = 0.0)
        cp("026400")
        val d = m.observe(moving = true, ended = false, key = false, kph = 4.0, grade = 0.0)
        assertEquals(listOf("2ADA:04"), acts(d))
        assertEquals(State.RUNNING, m.state)
        // OBSERVED: Runna then sends incline 0 and 1.6 km/h, which are obeyed.
        assertEquals(listOf("Speed(kph=1.6)", "2ADA:05A000"), acts(cp("02A000")))
    }

    @Test fun theSafetyKeyIsReportedAsAPause() {
        running()
        val d = m.observe(moving = false, ended = false, key = true, kph = 0.0, grade = 0.0)
        // Not 03: Runna's safety-key dialog cannot be cleared over FTMS.
        assertEquals(listOf("2ADA:0202"), acts(d))
        assertEquals(AppMode.HeldBy.KEY, m.heldBy)
        assertEquals("Safety key. Press START to resume", m.line())
    }

    @Test fun runnasOwnPauseAndResume() {
        running()
        assertEquals(listOf("Hold"), acts(cp("0802")))
        m.observe(moving = false, ended = false, key = false, kph = 0.0, grade = 0.0)
        assertEquals("Paused by your training app", m.line())
        // The app paused it, so the app may resume it.
        assertEquals(listOf("StartBelt(kph=0.8)"), acts(cp("07")))
    }

    @Test fun runnasStopEndsTheWalk() {
        running()
        cp("026400")                       // OBSERVED: 1.0 km/h, then Stop
        assertEquals(listOf("Finish", "2AD3:0001"), acts(cp("0801")))
        assertEquals(State.ENDED, m.state)
        assertEquals(FtmsCodec.RESULT_NOT_PERMITTED, response(cp("07")))
    }

    @Test fun endOnTheScreenTellsRunnaStopped() {
        running()
        val d = m.observe(moving = false, ended = true, key = false, kph = 0.0, grade = 0.0)
        assertEquals(listOf("2ADA:0201", "2AD3:0001"), acts(d))
        assertEquals(State.ENDED, m.state)
    }

    @Test fun losingTheAppStopsTheBelt() {
        running()
        assertEquals(listOf("Hold", "2AD3:0001"), acts(m.appDisconnected()))
        assertEquals(State.LOST, m.state)
        assertEquals("Training app disconnected. Belt stopped", m.line())
    }

    @Test fun losingTheBridgeStopsTheBelt() {
        running()
        assertEquals(listOf("Hold", "2AD3:0001"), acts(m.link(false)))
        assertEquals("Bridge lost. Belt stopped", m.line())
    }

    @Test fun losingTheAppWhileHeldNeedsNoSecondStop() {
        running()
        m.observe(moving = false, ended = false, key = false, kph = 0.0, grade = 0.0)
        assertEquals(listOf("2AD3:0001"), acts(m.appDisconnected()))
    }

    @Test fun aNewWorkoutAfterLossCarriesOn() {
        running()
        m.appDisconnected()
        m.observe(moving = false, ended = false, key = false, kph = 0.0, grade = 0.0)
        m.appConnected()
        assertEquals(State.READY, m.state)
        assertEquals(listOf("StartBelt(kph=0.8)", "2AD3:000D"), acts(cp("07")))
    }

    @Test fun handChangesAreReportedNotFought() {
        running()
        assertEquals(listOf("2ADA:055E01"), acts(m.observe(true, false, false, 3.5, 0.0)))
        assertEquals(listOf("2ADA:061E00"), acts(m.observe(true, false, false, 3.5, 3.0)))
        assertEquals(emptyList<String>(), acts(m.observe(true, false, false, 3.5, 3.0)))
    }

    @Test fun continueWithoutAppIgnoresTheApp() {
        running()
        m.appDisconnected()
        m.detach()
        m.appConnected()
        assertEquals(State.DETACHED, m.state)
        assertTrue(acts(cp("07")).isEmpty())
        assertEquals(FtmsCodec.RESULT_NOT_PERMITTED, response(cp("029001")))
    }
}
