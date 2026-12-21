package dev.stride.hud

import dev.stride.hud.MainActivity.Companion.TRIM_SPEED
import dev.stride.hud.MainActivity.Companion.TRIM_SMOOTH
import dev.stride.hud.MainActivity.Companion.TRIM_SETTLE_PER_SEC
import dev.stride.hud.MainActivity.Companion.TRIM_SETTLE_KPH
import dev.stride.hud.MainActivity.Companion.TRIM_POSITION
import dev.stride.hud.MainActivity.Companion.TRIM_MAX_KPH
import dev.stride.hud.MainActivity.Companion.TRIM_ARRIVED_KPH
import dev.stride.hud.MainActivity.Companion.TAG
import dev.stride.hud.MainActivity.Companion.STOPPED_KPH
import dev.stride.hud.MainActivity.Companion.SPEED_PROBE
import dev.stride.hud.MainActivity.Companion.SLIP_SETTLE_MS
import dev.stride.hud.MainActivity.Companion.SLIP_MIN_MS
import dev.stride.hud.MainActivity.Companion.MAX_STEP_MS
import dev.stride.hud.MainActivity.Companion.LEVEL_GRADE
import dev.stride.hud.MainActivity.Companion.LEVEL_STALL_POLLS
import dev.stride.hud.MainActivity.Companion.IDLE_STILL_MS
import dev.stride.hud.MainActivity.Companion.IDLE_ODO_METRES
import dev.stride.hud.MainActivity.Companion.FAN_OFF_NAGS
import dev.stride.hud.MainActivity.Companion.CRAWL_AFTER_NAGS
import dev.stride.hud.MainActivity.Companion.BELT_UP_KPH_PER_SEC
import dev.stride.hud.MainActivity.Companion.BELT_DOWN_KPH_PER_SEC
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread

/**
 * Everything that makes the belt stop, and stay stopped, when no workout is
 * moving it: the stop command, the nets that keep re-commanding it until the
 * board agrees, the deck and fan put back afterwards, the belt-speed estimate
 * those nets run on, and the incident record they write to.
 *
 * Moved out of [MainActivity] on 12 Dec 2026 with no change in behaviour: the
 * bodies are the same, and reach the activity's state through [a]. The state
 * that only these functions own (the nag counters, the runaway and slip
 * episodes, the odometer anchors and the speed model) moved with them.
 */
class BeltGuard(private val a: MainActivity) {

    private var fanStopping = false
    private var fanOffNags = 0

    /**
     * How fast the belt is turning while no workout is running, from the
     * odometer. See [idleBeltSpeed] — this is what [enforceStopped] actually
     * runs on, because [lastActualKph] is zero on this board at every speed.
     */
    @Volatile internal var idleBeltKph = 0.0
    /** Odometer anchor for [idleBeltSpeed]; negative means "not anchored yet". */
    private var idleOdoMetres = -1.0
    private var idleOdoAt = 0L

    /** The coast allowed after a stop the console commanded; see [CoastGrace]. */
    internal val coast = CoastGrace()

    /** How many times we have had to re-command a stop. Reset when it takes. */
    @Volatile internal var stopNags = 0

    /**
     * The speed a runaway belt is turning at, for [Snapshot.runawayKph]. Zero
     * when there is no runaway.
     *
     * Held separately from [runawayPeakKph], which is the worst seen and is for
     * the incident record. This one is what the alarm on screen is reading, so
     * it has to be *now* rather than the high-water mark — a belt that has been
     * commanded down to a crawl should say so.
     */
    @Volatile internal var runawayKph = 0.0

    /** Wall clock and uptime at which the current runaway was first seen. */
    internal var runawayAtWall = 0L
    internal var runawayAtUptime = 0L
    internal var runawayPeakKph = 0.0

