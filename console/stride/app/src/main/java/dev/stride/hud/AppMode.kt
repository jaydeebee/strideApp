package dev.stride.hud

import dev.stride.hud.FtmsCodec.Command

/**
 * A walk driven by a training app through the bridge: protocol/BRIDGE.md,
 * "What STRIDE does".
 *
 * Pure rules, no Android, tested in AppModeTest. Everything that happens
 * comes in as a call, and everything to be done goes out as [Do] actions,
 * which MainActivity applies to the belt and to [AppLink].
 *
 * Two kinds of input:
 *  - from the app, through the bridge: [command], [appConnected],
 *    [appDisconnected], [link];
 *  - from STRIDE, once a poll: [observe], which compares the walk as it now
 *    stands (the session, the safety key, the setpoints) with what this class
 *    last asked for, and so sees the screen's STOP and START, the console's
 *    keys, the safety key, END, and speed or incline changed by hand, without
 *    every one of those code paths having to call in here.
 *
 * **This departs from 1h8's rule on purpose.** [Ftms] says nothing but the
 * person on the belt sets its speed. On this fork that decision was made the
 * other way (the owner, 2026-12-20): the app drives, and the safety key and
 * both STOPs always win (rule 1).
 */
class AppMode(
    private val minKph: () -> Double,
    private val maxKph: () -> Double,
    private val minGrade: () -> Double,
    private val maxGrade: () -> Double,
) {
    enum class State {
        /** No app yet: either no bridge, or a bridge with no app on it. */
        WAITING,
        /** An app is connected; it has not started its workout. */
        READY,
        /** The app is driving. */
        RUNNING,
        /** Stopped: by the person (STOP, safety key) or by the app's Pause. */
        HELD,
        /** The app or the bridge went away mid-walk. Belt stopped. */
        LOST,
        /** The walk has ended (app's Stop, or END). */
        ENDED,
        /** "Continue without app": an ordinary walk now; the app is ignored. */
        DETACHED,
    }

    sealed class Do {
        /** Start the belt from a stop, at this pace. */
        data class StartBelt(val kph: Double) : Do()
        data class Speed(val kph: Double) : Do()
        data class Incline(val grade: Double) : Do()
        /** Stop the belt and hold the walk (a pause). */
        object Hold : Do() { override fun toString() = "Hold" }
        /** End the walk, to the summary, with no cool-down. */
        object Finish : Do() { override fun toString() = "Finish" }
        /** Send to the app, through the bridge. */
        class Notify(val uuid: Int, val bytes: ByteArray) : Do() {
            override fun toString() = "Notify(${"%04X".format(uuid)} ${AppLink.hex(bytes)})"
        }
        data class Log(val line: String) : Do()
    }

    /** Who put the walk in [State.HELD]. Only the app's own Pause lets the
     *  app's Start resume it (rule 1). */
    enum class HeldBy { PERSON, KEY, APP }

    var state = State.WAITING; private set
    var heldBy: HeldBy? = null; private set
    var linkUp = false; private set
    var appOn = false; private set
    /** Why the walk is LOST, for the screen. */
    var lostWhy = ""; private set

    /** The setpoints this class last asked for, to tell its own changes from
     *  changes made by hand. NaN until asked. */
    private var askedKph = Double.NaN
    private var askedGrade = Double.NaN
    /** A speed the app sent before its Start, to start at. */
    private var readyKph = Double.NaN
    /** What [observe] saw last poll. */
    private var wasMoving = false

    /** The one line the screen shows for this walk. */
    fun line(): String = when (state) {
        State.WAITING -> if (linkUp) "Start your training app" else "Bridge not connected"
        State.READY -> "Training app connected. Start your workout in the app"
        State.RUNNING -> "Driven by your training app"
        State.HELD -> when (heldBy) {
            HeldBy.KEY -> "Safety key. Press START to resume"
            HeldBy.APP -> "Paused by your training app"
            else -> "Press START to resume"
        }
        State.LOST -> "$lostWhy. Belt stopped"
        State.ENDED -> "Workout ended"
        State.DETACHED -> ""
    }

    // ---- the link and the app ------------------------------------------------

    fun link(up: Boolean): List<Do> {
        linkUp = up
        if (up) return emptyList()
        appOn = false
        return lose("Bridge lost")
    }

    fun appConnected(): List<Do> {
        appOn = true
        return when (state) {
            State.WAITING -> { state = State.READY; listOf(Do.Log("app connected")) }
            // A new workout in the app after it was lost: ready again, still
            // stopped, and the walk carries on from where it stood.
            State.LOST -> { state = State.READY; listOf(Do.Log("app connected again")) }
            else -> emptyList()
        }
    }

    fun appDisconnected(): List<Do> {
        appOn = false
        return lose("Training app disconnected")
    }

    /** Advertising again means no app, whatever was said before. */
    fun advertising(): List<Do> = if (appOn) appDisconnected() else emptyList()

    private fun lose(why: String): List<Do> = when (state) {
        State.READY -> { state = State.WAITING; listOf(Do.Log("$why before the workout started")) }
        State.RUNNING, State.HELD -> {
            val wasRunning = state == State.RUNNING
            state = State.LOST
            heldBy = null
            lostWhy = why
            readyKph = Double.NaN
            buildList {
                add(Do.Log("$why: belt stopped"))
                if (wasRunning) add(Do.Hold)
                add(training(FtmsCodec.TRAINING_IDLE))
            }
        }
        else -> emptyList()
    }

    // ---- the app's commands --------------------------------------------------

    fun command(c: Command): List<Do> {
        val out = mutableListOf<Do>()
        val result = when {
            state == State.DETACHED || state == State.ENDED -> FtmsCodec.RESULT_NOT_PERMITTED
            else -> run(c, out)
        }
        out.add(Do.Notify(FtmsCodec.CONTROL_POINT, FtmsCodec.response(c.op, result)))
        return out
    }

    private fun run(c: Command, out: MutableList<Do>): Int = when (c) {
        Command.RequestControl, Command.Reset -> FtmsCodec.RESULT_SUCCESS
        is Command.SetSpeed -> {
            val kph = clampKph(c.kph, out)
            when (state) {
                State.RUNNING -> { askedKph = kph; out.add(Do.Speed(kph)); status(out, FtmsCodec.statusTargetSpeed(kph)) }
                State.READY, State.WAITING -> readyKph = kph
                // Held: neither moves the belt nor becomes the pace to resume
                // at. Runna answers a stop with 1.0 km/h (rule 1).
                else -> out.add(Do.Log("held: speed ${"%.2f".format(kph)} km/h not applied"))
            }
            FtmsCodec.RESULT_SUCCESS
        }
        is Command.SetIncline -> {
            val g = c.grade.coerceIn(minGrade(), maxGrade())
            if (g != c.grade) out.add(Do.Log("incline ${c.grade}% clamped to $g%"))
            when (state) {
                State.RUNNING, State.READY -> {
                    askedGrade = g; out.add(Do.Incline(g)); status(out, FtmsCodec.statusTargetIncline(g))
                }
                else -> out.add(Do.Log("held: incline $g% not applied"))
            }
            FtmsCodec.RESULT_SUCCESS
        }
        Command.Start -> when {
            state == State.READY || (state == State.HELD && heldBy == HeldBy.APP) -> {
                val fromReady = state == State.READY
                val kph = if (readyKph.isNaN()) minKph() else readyKph
                readyKph = Double.NaN
                state = State.RUNNING
                heldBy = null
                askedKph = kph
                out.add(Do.StartBelt(kph))
                if (fromReady) out.add(training(FtmsCodec.TRAINING_MANUAL))
                FtmsCodec.RESULT_SUCCESS
            }
            state == State.RUNNING -> FtmsCodec.RESULT_SUCCESS
            else -> {
                out.add(Do.Log("start refused in $state: only START on the treadmill resumes"))
                FtmsCodec.RESULT_NOT_PERMITTED
            }
        }
        Command.Stop -> when (state) {
            State.RUNNING, State.HELD, State.READY, State.LOST -> {
                val started = state != State.READY
                state = if (started) State.ENDED else State.READY
                if (started) out.add(Do.Finish)
                out.add(training(FtmsCodec.TRAINING_IDLE))
                FtmsCodec.RESULT_SUCCESS
            }
            else -> FtmsCodec.RESULT_SUCCESS
        }
        Command.Pause -> when (state) {
            State.RUNNING -> { state = State.HELD; heldBy = HeldBy.APP; out.add(Do.Hold); FtmsCodec.RESULT_SUCCESS }
            State.HELD -> FtmsCodec.RESULT_SUCCESS
            else -> FtmsCodec.RESULT_NOT_PERMITTED
        }
        is Command.Other -> if (c.invalid) FtmsCodec.RESULT_INVALID else FtmsCodec.RESULT_NOT_SUPPORTED
    }

    private fun clampKph(kph: Double, out: MutableList<Do>): Double {
        val k = kph.coerceIn(minKph(), maxKph())
        if (k != kph) out.add(Do.Log("speed ${"%.2f".format(kph)} km/h clamped to ${"%.2f".format(k)}"))
        return k
    }

    // ---- what STRIDE did -----------------------------------------------------

    /**
     * Once a poll. [moving]: the walk's clock is running (warm-up, workout,
     * cool-down). [ended]: the walk is over (summary or welcome). [key]: the
     * safety key is out. [kph], [grade]: the setpoints as they now stand.
     */
    fun observe(moving: Boolean, ended: Boolean, key: Boolean, kph: Double, grade: Double): List<Do> {
        val out = mutableListOf<Do>()
        val was = wasMoving
        wasMoving = moving
        when (state) {
            State.RUNNING -> when {
                ended -> endedByPerson(out)
                !moving -> {
                    // STOP on the screen or the console, or the key; or a
                    // start that never took (the key was out). Not moving is
                    // held, whatever the reason.
                    state = State.HELD
                    heldBy = if (key) HeldBy.KEY else HeldBy.PERSON
                    // The key is told to the app as a pause, not as the key
                    // (03). Runna raises a safety-key dialog on 03 that
                    // nothing in FTMS can clear: there is no "key back" event,
                    // and after STRIDE resumed, Runna resumed too but left the
                    // dialog up for good (2026-12-20). STRIDE's own screen
                    // still says it was the key, and still wants it back and
                    // acknowledged before anything moves.
                    status(out, FtmsCodec.statusPausedByUser())
                }
                moving -> handChanges(kph, grade, out)
            }
            State.HELD -> when {
                ended -> endedByPerson(out)
                moving && !was -> {
                    // START on the screen or the console.
                    state = State.RUNNING
                    heldBy = null
                    askedKph = kph; askedGrade = grade
                    status(out, FtmsCodec.statusStartedByUser())
                }
            }
            State.READY, State.WAITING, State.LOST -> if (ended) state = State.ENDED
            else -> {}
        }
        return out
    }

    private fun endedByPerson(out: MutableList<Do>) {
        state = State.ENDED
        heldBy = null
        status(out, FtmsCodec.statusStoppedByUser())
        out.add(training(FtmsCodec.TRAINING_IDLE))
    }

    /** Rule 7: changes by hand are reported, not fought. */
    private fun handChanges(kph: Double, grade: Double, out: MutableList<Do>) {
        if (kph > 0.0 && (askedKph.isNaN() || Math.abs(kph - askedKph) > 0.05)) {
            askedKph = kph
            status(out, FtmsCodec.statusTargetSpeed(kph))
        }
        if (askedGrade.isNaN() || Math.abs(grade - askedGrade) > 0.05) {
            askedGrade = grade
            status(out, FtmsCodec.statusTargetIncline(grade))
        }
    }

    /** "Continue without app": an ordinary walk from here on. */
    fun detach(): List<Do> {
        state = State.DETACHED
        return listOf(training(FtmsCodec.TRAINING_IDLE), Do.Log("continuing without the app"))
    }

    private fun status(out: MutableList<Do>, b: ByteArray) =
        out.add(Do.Notify(FtmsCodec.MACHINE_STATUS, b))

    private fun training(t: Int) = Do.Notify(FtmsCodec.TRAINING_STATUS, FtmsCodec.trainingStatus(t))
}