    /** Uptime the current shortfall began at; 0 when the belt is keeping up. */
    private var slipSince = 0L
    /** Worst shortfall in the current episode, km/h, and the setpoint it was
     *  measured against. */
    private var slipWorst = 0.0
    private var slipTarget = 0.0
    /** Last setpoint seen and when it moved — see [SLIP_SETTLE_MS]. */
    private var slipLastTarget = -1.0
    private var slipTargetChangedAt = 0L

    /**
     * Write one line to the console's own incident record.
     *
     * Not Log.w. Logcat on this console holds roughly a day and had already
     * rolled past the start of the 2026-08-28 runaway by the time anyone
     * looked — the whole reason that morning has no answer. This file is small,
     * append-only, and survives both the buffer and a reboot.
     *
     * The clock is stamped as well as the uptime because this board boots at
     * 2010-01-01 and only jumps to the real time once the network is up. A line
     * claiming 2010 is not a broken record; it is a runaway that began before
     * NTP landed, and the uptime is what orders it.
     */
    internal fun recordIncident(line: String) {
        try {
            val f = java.io.File(a.filesDir, "incidents.log")
            // Keep it bounded. This should be a handful of lines a year, and a
            // file that can grow without limit on a device nobody logs into is
            // its own bug.
            if (f.length() > 64 * 1024) f.delete()
            val when_ = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date())
            f.appendText("$when_ (up ${SystemClock.elapsedRealtime() / 1000}s) $line\n")
        } catch (e: Exception) {
            Log.w(TAG, "could not write incident record: ${e.message}")
        }
    }
    /**
     * Watch for the belt running short of the pace it was told to hold, and
     * write one line per episode to the incident record.
     *
     * Edge-triggered rather than per-poll: an episode is a start, a worst
     * point and an end, and five polls a second of "still short" is not a
     * record, it is a flood. Nothing here stops or corrects anything — a belt
     * that cannot reach its pace is a maintenance question, not a safety one,
     * and the walker can already feel it. This exists so that the next time it
     * happens there is something to read afterwards, which on 8 September 2026
     * there was not.
     *
     * Be clear about what this can and cannot see: it compares the setpoint
     * against the odometer, and the odometer counts the drive roller. A belt
     * slipping *over* that roller moves neither number. See Snapshot.slipping.
     */
    internal fun watchSlip(s: Snapshot) {
        val now = SystemClock.elapsedRealtime()

        // A setpoint that has just moved is not a shortfall — the belt is on
        // its way. Abandon any episode in progress rather than attributing it
        // to a speed that is no longer the one being asked for.
        if (s.targetSpeed != slipLastTarget) {
            slipLastTarget = s.targetSpeed
            slipTargetChangedAt = now
            slipSince = 0L
            return
        }
        if (now - slipTargetChangedAt < SLIP_SETTLE_MS) { slipSince = 0L; return }

        if (s.slipping) {
            if (slipSince == 0L) { slipSince = now; slipWorst = 0.0 }
            val short = s.speed - s.beltKph
            if (short > slipWorst) { slipWorst = short; slipTarget = s.speed }
            return
        }

        if (slipSince == 0L) return
        val ran = now - slipSince
        slipSince = 0L
        if (ran < SLIP_MIN_MS) return
        recordIncident("BELT SHORT OF PACE for ${ran / 1000}s — worst " +
                "${"%.1f".format(slipWorst)} km/h under a " +
                "${"%.1f".format(slipTarget)} km/h setpoint (rpm ${"%.0f".format(s.rpm)})")
        Log.w(TAG, "belt short of pace for ${ran / 1000}s, worst " +
                "${"%.1f".format(slipWorst)} km/h under ${"%.1f".format(slipTarget)}")
    }

    @Volatile internal var levelNags = 0

    /** The grade at the last levelling nag, and how many nags it has held. */
    private var levelLastGrade = Double.NaN
    private var levelStalled = 0

    internal var missingSpeedPolls = 0
    internal var speedProbed = false

    // The belt-speed estimator — see beltSpeed(). Poll thread only.
    /** What the belt was told to do, rate-limited: the feed-forward half. */
    private var modelKph = 0.0
    /** What the ground says it actually did, minus that: the correction half.
     *  Persistent, because a correction the model erases every poll is not a
     *  correction. */
    private var trimKph = 0.0
    /** Where the model believes the board's odometer should have got to, and
     *  the smoothed disagreement with where it actually is. */
    private var modelMetres = 0.0
    private var trimResidual = 0.0
    private var lastEstimateAt = 0L

    /**
     * Stop the belt, now.
     *
     * There was a wind-down here: STOP shed speed at 6 km/h/s down to a
     * hand-over point and a workout ending shed it at 2 all the way, on the
     * reasoning that dropping someone from a run to a standstill can pitch
     * them forward. Removed on request, and the reasoning was thinner than it
     * looked on this hardware: the belt is halted by the *board*, through the
     * transition to Pause, and the board's own stop is as abrupt as it is
     * whether the setpoint arrived there gradually or not. All the wind-down
     * really did was delay it.
     *
     * The mode leads. `KPH 0` is below MIN_KPH and this board refuses it
     * outright, so the zero is bookkeeping — it keeps the console's own idea
     * of the setpoint honest, and it is the stop on any board that does accept
     * it. The poll loop's split is what puts them in that order.
     *
     * The physical safety key remains the stop of record. It cuts the motor
     * directly and owes nothing to any of this.
     */
    internal fun stopBelt(why: String) {
        // From the speed it was last told, before that is zeroed: the belt
        // runs down from there, and gets the time to (E12, every stop).
        coast.commanded(SystemClock.elapsedRealtime(), a.targetKph)
        a.targetKph = 0.0
        a.rampReason = ""
        a.pendingWrite = mapOf(
            FitPro.Field.WORKOUT_MODE to FitPro.Mode.PAUSE.toDouble(),
            FitPro.Field.KPH to 0.0,
        )
        Log.i(TAG, "$why — stopping the belt")
    }

    /**
     * Finish now, and let the belt catch up.
     *
     * Every automatic route to the summary comes through here — the cool-down
     * expiring and SKIP — so neither can drop the belt out from under someone.
     *
     * A plan running out used to be a third way in. It is not any more: a
     * finished route or template starts the cool-down instead, and arrives here
     * when *that* expires. Which means everything on this path now comes from a
     * belt already down at [Settings.cooldownKph].
     *
     * The summary goes up at the moment of ending, and the belt is commanded
     * to stop in the same breath — see [finishWorkout], which does both.
     */
    internal fun requestFinish() = a.finishWorkout()


    /**
     * The belt must not be moving unless a workout is.
     *
     * This exists because it was not true. On 31 July a guided walk finished,
     * the console logged "belt stopped", showed the summary, and went back to
     * the welcome screen — while the belt kept running. It ran for another
     * thirty-five seconds until somebody hit the physical stop button.
     *
     * The stop was sent once, as a one-shot `pendingWrite`, and the log for
     * that exact moment shows `dropped frame (status:failed)`. One lost frame
     * and the command was simply gone. Nothing retried it and nothing checked,
     * because the code treated "I decremented my own target to zero" as
     * meaning the machine had stopped.
     *
     * So this asks the board what it is actually doing, every poll, and keeps
     * commanding a stop until it agrees. A treadmill running with nobody
     * driving it is the worst failure this project has, and one dropped USB
     * frame should not be able to cause it.
     *
     * It then spent a month unable to fire. What it asked the board was
     * ActualKph, which this board reports as 0.00 at every speed — the same
     * fact [beltSpeed] and [probeSpeed] are both written around — so the guard
     * returned at `actualKph < STOPPED_KPH` on every poll of every day. On
     * 2026-08-28 the belt was found running against the welcome screen with
     * twenty-three hours of log behind it and not one line from here.
     *
     * The lesson is narrower than "test the net": the net *was* reasoned about
     * carefully. It was wired to the one signal the codebase already knew was
     * dead, in a different file, in a comment written by the same hand. A
     * safety check has to be fed something proven to move — see [beltStillKph].
     */
    /**
     * The best evidence available that the belt is turning, km/h.
     *
     * Whichever source can see it: the board's own ActualKph if it ever starts
     * answering, and otherwise the odometer — see [idleBeltSpeed]. Taking the
     * larger means a broken field reading zero can no longer outvote a moving
     * belt, which is exactly how the net came to be dead.
     */
    internal fun beltStillKph(): Double = maxOf(a.lastActualKph, idleBeltKph)

    internal fun enforceStopped(actualKph: Double): Map<FitPro.Field, Double>? {
        if (Session.isMoving(a.session)) return null
        if (actualKph < STOPPED_KPH) return null
        stopNags++
        // Stop commands go out from the first poll, grace or not (below);
        // only the declaration waits for a coasting belt. See CoastGrace.
        if (coast.moving(SystemClock.elapsedRealtime(), actualKph)) {
            runawayAtWall = System.currentTimeMillis()
            runawayAtUptime = SystemClock.elapsedRealtime()
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(runawayAtWall))
            recordIncident("BELT RUNNING UNATTENDED at ${"%.1f".format(actualKph)} km/h " +
                    "(session=${Session.name(a.session)}, boardMode=${a.lastBoardMode}) " +
                    "— commanding stop")
            a.mqtt.publishRunaway(true, actualKph, stamp, 0L)
        }
        if (coast.declared) {
            runawayKph = actualKph
            runawayPeakKph = maxOf(runawayPeakKph, actualKph)
        }
        if (stopNags == 1 || stopNags % 25 == 0) {
            Log.w(TAG, "belt still moving at ${"%.1f".format(actualKph)} km/h " +
                    "outside a workout — commanding stop again (attempt $stopNags)")
        }
        /*
         * One field per frame, rotating, because the net must not depend on
         * being right about which command a given board honours.
         *
         * It has been wrong three times now. It began as {KPH 0, WORKOUT_MODE
         * Pause} together, which this board rejects outright — a frame is
         * refused whole over any one bad field. It was narrowed to `KPH 0`
         * alone on the theory that the mode was at fault; on this board `KPH 0`
         * *is* the fault, because zero is below MIN_KPH and refused every
         * single time. It then alternated Pause and KPH 0, which is what was
         * running on 2026-09-12 when this happened:
         *
         *   10:42:01  workout ended — stopping the belt
         *   10:42:03  belt still moving at 4.3 km/h — commanding stop (attempt 1)
         *   10:42:03  board WorkoutMode -> 3 (pause)
         *   10:44:07  belt still moving at 4.3 km/h — commanding stop (attempt 600)
         *
         * Read that third line. The board *accepted* Pause and reported itself
         * paused, and the belt ran on at 4.3 km/h for two minutes and six
         * hundred commands. Half of those commands were `KPH 0`, which this
         * board refuses by definition, so the net was really sending one
         * command — the one the board had already agreed to and ignored.
         *
         * So: rotate through three, and stop repeating a refusal.
         *
         *  1. **Pause.** What halts the belt on this board when it works.
         *  2. **Idle**, in a frame of its own. ICON's own console makes this
         *     transition to bring a board out of any non-idle state, and the
         *     protocol notes verify `Kph=0` + `WorkoutMode=Idle` stopping the
         *     belt end to end. The old net never once tried it.
         *  3. **A speed.** Zero while there is any chance the board takes it;
         *     once it has refused for [CRAWL_AFTER_NAGS] polls, the board's own
         *     floor instead — see [crawlKph].
         *
         * None of this can *guarantee* a stop. A board that reports Pause while
         * its motor turns is lying, and no sequence of writes is a remedy for
         * that. Which is why the louder half of this fix is [Snapshot.runaway]
         * and the alarm every interface now raises: the person on the belt is
         * the only reliable actuator left, and until today the console was
         * arguing with the board in a log file nobody was reading.
         */
        return when (stopNags % 3) {
            1 -> mapOf(FitPro.Field.WORKOUT_MODE to FitPro.Mode.PAUSE.toDouble())
            2 -> mapOf(FitPro.Field.WORKOUT_MODE to FitPro.Mode.IDLE.toDouble())
            else -> mapOf(FitPro.Field.KPH to crawlKph())
        }
    }

    /**
     * The speed to command while a belt refuses to stop.
     *
     * Zero, at first, because zero is what is meant and some boards take it.
     *
     * Then the board's own minimum. This looks wrong — it is a stop routine
     * commanding motion — so the reasoning had better be good: on this board
     * zero is *below* [minKph] and is therefore refused every time it is sent,
     * which makes it worth nothing. The floor is 0.8 km/h and is accepted. A
     * belt at 0.8 km/h is a slow shuffle that somebody can step off; a belt at
     * the 4.3 km/h that was seen will take them off it. Given the choice
     * between a command that is refused and one that is obeyed and helps, the
     * refused one is not the safe option merely because its number is lower.
     *
     * Only after [CRAWL_AFTER_NAGS] polls, so a board that would have honoured
     * zero is given every chance to first.
     */
    private fun crawlKph(): Double =
        if (stopNags < CRAWL_AFTER_NAGS || a.minKph <= 0.0) 0.0 else a.minKph

    /**
     * The deck must not be left tilted when the walk is over.
     *
     * `enforceStopped` exists because one dropped frame left the belt running.
     * This is the same failure for the other axis, and it went unnoticed
     * longer: every hand-authored template ends flat, so nothing was ever left
     * standing on a slope. A route can end anywhere — and a walk stopped early
     * ends wherever the ground happened to be, which on the first one tried was
     * a −3% descent.
     *
     * Only while `levelling`, so this can never fight somebody setting an
     * incline by hand from the welcome screen: the flag is set when a workout
     * ends and cleared the moment the deck is level or anything else takes
     * charge of the grade.
     */
    internal fun enforceLevel(actualGrade: Double): Map<FitPro.Field, Double>? {
        if (!a.levelling) return null
        /* Abandoned when a walk proper is running, because then the grade
         * belongs to the plan or to whoever is pressing the incline keys.
         * **Not** during the cool-down: that is where levelling is now asked
         * for, and testing `isMoving` here cancelled it on the very next poll
         * after `end()` set it. */
        if (a.session == Session.WARMUP || a.session == Session.ACTIVE) {
            a.levelling = false
            return null
        }
        if (Math.abs(actualGrade) <= LEVEL_GRADE) { a.levelling = false; return null }
        /* A deck that has stopped moving short of level will not be argued
         * there. The X22i, paused, parked at 0.5% and was told "level" at 5 Hz
         * for minutes; since this outranks queued writes, the walk's
         * Results -> Idle sat behind it the whole time. Every levelling starts
         * with levelNags at 0, which is where the stall count starts too. */
        if (levelNags == 0) { levelLastGrade = Double.NaN; levelStalled = 0 }
        if (actualGrade == levelLastGrade) levelStalled++ else levelStalled = 0
        levelLastGrade = actualGrade
        if (levelStalled >= LEVEL_STALL_POLLS) {
            Log.w(TAG, "deck stuck at ${"%.1f".format(actualGrade)}% after " +
                    "$levelNags nag(s) — giving up on levelling")
            a.levelling = false
            return null
        }
        levelNags++
        if (levelNags == 1 || levelNags % 25 == 0) {
            // "after the walk" no longer: this also runs through the
            // cool-down, which is where levelling is now asked for.
            Log.w(TAG, "deck still at ${"%.1f".format(actualGrade)}% " +
                    "— commanding level again (attempt $levelNags)")
        }
        return mapOf(FitPro.Field.GRADE to 0.0)
    }

    /**
     * Turn the fan off after the walk, and keep asking until it is.
     *
     * The belt stops and the deck levels, both of them enforced rather than
     * asked once — and the fan was left out of that. It ran on after a walk
     * ended on 2026-08-07. It is not a safety interlock like the belt, but it
     * is the same promise: what the walk turned on, the end of the walk turns
     * off, and it is *seen* to turn off.
     *
     * Gives up after [FAN_OFF_NAGS] rather than nagging for ever, because on a
     * board that does not report FAN_STATE there is nothing to confirm against
     * and a silent forever-loop of writes is its own bug.
     */
    internal fun enforceFanOff(): Map<FitPro.Field, Double>? {
        if (!fanStopping) return null
        if (Session.isMoving(a.session)) { fanStopping = false; return null }
        // Confirmed off by the board, where the board will say.
        if (a.board.fanReadable == true && a.fanState == 0) {
            fanStopping = false
            Log.i(TAG, "fan: confirmed off")
            return null
        }
        fanOffNags++
        if (fanOffNags > FAN_OFF_NAGS) {
            fanStopping = false
            // Not readable means not confirmable — say so rather than claim it.
            if (a.board.fanReadable == true) Log.w(TAG, "fan: still on after $fanOffNags attempts")
            else Log.i(TAG, "fan: off commanded (board does not report fan state)")
            return null
        }
        a.fanState = 0
        return mapOf(FitPro.Field.FAN_STATE to 0.0)
    }

    /**
     * Put the deck back to level and the fan off, and keep asking until the
     * board agrees on both — [enforceLevel] and [enforceFanOff] do the asking.
     *
     * Split out of [finishWorkout] because it does not always run there: a
     * workout can end while the belt is still winding down, and everything in
     * here has to wait until it has stopped.
     */
    internal fun parkDeckAndFan() {
        a.targetGrade = 0.0
        a.pendingWrite = mapOf(FitPro.Field.GRADE to 0.0)
        a.levelling = true
        levelNags = 0
        // The fan goes off with everything else. It was running on after the
        // walk ended because nothing here ever told it to stop.
        fanStopping = true
        fanOffNags = 0
    }

    /**
     * Belt speed in km/h.
     *
     * `ActualKph` (field 16) reads 0.00 on this board at every speed. It is not
     * a framing bug — `ActualIncline` decodes correctly from the two bytes
     * immediately after it, a bare single-field read of it returns the expected
     * 7-byte frame, and devices 2 and 65 answer the same way. The board simply
     * never fills it in.
     *
     * `Distance` *is* live and truthful though, so the belt tells us its speed
     * whether or not the firmware will say so.
     *
     * **What was wrong with reading it straight off the odometer.** Distance
     * arrives in whole metres, which is far too coarse to differentiate between
     * two polls, so it used to be differentiated across a four-second window.
     * That window is the bug. It reports the average of the last four seconds,
     * so the instant the pace changes the number is describing the pace you
     * *were* walking, and the whole-metre quantisation puts about ±0.5 km/h of
     * hash on top of it. A settle band hid all of that at a steady pace by
     * switching the readout over to the commanded speed — which meant the
     * moment you pressed a button the readout dropped out of the band, stopped
     * showing 6.0 and started showing the four-second average with the hash
     * back on it. Reported from the belt as "6 to 4.5 and then it slowly
     * settles", repeatedly, and quite right.
     *
     * **What it does instead.** Two halves that fail in opposite directions:
     *
     *  * [modelKph] — the belt chasing the commanded pace at a bounded rate.
     *    Instant and smooth, and wrong whenever the belt does not obey.
     *  * [trimKph] — the difference the odometer has actually accumulated,
     *    integrated slowly. Late and coarse, and the only thing here that has
     *    measured any real ground.
     *
     * The model carries the change, so pressing 7 at 6 km/h climbs from 6 to 7
     * and stops there. The trim carries the truth, so a belt that will not
     * reach 7 is shown at what it is doing within about ten seconds, and a
     * treadmill unplugged from its motor reads zero however hard the console
     * asks for 7. Neither half alone is honest; the readout is the sum.
     *
     * Returns null when there is no walk in progress.
     */
    internal fun beltSpeed(rawDistance: Double): Double? {
        val now = SystemClock.elapsedRealtime()
        if (!Session.isMoving(a.session)) {
            modelKph = 0.0; trimKph = 0.0; trimResidual = 0.0; lastEstimateAt = 0L
            return null
        }

        // First frame of a walk, a poll gap long enough that integrating across
        // it would be invention, or a board that has reset its odometer: seed
        // and say nothing new. `+ 0.5` throughout because Distance is whole
        // metres rounded down, and a half-metre bias would read as a permanent
        // 0.2 km/h of shortfall at walking pace.
        val gap = now - lastEstimateAt
        if (lastEstimateAt == 0L || gap > MAX_STEP_MS || rawDistance + 0.5 < modelMetres - 5.0) {
            modelMetres = rawDistance + 0.5
            lastEstimateAt = now
            return (modelKph + trimKph).coerceIn(0.0, a.maxKph)
        }
        lastEstimateAt = now
        val dt = gap / 1000.0

        // Predict: the belt chases what it was told, no faster than a belt can.
        val up = BELT_UP_KPH_PER_SEC * dt
        val down = BELT_DOWN_KPH_PER_SEC * dt
        modelKph += (a.targetKph - modelKph).coerceIn(-down, up)

        val kph = (modelKph + trimKph).coerceAtLeast(0.0)
        modelMetres += kph / 3.6 * dt

        // Correct: how far off the ground says we are. Part goes straight back
        // into position, so the residual measures the speed error rather than
        // accumulating for ever; the rest is smoothed and integrated into the
        // speed, which is the only path by which the odometer can overrule the
        // number the console asked for.
        val residual = (rawDistance + 0.5) - modelMetres
        modelMetres += TRIM_POSITION * residual

        // But only while the model has arrived.
        //
        // The model climbs at BELT_UP_KPH_PER_SEC, deliberately slower than the
        // machine. While it is still climbing, the ground disagreeing with it
        // says nothing about how fast the belt is going — only that the model
        // has not caught up yet. Integrating that is integrating a known lag,
        // and it winds up: pressing + from 3 to 8 km/h on 2026-08-10 put five
        // km/h of climb into the correction, and the readout reached 8, kept
        // going to 9, and then walked back down as the trim unwound. Exactly
        // the wobble the estimator's own notes set out to avoid, arriving by
        // the one route they did not consider.
        //
        // So the correction is frozen — not reset — for the couple of seconds
        // the model spends catching up, and resumes untouched once it has.
        // This costs nothing that matters: the model always converges on the
        // target regardless of what the belt does, so a belt that genuinely
        // cannot reach the commanded pace still ends up arrived, still gets
        // corrected, and the odometer still outvotes the setpoint. That was
        // the behaviour worth protecting and it is untouched.
        val arrived = Math.abs(a.targetKph - modelKph) <= TRIM_ARRIVED_KPH
        if (arrived) {
            trimResidual += TRIM_SMOOTH * (residual - trimResidual)
            trimKph += TRIM_SPEED * trimResidual / dt * 3.6
        }

        // A small disagreement is noise or belt calibration. Let it bleed away
        // rather than sit there moving the last digit — see TRIM_SETTLE_KPH.
        if (Math.abs(trimKph) < TRIM_SETTLE_KPH) {
            val bleed = TRIM_SETTLE_PER_SEC * dt
            trimKph -= trimKph.coerceIn(-bleed, bleed)
        }
        trimKph = trimKph.coerceIn(-TRIM_MAX_KPH, TRIM_MAX_KPH)

        return (modelKph + trimKph).coerceIn(0.0, a.maxKph)
    }

    /**
     * How fast the belt is turning while no workout is running.
     *
     * [enforceStopped] is the net that catches a belt running with nobody
     * driving it, and it was fed [lastActualKph] — which this board reports as
     * 0.00 at every speed, as [probeSpeed] and [beltSpeed] both say at length.
     * A net whose input is always zero can never fire, so on this hardware the
     * one failure the net exists for was completely unguarded. On the morning of
     * 2026-08-28 the belt was found running on the welcome screen, and there is
     * not one "belt still moving" line in the log for the twenty-three hours
     * before it: the check ran every poll and returned at the first `if` every
     * time.
     *
     * Distance is the signal that works. It is whole metres and monotonic, it is
     * already polled every [POLL_MS], and it only advances when the belt turns —
     * so it says nothing about how fast, but it is decisive about *whether*,
     * which is the entire question the net asks.
     *
     * [beltSpeed] cannot serve here: it returns null unless a walk is in
     * progress, which is precisely when this is not needed.
     */
    internal fun idleBeltSpeed(rawDistance: Double) {
        if (Session.isMoving(a.session)) {
            idleOdoMetres = -1.0
            idleBeltKph = 0.0
            return
        }
        val now = SystemClock.elapsedRealtime()
        // First idle frame, or an odometer that has gone backwards because the
        // board reseeded it: anchor here and claim nothing.
        if (idleOdoMetres < 0.0 || rawDistance < idleOdoMetres) {
            idleOdoMetres = rawDistance
            idleOdoAt = now
            idleBeltKph = 0.0
            return
        }
        val moved = rawDistance - idleOdoMetres
        val dt = now - idleOdoAt
        if (moved >= IDLE_ODO_METRES) {
            idleBeltKph = if (dt > 0L) moved / (dt / 1000.0) * 3.6 else 0.0
            idleOdoMetres = rawDistance
            idleOdoAt = now
        } else if (moved <= 0.0 && dt > IDLE_STILL_MS) {
            // Nothing has moved at all for long enough to call it still. Only
            // then is the anchor thrown away — a belt that has crawled one metre
            // keeps it, so slow movement still accumulates to a verdict instead
            // of being reset out of existence on every timeout.
            idleBeltKph = 0.0
            idleOdoMetres = rawDistance
            idleOdoAt = now
        }
    }

    /**
     * One-shot, read-only hunt for a live belt speed.
     *
     * Device 4 answers for everything else, but reports ActualKph as zero. The
     * device table has metrics as addressable devices in their own right
     * (SPEED = 65), so the reading may simply live somewhere else. Rpm comes
     * along because a motor tachometer would do just as well as a speedometer.
     */
    internal fun probeSpeed() {
        Log.i(TAG, "--- speed probe: ActualKph reads 0 while the belt is moving ---")
        for (dev in MainActivity.DEVICE_CANDIDATES + FitPro.Dev.SPEED) {
            val reply = a.conn.exchange(FitPro.readWrite(dev, SPEED_PROBE))
            if (reply == null) { Log.i(TAG, "  dev $dev: no reply"); continue }
            val why = FitPro.rejectReason(reply, SPEED_PROBE)
            if (why != null) { Log.i(TAG, "  dev $dev: rejected ($why) ${FitPro.hex(reply)}"); continue }
            val p = FitPro.parse(reply, SPEED_PROBE)
            Log.i(TAG, "  dev $dev: rpm=${p[FitPro.Field.RPM]} " +
                    "actualKph=${p[FitPro.Field.ACTUAL_KPH]}  raw=${FitPro.hex(reply)}")
            Thread.sleep(100)
        }
        Log.i(TAG, "--- end speed probe (target was ${"%.1f".format(a.targetKph)} km/h) ---")
    }
}
