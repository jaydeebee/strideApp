package dev.stride.hud

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * STRIDE HUD.
 *
 * Kotlin owns the treadmill (USB + FitPro + MQTT) and the workout session; the
 * UI is an HTML page in a WebView so it can be designed and iterated in a
 * browser. State is pushed to JS at poll rate; button presses come back over
 * the `Stride` bridge.
 *
 * The physical safety key remains the stop of record.
 */
class MainActivity : Activity() {

    companion object {
        const val TAG = FitProConnection.TAG

        /** Where treadmill fields may live, in the order they are tried. */
        val DEVICE_CANDIDATES = listOf(
            FitPro.Dev.TREADMILL, FitPro.Dev.INCLINE_TRAINER, FitPro.Dev.MAIN,
        )

        /**
         * The one MainActivity driving the board. The manifest's singleTask
         * should make a second one impossible; this is the net under it,
         * because a second instance is a second poll loop on the same board
         * (see the manifest comment, and [duplicate]).
         */
        @Volatile private var live: MainActivity? = null
        private var lives = 0
        const val ACTION_USB_PERMISSION = "dev.stride.hud.USB_PERMISSION"
        const val POLL_MS = 200L

        /** Request code for the location permission a BLE scan needs. */
        const val SCAN_PERMISSION = 1

        /** How long to wait before answering a securityBlock again. The board
         *  can refuse for a moment while it settles; hammering VerifySecurity
         *  at 5 Hz would be its own kind of denial of service. */
        const val UNLOCK_RETRY_MS = 2000L

        /** How long our own write owns the target before the board's echo is
         *  believed again. Six polls — comfortably longer than the board takes
         *  to reflect a write, short enough that a physical press still feels
         *  immediate. */
        const val FOLLOW_SETTLE_MS = 1200L

        /**
         * How long the setpoint must have been still before a shortfall counts
         * as the belt failing rather than the belt on its way somewhere.
         *
         * The board ramps to a new speed over several seconds, during which the
         * odometer is honestly and correctly below the setpoint. Without this,
         * every press of + would be filed as a slip.
         */
        const val SLIP_SETTLE_MS = 8_000L

        /** Shortest shortfall worth a line in the incident record. Below this
         *  it is the estimator's own noise, which is what the wide band on
         *  Snapshot.slipping already allows for. */
        const val SLIP_MIN_MS = 3_000L

        /** The grid the speed keys move on. An adopted value snaps to it, so a
         *  board reporting 6.499 cannot render as 6.4 and then take two presses
         *  to reach 6.5. Grade is deliberately not quantised — its step size is
         *  not settled here and incline is not what was reported broken. */
        const val KPH_STEP = 0.1
        /** A HIIT ramp writes no more often than this; see hiitTick. */
        const val RAMP_WRITE_MS = 2000L

        /** How often the heart model is logged during a walk. Often enough to
         *  watch it converge in `logcat -d`, rarely enough not to bury it. */
        const val HR_MODEL_LOG_MS = 10_000L

        /**
         * What a session is called, now that there is only one kind.
         *
         * Was "walk" or "run", chosen on a screen of its own. The distinction
         * bought a word and cost a tap, and the ceiling it advertised — 6.5 km/h
         * against 19 — was never enforced anywhere: both clamp to the board's
         * own MIN_KPH/MAX_KPH. Deriving it from pace instead would be a guess,
         * because 7-8 km/h is a walk for some people and a jog for the same
         * person on a different day. The console does not know, so it does not
         * say. Sessions recorded before 2026-09-07 still read "walk"; nothing
         * rewrites them.
         */
        const val WORKOUT = "workout"

        /**
         * How far the wall clock may disagree with the monotonic clock before
         * it counts as having been corrected rather than merely drifting.
         *
         * NTP moves this board by *sixteen years*, so anything in the region of
         * a minute separates the two cases with room to spare. Small enough to
         * catch an ordinary time-zone correction too; large enough that normal
         * clock skew over a 40-minute walk never trips it.
         */
        const val CLOCK_JUMP_MS = 60_000L

        /**
         * Before this, a date is the board's boot clock rather than a date.
         *
         * 2024-01-01. The console cannot have recorded a walk before it was
         * built, so anything earlier is the 2010 epoch this board comes up on —
         * whatever year it happens to claim.
         */
        const val SANE_EPOCH_MS = 1_704_067_200_000L

        /**
         * Longer than this between two live pulse readings and the seconds in
         * between are credited to no zone.
         *
         * The strap reports about once a second; four seconds is a dropout, and
         * on 17 August 2026 one lasted from the end of the walk until the strap
         * was taken off entirely. Time nobody was measured is not time in a zone.
         */
        const val ZONE_MAX_GAP_MS = 4_000L

        /** Fan is polled on its own exchange, not folded into TELEMETRY —
         *  see [readFan]. */
        const val FAN_EVERY_MS = 1000L

        /** How many times to command the fan off before letting it go. On a
         *  board that will not report fan state there is nothing to confirm
         *  against, so this cannot be "until it agrees" the way levelling is. */
        const val FAN_OFF_NAGS = 25

        /** How many consecutive rejections before a queued write is abandoned.
         *
         *  This is a responsiveness number, not just a safety valve. PAUSE and
         *  STOP are queued writes, so however long we keep retrying is how long
         *  the console feels unresponsive when the board is refusing — the
         *  first attempt at fifty tries meant ten seconds of nothing happening
         *  after a tap, which read as broken rather than busy.
         *
         *  Fifteen is three seconds: still far more than the "one dropped frame
         *  must not spend a command" rule needs, and short enough that a
         *  refusal surfaces while the person is still looking at the button. */
        const val WRITE_TRIES = 15
        const val MQTT_EVERY_MS = 1000L
        /** How often the plan sensors are looked at; sent only when they change (see publishPlans). */
        const val PLAN_MQTT_EVERY_MS = 60_000L
        /** ...or after this long, so a broker that lost its retained copy gets one back. */
        const val PLAN_MQTT_REFRESH_MS = 15 * 60_000L

        /**
         * How long the board may say nothing before it counts as not answering.
         *
         * Distinct from a refused frame, which is the board talking. Silence is
         * either the machine asleep — see [FitPro.Mode.SLEEP] — or the board
         * gone from the USB bus, and the second of those is only ever fixed by
         * a new connection.
         */
        const val SILENCE_MS = 5_000L

        /** How long to leave between two attempts at rebuilding the transport.
         *  Nothing about a silent board is urgent enough to retry at poll rate. */
        const val REACQUIRE_MS = 5_000L

        /**
         * How long a wake is given before it is called a failure.
         *
         * Long enough for a reacquire and a mode write to land at 5 Hz, short
         * enough that somebody standing in front of a dark machine at 6am gets
         * a straight answer rather than a spinner.
         */
        const val WAKE_WAIT_MS = 8_000L

        /**
         * How long to wait before trying the *first* MQTT connection again,
         * and the ceiling the wait backs off to.
         *
         * Paho reconnects by itself, but only once it has connected once: a
         * first attempt that throws is final, and nothing after it ever tries
         * again. On a console that starts itself at boot that is the common
         * case, not the rare one — this machine autostarts 0.3 s after the
         * boot broadcast and its Wi-Fi associates about ten seconds later, so
         * the one attempt reliably lands in the window where there is no
         * network to connect over. It came back up, ran a whole walk with the
         * coach mute, and logged "mqtt down, event not sent" thirty times.
         *
         * Backing off to a minute rather than hammering: nothing here is
         * urgent, and a broker that is down is usually down for a while.
         */
        const val MQTT_RETRY_MS = 5_000L
        const val MQTT_RETRY_MAX_MS = 60_000L

        /**
         * The selectable themes, in the order the settings screen shows them.
         *
         * Both are the one document [UI_DOC] in `assets/ui/`: the page asks
         * [Bridge.currentUi] which palette to paint before its first frame.
         * The console's other interfaces were removed on 11 Dec 2026 at the
         * owner's request; a console that had one of them saved — or
         * "original", Dark's old name — falls back to [DEFAULT_UI], because
         * [chosenUi] only honours a name in this list.
         */
        val UIS = listOf("dark", "light")
        const val DEFAULT_UI = "dark"
        const val UI_DOC = "hud.html"

        const val PREFS = "stride"
        const val PREF_UI = "ui"




        /**
         * Below this the belt counts as stopped. Not zero: the board reports
         * small non-zero speeds while the belt coasts to rest, and demanding
         * an exact zero would nag forever.
         */
        const val STOPPED_KPH = 0.3

        /**
         * Polls of a refused `KPH 0` before a runaway is asked to crawl instead.
         *
         * 25 at a fifth of a second each, so five seconds of trying to do the
         * obviously right thing before settling for the thing that works. See
         * [crawlKph].
         */
        const val CRAWL_AFTER_NAGS = 25

        /**
         * Metres the odometer must advance before an idle belt counts as moving.
         *
         * Distance is whole metres, so one of them can appear at the boundary of
         * a walk that has just ended. Two cannot arrive on a belt that is
         * standing still — nothing fabricates metres.
         */
        const val IDLE_ODO_METRES = 2.0

        /**
         * No odometer movement at all for this long, and the idle belt really is
         * stopped. Only ever consulted when *nothing* has moved: a belt crawling
         * too slowly to have covered [IDLE_ODO_METRES] yet keeps its anchor, so
         * a slow runaway is still caught, however long it takes to prove.
         */
        const val IDLE_STILL_MS = 4000L

        /** Close enough to level to stop asking. The C1750 deck reports whole
         *  percent; the X22i reports halves and settles at 0.5 coming down, so
         *  half a percent counts as level. */
        const val LEVEL_GRADE = 0.5

        /** Polls with the deck not moving before levelling gives up (5 s). */
        const val LEVEL_STALL_POLLS = 25

        /* ---- the speed readout ------------------------------------------
         *
         * See [beltSpeed]. The board will not tell us the belt speed, so it is
         * estimated from two things that disagree in useful ways: what the belt
         * was told to do, which is instant but may be a lie, and the odometer,
         * which is the truth but arrives in whole metres and several seconds
         * late. These are the weights on that trade.
         */

        /** How fast the model lets the belt gain and shed speed, km/h per
         *  second. Deliberately a little *under* what the machine can do: a
         *  readout that arrives slightly behind climbs smoothly, and one that
         *  arrives ahead has to come back down, which is a wobble. */
        const val BELT_UP_KPH_PER_SEC = 1.2
        const val BELT_DOWN_KPH_PER_SEC = 2.5

        /** How much of the odometer's disagreement is taken back per poll —
         *  into where the model thinks it is, and into how fast it thinks it is
         *  going. The second is small on purpose: it is an integrator, and it
         *  is the only thing that can outvote the commanded pace. */
        const val TRIM_POSITION = 0.15
        const val TRIM_SPEED = 0.006

        /** Whole metres at 6 km/h is a sawtooth with a 0.6 s period. Nothing
         *  about a belt changes that fast, so the disagreement is smoothed
         *  before it is allowed to move the number on screen. Without this the
         *  last digit flickers about half of every second. */
        const val TRIM_SMOOTH = 0.15

        /** A disagreement smaller than this is measurement noise or belt
         *  calibration, not news, and it bleeds away at [TRIM_SETTLE_PER_SEC]
         *  so a steady pace reads as the pace that was asked for.
         *
         *  This is the old settle band, kept as a decision but moved: it used
         *  to switch the whole readout over to the target once it came close,
         *  which is why leaving it looked like a jump. Now it pulls the
         *  *correction* to nothing, so arriving and leaving are both smooth,
         *  and a belt that is genuinely a long way off still says so. */
        const val TRIM_SETTLE_KPH = 0.35
        const val TRIM_SETTLE_PER_SEC = 0.10

        /** The correction is bounded, so one wild odometer frame cannot run the
         *  readout away from the machine. */
        const val TRIM_MAX_KPH = 4.0

        /**
         * How close the model must be to the commanded pace before the odometer
         * is allowed to correct it at all.
         *
         * Wider than one step of the model's own ramp (BELT_UP_KPH_PER_SEC at
         * POLL_MS is 0.24 km/h), so "arrived" is not a state it can skip over
         * between two polls, and far below the smallest change anyone can ask
         * for by hand. See beltSpeed() for what this protects against.
         */
        const val TRIM_ARRIVED_KPH = 0.30

        /**
         * Fallbacks only. The live values are in [Settings] — warm-up length,
         * cool-down length and warm-up speed are all set on the console now,
         * and these are what a fresh install starts from.
         */
        const val WARMUP_KPH = 2.0
        const val WARMUP_MS = 2 * 60 * 1000L
        const val COOLDOWN_MS = 2 * 60 * 1000L

        /** Longer than this between polls and the estimator re-seeds rather
         *  than integrating across a gap it knows nothing about. */
        const val MAX_STEP_MS = 2000L

        /**
         * How fast a guided walk is allowed to move the deck.
         *
         * One percent at a time, no more often than every three seconds, so the
         * biggest jump in any template — flat to nine percent — takes about half
         * a minute to arrive rather than landing under someone mid-stride.
         */
        const val INCLINE_STEP = 1.0
        const val INCLINE_EVERY_MS = 3000L

        /**
         * How long one lap of an open-ended route is.
         *
         * "Open" means walk until you have had enough, and the ground repeats
         * rather than being invented — so a template becomes a circuit and you
         * go round it. Twenty minutes is long enough to have a shape and short
         * enough that you actually come round again; at thirty most walks would
         * never see the same hill twice, which is the same as not looping.
         */
        const val OPEN_LOOP_MIN = 20

        val TELEMETRY = listOf(
            FitPro.Field.ACTUAL_KPH,
            FitPro.Field.ACTUAL_INCLINE,
            FitPro.Field.WORKOUT_MODE,
            FitPro.Field.DISTANCE,
            FitPro.Field.CURRENT_TIME,
            FitPro.Field.PULSE,
            FitPro.Field.CALORIES,
            // Read on the chance it is a different sensor from DISTANCE — see
            // Snapshot.rpm. It has only ever been asked for by probeSpeed(),
            // which runs once per app start and had already rolled out of the
            // buffer every time anyone went looking. Reading it every poll is
            // how we find out what it does over a whole walk.
            FitPro.Field.RPM,
        )
        val LIMITS = listOf(
            FitPro.Field.MIN_KPH, FitPro.Field.MAX_KPH,
            FitPro.Field.MIN_GRADE, FitPro.Field.MAX_GRADE,
        )
        /** Kept out of TELEMETRY on purpose — see [readFan]. */
        val FAN_READ = listOf(FitPro.Field.FAN_STATE)

        /** The board's own idle timer, read once at startup — see [readSleepConfig]. */
        val SLEEP_FIELDS = listOf(
            FitPro.Field.IDLE_TIMEOUT,
            FitPro.Field.IDLE_MODE_LOCKOUT,
            FitPro.Field.SLEEP_TIMER_STATE,
        )

        /** KPH/GRADE are the board's *targets* — read so physical buttons don't desync us. */
        val READS = listOf(FitPro.Field.KPH, FitPro.Field.GRADE) + TELEMETRY

        /** Candidate sources for a real belt speed — see probeSpeed(). */
        val SPEED_PROBE = listOf(FitPro.Field.RPM, FitPro.Field.ACTUAL_KPH)
    }

    private lateinit var web: WebView

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    internal val conn by lazy { FitProConnection(this) }
    internal val mqtt = MqttPublisher()
    internal val cfg by lazy { Settings(this) }
    /* The strap hunt is held off while an FTMS client is subscribed: this
       console's radio cannot scan as a central and hold a peripheral link at
       the same time. See HeartRate.seek. */
    internal val strap by lazy {
        HeartRate(this) { ftms.listeners > 0 }.apply {
            // A strap whose address rotates turns up somewhere new and is
            // recognised by name — see HeartRate.wantedName. Writing the new
            // address down means the next hunt has a current lead, and a
            // console that restarts does not have to fall back to the name.
            onAddressChanged = { name, addr -> cfg.noteStrapAddress(name, addr) }
        }
    }
    /** The treadmill as a standard Bluetooth fitness machine, for Zwift and
     *  friends. Telemetry only, and silent on a radio that cannot advertise. */
    internal val ftms by lazy { Ftms(this) }
    internal val voice by lazy { CoachVoice(this) }
    internal val coach = Coach()
    internal val board = BoardLink(this)
    internal val guard = BeltGuard(this)

    @Volatile internal var running = false
    @Volatile internal var deviceId: Byte = FitPro.Dev.TREADMILL
    @Volatile internal var targetKph = 0.0
    @Volatile internal var targetGrade = 0.0
    @Volatile internal var fanState = 0
    @Volatile internal var pendingWrite: Map<FitPro.Field, Double>? = null

    /** When we last wrote a target. Until this settles, our value outranks the
     *  board's echo of it — see the follow block in [pollLoop]. */
    internal var lastWriteMs = 0L
    private var sinceFan = 0L
    /** Consecutive rejections of the same queued write, and the last snapshot
     *  that came off a good frame — what the HUD keeps showing while the board
     *  is refusing. */
    private var writeTries = 0
    @Volatile private var lastSnap: Snapshot? = null
    /** Snap to a step grid, killing float drift like 6.500000000000001. */
    internal fun quantise(v: Double, step: Double) = Math.round(v / step) * step

    /**
     * A pace the console is about to ask for, inside what the machine accepts.
     *
     * Every speed this console commands goes through here, and every one of
     * them is commanded *at once*. The console used to walk its own setpoint
     * towards a target over several seconds — a ramp on starting a walk, one
     * on resuming, one easing into the cool-down. All three are gone. The
     * setpoint is not the belt: the board runs its own motor ramp underneath
     * whatever number it is handed, so a setpoint crawling towards a target
     * while that ramp chases it is two ramps for one press, and the visible
     * result is a treadmill that takes five seconds to become a walk.
     *
     * Clamped rather than trusted. Speeds come from stored preferences and
     * from a paused session, and the board's real limits are only known once
     * [readLimits] has run — below [minKph] there is no "slow", only stopped.
     *
     * Deliberately not `coerceIn(minKph, maxKph)`, which throws when the range
     * is empty. Both limits come off the board, this runs on the WebView
     * thread inside a `@JavascriptInterface` call, and a machine that reported
     * them the wrong way round would take the console down at the moment
     * somebody tapped to start a walk. Applied in this order the floor wins,
     * which is the right way for it to fail: a walk that moves.
     */
    internal fun paceKph(kph: Double): Double =
        kph.coerceAtMost(maxKph).coerceAtLeast(minKph)

    /** The pace a walk opens at. */
    internal fun startKph(): Double = paceKph(cfg.warmupKph())

    /**
     * Average pace for the session, km/h, from distance over time.
     *
     * Both numbers are counters the board keeps, so this is measured rather than
     * estimated — unlike the old average, which was the mean of the odometer
     * estimator's per-poll output and therefore carried all of that estimator's
     * drift into the summary screen.
     */
    private fun avgPace(): Double {
        val secs = elapsedSec()
        return if (secs > 1.0) sessionDistance / secs * 3.6 else 0.0
    }

    /** Pace at the moment of pausing, and the speed the resume ramp is climbing
     *  towards. Zero means there is no pace to go back to. */
    @Volatile internal var pausedKph = 0.0

    /**
     * Uptime the walk went into PAUSED at, 0 when it is not paused. Set by
     * PAUSE and by a key pull, and cleared whenever the session is anything
     * else — see [checkLongPause].
     */
    @Volatile internal var pausedAt = 0L

    /**
     * The last non-zero setpoint a frame left behind. A STOP on the treadmill's keys
     * can arrive in the same frame as the board's speed echo dropping, and
     * the echo is adopted into [targetKph] before [accumulate] sees the mode,
     * so RESUME's pace and the coast grace both have to come from here.
     */
    @Volatile private var lastFrameKph = 0.0

    /** The page's `Stride` object, kept so the poll loop can answer the
     *  treadmill's own START with the same RESUME the screen gives. */
    private val bridge by lazy { Bridge(this) }

    /* ---- a walk driven by a training app, through an FTMS bridge ----------
     *
     * protocol/BRIDGE.md. [appLink] is the TCP link to the bridge board, up
     * whenever a secret is set; [appMode] the rules of one app walk, present
     * only while one is in progress. The link's events arrive on its own
     * threads and are queued for the poll thread, so everything that touches
     * the belt happens on that one thread, in poll order. */
    @Volatile internal var appLink: AppLink? = null
    @Volatile internal var appMode: AppMode? = null
    /** The bridge's last word, kept between app walks to seed the next. */
    @Volatile private var bridgeUp = false
    @Volatile private var bridgeApp = false
    private val appEvents = java.util.concurrent.ConcurrentLinkedQueue<AppLink.Event>()
    @Volatile private var appDetachAsked = false
    private var appDataAt = 0L

    internal fun startAppLink() {
        appLink?.stop()
        bridgeUp = false; bridgeApp = false
        val l = AppLink(cfg.appPort(), { cfg.appSecret() }, { appEvents.add(it) }, { Log.i(TAG, it) })
        l.value(FtmsCodec.FEATURE, FtmsCodec.feature())
        l.value(FtmsCodec.SPEED_RANGE, FtmsCodec.speedRange(minKph, maxKph))
        l.value(FtmsCodec.INCLINE_RANGE, FtmsCodec.inclineRange(minGrade, maxGrade))
        l.value(FtmsCodec.TRAINING_STATUS, FtmsCodec.trainingStatus(FtmsCodec.TRAINING_IDLE))
        appLink = l
        l.start()
    }

    /** A new app walk, told what the bridge already knows. Any thread. */
    internal fun startAppWalk() {
        val m = AppMode({ minKph }, { maxKph }, { minGrade }, { maxGrade })
        if (bridgeUp) m.link(true)
        if (bridgeApp) m.appConnected()
        appDetachAsked = false
        appMode = m
        appLink?.notify(FtmsCodec.TRAINING_STATUS, FtmsCodec.trainingStatus(FtmsCodec.TRAINING_IDLE))
        Log.i(TAG, "app walk: ${m.line()}")
    }

    /** "Continue without app", from the screen. Done on the poll thread. */
    internal fun askDetachApp() { appDetachAsked = true }

    /** The snapshot's view of an app walk: its state, and its line. */
    private fun appState(): String =
        appMode?.state?.takeIf { it != AppMode.State.DETACHED }?.name?.lowercase() ?: ""
    private fun appLine(): String = if (appState().isEmpty()) "" else appMode?.line() ?: ""

    /** Poll thread, once a poll: the bridge's news, the walk as it stands,
     *  and a second's Treadmill Data. */
    private fun appTick() {
        val link = appLink ?: return
        while (true) {
            val e = appEvents.poll() ?: break
            val m = appMode
            val acts: List<AppMode.Do> = when (e) {
                is AppLink.Event.LinkUp -> { bridgeUp = true; Log.i(TAG, "app: bridge up"); m?.link(true) }
                is AppLink.Event.LinkDown -> { bridgeUp = false; bridgeApp = false; m?.link(false) }
                is AppLink.Event.Advertising -> { bridgeApp = false; m?.advertising() }
                is AppLink.Event.AppConnected -> { bridgeApp = true; m?.appConnected() }
                is AppLink.Event.AppDisconnected -> { bridgeApp = false; m?.appDisconnected() }
                is AppLink.Event.ControlPoint -> {
                    val c = FtmsCodec.decode(e.bytes)
                    Log.i(TAG, "app: <- $c (${AppLink.hex(e.bytes)}) in ${m?.state ?: "no app walk"}")
                    m?.command(c) ?: listOf(AppMode.Do.Notify(FtmsCodec.CONTROL_POINT,
                        FtmsCodec.response(c.op, FtmsCodec.RESULT_NOT_PERMITTED)))
                }
                else -> null
            } ?: emptyList()
            applyApp(acts)
        }
        appMode?.let { m ->
            if (appDetachAsked) {
                appDetachAsked = false
                applyApp(m.detach())
                appMode = null
                kind = "casual"
                planName = ""
                repaint()
                return@let
            }
            applyApp(m.observe(
                moving = Session.isMoving(session),
                ended = session == Session.SUMMARY || session == Session.WELCOME,
                key = dmk, kph = targetKph, grade = targetGrade))
        }
        val now = SystemClock.elapsedRealtime()
        if (link.up && now - appDataAt >= 1000L) {
            appDataAt = now
            val moving = Session.isMoving(session)
            link.notify(FtmsCodec.TREADMILL_DATA, FtmsCodec.treadmillData(
                if (moving) targetKph else 0.0, lastActualGrade, sessionDistance,
                if (workout == WORKOUT) elapsedSec().toLong() else 0L,
                // STRIDE's own strap or watch, so an app with no sensor of its
                // own on this walk still sees the walker's heart rate.
                lastSnap?.pulse ?: 0))
        }
    }

    /** Poll thread. What [AppMode] asked for, done to the belt and the link. */
    private fun applyApp(acts: List<AppMode.Do>) {
        var redraw = false
        for (d in acts) when (d) {
            is AppMode.Do.StartBelt -> {
                Log.i(TAG, "app: start at ${"%.2f".format(d.kph)} km/h")
                pausedKph = paceKph(d.kph)
                bridge.resume()
                redraw = true
            }
            is AppMode.Do.Speed -> {
                Log.i(TAG, "app: speed ${"%.2f".format(d.kph)} km/h")
                targetKph = paceKph(d.kph)
                pendingWrite = (pendingWrite ?: emptyMap()) + (FitPro.Field.KPH to targetKph)
                redraw = true
            }
            is AppMode.Do.Incline -> {
                Log.i(TAG, "app: incline ${"%.1f".format(d.grade)}%")
                inclineAuto = false
                levelling = false
                targetGrade = d.grade
                pendingWrite = (pendingWrite ?: emptyMap()) + (FitPro.Field.GRADE to d.grade)
                redraw = true
            }
            AppMode.Do.Hold -> {
                Log.i(TAG, "app: belt held")
                bridge.pause()
            }
            AppMode.Do.Finish -> {
                Log.i(TAG, "app: the training app ended the workout")
                finishWorkout()
                redraw = true
            }
            is AppMode.Do.Notify -> {
                // Responses to the app's own commands are routine; what STRIDE
                // tells it of its own accord is what explains the app's screen.
                if (d.uuid != FtmsCodec.CONTROL_POINT) Log.i(TAG, "app: -> " + when (d.uuid) {
                    FtmsCodec.MACHINE_STATUS -> "status " + FtmsCodec.statusName(d.bytes)
                    FtmsCodec.TRAINING_STATUS -> "training " +
                        (if (d.bytes.getOrNull(1)?.toInt() == FtmsCodec.TRAINING_MANUAL) "manual" else "idle")
                    else -> "%04X ${AppLink.hex(d.bytes)}".format(d.uuid)
                })
                appLink?.notify(d.uuid, d.bytes)
            }
            is AppMode.Do.Log -> Log.i(TAG, "app: ${d.line}")
        }
        if (redraw) repaint()
    }

    /**
     * Into PAUSED with the timer held — what the screen's STOP and the
     * treadmill's own STOP have in common. The caller stops the belt, or
     * (for the treadmill's key) the board already has.
     *
     * @param kphAtPress the pace RESUME should return to.
     */
    internal fun enterPause(kphAtPress: Double) {
        val p = SessionRules.onPause(session, kphAtPress, pausedKph)
        if (p.leaveMoving) {
            accumulatedMs += SystemClock.elapsedRealtime() - activeSince
            // Before the phase is torn down, because it is the phase that
            // is being remembered — see holdWarmup.
            holdWarmup()
            session = Session.PAUSED
            pausedAt = SystemClock.elapsedRealtime()
            phaseEndsAt = 0L
            phaseTotalMs = 0L
        }
        pausedKph = p.pausedKph
    }

    /**
     * The warm-up a pause interrupted, held until RESUME hands it back.
     *
     * A pause in the middle of the warm-up is a pause in the middle of the
     * warm-up, not the end of one — see [holdWarmup], which is where the
     * reasoning lives, and [Bridge.resume], which spends these.
     *
     * The total is remembered as well as the remainder because the progress
     * bar needs the denominator the phase actually started with. Reading
     * [Settings.warmupMs] again on the way back out would take whatever the
     * stepper says now, and settings are live on this console.
     */
    @Volatile internal var pausedInWarmup = false
    @Volatile internal var pausedWarmupLeftMs = 0L
    @Volatile internal var pausedWarmupTotalMs = 0L

    /**
     * Reaches the page as `ramping`, and "cooldown" is the only value left.
     *
     * It used to be "warmup", "resuming", "cooldown" or "stopping", back when
     * the console walked its own setpoint towards a target over several
     * seconds. Nothing does that now: every speed it asks for it asks for at
     * once, and the board's motor ramp is the only easing there is — see
     * [paceKph]. What survives is one signal the coach reads, to hold its
     * tongue while a walk is winding up its cool-down.
     */
    @Volatile internal var rampReason = ""

    /** Deadline for a timed phase (warm-up / cool-down), on the elapsedRealtime clock. */
    @Volatile internal var phaseEndsAt = 0L

    /**
     * How long the running timed phase was set to last, ms, or 0.
     *
     * The countdown alone cannot say how far through a phase you are, and the
     * HUD's progress bar was filling against a hardcoded two minutes — so a
     * five-minute cool-down sat at empty for three minutes and then raced. The
     * phase knows its own length; it just never told anyone.
     */
    @Volatile internal var phaseTotalMs = 0L

    // --- session (ours, not the board's) ------------------------------------
    @Volatile internal var session = Session.WELCOME
    @Volatile internal var workout = "none"
    @Volatile internal var dmk = false

    /**
     * Whose walk this is. Set from the welcome screen, defaulting to whoever
     * Settings names — which is nobody on a fresh install, so the screen asks.
     */
    @Volatile internal var walker = ""

    /**
     * The current walker's maximum heart rate, or 0 if they have not given a
     * birthday. Cached rather than looked up per frame: reading it means
     * parsing the whole person list out of JSON in SharedPreferences, and the
     * poll loop builds a Snapshot five times a second. Refreshed wherever
     * [walker] is set, which is the only thing that can change the answer
     * mid-walk.
     */
    @Volatile internal var walkerHrMax = 0

    /**
     * The bpm this walker's zones start at, 0-5, or empty when there are none.
     *
     * Cached beside [walkerHrMax] and for the same reason, and kept as the
     * *floors* rather than recomputed from a share on every frame: since the
     * zones may be Karvonen, "which zone is this pulse" is no longer a
     * division. Two consumers now depend on it landing in the same place every
     * time — the summary's time-in-zone totals and the loop that drives the
     * belt — and a boundary that moved between them would be a belt speeding
     * up to reach a zone the summary says it was already in.
     */
    @Volatile internal var walkerZoneFloors: IntArray = IntArray(0)

    /**
     * The walker's own age and resting rate, cached for the same reason.
     *
     * Kept so the summary can offer a VO2 max without going back to
     * SharedPreferences at the moment the belt stops, and so a guest who was
     * asked for an age at the start of a quick-play walk gets zones for the
     * walk they are on — see [guestAge], which is where that age lives, since
     * a guest is by definition not in the person list.
     */
    @Volatile internal var walkerAge = 0
    @Volatile internal var walkerRhr = 0

    /**
     * A maximum this walker measured rather than one derived from their age,
     * or 0.
     *
     * Cached beside the rest for the same reason, and kept separately from
     * [walkerHrMax] — which is the answer — because the page wants to say
     * *which* it is showing, and because a walker who set an override and then
     * had a birthday should still be using the override rather than a stale
     * copy of a formula. See Settings.Person.maxHr.
     */
    @Volatile internal var walkerMaxHr = 0

    /**
     * An age typed at the start of a quick-play walk by somebody who is not in
     * the person list, or 0.
     *
     * A guest has nowhere to store an age, and asking them to create a profile
     * before they can have zones is asking them to create a profile. This holds
     * the answer for the length of one walk and is cleared when it ends — see
     * [Bridge.setGuestAge] and the reset in [beginSession].
     *
     * Never written to Settings. Somebody who tapped GUEST has not agreed to
     * the console remembering anything about them, which is the same reasoning
     * that keeps a guest's walk off Home Assistant.
     */
    @Volatile internal var guestAge = 0

    /**
     * True when [guestAge] is the console's assumption rather than anybody's
     * answer — see [HrZones.ASSUMED_AGE].
     *
     * Reaches the page in `hrZones()` and is the reason the HUD can put
     * "assumed" next to a zone. Everything downstream treats the zones as
     * real, because the alternative is having no zones at all for the walker
     * who skipped the prompt; this flag is how the console stays honest about
     * that without refusing to do the work.
     */
    @Volatile internal var guestAgeAssumed = false

    internal fun refreshWalkerZones() {
        val p = cfg.person(walker)
        // A guest is not in the list, so `p` is null and the age — if there is
        // one — came from the prompt instead. A named walker's stored birthday
        // always wins over anything typed at the welcome screen.
        walkerAge = p?.age?.takeIf { it > 0 } ?: guestAge
        walkerRhr = p?.restingHr ?: 0
        // A guest has no override — tapping GUEST is not agreeing to be
        // remembered, and there is nowhere to remember this either.
        walkerMaxHr = p?.maxHr ?: 0
        walkerHrMax = HrZones.maxPulse(walkerAge, walkerMaxHr)
        walkerZoneFloors = HrZones.floors(walkerAge, walkerRhr, walkerMaxHr)
        // The zone loop sizes its moves from the walker's *stored* K, never
        // this walk's estimate — see ZoneControl.gainFor. A guest gets the
        // textbook prior and the smaller cap.
        walkerZoneGain = ZoneControl.gainFor(p?.hrModel)
        walkerMaxAutoKph = p?.maxAutoKph ?: 0.0
    }

    /** bpm per km/h and move cap for the zone loop, cached with the ladder
     *  because [Settings.person] parses the people list on every call. */
    @Volatile private var walkerZoneGain = ZoneControl.Gain.PRIOR

    /** The walker's max auto speed, km/h, or 0 for the board's maximum. */
    @Volatile private var walkerMaxAutoKph = 0.0

    /**
     * The speed the zone loop steers while the belt is paced to the grade:
     * what would hold the zone on a level road. The belt itself is
     * [HillPace.belt] of this on the deck's grade — see [driveZone]. Equal to
     * [targetKph] whenever the belt is not being paced.
     */
    @Volatile private var zoneFlatKph = 0.0
    /** The belt is being paced to the grade this frame. */
    @Volatile private var zoneHillPacing = false

    // --- guided walk ---------------------------------------------------------
    /** Empty on a casual walk. Set once at START and never rewritten mid-walk. */
    @Volatile internal var planName = ""
    /**
     * casual, guided, route or hiit — what [History] records the walk as, so
     * records compare like with like. Set beside [planName] by each pick.
     */
    @Volatile internal var kind = ""
    /** The route walked, `<route id>` or `<route id>:loop`; empty off a route.
     *  What a route best is kept against. */
    @Volatile internal var routeKey = ""

    /** Each walker's fastest completed walk of each route — see [RouteBests]. */
    internal val routeBests by lazy { RouteBests(java.io.File(filesDir, "route_bests.json")) }
    /** The best this walk is racing, read when the route is picked; null for
     *  none (first time round, a guest, or no route). */
    @Volatile internal var routeBest: RouteBests.Best? = null
    /** Moving seconds at each [RouteBests.SPLIT_M] of this walk so far. Replaced,
     *  never mutated: the poll thread adds, the bridge thread resets. */
    @Volatile internal var routeSplits: List<Double> = emptyList()
    /** Seconds behind the best right now, negative ahead; null when there is
     *  nothing to compare. On the snapshot for the HUD's readout. */
    @Volatile internal var routeBestDelta: Double? = null
    /** What the finish made of the best, for the summary; null until then. */
    @Volatile internal var routeBestLine: String? = null

    internal fun forgetRouteBest() {
        routeBest = null
        routeSplits = emptyList()
        routeBestDelta = null
        routeBestLine = null
    }
    /**
     * The route being walked, if this is a route rather than a template.
     *
     * Held alongside `planSteps` rather than replacing it: the HUD's sparkline
     * and segment counter read the steps, so a route fills both — the steps for
     * anything that wants to draw the ground, and this for the thing that
     * decides which part of it you are standing on.
     */
    @Volatile internal var route: Route? = null

    /** This route walk's flat offset, read from Settings when it was chosen. */
    @Volatile internal var routeFlatOffset = 0.0

    /**
     * The offset in force on the deck right now: only while a route is walked
     * (ACTIVE, not its warm-up or cool-down) and is driving the deck. A hand
     * on the incline takes the deck back, and from then until the next
     * segment the walker's grade is just the grade. See [FlatOffset].
     */
    private fun flatOffsetNow(): Double =
        if (route != null && inclineAuto && session == Session.ACTIVE) routeFlatOffset else 0.0

    /** A deck grade as the heart models and the walk's figures read it (C-1). */
    private fun outdoorGrade(deck: Double): Double = FlatOffset.outdoor(deck, flatOffsetNow())

    /**
     * Whether this walk is the route out and then home again.
     *
     * The out-and-back is resolved into [route] before the walk starts — twice
     * the segments, the second half reversed and inverted — so nothing that
     * drives the deck needs to know. The map does: the return leg has no
     * coordinates of its own, and the only way to place a dot on it is to know
     * that metre `2d - x` is standing where metre `x` was.
     */
    @Volatile internal var routeLooped = false

    /**
     * Whether the plan — a route's ground or a template's timetable — has been
     * walked all the way through.
     *
     * Reaching the end starts the cool-down rather than the summary, and a
     * cool-down is a phase RESUME can come back out of — which lands back in
     * [routeTick] or [planTick] with the plan still finished. Without this the
     * walker gets a brand-new countdown for pressing RESUME, which is the
     * opposite of what they asked for. Once the plan is done it stays done,
     * and whatever is walked past it is an ordinary walk that ends on END.
     *
     * Never set on an open circuit: nothing ends one of those but STOP — see
     * [planLoops].
     */
    @Volatile internal var planFinished = false

    /**
     * A casual run's Target, or null for a standard one — see [RunTarget].
     * Set by [Bridge.chooseTarget] straight after [Bridge.choose]; dropped by
     * [clearPlan] and by the other two ways of starting a walk.
     */
    @Volatile internal var runTarget: RunTarget? = null
    /** Moving seconds and metres at the moment the warm-up ended. NaN until it
     *  has, which is how the target knows it is still warming up. */
    @Volatile internal var targetBaseSec = Double.NaN
    @Volatile internal var targetBaseM = Double.NaN
    /** Wall clock when the target was set, for a clock target's progress bar. */
    @Volatile internal var targetArmedAt = 0L
    /** Met once and gone: RESUME out of the cool-down it started runs on open,
     *  the way it does past the end of a plan or a route. */
    @Volatile internal var targetReached = false

    @Volatile internal var planSteps: List<Plan.Step> = emptyList()
    @Volatile internal var stepIndex = -1

    /**
     * A HIIT workout being run, or empty — see [Hiit] and [hiitTick].
     *
     * [planSteps] carries the same phases at the same times, so the segment
     * counter, the coach, the sparkline and [driveIncline] treat it as a
     * timetable like any other. This list adds what a template does not
     * have: a commanded belt speed per phase, and the group and round each
     * phase is in.
     */
    @Volatile internal var hiitSteps: List<Hiit.Step> = emptyList()
    /** The phase has changed and its speed has not been written yet; held
     *  until no other write is queued, because the board takes one per poll. */
    @Volatile internal var hiitSpeedDue = false
    /**
     * A hand took the speed during a ramped phase: the ramp stops writing
     * until the next phase, as a press on a flat phase holds until then.
     * Set by the speed buttons, and by hiitTick when the setpoint is found
     * away from the ramp's last write (the treadmill's own keys).
     */
    @Volatile internal var hiitRampHeld = false
    /**
     * NEXT (fork-merge D8). The page asks with [hiitSkipAsked]; the poll loop
     * answers in [hiitTick], so the timetable is only ever moved on one
     * thread. The phases after the skipped one move up to start now (see
     * [Hiit.advance]); the belt's own elapsed and distance never see it, so
     * the summary reports what was walked.
     */
    /** The HIIT warning over other apps (D11), and whether STRIDE is in front. */
    internal val stepWarn by lazy { StepWarning(this) }
    @Volatile private var inFront = true

    @Volatile internal var hiitSkipAsked = false

    /**
     * Where the workout's own clock and metres start: 0 for HIIT chosen from
     * the list, which starts at once. A plan day starts after the console's
     * warm-up, and with "carry the warm-up" on the session's time and metres
     * include it, so the workout counts from here instead.
     */
    @Volatile internal var hiitBaseSec = 0.0
    @Volatile internal var hiitBaseM = 0.0
    /** Workout metres the running phase is measured from; see [Hiit.advance]. */
    @Volatile internal var hiitPhaseM = 0.0

    /**
     * The Training Plan day being run, or null. Carried from the moment the
     * day is chosen to the moment the run is recorded, so an edited or
     * swapped workout still lands on the right day.
     */
    @Volatile internal var planRun: TrainingPlan.Run? = null

    /**
     * Where each phase of a plan day began, in the walk's own seconds and
     * metres, appended as the phases change. Kept with the session so the
     * trace can be cut by phase (step 5) without the HIIT timetable, which is
     * retimed as distance phases run long or short.
     */
    private data class PlanEdge(val idx: Int, val sec: Double, val m: Double)
    private val planEdges = java.util.Collections.synchronizedList(mutableListOf<PlanEdge>())
    /** When the work ended: the cool-down's start, or the summary's. NaN until then. */
    @Volatile private var planWorkEndSec = Double.NaN
    @Volatile private var planWorkEndM = Double.NaN

    /**
     * Today as an epoch day in the console's own time zone, or null while
     * the clock still reads the board's boot epoch. A plan is a calendar, and
     * a calendar from a clock reading 2010 is not a smaller version of the
     * truth (the same rule History follows).
     */
    internal fun planToday(): Long? {
        val now = System.currentTimeMillis()
        if (now < SANE_EPOCH_MS) return null
        return Math.floorDiv(now + java.util.TimeZone.getDefault().getOffset(now), 86_400_000L)
    }

    /** The plan day's work has ended here, if it began and has not ended already. */
    private fun planWorkEnds() {
        if (planRun == null || planEdges.isEmpty() || !planWorkEndSec.isNaN()) return
        planWorkEndSec = elapsedSec()
        planWorkEndM = sessionDistance
    }

    /**
     * Log the plan day just run, linked to the walk History kept ([walkId],
     * empty when it kept none). Nothing is logged for a day ended before its
     * work began: a warm-up alone is not a run of the day.
     */
    /**
     * The just-logged plan day against the last one like it (PlanMetrics),
     * for the summary's "vs last" panel; null when there is nothing to
     * compare it with. Cleared when the next workout starts.
     */
    @Volatile internal var lastPlanCompare: org.json.JSONObject? = null

    private fun recordPlanSession(walkId: String, avgPulse: Int, trace: List<HrTrace.Sample>) {
        val r = planRun ?: return
        val edges = synchronized(planEdges) { planEdges.toList() }
        if (edges.isEmpty()) {
            Log.i(TAG, "plan: ended in the warm-up; week ${r.week} day ${r.weekday + 1} not logged")
            return
        }
        val endSec = if (planWorkEndSec.isNaN()) elapsedSec() else planWorkEndSec
        val endM = if (planWorkEndM.isNaN()) sessionDistance else planWorkEndM
        val steps = hiitSteps
        val segs = edges.mapIndexed { i, e ->
            val next = edges.getOrNull(i + 1)
            val st = steps.getOrNull(e.idx)
            TrainingPlan.Segment(st?.label ?: "", e.sec, next?.sec ?: endSec, e.m, next?.m ?: endM, st?.kph ?: 0.0)
        }
        val actualM = (endM - hiitBaseM).coerceAtLeast(0.0)
        val actualSec = (endSec - hiitBaseSec).coerceAtLeast(0.0)
        val today = planToday()
        if (today == null) {
            Log.w(TAG, "plan: the clock is not set; week ${r.week} day ${r.weekday + 1} not logged")
            return
        }
        val status = TrainingPlan.runStatus(r.planned, actualM, actualSec)
        val s = TrainingPlan.Session(
            id = java.util.UUID.randomUUID().toString().take(8),
            planId = r.planId, planVersion = r.planVersion, planStart = r.planStart, enrollmentId = r.enrollmentId,
            week = r.week, weekday = r.weekday, date = TrainingPlan.iso(today),
            source = "treadmill", status = status, planned = r.planned,
            actualM = actualM, actualSec = actualSec, edited = r.edited, swapped = r.swapped,
            walkRecordId = walkId.ifEmpty { null }, workout = r.workout, segments = segs,
            avgHr = avgPulse.takeIf { it > 0 }, at = System.currentTimeMillis(),
            metrics = if (r.key.isEmpty()) null else PlanMetrics.ofTreadmill(r.key, r.type, segs, trace),
        )
        try {
            planStore.addSession(r.personId, s)
            lastPlanCompare = PlanMetrics.compareJson(s, planStore.sessions(r.personId), today)
            Log.i(TAG, "plan: logged week ${r.week} day ${r.weekday + 1} as $status — " +
                "${"%.0f".format(actualM)} m in ${"%.0f".format(actualSec)} s against " +
                (if (r.planned.byDistance) "${"%.0f".format(r.planned.m)} m" else "${"%.0f".format(r.planned.sec)} s") +
                (if (dmkLatched) ", safety key out" else ""))
        } catch (e: Exception) {
            Log.w(TAG, "plan: session not saved: ${e.message}")
        }
    }

    /**
     * May this run teach the heart-rate model? Not HIIT (owner, 6 Dec 2026);
     * a plan day only when it is steady running or walking (owner, D-3).
     */
    internal fun hrTeaches(): Boolean = hiitSteps.isEmpty() || planRun?.teaches == true

    /** The timetable the rest of the console reads, from HIIT's steps. */
    internal fun hiitPlanSteps(steps: List<Hiit.Step>): List<Plan.Step> =
        steps.map { Plan.Step(it.startSec, it.endSec, it.grade, 0.0, it.label, "") }

    /** The speed the ramp last wrote, and when; see [hiitTick]. */
    @Volatile internal var hiitRampKph = 0.0
    private var hiitRampAt = 0L

    /**
     * The speed the workout means the belt to be at now (fork-merge D9). On a
     * ramp still being followed, that is the last speed the ramp wrote: the
     * belt trails the line by up to a write step, and that lag is not a hand.
     * Held, it is where the ramp has got to. A flat phase is its own speed.
     */
    internal fun hiitPlanKph(st: Hiit.Step): Double =
        if (st.endKph != st.kph && !hiitRampHeld && hiitRampKph > 0.0) hiitRampKph
        else quantise(paceKph(st.kphAt(planElapsed)), KPH_STEP)

    /**
     * The last [StepWarning.WARN_SEC] seconds of a HIIT phase, over another
     * app (fork-merge D11): the next phase's name, its speed and grade, and
     * the seconds left. Hidden whenever STRIDE is in front, the workout is
     * not ACTIVE (a pause hides it), the setting is off, or on the last phase.
     */
    private fun stepWarnTick() {
        val steps = hiitSteps
        if (!cfg.overlayWarnings() || inFront || session != Session.ACTIVE || steps.isEmpty()) {
            stepWarn.hide(); return
        }
        val cur = steps.getOrNull(stepIndex)
        val nxt = steps.getOrNull(stepIndex + 1)
        if (cur == null || nxt == null) { stepWarn.hide(); return }
        val left = Math.ceil(cur.endSec - planElapsed).toInt()
        if (left in 1..StepWarning.WARN_SEC) {
            val spd = if (cfg.metric()) "%.1f km/h".format(nxt.kph) else "%.1f mph".format(nxt.kph / 1.609344)
            stepWarn.update(nxt.label, "$spd  ·  ${"%.1f".format(nxt.grade)}%", left)
        } else stepWarn.hide()
    }

    /** Metres left in the running distance phase, or null when it is timed or nothing is running. */
    internal fun hiitMetres(): Double? {
        if (stepIndex < 0) return null
        val st = hiitSteps.getOrNull(stepIndex) ?: return null
        val target = st.meters ?: return null
        return (target - (sessionDistance - hiitBaseM - hiitPhaseM)).coerceAtLeast(0.0)
    }

    /** A HIIT phase whose speed ramps, and is not already held by hand. */
    internal fun hiitRampable(): Boolean {
        val st = hiitSteps.getOrNull(stepIndex) ?: return false
        return st.endKph != st.kph && !hiitRampHeld
    }

    /**
     * An open-ended route: walk until you decide to stop, and the ground goes
     * round again rather than being invented. The template becomes a circuit
     * one [OPEN_LOOP_MIN] lap long, and nothing ever ends the walk except the
     * person on it.
     */
    @Volatile internal var planLoops = false
    @Volatile internal var planLap = 1
    /** Plan time, wrapped into the current lap. Equals elapsed when not looping. */
    @Volatile internal var planElapsed = 0.0

    /**
     * The pace Sam settled at during the opening segment. Every suggestion is
     * relative to this, so a plan adapts to the day instead of assuming a number
     * that was true whenever the template was written.
     */
    @Volatile internal var baselineKph = 0.0

    /**
     * Cleared the moment he touches INCLINE, and only restored at the next
     * segment. A plan that argues with the person on the treadmill about the
     * hill they are standing on is a plan that feels possessed.
     */
    @Volatile internal var inclineAuto = false
    internal var lastInclineMoveAt = 0L

    /**
     * The zone the belt is steering towards, 1-5, or 0 for "not steering".
     *
     * The switch for the whole feature. Off is the default and off is what
     * every walk starts as — see [resetSession] — because a console that
     * remembered it was driving the belt last Tuesday and resumed doing so
     * under somebody who did not ask is the exact failure the safety
     * documents were rewritten to be honest about.
     */
    @Volatile internal var zoneTarget = 0

    /**
     * False once a hand on SPEED has taken the belt back for the rest of the
     * walk. Restored only by an explicit RESUME.
     *
     * Deliberately the same shape as [inclineAuto], which has done this for
     * the deck since the guided walks went in, and deliberately *not* the same
     * lifetime: [inclineAuto] comes back by itself at the next segment,
     * because a plan's hill is a per-segment opinion. This does not come back
     * by itself at all. The deck cannot run away underneath anybody and the
     * belt can, so "I have taken the speed back" has to mean it until the
     * walker says otherwise, rather than expiring quietly on a timer they
     * are not watching.
     */
    @Volatile internal var zoneAuto = false

    /** The loop itself. Pure, unit-tested, and it owns the waits. */
    internal val zoneControl = ZoneControl()

    /** Whether AT LIMIT has been logged since it began. Poll thread only. */
    private var zoneLimitLogged = false

    /**
     * This walk's model of the walker's heart — see [HrModel] — or null
     * before the walk has begun.
     *
     * Created on the first moving frame from whatever the walker has stored,
     * and fed on every frame after that, zone targeting on or off: a walk
     * with SPEED pressed by hand teaches it exactly as well as one the loop
     * is driving. Nothing reads it to move the belt: the zone loop sizes its
     * moves from the walker's *stored* K, merged from this model at the end
     * of each walk — see [walkerZoneGain].
     * Touched only from the poll thread; [resetSession] drops the reference,
     * which is safe from any thread.
     */
    @Volatile private var hrModel: HrModel? = null

    /** The model's settling pulse for this frame, or 0. See Snapshot.hrPredicted. */
    @Volatile private var hrPredicted = 0

    /** True once this walk has been merged into the walker's stored model,
     *  so the summary screen's many frames merge it once. */
    private var hrModelMerged = false
    private var hrModelLoggedAt = 0L

    /** The coach's closing line, asked for near the end and shown on the summary. */
    @Volatile internal var summaryLine = ""

    /** Its audio, held back until the summary is actually on screen. */
    @Volatile internal var summaryUrl = ""
    @Volatile internal var summarySpoken = false

    /** Last speed the *board* reported, as opposed to what we asked for. */
    @Volatile internal var lastActualKph = 0.0
    /** The grade the board last reported, for enforceLevel. */
    @Volatile private var lastActualGrade = 0.0

    /** True while the deck is being walked back to level after a workout. */
    @Volatile internal var levelling = false
    /** Wall time is unusable here — the console's clock is years out and may
     *  jump if NTP ever reaches it. elapsedRealtime() only ever moves forward. */
    @Volatile internal var activeSince = 0L
    @Volatile internal var accumulatedMs = 0L

    /** The board's counters are lifetime-ish, so a session is a delta from
     *  wherever they happened to be when START was pressed. */
    @Volatile private var armBaseline = false
    @Volatile private var baseDistance = 0.0
    @Volatile private var baseCalories = 0.0
    @Volatile internal var sessionDistance = 0.0
    @Volatile private var sessionCalories = 0.0

    // Rolling stats for the summary screen.
    @Volatile private var maxSpeed = 0.0
    @Volatile private var maxIncline = 0.0
    /**
     * The climbing half of the walk, and only that half.
     *
     * Written by the poll thread, cleared from the WebView thread on START.
     *
     * Averaged over the frames the deck was *going up*, not over the walk —
     * which is the difference between a number and nothing at all. Summed
     * signed across every frame, the mean grade of a route that ends where it
     * started is zero by construction: a loop has exactly as much descent in it
     * as ascent, and the two cancel. "Local loop 5k" — 5 km, 34 m of climbing —
     * averaged -0.03% and was rendered, quite correctly and quite uselessly, as
     * `-0.0`. Every GPX loop does this; the steeper the hills, the more
     * emphatically they cancel.
     *
     * So the question this answers is "how steep were the hills", which a
     * descent has no part in. The same walk now reads 1.6%, and the big loop
     * — 96 m of climbing in 5 km — reads 4.2% rather than 0.8%.
     *
     * Zero when the deck never climbed, which is honest: a flat walk had no
     * hills to be steep.
     */
    @Volatile private var inclineSum = 0.0
    @Volatile private var climbingFrames = 0

    /** Pulse keeps its own count: it is the one number that can be absent for
     *  part of a walk, and averaging zeros from before the strap connected
     *  would report a heart rate nobody had. */
    @Volatile private var maxPulse = 0
    @Volatile private var pulseSum = 0L
    @Volatile private var pulseSamples = 0

    /**
     * Seconds in each heart-rate zone, 0-5. Index 0 is below zone 1.
     *
     * Accumulated in wall-clock time rather than in samples, so a strap that
     * drops out for a minute does not quietly donate that minute to whichever
     * zone it was in when it went. Only advanced while a reading is live.
     */
    private val zoneSecs = DoubleArray(6)
    @Volatile private var lastZoneAt = 0L

    /**
     * Heart rate and pace over the walk so far, for the live graph and the
     * summary's line.
     *
     * Downsamples as it fills — see [HrTrace] — because the poll loop makes
     * 18 000 readings in an hour and the strip they are drawn into is 1210
     * pixels wide. Read by the page through [Bridge.hrTrace] rather than sent
     * on every [Snapshot]: the frame goes out five times a second and a few
     * kilobytes of trace on each of them would be the largest thing crossing
     * the bridge, to redraw a line that only moves once every five seconds.
     *
     * In memory and for this walk only, by the owner's choice. Cleared in
     * [resetSession].
     */
    internal val walkTrace = HrTrace()

    /**
     * Metres climbed, integrated as the walk goes.
     *
     * The HUD has always computed this in the page (see profile() in
     * stride-core.js) and thrown it away at the end. History needs it after the
     * fact, so it is accumulated here too, from the same rise-over-run.
     */
    @Volatile private var climbM = 0.0
    @Volatile private var lastClimbMetres = 0.0

    /**
     * The workout's totals at the instant the cool-down began, or null when
     * there has been no cool-down (or RESUME took it back). What the summary
     * and History report — see [RunTotals] for why the live figures are left
     * alone.
     */
    @Volatile internal var runTotals: RunTotals? = null

    /**
     * The trace as it stood when the cool-down began, frozen with [runTotals]
     * and thrown away with it by RESUME.
     *
     * Cutting the live trace at the run's elapsed time, which is what the
     * summary did until 19 Dec 2026, left the bucket that straddled the
     * cool-down's start in it: the owner's 5k route that morning ended
     * `12.9, 12.9, 8.2 km/h`, the last point half running and half the belt
     * easing down, and that was the "speed tracked in the cool-down" the owner
     * saw on the graph. At the instant of the freeze the open bucket holds
     * only frames of the run, so a snapshot then is exactly the run.
     */
    @Volatile internal var runTrace: List<HrTrace.Sample>? = null

    /** Mile and kilometre splits of the run, fed only while the run itself is
     *  on — never in the cool-down (owner, 19 Dec 2026). See [RunDetail]. */
    internal val runSplits = RunDetail.Pair()

    /** The pulse through the cool-down, for the summary's Recovery page —
     *  the one thing the cool-down contributes to the summary (owner). */
    internal val recovery = RunDetail.Recovery()

    /** The run's trace: frozen at the cool-down, or the live one before it. */
    internal fun traceNow(): List<HrTrace.Sample> = runTrace ?: walkTrace.samples()

    /** Splits ended at the run's end, and the recovery so far. */
    internal fun keptNow(): RunDetail.Kept {
        val r = runOnly()
        return RunDetail.Kept(runSplits.mi.result(r.elapsed, r.distance, r.climbM),
            runSplits.km.result(r.elapsed, r.distance, r.climbM), recovery.samples())
    }

    /** Everything so far, cool-down included. */
    private fun liveTotals() = RunTotals(
        elapsed = elapsedSec(),
        distance = sessionDistance,
        calories = sessionCalories,
        climbM = climbM,
        avgSpeed = avgPace(),
        maxSpeed = maxSpeed,
        avgIncline = if (climbingFrames > 0) inclineSum / climbingFrames else 0.0,
        maxIncline = maxIncline,
        avgPulse = avgPulseNow(),
        maxPulse = maxPulse,
        zoneSecs = if (walkerHrMax > 0) zoneSecs.map { Math.round(it).toInt() }
                   else emptyList(),
    )

    /** The workout without its cool-down. */
    private fun runOnly() = runTotals ?: liveTotals()

    /** Set once when the belt stops, so the summary screen can show it. */
    @Volatile private var earned: List<String> = emptyList()
    @Volatile private var sessionStartedAt = 0L

    /**
     * The same instant as [sessionStartedAt], on the clock that cannot be moved.
     *
     * [SystemClock.elapsedRealtime] counts since boot and is unaffected by NTP,
     * which is the whole point: it is the only witness to how long ago the walk
     * began that survives the wall clock being corrected underneath it. See
     * [sessionStartWall].
     */
    @Volatile private var sessionStartedUptime = 0L

    @Volatile internal var maxKph = 19.0
    @Volatile internal var minKph = 1.6
    @Volatile internal var maxGrade = 12.0
    @Volatile internal var minGrade = -3.0

    // Speed-probe bookkeeping — see probeSpeed().
    /** Last board mode we logged, so transitions are visible without spam. */
    @Volatile internal var lastBoardMode: Int? = null
    /** The start command an IDLE has already been sent ahead of; see the poll loop. */
    private var idleLeadFor: Map<FitPro.Field, Double>? = null
    /** What to queue once a detour through WorkoutMode=Results has landed:
     *  the Idle it stands in for, plus anything that rode with it. */
    private var afterResults: Map<FitPro.Field, Double>? = null

    /** Sticky safety-key alarm — see accumulate(). Cleared only by acknowledging. */
    @Volatile internal var dmkLatched = false

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            if (granted && device != null) start(device) else Log.w(TAG, "usb permission denied")
        }
    }


    /**
     * Which pulse to believe.
     *
     * The board's number comes from contact grips on machines that have them,
     * and is only there while both hands are on the bar — so it drops out on
     * exactly the hills where it is worth having. On a machine with no grips,
     * which is most of them now, it is zero for the whole walk. A strap does
     * not care what your arms are doing, and is the source that always works.
     *
     * Automatic prefers the strap and falls back, and the fallback is on the
     * strap's *reading* rather than its connection: a strap can be connected
     * and still reporting nothing, having been put on dry or slipped. Zero from
     * either source means "no reading", never "no pulse".
     */
    private fun pulseNow(fromBoard: Int): Int = when (cfg.hrSource()) {
        "grips" -> fromBoard
        "strap" -> strap.bpm()
        else -> strap.bpm().takeIf { it > 0 } ?: fromBoard
    }

    // --- applying settings ----------------------------------------------------

    /**
     * Bumped on every apply, so a retry still sleeping against the old broker
     * settings knows it has been superseded and stops.
     */
    private val mqttGen = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Connect, reconnect or stay down, according to what is configured.
     *
     * Called at start-up and whenever a broker setting changes. **A console
     * with no broker set is a working treadmill, not a broken one** — it does
     * not retry, does not warn, and does not log an error every poll. A
     * console with a broker set that could not be reached is a different
     * thing, and does keep trying: see [retryMqtt].
     */
    internal fun applyMqttSettings() {
        val gen = mqttGen.incrementAndGet()
        if (!cfg.haEnabled()) {
            mqtt.close()
            Log.i(TAG, "mqtt: not configured, running standalone")
            return
        }
        mqtt.reconfigure(cfg.brokerUri(), cfg.mqttUser(), cfg.mqttPass(), cfg.mqttPrefix())
        // Re-registered because reconfigure() dropped the client, and a clean
        // session forgets subscriptions with it.
        mqtt.onMessage(mqtt.coachTopic, ::onCoachLine)
        mqtt.onMessage(mqtt.uiTopic, ::onUiCommand)
        mqtt.onMessage(mqtt.personsTopic, ::onPersons)
        mqtt.onMessage(mqtt.routesTopic, ::onRoutesTopic)
        val err = mqtt.connect()
        if (err == null) {
            if (mqtt.connected) mqtt.publishUi(chosenUi())
            return
        }
        Log.w(TAG, "mqtt: $err")
        retryMqtt(gen)
    }

    /**
     * Keep trying until the broker answers, then hand over to Paho.
     *
     * **On its own thread, deliberately.** The start-up call to
     * [applyMqttSettings] is made from [pollLoop], and sleeping there would
     * stall telemetry, the coach and every board write behind a broker that
     * has nothing to do with any of them. A treadmill whose belt stops
     * responding because Home Assistant is down is a far worse machine than
     * one that walks fine without a coach.
     *
     * Stops at the first success rather than staying resident: from there
     * Paho's own `automaticReconnect` owns the connection, and it is better at
     * it than this is. The gap being filled is only the one Paho does not
     * cover — the first connection, which it never retries.
     */
    private fun retryMqtt(gen: Int) {
        Thread {
            var wait = MQTT_RETRY_MS
            while (gen == mqttGen.get() && running) {
                try {
                    Thread.sleep(wait)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                // Settings changed, or HA was switched off, while we slept.
                if (gen != mqttGen.get()) return@Thread
                val err = mqtt.connect()
                if (err == null) {
                    Log.i(TAG, "mqtt: connected on retry")
                    if (mqtt.connected) mqtt.publishUi(chosenUi())
                    return@Thread
                }
                wait = (wait * 2).coerceAtMost(MQTT_RETRY_MAX_MS)
                Log.w(TAG, "mqtt: $err — trying again in ${wait / 1000}s")
            }
        }.start()
    }

    /**
     * React to one setting having changed, where it needs more than being
     * stored. Anything read at the point of use — warm-up length, incline rate,
     * units — needs nothing here and is deliberately absent.
     */
    internal fun applySetting(key: String) {
        when (key) {
            Settings.HA_ENABLED, Settings.MQTT_HOST, Settings.MQTT_PORT,
            Settings.MQTT_USER, Settings.MQTT_PASS, Settings.MQTT_TLS,
            Settings.MQTT_PREFIX -> Thread { applyMqttSettings() }.start()

            Settings.BRIGHTNESS -> applyBrightness()

            Settings.HR_SOURCE, Settings.HR_ADDR -> applyStrap()

            Settings.RESOLUTION -> applyResolution()

            // The secret is read at each authentication, so only the port
            // needs the listener restarted.
            Settings.APP_PORT -> if (appLink != null) startAppLink()

            // A reset changes everything at once.
            "" -> {
                if (appLink != null) startAppLink()
                Thread { applyMqttSettings() }.start()
                applyBrightness()
                applyStrap()
                applyResolution()
            }
        }
    }

    /** What the page now on screen was loaded for; see [applyResolution]. */
    @Volatile private var loadedRes = ""

    /**
     * The page works out its scale once, in its <head>, so a new resolution
     * needs a reload. That is refused while the belt is moving, for the reason
     * [switchUi] gives: during the reload there is no STOP button. The change is
     * saved either way and the next load picks it up.
     */
    private fun applyResolution() {
        val res = cfg.resolution()
        if (res == loadedRes) return
        if (Session.isMoving(session)) {
            Log.i(TAG, "display: $res saved, applies at the next load (belt moving)")
            return
        }
        Log.i(TAG, "display: reloading for $res")
        runOnUiThread { loadUi() }
    }

    private fun loadUi() {
        loadedRes = cfg.resolution()
        web.loadUrl(uiUrl)
    }

    /**
     * Measure the panel and save it for Auto. Real metrics, so the navigation
     * bar this app hides is counted, and in dp, because that is what the page's
     * CSS pixels are: a 1920x1080 panel at density 1.5 already gives the WebView
     * a 1280-wide page and needs no scaling. The fork measures the same way.
     */
    private fun detectResolution() {
        try {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            val density = if (dm.density > 0f) dm.density else 1f
            val across = Math.max(dm.widthPixels, dm.heightPixels) / density
            val res = if (across >= 1600f) "1920x1080" else "1280x800"
            Log.i(TAG, "display: ${dm.widthPixels}x${dm.heightPixels} @$density -> $res")
            cfg.saveDetectedResolution(res)
        } catch (e: Exception) {
            Log.w(TAG, "display: could not measure (${e.message})")
        }
    }

    private fun applyBrightness() = runOnUiThread {
        window.attributes = window.attributes.apply { screenBrightness = cfg.brightness() }
    }

    /** Hold a connection only when a strap could actually be used. */
    internal fun applyStrap() {
        val known = cfg.knownStraps()
        if (cfg.hrSource() == "grips" || known.isEmpty()) strap.disconnect()
        else strap.connect(known)
    }

    /**
     * A BLE scan on API 23–30 returns an empty list, not an error, without a
     * location permission. This app targets 28, so that is the rule that
     * applies — and an empty list is exactly what "no straps here" looks like,
     * which makes it the single most confusing way for this feature to fail.
     */
    internal fun ensureScanPermission(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 23) return true
        val perm = android.Manifest.permission.ACCESS_COARSE_LOCATION
        if (checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return true
        }
        Log.i(TAG, "hr: asking for location permission so a BLE scan can return results")
        requestPermissions(arrayOf(perm), SCAN_PERMISSION)
        return false
    }

    /** The scan the user asked for, once they have answered the dialog. */
    override fun onRequestPermissionsResult(
        code: Int, permissions: Array<out String>, results: IntArray
    ) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != SCAN_PERMISSION) return
        val granted = results.firstOrNull() ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) strap.scan()
        else Log.w(TAG, "hr: location refused, a BLE scan will find nothing")
    }

    // --- which interface ------------------------------------------------------

    /** The themes in [UIS], if the document that draws them is in this APK. */
    internal fun available(): List<String> {
        val present = try {
            assets.list("ui")?.toSet() ?: emptySet()
        } catch (e: java.io.IOException) {
            Log.w(TAG, "ui: cannot list assets/ui (${e.message})")
            emptySet<String>()
        }
        return if (present.contains(UI_DOC)) UIS else emptyList()
    }

    /** Whatever was chosen last, if it still exists in this build. */
    internal fun chosenUi(): String {
        val saved = prefs.getString(PREF_UI, DEFAULT_UI) ?: DEFAULT_UI
        return if (available().contains(saved)) saved else DEFAULT_UI
    }

    /** One document for every theme: the page picks its palette itself, so a
     *  switch is a reload of the same URL after [PREF_UI] has changed. */
    private val uiUrl = "file:///android_asset/ui/$UI_DOC"

    /**
     * A route list published to `stride/routes`.
     *
     * Ignored outright once this console fetches its own — and that is the
     * point of the check rather than tidiness. The topic is *retained*, so the
     * broker hands over its last payload the moment the console connects, every
     * time. Without this, a console that had just read three current routes off
     * Home Assistant would have them replaced seconds later by whatever
     * `stride_gpx.py` last published, which on this machine was a list from
     * before a file was renamed. The fresher answer would lose the race on
     * every boot, and the symptom would be "it works until it doesn't".
     *
     * Still honoured when route fetching is off or unconfigured, because that
     * is the older path and it is somebody's only path.
     */
    private fun onRoutesTopic(payload: String) {
        if (cfg.routeFetchReady()) {
            Log.i(TAG, "mqtt: ignoring a retained ${mqtt.routesTopic} payload — " +
                    "this console reads its routes from Home Assistant itself")
            return
        }
        routes.accept(payload)
    }

    /** Both routes in — a tap on the settings screen and a publish from HA —
     *  land here, so neither can switch under conditions the other refuses. */
    internal fun switchUi(name: String) {
        if (Session.isMoving(session)) {
            Log.i(TAG, "ui: not switching to $name while the belt is moving")
            return
        }
        if (!available().contains(name)) {
            Log.w(TAG, "ui: no such interface: $name")
            return
        }
        if (name == chosenUi()) return
        prefs.edit().putString(PREF_UI, name).apply()
        Log.i(TAG, "ui: switching to $name")
        mqtt.publishUi(name)
        runOnUiThread { loadUi() }
    }

    /**
     * Home Assistant's people, retained on the broker by ha/stride_persons.py.
     *
     * Held rather than acted on. The console offers them under "Add from Home
     * Assistant" and somebody standing in front of it decides — a list arriving
     * over MQTT is not permission to create walkers.
     */
    /**
     * Routes from real walks. Unlike [haPersons] this is not a volatile field
     * holding whatever last arrived — it is cached to disk, because the console
     * can boot with no network and a route that is not already here cannot be
     * fetched at the moment somebody is standing on the belt choosing it.
     */
    internal val routes by lazy { Routes(this) }

    /** HIIT workouts, console-wide: everybody's, in `hiit.json` beside the routes. */
    internal val hiitStore by lazy { Hiit.Store(java.io.File(filesDir, "hiit.json")) }

    /** Training Plans: the bundled catalogue, and each walker's place in one. */
    internal val plans by lazy { PlanRepository.fromAssets(assets) }
    internal val planStore by lazy { TrainingPlan.Store(java.io.File(filesDir, "plans")) }

    /**
     * Reads the route folder off Home Assistant and converts it here.
     *
     * The deck limits go in as a lambda rather than a pair because this is
     * constructed before the board has said what they are — see [RouteSync].
     */
    internal val routeSync by lazy { RouteSync(cfg, routes) { Pair(minGrade, maxGrade) } }

    /** Answers the map's tile requests. Idle unless a route view asks. */
    internal val tiles by lazy { Tiles(this, cfg) }

    /** Every walk this console has recorded — see History. */
    internal val history by lazy { History(this) }

    /** The session's average pulse so far, or 0 if nothing ever read. */
    private fun avgPulseNow(): Int =
        if (pulseSamples > 0) (pulseSum / pulseSamples).toInt() else 0

    @Volatile internal var haPersons: String = "[]"

    private fun onPersons(payload: String) {
        haPersons = payload.trim().ifBlank { "[]" }
        Log.i(TAG, "persons: received ${haPersons.length} bytes from HA")
    }

    /** A UI name published from Home Assistant. */
    private fun onUiCommand(payload: String) {
        val name = payload.trim().lowercase()
        Log.i(TAG, "ui: requested \"$name\" over mqtt")
        switchUi(name)
    }

    /**
     * Show the recap, stop the belt and put the machine back how it should be
     * found.
     *
     * Every route to the summary lands here, and all of it happens at once:
     * the belt is commanded to stop, the deck is set to level and the fan off.
     * The stop goes in front — [enforceLevel] and [enforceFanOff] nag until
     * the board agrees, so nothing is lost by letting the belt go first, and a
     * belt still at running pace must not queue behind a deck that moves one
     * percent every three seconds.
     *
     * The numbers are those of the moment of ending, not of the moment the belt
     * finally rests. A summary whose distance kept climbing while it was being
     * read would be a stranger thing than a couple of coasting metres missing
     * from it.
     */
    /**
     * The run's own VO2 max estimate, added to its totals for the summary.
     *
     * Read from the trace up to the run's end, so the cool-down is left out
     * as it is everywhere else on the summary (owner, 11 Dec 2026). The lag is
     * the walker's learned one, the textbook prior when nothing believable is
     * stored. Zero when the run does not support an estimate — see
     * [Vo2Estimate] for when that is.
     */
    private fun withVo2(run: RunTotals): RunTotals {
        val m = cfg.person(walker)?.hrModel?.takeIf { it.sane() } ?: HrModel.Stored.PRIOR
        val est = Vo2Estimate.estimate(traceNow(), run.elapsed,
            walkerRhr, walkerHrMax, m.tauUp, m.theta)
        Log.i(TAG, if (est != null)
            "vo2: estimate ${"%.1f".format(est.vo2max)} from ${"%.0f".format(est.seconds)} s " +
                "(rest $walkerRhr, max $walkerHrMax, tau ${"%.0f".format(m.tauUp)})"
            else "vo2: no estimate (rest $walkerRhr, max $walkerHrMax)")
        return if (est != null) run.copy(vo2max = est.vo2max) else run
    }

    internal fun finishWorkout() {
        // Taken before the clock is banked below: elapsedSec() and avgPace()
        // add the live stretch while the session is still moving, so reading
        // them after the bank would count that stretch twice. Pinned into
        // runTotals so every summary frame shows the same figures.
        planWorkEnds()
        val whole = liveTotals()
        val run = withVo2(runTotals ?: whole)
        runTotals = run
        if (Session.isMoving(session)) {
            accumulatedMs += SystemClock.elapsedRealtime() - activeSince
        }
        session = Session.SUMMARY
        phaseEndsAt = 0L
        phaseTotalMs = 0L
        pausedKph = 0.0
        Log.i(TAG, "workout ended: ${"%.0f".format(sessionDistance)} m in " +
                "${accumulatedMs / 1000} s, ${"%.0f".format(sessionCalories)} kcal" +
                (if (pulseSamples > 0) ", hr ${avgPulseNow()}/${maxPulse}" else "") +
                "; without the cool-down ${"%.0f".format(run.distance)} m in " +
                "${"%.0f".format(run.elapsed)} s, climb ${"%.1f".format(run.climbM)} m" +
                (if (run.avgPulse > 0) ", hr ${run.avgPulse}/${run.maxPulse}" else ""))
        // Recorded before the screen draws, so the summary can show what this
        // walk beat. Guests are summarised and forgotten — see History.record.
        // A finished route's line comes first: it is about this walk alone.
        // The walk keeps what its summary shows, trace included, so it can be
        // opened from History later (14 Dec 2026). The trace is cut at the
        // run's end, as the summary's heart view cuts it.
        earned = history.record(History.Walk(
            who = walker,
            startedAt = sessionStartWall(),
            elapsed = run.elapsed,
            distance = run.distance,
            calories = run.calories,
            climbM = run.climbM,
            avgSpeed = run.avgSpeed,
            maxSpeed = run.maxSpeed,
            maxIncline = run.maxIncline,
            avgPulse = run.avgPulse,
            maxPulse = run.maxPulse,
            plan = planName,
            kind = kind,
            routeKey = routeKey,
            vo2max = run.vo2max,
            avgIncline = run.avgIncline,
            zoneSecs = run.zoneSecs,
            zoneFloors = if (run.zoneSecs.isEmpty()) emptyList() else walkerZoneFloors.toList(),
            coachLine = summaryLine,
            planRef = planRun?.let { History.PlanRef(it.planId, it.planVersion, it.week, it.weekday) },
        ), lead = listOfNotNull(routeBestLine),
           trace = traceNow().filter { it.at <= run.elapsed + 0.5 },
           bucketSec = walkTrace.bucketSec,
           kept = keptNow())
        recordPlanSession(history.lastId, run.avgPulse, traceNow().filter { it.at <= run.elapsed + 0.5 })
        publishLastRun(run, whole)
        if (earned.isNotEmpty()) Log.i(TAG, "achievements: ${earned.joinToString("; ")}")
        // Park the deck and the fan, then put the stop in front of them.
        // parkDeckAndFan queues the grade; stopBelt replaces that queue, which
        // is fine and deliberate — `levelling` is set, so enforceLevel commands
        // the deck every poll until the board agrees, and the belt must not
        // wait behind a deck that moves one percent every three seconds.
        guard.parkDeckAndFan()
        guard.stopBelt("workout ended")
    }

    /** The segment after [idx], wrapping on a circuit and null at the end. */
    private fun nextStep(idx: Int): Plan.Step? {
        val steps = planSteps
        if (steps.isEmpty() || idx < 0) return null
        if (idx + 1 < steps.size) return steps[idx + 1]
        return if (planLoops) steps.firstOrNull() else null
    }

    internal fun clearTarget() {
        runTarget = null
        targetBaseSec = Double.NaN
        targetBaseM = Double.NaN
        targetArmedAt = 0L
        targetReached = false
    }

    /** Moving seconds since the warm-up ended, or null while still in it. */
    private fun targetWorkSec(): Double? =
        if (targetBaseSec.isNaN()) null else (elapsedSec() - targetBaseSec).coerceAtLeast(0.0)

    /** Metres since the warm-up ended, or null while still in it. */
    private fun targetWorkM(): Double? =
        if (targetBaseM.isNaN()) null else (sessionDistance - targetBaseM).coerceAtLeast(0.0)

    /**
     * Ends a targeted run in the cool-down when the target is met.
     *
     * Called in WARMUP as well as ACTIVE, but [RunTarget.reached] never lets
     * time or distance fire from a warm-up — only the clock, which cannot wait.
     * Not called paused: a clock that passes during a pause ends the run the
     * moment RESUME puts it back on the belt, which is the honest reading of
     * "until 7:30".
     */
    private fun targetTick() {
        val t = runTarget ?: return
        if (targetReached) return
        if (!t.reached(targetWorkSec(), targetWorkM(), System.currentTimeMillis())) return
        targetReached = true
        beginCooldown("target reached: ${t.describe(cfg.metric())}")
    }

    internal fun clearPlan() {
        clearTarget()
        route = null
        routeFlatOffset = 0.0
        routeLooped = false
        planFinished = false
        planName = ""
        kind = ""
        routeKey = ""
        forgetRouteBest()
        planSteps = emptyList()
        hiitSteps = emptyList()
        hiitSpeedDue = false
        hiitRampHeld = false
        hiitSkipAsked = false
        hiitBaseSec = 0.0
        hiitBaseM = 0.0
        hiitPhaseM = 0.0
        planRun = null
        lastPlanCompare = null
        coach.plan = null
        planEdges.clear()
        planWorkEndSec = Double.NaN
        planWorkEndM = Double.NaN
        stepIndex = -1
        baselineKph = 0.0
        inclineAuto = false
        planLoops = false
        planLap = 1
        planElapsed = 0.0
    }

    /** The segment the walk is currently in, or null on a casual walk. */
    private fun currentStep(): Plan.Step? {
        if (planSteps.isEmpty()) return null
        return planSteps.getOrNull(stepIndex.coerceAtLeast(0))
    }

    /**
     * Run the guided walk: advance the segment, then nudge the deck towards
     * whatever that segment asks for.
     *
     * Plan time is *session* time, which already excludes anything spent
     * paused — a walk interrupted for two minutes should still be the walk that
     * was chosen, not two minutes shorter.
     */
    /**
     * Run a route: the same job as [planTick], driven by **distance travelled**
     * rather than by the clock.
     *
     * This is the one substantive difference between a route and a template,
     * and it is not a detail. A route was recorded outdoors, where the hill
     * arrived at a certain point on the ground. Replay it on a timer while
     * walking slower indoors than out and the hill arrives late, the walk ends
     * before the route does, and the summit — the reason for choosing it — is
     * never reached. Driven by distance, the ground arrives where it did
     * outdoors however fast it is taken.
     */
    private fun routeTick(metres: Double) {
        val r = route ?: return

        // The HUD's position marker reads planElapsed against the plan steps,
        // and a route's steps are in metres — so this is metres too. Without
        // it the walker sat at the start line for the whole walk while the
        // ground moved under them, which is what the first route showed.
        //
        // Clamped at the finish line, because the walk no longer stops there:
        // the cool-down runs on, and RESUME out of it runs on further. An
        // unclamped position walks the marker off the end of the path and the
        // dot off the end of the map.
        planElapsed = metres.coerceAtMost(r.distanceM)

        if (metres >= r.distanceM) {
            if (!planFinished) {
                planFinished = true
                Log.i(TAG, "route: ${r.name} complete at ${"%.0f".format(metres)} m")
                // Only a walk that reached the end is offered as a best, and
                // at the moment it reached it: the cool-down is not part of
                // the route.
                routeBestLine = routeBests.offer(walker, routeKey, routeSplits, elapsedSec(),
                    r.distanceM, finished = true).line()
                routeBestDelta = null
                routeBestLine?.let { Log.i(TAG, "route: $it") }
                // The route is *not* cleared here, for the same reason a
                // template is not — see planTick. Clearing it dropped the guided
                // view, and what the console fell back to was the casual lap
                // counter, which is where a finished route used to spend its
                // last few seconds. It goes on the way out of the summary.
                //
                // Nor does it go straight to the summary any more. Reaching the
                // end of a route dropped the belt from route pace to a stop
                // with no cool-down at all — and it was the only ending a route
                // had that did not offer one, since COOL DOWN has always worked
                // on a route the same as anywhere else. It gets the same
                // cool-down that button gives, out of the same function.
                beginCooldown("route complete")
            }
            return
        }

        // A split at each 100 m crossed, in moving time, and the readout
        // against the best at the same point of the ground.
        val now = elapsedSec()
        while ((routeSplits.size + 1) * RouteBests.SPLIT_M <= metres) routeSplits = routeSplits + now
        routeBestDelta = routeBest?.let { RouteBests.delta(it, metres, now) }

        val idx = r.segments.indexOfFirst { metres < it.endM }.coerceAtLeast(0)
        if (idx != stepIndex) {
            if (stepIndex == 0 && baselineKph <= 0.0) {
                baselineKph = if (targetKph > 0.0) targetKph else cfg.warmupKph()
                Log.i(TAG, "route: baseline pace ${"%.1f".format(baselineKph)} km/h")
            }
            stepIndex = idx
            inclineAuto = true
            Log.i(TAG, "route: segment ${idx + 1}/${r.segments.size} at " +
                    "${"%.0f".format(metres)} m — ${"%.1f".format(r.segments[idx].incline)}%")
        }
        driveIncline(FlatOffset.deck(r.inclineAt(metres), flatOffsetNow(), minGrade, maxGrade))
    }

    private fun planTick(elapsed: Double) {
        val steps = planSteps
        if (steps.isEmpty()) return
        val lap = steps.last().endSec

        if (planLoops) {
            // Round again. The hills are the same hills — that is the point of
            // a circuit — so nothing is regenerated and nothing ends the walk
            // but STOP.
            if (lap > 0) {
                val was = planLap
                planLap = (elapsed / lap).toInt() + 1
                planElapsed = elapsed % lap
                if (planLap != was) Log.i(TAG, "guided: lap $planLap of the circuit")
            }
        } else {
            // Clamped at the end of the plan, for the reason routeTick clamps
            // at the finish line: the walk no longer stops there, so an
            // unclamped position runs the marker off the end of the path.
            planElapsed = elapsed.coerceAtMost(lap)
            // The whole plan is done: ease down here rather than running the
            // belt on.
            if (elapsed >= lap) {
                if (!planFinished) {
                    planFinished = true
                    Log.i(TAG, "guided: plan complete")
                    // The plan is deliberately *not* cleared here. Clearing it
                    // drops the guided view and the console falls back to the
                    // casual oval; it is also what the summary reads its name
                    // off, so a guided walk would be recapped as a manual one.
                    // It is cleared on the way out of the summary instead.
                    //
                    // Nor does it go straight to the summary any more. A
                    // template's closing segment is a settle, not a cool-down:
                    // it eases the *hill* off and leaves the pace alone, so the
                    // belt still went from plan pace to a stop with the summary
                    // already up. It gets the cool-down COOL DOWN gives, out of
                    // the same function — which does mean a plan now runs
                    // `cooldown_min` past its stated duration.
                    beginCooldown("plan complete")
                }
                return
            }
        }

        val idx = steps.indexOfFirst { planElapsed < it.endSec }.coerceAtLeast(0)
        if (idx != stepIndex) {
            val step = steps[idx]
            // The opening segment is where he chooses a pace; everything after
            // is suggested relative to it.
            if (stepIndex == 0 && baselineKph <= 0.0) {
                baselineKph = if (targetKph > 0.0) targetKph else cfg.warmupKph()
                Log.i(TAG, "guided: baseline pace ${"%.1f".format(baselineKph)} km/h")
            }
            stepIndex = idx
            // A new segment hands the deck back, whatever happened in the last one.
            inclineAuto = true
            Log.i(TAG, "guided: segment ${idx + 1}/${steps.size} — ${step.label}, " +
                    "${"%.1f".format(step.incline)}%")
        }

        val step = steps.getOrNull(stepIndex) ?: return
        driveIncline(step.incline)
    }

    /**
     * Run a HIIT workout: find the phase, write its speed once at the start
     * of it, and move the deck towards its grade.
     *
     * The speed is written **once per phase**, not every frame. A hand on the
     * belt, from the screen or from the treadmill's own keys (followed through
     * the board's echo), keeps the belt until the next phase takes it back.
     * That is the rule [inclineAuto] already applies to the deck.
     *
     * Moving time, like [planTick], so a pause freezes the workout. At the
     * end it goes straight to the summary with no cool-down (owner).
     */
    /**
     * One poll of a HIIT workout, or of a plan day, which is one.
     *
     * @param clock  workout seconds, from [hiitBaseSec]
     * @param metres workout metres, from [hiitBaseM], as the board counts them
     */
    private fun hiitTick(clock: Double, metres: Double) {
        if (hiitSteps.isEmpty() || stepIndex < 0) return
        val skip = hiitSkipAsked && !dmk && stepIndex < hiitSteps.size
        hiitSkipAsked = false
        val before = hiitSteps
        val p = Hiit.advance(before, stepIndex, clock, metres, hiitPhaseM, skip)
        if (skip) {
            val cur = before[stepIndex]
            Log.i(TAG, "hiit: NEXT — ended phase ${stepIndex + 1}/${before.size} (${cur.label}) early" +
                if (stepIndex == before.size - 1) ", the last: finishing" else "")
        }
        hiitPhaseM = p.phaseStartM
        if (p.steps !== before) {
            // A phase ended off its planned second, or a distance is running
            // long: everything that reads the timetable gets the new one.
            hiitSteps = p.steps
            planSteps = hiitPlanSteps(p.steps)
            pushPlan()
        }
        val steps = p.steps
        val elapsed = clock
        val total = steps.last().endSec
        planElapsed = elapsed.coerceAtMost(total)
        val idx = p.idx
        if (planRun != null && idx < steps.size && planEdges.lastOrNull()?.idx != idx) {
            planEdges.add(PlanEdge(idx, hiitBaseSec + clock, hiitBaseM + metres))
        }
        if (idx >= steps.size) {
            if (!planFinished) {
                planFinished = true
                stepIndex = steps.size - 1
                if (planRun != null) {
                    planWorkEnds()
                    // A plan day ends in the console's cool-down, as every
                    // walk but plain HIIT does.
                    Log.i(TAG, "plan: day complete, ${"%.0f".format(metres)} m in ${"%.0f".format(clock)} s")
                    beginCooldown("plan day complete")
                } else {
                    Log.i(TAG, "hiit: workout complete")
                    finishWorkout()
                }
            }
            return
        }
        if (idx != stepIndex) {
            stepIndex = idx
            inclineAuto = true
            hiitSpeedDue = true
            hiitRampHeld = false
            val st = steps[idx]
            Log.i(TAG, "hiit: phase ${idx + 1}/${steps.size} — ${st.label}" +
                (if (st.rounds > 0) " (${st.groupName}, round ${st.round}/${st.rounds})" else "") +
                ", ${"%.1f".format(st.kph)} km/h at ${"%.1f".format(st.grade)}%" +
                (st.meters?.let { " for ${"%.1f".format(it)} m from ${"%.0f".format(hiitPhaseM)} m" } ?: "") +
                if (st.ramped) " ramping to ${"%.1f".format(st.endKph)} km/h at ${"%.1f".format(st.endGrade)}%" else "")
        }
        val step = steps[stepIndex]
        val now = SystemClock.elapsedRealtime()
        if (hiitSpeedDue && pendingWrite == null && !dmk) {
            hiitSpeedDue = false
            // At the ramp's current point, which at a phase edge is its start.
            targetKph = quantise(paceKph(step.kphAt(elapsed)), KPH_STEP)
            pendingWrite = mapOf(FitPro.Field.KPH to targetKph)
            hiitRampKph = targetKph
            hiitRampAt = now
            return
        }
        // A hand on the speed (the SPEED buttons, or the treadmill's own keys
        // through the echo) sets hiitRampHeld; the ramp then leaves the belt
        // alone until the next phase.
        if (step.endKph != step.kph && !hiitRampHeld && !dmk && pendingWrite == null) {
            // Moved at least 0.1 km/h, and no more often than every 2 s: a
            // stream of tiny setpoints is noise to the board's motor ramp. On
            // the board's own 0.1 step, so its echo matches what was written.
            val want = quantise(paceKph(step.kphAt(elapsed)), KPH_STEP)
            if (Math.abs(want - hiitRampKph) >= 0.1 - 1e-9 && now - hiitRampAt >= RAMP_WRITE_MS) {
                targetKph = want
                pendingWrite = mapOf(FitPro.Field.KPH to targetKph)
                hiitRampKph = want
                hiitRampAt = now
                return
            }
        }
        driveIncline(step.gradeAt(elapsed))
    }

    /**
     * Move the deck towards the segment's target, slowly.
     *
     * Only ever while the belt is genuinely moving and under the plan's control:
     * a paused walk, a pulled safety key or a manual override all stop the hill
     * dead where it is.
     */
    private fun driveIncline(target: Double) {
        if (!inclineAuto || dmk || !Session.isMoving(session) || planSteps.isEmpty()) return
        if (pendingWrite != null) return          // don't stamp on a queued write

        val goal = target.coerceIn(minGrade, maxGrade)
        if (Math.abs(targetGrade - goal) < 0.05) return

        // A HIIT phase can be 30 s long, and at the normal 1% every 3 s a
        // 6% sprint would spend half of it getting there. HIIT moves at
        // least as fast as the "quick" preset, which is still a named,
        // reasoned rate rather than a new number — see Settings.INCLINE_RATES.
        val quick = Settings.INCLINE_RATES.getValue("quick")
        val hiit = hiitSteps.isNotEmpty()
        val every = if (hiit) minOf(cfg.inclineEveryMs(), quick.second) else cfg.inclineEveryMs()
        val by = if (hiit) maxOf(cfg.inclineStep(), quick.first) else cfg.inclineStep()

        val now = SystemClock.elapsedRealtime()
        if (now - lastInclineMoveAt < every) return
        lastInclineMoveAt = now

        val next = if (targetGrade < goal) {
            (targetGrade + by).coerceAtMost(goal)
        } else {
            (targetGrade - by).coerceAtLeast(goal)
        }
        targetGrade = next.coerceIn(minGrade, maxGrade)
        pendingWrite = mapOf(FitPro.Field.GRADE to targetGrade)
        Log.i(TAG, "guided: incline -> ${"%.1f".format(targetGrade)}% (goal ${"%.1f".format(goal)}%)")
    }

    /**
     * Move the belt towards the target heart-rate zone, slowly.
     *
     * The counterpart of [driveIncline] and the first thing in this console
     * that commands belt speed unasked. [ZoneControl] holds all of the
     * judgement — the step, the dwell, the settled average, the holds — and
     * this method is only the plumbing that connects it to a board.
     *
     * **The pulse is sampled whether or not the loop is driving.** A walker
     * who has had the belt by hand for five minutes and presses RESUME should
     * get a controller with a warm window rather than one that has to watch
     * them for another ten seconds before it knows anything. The gates that
     * follow the sample therefore stop the *driving*, not the *watching*.
     *
     * ACTIVE only, not [Session.isMoving]. A warm-up has a speed of its own
     * and a purpose the walker chose; a cool-down is a deliberate wind-down
     * and a loop that spotted a heart rate falling out of zone 3 during one
     * would fight it all the way to the summary screen. Same reasoning as the
     * plan tick above it, and the same bug avoided.
     */
    private fun driveZone(pulse: Int) {
        val now = SystemClock.elapsedRealtime()
        // Pace with the grade (phase 4, owner's choice of 4 Dec 2026): while
        // the loop drives a walk whose deck a route or plan is moving, the
        // loop steers a flat speed and the belt is that speed paced to the
        // deck's grade — HillPace. Picked up from wherever the belt is, so
        // switching on, or RESUME, part-way up a hill is not itself a change
        // of pace; and put down where the belt is, so a hand on the deck or
        // a pause is not one either.
        val gain = walkerZoneGain
        val hill = zoneTarget in 1..HrZones.TOP && zoneAuto && session == Session.ACTIVE && !dmk &&
            planSteps.isNotEmpty() && inclineAuto
        if (hill && !zoneHillPacing) {
            zoneFlatKph = HillPace.flat(targetKph, outdoorGrade(targetGrade), gain.kRun, gain.kgsRun)
            Log.i(TAG, "zone: pacing with the grade — flat ${"%.1f".format(zoneFlatKph)} km/h " +
                "(belt ${"%.1f".format(targetKph)} at ${"%.1f".format(targetGrade)}%), " +
                "K ${"%.1f".format(gain.kRun)}, hill ${"%.2f".format(gain.kgsRun)} bpm per % per km/h")
        }
        if (!hill) {
            if (zoneHillPacing) Log.i(TAG, "zone: pacing with the grade off at ${"%.1f".format(targetKph)} km/h")
            zoneFlatKph = targetKph
        }
        zoneHillPacing = hill
        // Before the zone check: a walker who changes speed and then switches
        // the loop on has to be seen doing it, so the first move waits for
        // the heart to answer their change — see ZoneControl.noteSetpoint.
        // The flat speed, so the hill's own pace changes are not mistaken for
        // a hand on the belt.
        zoneControl.noteSetpoint(now, zoneFlatKph)
        if (zoneTarget < 1 || zoneTarget > HrZones.TOP) return

        zoneControl.sample(now, pulse)

        // Not a walk this loop may steer: the safety key is out, or the belt
        // is in a warm-up, a cool-down or a pause. Re-arm the dwell on every
        // such frame, so that whenever the walk becomes ACTIVE again the
        // walker gets a full twenty seconds before anything moves.
        //
        // This is what stops a pause from being felt as an adjustment. The
        // dwell would otherwise run out while the belt stood still, and the
        // first ACTIVE frame after RESUME would act on a mean gathered from
        // somebody standing on the side rail — a heart rate that is genuinely
        // below the target zone and genuinely says nothing about the pace
        // they were walking at.
        if (dmk || session != Session.ACTIVE) {
            // rearm, not reset: a pause restarts the wait but must not clear
            // NO RESPONSE — see ZoneControl.rearm.
            zoneControl.rearm(now)
            return
        }
        if (!zoneAuto) return
        // Don't stamp on a queued write — same rule as driveIncline. The board
        // takes one field at a time and the loop is never the urgent writer.
        if (pendingWrite != null) return

        val wasNoResponse = zoneControl.noResponse
        val wasLimit = zoneLimitLogged
        val d = zoneControl.decide(
            now, pulse, walkerZoneFloors, zoneTarget, zoneFlatKph, minKph, maxKph,
            gain, walkerHrMax, walkerMaxAutoKph,
        )
        // The two states that stop the loop without a move are each logged
        // once, when they begin, so a walk log says why the belt sat still.
        if (zoneControl.noResponse && !wasNoResponse) {
            Log.i(TAG, "zone: NO RESPONSE — level ${zoneControl.level} bpm has not " +
                "answered the climb; upward moves stop until RESUME or the pulse catches up")
        }
        zoneLimitLogged = zoneControl.atLimit
        if (zoneControl.atLimit && !wasLimit) {
            Log.i(TAG, "zone: AT LIMIT at ${"%.1f".format(targetKph)} km/h, level " +
                "${zoneControl.level} bpm" +
                if (walkerMaxAutoKph > 0.0) " (max auto ${"%.1f".format(walkerMaxAutoKph)})" else "")
        }
        if (!hill) {
            if (d == null) return
            // Through paceKph like every other commanded speed, so the board's own
            // reported range has the last word. ZoneControl already clamps to the
            // same limits; this is the belt-and-braces the safety document keeps
            // even though the suggest-only invariant went — it is a machine-limits
            // rule, not that one.
            targetKph = paceKph(d.kph)
            pendingWrite = mapOf(FitPro.Field.KPH to targetKph)
            Log.i(TAG, "zone: speed -> ${"%.1f".format(targetKph)} km/h — ${d.why}")
            return
        }

        if (d != null) zoneFlatKph = d.kph
        val ceiling = if (walkerMaxAutoKph > 0.0) Math.min(maxKph, walkerMaxAutoKph) else maxKph
        val belt = paceKph(HillPace.belt(zoneFlatKph, outdoorGrade(targetGrade), gain.kRun, gain.kgsRun, ceiling))
        if (d != null) {
            Log.i(TAG, "zone: speed -> ${"%.1f".format(zoneFlatKph)} km/h flat, belt " +
                "${"%.1f".format(belt)} at ${"%.1f".format(targetGrade)}% — ${d.why}")
        }
        if (Math.abs(belt - targetKph) < 0.05) return
        if (d == null) {
            Log.i(TAG, "zone: hill pace -> ${"%.1f".format(belt)} km/h at " +
                "${"%.1f".format(targetGrade)}% (flat ${"%.1f".format(zoneFlatKph)})")
        }
        targetKph = belt
        pendingWrite = mapOf(FitPro.Field.KPH to targetKph)
    }

    /**
     * Take the belt back from the loop for the rest of the walk.
     *
     * Called from both on-screen speed controls, and from the poll loop when
     * the board reports a speed set on the treadmill's own keys — see
     * [ZoneControl.isHandEcho]. The person on the treadmill outranks the
     * loop, which is the same rule [Bridge.incline] applies to the plan —
     * except that this one does not expire. See [zoneAuto].
     */
    internal fun zoneTakenByHand(how: String = "") {
        if (!zoneAuto || zoneTarget < 1) return
        zoneAuto = false
        Log.i(TAG, "zone: belt taken over by hand$how, targeting is off until RESUME")
    }

    /**
     * Teach this walk's heart model, and merge it into the walker's stored one
     * when the walk ends.
     *
     * Phase 1 of the predictive-control design notes: shadow only. The
     * model is fed and logged and its prediction put on the frame, and
     * [driveZone] carries on deciding exactly as it did. The point of the
     * phase is to watch the model converge on real walks before anything is
     * allowed to steer by it.
     *
     * Fed in every phase from the first moving frame on — paused frames too,
     * as a stopped belt, because the heart goes on answering a pause — and
     * the model itself decides what it may learn from: see [HrModel.sample].
     *
     * The merge happens here, on the poll thread, on the first SUMMARY frame,
     * rather than in [finishWorkout], which can be reached from a WebView
     * thread while this one is half-way through a sample.
     */
    private fun feedHrModel(pulse: Int, kph: Double, grade: Double) {
        val now = SystemClock.elapsedRealtime()
        var model = hrModel
        if (model == null) {
            if (!Session.isMoving(session)) return
            val stored = cfg.person(walker)?.hrModel
            model = HrModel(stored ?: HrModel.Stored.PRIOR, fromRest = true)
            hrModel = model
            hrModelLoggedAt = now
            Log.i(TAG, "zone: model for ${walker.ifBlank { "guest" }} starts from " +
                if (stored != null) "${describe(stored)} (${stored.walks} walks)" else "the textbook prior")
        }

        if (session == Session.SUMMARY) {
            hrPredicted = 0
            if (!hrModelMerged) {
                hrModelMerged = true
                // A HIIT run teaches the model nothing (owner, 6 Dec 2026):
                // anaerobic intervals that end before the heart settles are
                // not the first-order answer it describes, and would pull the
                // K and τ that zone targeting steers by.
                if (!hrTeaches()) Log.i(TAG, "zone: model end of walk, " +
                    (if (planRun != null) "plan day of changing pace" else "HIIT") + " — not merged")
                else mergeHrModel(model)
            }
            return
        }
        if (session == Session.WELCOME) { hrPredicted = 0; return }

        // A cool-down is fed as "not moving": the filters keep running, but
        // nothing in it is learned. On 28 Nov 2026 the cool-down's cut from a
        // run to 4 km/h was counted as an event, the last 90 s of the walk
        // pulled the fit to K 10.6 against the run's 4–5, and that is what
        // was merged. The step from running to a slow walk is not the linear
        // answer the model describes, any more than the start-up is.
        val moving = Session.isMoving(session) && session != Session.COOLDOWN &&
            !dmk && kph > 0.0 && hrTeaches()
        // Changes of speed are judged on the loop's flat speed while the belt
        // is paced to the grade, so a hill stays a lesson about hills — see
        // HrModel.sample.
        val ticked = model.sample(now, pulse, kph, grade, moving,
            eventKph = if (zoneHillPacing) zoneFlatKph else kph)
        if (!ticked) return

        // No reading is "cannot say", from the instantaneous pulse as well as
        // the model's short mean: a strap that died this second must not
        // leave a prediction standing on the frame.
        hrPredicted = if (pulse > 0)
            HrPredictor.predictedEq(model.fit(), model.recentHr(), targetKph, outdoorGrade(targetGrade)) else 0

        // One line a second while a walk is on: what the heart was asked to
        // answer and what it said. The model's own line below is every 10 s
        // and carries no belt, and three walks of reconstructing speed
        // changes from its `eq` jumps showed that is not enough to design a
        // controller on. Logcat only — the console still writes no trace to
        // storage — and captured off the console by the host when asked.
        Log.i(TAG, "zone: trace hr=$pulse kph=${"%.1f".format(kph)} " +
            "grade=${"%.1f".format(grade)} target=$zoneTarget auto=$zoneAuto " +
            "s=$session dmk=$dmk")

        if (now - hrModelLoggedAt >= HR_MODEL_LOG_MS) {
            hrModelLoggedAt = now
            val e = model.estimate()
            Log.i(TAG, "zone: model K=${"%.1f".format(e.k)} " +
                "τ=${"%.0f".format(e.tauUp)}/${"%.0f".format(e.tauDown)} " +
                "θ=${"%.0f".format(e.theta)} Kg=${"%.1f".format(e.kg)} " +
                "eq=$hrPredicted now=${model.recentHr()} " +
                "events=${e.events} (${e.upEvents}↑ ${e.downEvents}↓ ${e.gradeEvents} grade) " +
                "learning=${model.learningSeconds}s" +
                (if (model.settled) "" else " (settling)") +
                if (e.learned) "" else " (prior)")
        }
    }

    /** End of a walk: fold it into the walker's stored model, or say why not. */
    private fun mergeHrModel(model: HrModel) {
        val p = cfg.person(walker)
        val e = model.estimate()
        val before = p?.hrModel ?: HrModel.Stored.PRIOR
        val walk = "K=${"%.1f".format(e.k)} τ=${"%.0f".format(e.tauUp)}/${"%.0f".format(e.tauDown)} " +
            "θ=${"%.0f".format(e.theta)} Kg=${"%.1f".format(e.kg)} rms=${"%.1f".format(e.rms)} " +
            "events=${e.events} (${e.upEvents}↑ ${e.downEvents}↓ ${e.gradeEvents} grade), " +
            "K averaged over learning ${"%.1f".format(e.kAvg)}, " +
            "walking ${"%.1f".format(e.kAvgWalk)} (${e.walkSecs} s, ${e.walkEvents} events), " +
            "running ${"%.1f".format(e.kAvgRun)} (${e.runSecs} s, ${e.runEvents} events), " +
            "running hill ${"%.2f".format(e.kgsRun)} (${e.kgsRunSecs} s, ${e.gradeRunEvents} events)"
        val after = HrModel.endOfWalk(before, e, guest = p == null)
        when {
            p == null -> Log.i(TAG, "zone: model end of walk, guest — not kept. $walk")
            after == null -> {
                val why = if (e.learned) "" else ", and a fit inside the bounds"
                Log.i(TAG, "zone: model end of walk, not merged (needs " +
                    "${HrModel.MIN_EVENTS} changes of pace, or of grade, with a pulse$why). $walk")
            }
            else -> {
                cfg.setHrModel(p.id, after)
                Log.i(TAG, "zone: model end of walk for ${p.name}: $walk. " +
                    "Stored ${describe(before)} -> ${describe(after)}, ${after.walks} walks " +
                    "(${after.runWalks} running, ${after.gradeWalks} with hills)")
            }
        }
    }

    private fun describe(m: HrModel.Stored) =
        "K=${"%.1f".format(m.k)}" + (if (m.kRun > 0.0) "/run ${"%.1f".format(m.kRun)}" else "") + " τ=${"%.0f".format(m.tauUp)}/${"%.0f".format(m.tauDown)} " +
            "θ=${"%.0f".format(m.theta)} Kg=${"%.1f".format(m.kg)}" +
            (if (m.kgsRun > 0.0) " hill ${"%.2f".format(m.kgsRun)}/km/h (${m.gradeRunWalks} runs)" else "")

    /**
     * Arm the warm-up: WARMUP for [Settings.warmupMs], belt at
     * [Settings.warmupKph], SKIP offered on the screen it puts up.
     *
     * Shared by [Bridge.choose] and [Bridge.chooseRoute] rather than written
     * out twice, which is the point of it — a route's warm-up is not *like* a
     * manual walk's, it is the same one, and the two cannot drift apart if
     * there is only one of them. Whoever calls it owns the write that follows:
     * a route levels the deck in the same breath, a manual walk has no opinion
     * about the incline it starts on.
     *
     * Zero minutes is a warm-up that ends on the next poll — that is what a
     * zero on the stepper means, and it means the same thing here as it always
     * did on a manual walk.
     */
    internal fun beginWarmup(ms: Long = cfg.warmupMs()) {
        session = Session.WARMUP
        activeSince = SystemClock.elapsedRealtime()
        phaseEndsAt = activeSince + ms
        phaseTotalMs = ms
        targetKph = startKph()
        rampReason = ""
        forgetHeldWarmup()
    }

    /**
     * Hold the warm-up over a pause, so RESUME comes back to it rather than
     * skipping it — see [Bridge.resume].
     *
     * Stopping mid-warm-up used to end the warm-up, and the countdown was the
     * smaller half of what that cost. The warm-up ends at [beginWorkout], and
     * [beginWorkout] is what re-zeroes the session — so a warm-up abandoned at
     * a pause never reached it, and its time and its metres were counted
     * against the workout even with `carry_warmup` off. On a route those
     * metres are route already walked: the walk resumed some way past the
     * trailhead and finished that far short of the far end.
     *
     * Called from all three things that can cut a warm-up short without
     * finishing it, though only two of them can actually happen in one:
     *
     *  * **COOL DOWN** — see [beginCooldown]. The common case, and the one
     *    that produced the 13 m bug.
     *  * **The safety key** — a pull lands in PAUSED like any other stop.
     *  * **[Bridge.pause]** — defensive only. Every interface puts SKIP in the
     *    lead button during a warm-up, never PAUSE (`case 'warmup':
     *    Stride.skipWarmup()`, in all five of them), so there is no way to
     *    pause out of a warm-up from the screen. Kept because the call is one
     *    line and the day that button changes should not be the day the
     *    warm-up silently starts being charged to the workout again.
     *
     * The key pull deliberately forgets the *pace*, which is a different
     * question and answers itself: [Bridge.resume] falls back to
     * [Settings.warmupKph] when there is no pace to return to, and in a warm-up
     * that is the right pace anyway.
     */
    internal fun holdWarmup() {
        val held = SessionRules.holdWarmup(session, phaseEndsAt, phaseTotalMs,
            SystemClock.elapsedRealtime())
        if (held != null) {
            pausedInWarmup = true
            pausedWarmupLeftMs = held.leftMs
            pausedWarmupTotalMs = held.totalMs
        } else {
            forgetHeldWarmup()
        }
    }

    /**
     * There is no warm-up to come back to.
     *
     * Said by everything that starts a warm-up, ends one, or starts a walk,
     * which is why it is a function. A stale remainder is not a
     * harmless leftover: it would put the *next* walk back into a warm-up on
     * its first RESUME.
     */
    internal fun forgetHeldWarmup() {
        pausedInWarmup = false
        pausedWarmupLeftMs = 0L
        pausedWarmupTotalMs = 0L
    }

    /**
     * Ease down: belt to [Settings.cooldownKph], deck to level, and the
     * configured cool-down counting away to the summary through [advancePhase].
     *
     * Three ways in and one implementation, for the same reason as
     * [beginWarmup]: COOL DOWN pressed on a walk in progress, a route reaching
     * its end (see [routeTick]) and a template running out of timetable (see
     * [planTick]). Only the first of those went anywhere near a cool-down
     * before. The other two dropped the belt from working pace to a stop with
     * the summary already up, which is the one thing a cool-down is for — and
     * they are the endings a guided walk is *most* likely to have, since
     * walking the thing to its end is the point of choosing it.
     */
    internal fun beginCooldown(why: String) {
        // Before the phase is replaced. A cool-down can interrupt a warm-up —
        // COOL DOWN is on screen throughout one — and RESUME out of it then
        // owes the walker the rest of that warm-up, for exactly the reasons in
        // holdWarmup. Observed on 2026-09-12: a route warmed up for 8 s, COOL
        // DOWN, RESUME four seconds later, and the route opened at "segment
        // 1/30 at 13 m" instead of 0 m — 13 m of trailhead never walked, and
        // 13 m short at the far end.
        //
        // The other two callers are always ACTIVE, so for them this is the
        // else branch and a no-op.
        holdWarmup()
        planWorkEnds()
        // Frozen before anything below changes the session or restarts the
        // clock: out of a pause elapsedSec() is still the held figure. Kept if
        // already set — a second COOL DOWN path must not move the line.
        if (runTotals == null) {
            runTotals = liveTotals()
            runTrace = walkTrace.samples()
            recovery.clear()
        }
        val now = SystemClock.elapsedRealtime()
        // Coming out of a pause the clock is already stopped; restart it so
        // the cool-down is counted like any other part of the workout.
        if (!Session.isMoving(session)) activeSince = now
        session = Session.COOLDOWN
        phaseEndsAt = now + cfg.cooldownMs()
        phaseTotalMs = cfg.cooldownMs()
        // Remembered so RESUME has a pace to climb back to. It used to be
        // zeroed here, which was right when a cool-down was a one-way trip
        // to the summary and nothing could come back out of it.
        if (targetKph > 0.0) pausedKph = targetKph
        // Never faster than the walk already was. COOL DOWN pressed during a
        // 2.0 km/h warm-up sped the belt up to the 3.2 km/h cool-down pace,
        // which is the opposite of what the button says. Out of a pause the
        // belt is stopped and there is no pace to compare, so it restarts at
        // the cool-down pace as before.
        val easeTo = cfg.cooldownKph()
        targetKph = paceKph(if (targetKph > 0.0) minOf(easeTo, targetKph) else easeTo)
        rampReason = "cooldown"
        // Put the machine back how you'd want to find it. Incline is the one
        // setting that persists otherwise, and starting the next walk on
        // yesterday's hill is a nasty surprise. It matters more coming off a
        // route, which can be a dozen percent up a hill when the finish line
        // arrives.
        //
        // Asked once *and* enforced, the same way the end of a walk does it
        // — see parkDeckAndFan. One write is a request; a board that drops
        // the frame, or a deck that was mid-travel when it arrived, leaves
        // you cooling down on a hill. `levelling` makes enforceLevel
        // command it every poll until the board reports level, and a hand
        // on the incline keys still outranks it.
        targetGrade = 0.0
        levelling = true
        guard.levelNags = 0
        pendingWrite = mapOf(
            FitPro.Field.GRADE to 0.0,
            FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
            FitPro.Field.KPH to targetKph,
        )
        Log.i(TAG, "$why — cooling down for ${cfg.cooldownMs() / 1000}s " +
                "at ${"%.1f".format(targetKph)} km/h")
    }

    /**
     * The warm-up is over and the workout proper begins here — whether the
     * clock ran out or somebody pressed SKIP. Both used to do this inline,
     * which is how one of them could learn something the other did not.
     *
     * Unless the walker has asked to carry it, everything measured so far
     * belonged to the warm-up and goes back to zero. That is [resetSession]
     * in full and deliberately so: it is exactly "start measuring from now".
     * Zeroing only the two numbers on the HUD would leave an average speed
     * drawn from ground the distance no longer admits to, a climb total from
     * hills that are no longer on the card, and a summary that does not add
     * up against itself.
     *
     * Note what this also does to a guided walk. The plan advances on elapsed
     * time and the warm-up is moving time, so a two-minute warm-up used to
     * eat the first two minutes of a thirty-minute plan. Restart the clock
     * and the plan gets all thirty. That is the same fix, not a second one.
     *
     * And it is what lets a route have a warm-up at all — see
     * [Bridge.chooseRoute]. A route advances on distance, so without the
     * re-zeroing the warm-up's hundred-odd metres would be a hundred metres of
     * the route already walked: the summit arriving early and the last stretch
     * never arriving. Same fix a third time.
     *
     * Which is also why [Settings.carryWarmup] costs a route its first stretch
     * of ground rather than nothing. That is what the setting asks for — the
     * warm-up counted as part of the walk — and it is the same bargain it has
     * always struck with a template's clock.
     */
    internal fun beginWorkout(how: String) {
        session = Session.ACTIVE
        phaseEndsAt = 0L
        phaseTotalMs = 0L
        if (cfg.carryWarmup()) {
            Log.i(TAG, "$how - carrying the warm-up into the workout")
        } else {
            Log.i(TAG, "$how - warm-up was ${"%.0f".format(elapsedSec())} s and " +
                    "${"%.0f".format(sessionDistance)} m; the workout starts from zero")
            resetSession()
        }
        // The run target starts counting here and nowhere earlier — after the
        // reset, so with "carry the warm-up" on the warm-up's minutes and
        // metres are subtracted rather than counted. Once only: a cool-down
        // that interrupted the warm-up and was RESUMEd back into it comes
        // through here again, and the line must not move.
        // A plan day's phases start here, whatever the warm-up carried.
        // Once only, like the target below: RESUME back into a warm-up that a
        // cool-down interrupted must not restart the workout's clock.
        if (hiitSteps.isNotEmpty() && stepIndex < 0) {
            hiitBaseSec = elapsedSec()
            hiitBaseM = sessionDistance
            hiitPhaseM = 0.0
            stepIndex = 0
            hiitSpeedDue = true
            inclineAuto = true
            Log.i(TAG, "plan: warm-up over, phase 1 of ${hiitSteps.size} from " +
                "${"%.0f".format(hiitBaseSec)} s, ${"%.0f".format(hiitBaseM)} m")
        }
        if (runTarget != null && targetBaseSec.isNaN()) {
            targetBaseSec = elapsedSec()
            targetBaseM = sessionDistance
            Log.i(TAG, "target: counting from here (${"%.0f".format(targetBaseSec)} s, " +
                    "${"%.0f".format(targetBaseM)} m carried)")
        }
    }

    /** Warm-up rolls into the workout; cool-down rolls into the summary. */
    private fun advancePhase() {
        if (phaseEndsAt == 0L || SystemClock.elapsedRealtime() < phaseEndsAt) return
        when (session) {
            Session.WARMUP -> beginWorkout("warm-up complete")
            Session.COOLDOWN -> guard.requestFinish()
        }
    }

    /**
     * A pause left alone ends the workout after [SessionRules.PAUSE_END_MS],
     * the same way END from a pause does: no cool-down, the belt is already
     * stopped, and the walk is recorded and published. The screen has been
     * dimmed by the HUD since the 10-minute mark.
     *
     * Checked at the top of every poll rather than on a good board frame,
     * because a paused board can stop answering and the walk must still end.
     * Anything that is not PAUSED clears the timer, so RESUME, END and a new
     * walk all start it afresh.
     */
    private fun checkLongPause() {
        if (session != Session.PAUSED) { pausedAt = 0L; return }
        val now = SystemClock.elapsedRealtime()
        // PAUSE and a key pull both set it; this covers any way into PAUSED
        // that does not, so the timer cannot silently never run.
        if (pausedAt == 0L) pausedAt = now
        val forMs = SessionRules.pausedForMs(pausedAt, now)
        if (SessionRules.pauseAction(forMs) != SessionRules.PauseAction.FINISH) return
        Log.i(TAG, "paused ${forMs / 60_000} min — ended")
        pausedAt = 0L
        finishWorkout()
        repaint()
    }

    private fun pausedForSec(): Double =
        if (session != Session.PAUSED) 0.0
        else SessionRules.pausedForMs(pausedAt, SystemClock.elapsedRealtime()) / 1000.0

    private fun phaseLeftSec(): Double {
        if (phaseEndsAt == 0L) return 0.0
        return ((phaseEndsAt - SystemClock.elapsedRealtime()) / 1000.0).coerceAtLeast(0.0)
    }

    internal fun resetSession() {
        forgetHeldWarmup()
        accumulatedMs = 0L
        activeSince = SystemClock.elapsedRealtime()
        armBaseline = true
        sessionDistance = 0.0
        sessionCalories = 0.0
        maxSpeed = 0.0
        maxIncline = 0.0
        inclineSum = 0.0
        climbingFrames = 0
        maxPulse = 0
        pulseSum = 0L
        pulseSamples = 0
        zoneSecs.fill(0.0)
        lastZoneAt = 0L
        walkTrace.clear()
        runTrace = null
        runSplits.clear()
        recovery.clear()
        // Off, every walk, for everybody. Not remembered across walks — see
        // zoneTarget — and the window is thrown away rather than reset
        // because the last walker's pulse is not evidence about this one.
        zoneTarget = 0
        zoneAuto = false
        zoneControl.clear()
        // A new walk, and possibly a new walker: the next moving frame builds
        // a fresh model from whoever is walking then.
        hrModel = null
        hrPredicted = 0
        hrModelMerged = false
        climbM = 0.0
        lastClimbMetres = 0.0
        runTotals = null
        earned = emptyList()
        sessionStartedAt = System.currentTimeMillis()
        sessionStartedUptime = SystemClock.elapsedRealtime()
    }

    /**
     * When this session actually began, in wall-clock time — or 0 if unknowable.
     *
     * This board boots at 2010-01-01 and only jumps to the real time once the
     * network is up, which takes five to ten minutes. Start a walk inside that
     * window and it is stamped 2010, which is what happened to three of the
     * first five walks this console ever recorded: two of them are dated
     * 2010-01-01 10:30 and 10:31, minutes apart, on days that were weeks apart.
     *
     * The correction is arithmetic rather than a guess. Two clocks started
     * together at [resetSession]: the wall clock, which NTP can yank, and
     * [SystemClock.elapsedRealtime], which it cannot. If the wall clock has
     * advanced by more than the monotonic clock says has actually passed, it
     * was corrected mid-walk — and *now* is trustworthy, so the true start is
     * simply now minus however long the walk has really been running. A walk
     * that began before NTP and ended after it dates itself exactly. Since
     * walks run 25-40 minutes and NTP lands in 5-10, that is the usual case.
     *
     * The remaining case is a walk that both starts and ends before the network
     * arrives. Nothing can date that one, so it returns 0 — "no date" — rather
     * than 2010. History treats 0 as undateable and leaves it out of streaks
     * and weekly counts instead of quietly filing it under a day in 2010 and
     * reporting a number that is wrong. Same rule as everywhere else here:
     * withhold rather than caption.
     */
    /**
     * One finished run to Home Assistant, as `stride/person/<id>/last_run`.
     *
     * Same rule as the per-person state topic: named walkers who have
     * publishing switched on, never a guest. Written after History so the
     * figures are exactly the ones saved on the console.
     */
    /** What each walker's plan sensors were last sent, and when (poll thread only). */
    private val planSent = HashMap<String, Pair<String, Long>>()

    /**
     * Each publishing walker's plan, for their Home Assistant device
     * (PlanTalk.status). Looked at once a minute and sent when it changes:
     * a run logged, a day checked off, a new week, a new day's workout at
     * midnight. Anyone who has never had a plan is left out, so nobody gets
     * plan sensors for a feature they do not use; one who stopped theirs
     * reads "None". Guests have no Person and never reach here.
     */
    private fun publishPlans() {
        if (!mqtt.connected) { planSent.clear(); return }   // sent afresh on reconnect
        val now = SystemClock.elapsedRealtime()
        for (p in cfg.people().filter { it.publish }) {
            try {
                val st = planStore.state(p.id)
                val e = st.enrollment
                if (e == null && st.past.isEmpty()) continue
                val entry = e?.let { en -> plans.index().firstOrNull { it.id == en.planId } }
                val plan = e?.let { plans.plan(it.planId, it.planVersion) }
                val json = PlanTalk.status(entry, plan, e, if (e != null) planStore.sessions(p.id, e) else emptyList(),
                    planToday(), cfg.units() == "mi").toString()
                val last = planSent[p.id]
                if (last != null && last.first == json && now - last.second < PLAN_MQTT_REFRESH_MS) continue
                if (mqtt.publishPlan(p, json)) {
                    planSent[p.id] = json to now
                    if (last?.first != json) Log.i(TAG, "mqtt: plan published for ${p.name}")
                }
            } catch (ex: Exception) {
                Log.w(TAG, "mqtt: plan for ${p.name} not published: ${ex.message}")
            }
        }
    }

    private fun publishLastRun(run: RunTotals, whole: RunTotals) {
        val person = cfg.person(walker)?.takeIf { it.publish } ?: return
        // A walk wholly inside the boot-before-NTP window has no true end time,
        // and HA's timestamp sensor would file it under 2010. Withheld rather
        // than misdated — the same rule as sessionStartWall.
        if (System.currentTimeMillis() < SANE_EPOCH_MS) {
            Log.i(TAG, "mqtt: last run not published — clock not yet set")
            return
        }
        val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US)
        val started = sessionStartWall()
        val payload = RunTotals.lastRunJson(
            run = run,
            session = whole,
            who = person.name,
            haPerson = person.haPerson,
            startedAt = if (started > 0L) iso.format(java.util.Date(started)) else "",
            endedAt = iso.format(java.util.Date()),
            plan = planName,
            workout = workout,
            units = cfg.units(),
            zoneTarget = zoneTarget,
            hrMax = walkerHrMax,
        )
        try {
            mqtt.publishLastRun(person, payload)
            Log.i(TAG, "mqtt: last run published for ${person.name}")
            // Only a run that gave an estimate moves the VO2 max sensor.
            if (run.vo2max > 0.0) {
                mqtt.publishVo2(person, run.vo2max)
                Log.i(TAG, "mqtt: vo2 max ${"%.1f".format(run.vo2max)} published for ${person.name}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "mqtt: last run not published: ${e.message}")
        }
    }

    private fun sessionStartWall(): Long {
        if (sessionStartedAt <= 0L || sessionStartedUptime <= 0L) return 0L
        val ran = SystemClock.elapsedRealtime() - sessionStartedUptime
        val now = System.currentTimeMillis()
        val drifted = Math.abs(now - (sessionStartedAt + ran)) > CLOCK_JUMP_MS
        val started = if (drifted) now - ran else sessionStartedAt
        return if (started < SANE_EPOCH_MS) 0L else started
    }

    internal fun elapsedSec(): Double {
        val live = if (Session.isMoving(session))
            SystemClock.elapsedRealtime() - activeSince else 0L
        return (accumulatedMs + live) / 1000.0
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    /** True for an instance that found another already driving the board. */
    private var duplicate = false
    /** Which MainActivity this is since the process started, for the lifecycle log. */
    private val life = ++lives

    /** One line per lifecycle step: which instance, which task, and why. */
    private fun lifeLog(what: String) = Log.i(TAG, "life #$life task ${taskId}: $what" +
        (if (duplicate) " (duplicate)" else "") + " session=${Session.name(session)}")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifeLog("create from ${intent?.action} ${intent?.categories ?: ""} flags=0x${Integer.toHexString(intent?.flags ?: 0)}" +
            (if (savedInstanceState != null) ", restored" else "") +
            ", live=${live?.let { "#" + it.life + if (it.isDestroyed) " destroyed" else if (it.isFinishing) " finishing" else "" } ?: "none"}")

        // Never two drivers on one board. A second instance closes before it
        // opens the connection, starts a poll loop or loads the page, and
        // hands the screen back to the one with the walk in it.
        val other = live
        if (other != null && other !== this && !other.isFinishing && !other.isDestroyed) {
            duplicate = true
            Log.w(TAG, "a second STRIDE screen was started (${intent?.action}, " +
                "${intent?.categories}) — closing it and returning to the one driving the board")
            // Two ways back, because each fails where the other works (both
            // seen on the console, 14 Dec 2026):
            //  - The intent. Android resolves it, and when the live one sits in
            //    the home stack (started by the HOME key) it hands it straight
            //    back to this duplicate, which closes and leaves the walker on
            //    the launcher. Recents does not list home-stack tasks either.
            //  - The task id. Android ignores moveTaskToFront for 5 s after a
            //    HOME press unless the caller holds STOP_APP_SWITCHES, which an
            //    app cannot. A startActivity from the app on screen is exempt.
            // Intent first, task id last, so the task id has the final word
            // whenever Android accepts it.
            try {
                startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            } catch (e: Exception) { Log.w(TAG, "could not return to it by intent: ${e.message}") }
            try {
                (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager)
                    .moveTaskToFront(other.taskId, 0)
            } catch (e: Exception) { Log.w(TAG, "could not return to it by task: ${e.message}") }
            finish()
            return
        }
        live = this

        // Lets the HUD be inspected and driven from a laptop over adb, so
        // layout can be checked against fake state without arming the belt.
        //
        // Debug builds only. The DevTools socket this opens will execute
        // anything in the page's context — including the `Stride` bridge,
        // which is to say the belt — for whoever can reach it. That is a fair
        // trade on a bench and no trade at all on a treadmill in a hallway.
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        cfg.seedFromBuildConfig()
        cfg.seedRoutesFromBuildConfig()
        walker = cfg.defaultWalker()
        refreshWalkerZones()
        detectResolution()
        applyBrightness()
        applyStrap()

        val ui = chosenUi()
        Log.i(TAG, "ui: $ui (available: ${available().joinToString(", ")})")

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            /* The launch screen's field colour, not the Dark theme's navy. The
               WebView paints this before the document does, so it is the one
               frame between the splash and the UI — matching it makes the
               handover invisible, whichever theme then paints. */
            setBackgroundColor(0xFF100F0E.toInt())
            addJavascriptInterface(bridge, "Stride")
            /* A UI switch reloads the page, and the plan is the one thing sent
               once rather than at poll rate — so it has to go over again or the
               new document draws a guided walk with no ground ahead of it. */
            webViewClient = object : android.webkit.WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (planSteps.isNotEmpty()) pushPlan()
                }

                /* Map tiles, and nothing else. Everything the interface itself
                   loads is a local asset and goes straight through — see
                   Tiles.intercept, which returns null for anything that is not
                   addressed to its own host. */
                override fun shouldInterceptRequest(
                    view: WebView?, request: WebResourceRequest
                ): WebResourceResponse? = tiles.intercept(request)
            }
        }
        loadUi()
        setContentView(web)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(permissionReceiver, filter)
        }

        board.acquireBoard()
    }

    internal fun start(device: UsbDevice) {
        val err = conn.open(device)
        if (err != null) { Log.e(TAG, "open failed: $err"); return }
        running = true
        thread(name = "fitpro-poll") { pollLoop() }
    }

    /**
     * A coach line has come back from Home Assistant: show it, speak it.
     *
     * Re-serialised through JSONObject rather than injected raw — a malformed
     * payload should produce nothing, not a syntax error that takes the whole
     * page's script down with it.
     */
    private fun onCoachLine(payload: String) {
        val obj = org.json.JSONObject(payload)
        val line = obj.optString("line").trim()
        if (line.isEmpty()) return
        val safe = org.json.JSONObject()
            .put("line", line)
            .put("kind", obj.optString("kind"))
            .toString()
        // The round trip, every time. The fallback firing is the only symptom
        // slow coaching has, and it looks identical whether Home Assistant took
        // nine seconds or never answered at all. `grep "round trip"` over a
        // walk's logcat says which, and how close to the wire the good ones are.
        val took = coach.heard(line)
        if (took >= 0) Log.i(TAG, "coach: round trip ${took} ms — \"$line\"")
        else Log.i(TAG, "coach: \"$line\" (nothing was waiting on it)")
        if (obj.optString("kind") == "summary") {
            // Held, both the words and the audio. This was asked for at 98% of
            // the plan, so it arrives while there is still walking to do —
            // showing or speaking it then would be the opposite of the point.
            // `speakSummary` releases it once the summary is actually up.
            summaryLine = line
            summaryUrl = obj.optString("url")
            Log.i(TAG, "coach: closing line ready" +
                    if (summaryUrl.isEmpty()) " (no audio)" else "")
            return
        }
        showCoach(safe)
        obj.optString("url").takeIf { it.isNotEmpty() }?.let { voice.play(it) }
    }

    /**
     * Say the closing line, once, and only while the summary is on screen.
     *
     * Waiting for the screen rather than firing on arrival: the line is asked
     * for at 98% of the plan and can come back with a minute of walking still
     * to go. Reading somebody their summary while they are still on the belt
     * would be worse than silence.
     *
     * Polled rather than triggered from `finishWorkout`, because the answer may
     * not have arrived yet when the belt stops — this catches it whichever way
     * round they happen.
     *
     * Latched on the *result*, not the attempt. `play` drops a line when
     * something else is still speaking, so latching on the call would silently
     * lose the closing line whenever the last segment's coaching ran long.
     */
    private fun speakSummary() {
        if (session != Session.SUMMARY || summarySpoken) return
        if (summaryUrl.isEmpty()) return
        if (voice.play(summaryUrl)) {
            summarySpoken = true
            Log.i(TAG, "coach: speaking the closing line")
        }
    }

    private fun showCoach(json: String) {
        runOnUiThread { web.evaluateJavascript("window.coach($json)", null) }
    }

    /**
     * One frame through the coach: emit a moment if there is one, and fall back
     * to the canned line if Home Assistant does not answer in time.
     *
     * The workout never waits on any of this — a moment that cannot be sent is
     * simply lost, which is the correct outcome for a thing that was only ever
     * going to be a sentence.
     */
    private fun coachTick(snap: Snapshot) {
        coach.observe(snap)?.let { moment ->
            Log.i(TAG, "coach moment: ${moment.kind} — ${moment.detail}")
            // The live-coach prompt in Home Assistant carries one person's
            // weight, blood pressure and target. Sending somebody else's walk
            // to it would put those numbers in front of whoever is on the belt,
            // so this has always been gated — but it was gated on the walker
            // being *named Sam*, which meant a second person in the same
            // house silently got a different product and no way to change it.
            //
            // It is now a property of the person, set in Settings, and an
            // unknown walker gets nothing rather than falling through to "not
            // Sam". Everyone else still gets the local canned lines, which
            // are generic and name nobody.
            //
            // Whether the question actually left the building decides how long
            // it is worth waiting for an answer. If it did not — no broker, or
            // a walker with no coaching set up — there is nothing in flight and
            // the eight-second wait is eight seconds of silence for nothing.
            // Take the local line now.
            val asked = if (cfg.coachedFor(walker)) {
                mqtt.publishEvent(coach.payload(moment, snap))
                mqtt.connected
            } else {
                Log.i(TAG, "coach: $walker is not set up for coaching, keeping it local")
                false
            }
            if (!asked) coach.giveUp()?.let { showLocalCoach(it, "nobody to ask") }
        }
        coach.timedOut()?.let {
            showLocalCoach(it, "no answer from HA in ${Coach.FALLBACK_MS / 1000}s")
        }
    }

    /**
     * A line the console wrote itself.
     *
     * The closing line is held rather than shown, exactly as it is when Home
     * Assistant answers — it is asked for at 98% of the plan, so a walk with no
     * coaching used to put "That is another one done" over the belt with a
     * minute still to walk, and then show a blank summary.
     */
    private fun showLocalCoach(local: Coach.Local, why: String) {
        Log.i(TAG, "coach: $why, using \"${local.text}\"")
        if (local.kind == "summary") {
            summaryLine = local.text
            return
        }
        showCoach(org.json.JSONObject()
            .put("line", local.text).put("kind", "local").toString())
    }

    private fun pollLoop() {
        if (!board.resolveDeviceId()) { Log.e(TAG, "board did not answer on any of $DEVICE_CANDIDATES"); return }
        // Before anything else. A locked board refuses reads too, so limits,
        // telemetry and every workout command all depend on this.
        board.unlockWithRetries()
        board.readLimits()
        board.readSleepConfig()
        // Here, and not in onCreate, because readLimits() is what turns
        // minGrade/maxGrade from the conservative defaults into what this deck
        // actually does. A sync racing ahead of it would clamp a route's
        // profile to 12% on a board that gives 15, and would do it only
        // sometimes — a route whose hills depended on who won a race at boot.
        //
        // It does mean a board that never answers never syncs. That is the
        // right way round: nothing can be walked in that state anyway, and the
        // settings screen still has a button.
        if (cfg.routeFetch()) routeSync.refresh("routes: boot")
        // After readLimits, for the same reason: the ranges the app reads are
        // this board's. Always listening; a bridge is refused until a secret
        // is set, and outside an app walk its commands are refused.
        startAppLink()
        mqtt.onMessage(mqtt.coachTopic, ::onCoachLine)
        mqtt.onMessage(mqtt.uiTopic, ::onUiCommand)
        mqtt.onMessage(mqtt.personsTopic, ::onPersons)
        mqtt.onMessage(mqtt.routesTopic, ::onRoutesTopic)
        applyMqttSettings()
        mqtt.publishUi(chosenUi())

        var sinceMqtt = 0L
        var sincePlanMqtt = PLAN_MQTT_EVERY_MS - 5_000L   // a first look soon after start
        var rejects = 0
        while (running) {
            checkLongPause()
            // enforceStopped comes first and outranks everything, including a
            // queued write: nothing is more important than a belt that should
            // not be moving. A wind-down comes next for the same reason: deck
            // and fan cleanup must not consume the poll that takes speed off.
            /* A mode change travels alone.
             *
             * The board rejects the *whole* frame if any one field in it is
             * invalid, and WORKOUT_MODE is the field most likely to be: it is
             * a state machine, and a transition the board does not accept from
             * where it currently is fails the speed write riding alongside it.
             * On 2026-08-07 starting a run against a board wedged in
             * WorkoutMode 2 refused {KPH, WORKOUT_MODE} together, over and
             * over, and the console cycled start → refuse → end → start.
             *
             * Sending the mode by itself also gets the order right, which
             * matters on this hardware: FitPro.Mode notes that the belt will
             * not act on a speed write while the console is IDLE. Mode first,
             * then the speed it enables — and if the mode is refused, the
             * speed is still queued rather than lost with it.
             *
             * **Stopping needs the mode first too, and for a blunter reason.**
             * `KPH = 0` is below MIN_KPH, and this board rejects a speed
             * outside its own range like any other bad field — every bare
             * `KPH 0` written to it comes back `status:failed`, always. What
             * actually halts the belt is the transition to Pause. Putting the
             * speed in front of it, which this did briefly, bought fifteen
             * refusals at 5 Hz before the give-up promoted the mode: three
             * seconds between pressing stop and the belt stopping. The mode
             * leads and the zero follows it, where being refused costs
             * nothing because the belt has already stopped. */
            var queued = pendingWrite
            var rest: Map<FitPro.Field, Double>? = null
            /* A start the board will refuse from where it is (RESULTS, which
               it drifts into ten minutes after a pause): IDLE goes first, on
               its own, and the whole start follows it once it lands. Once per
               command, by identity: if IDLE is refused too, the give-up below
               promotes the same start, which is then sent as before rather
               than led by IDLE again for ever. See FitPro.Mode.acceptsStart. */
            val start = queued
            if (start != null && start !== idleLeadFor &&
                start[FitPro.Field.WORKOUT_MODE] == FitPro.Mode.RUNNING.toDouble() &&
                !FitPro.Mode.acceptsStart(lastBoardMode)) {
                idleLeadFor = start
                Log.i(TAG, "start: board is ${FitPro.Mode.name(lastBoardMode ?: 0)}, " +
                           "which refuses a start — sending idle first")
                rest = start
                queued = mapOf(FitPro.Field.WORKOUT_MODE to FitPro.Mode.IDLE.toDouble())
            } else if (queued != null && queued.size > 1 &&
                queued.containsKey(FitPro.Field.WORKOUT_MODE)) {
                rest = queued.filterKeys { it != FitPro.Field.WORKOUT_MODE }
                queued = mapOf(FitPro.Field.WORKOUT_MODE to
                               queued.getValue(FitPro.Field.WORKOUT_MODE))
            }

            /* A queued mode change goes ahead of the deck and the fan.
             * finishWorkout levels the deck and then queues Pause; with
             * enforceLevel first, the Pause waited for the deck. Ending a walk
             * on 3% on the X22i (2026-12-13) left the belt running 3.5 s,
             * until enforceStopped saw it move. Other queued writes (the
             * cool-down's speed steps) still wait, so they cannot starve the
             * levelling. */
            val modeQueued = queued?.containsKey(FitPro.Field.WORKOUT_MODE) == true
            val writes = guard.enforceStopped(guard.beltStillKph())
                ?: (if (modeQueued) queued else null)
                ?: guard.enforceLevel(lastActualGrade)
                ?: guard.enforceFanOff()
                ?: queued

            if (writes != null) lastWriteMs = SystemClock.elapsedRealtime()
            val reply = conn.exchange(FitPro.readWrite(deviceId, READS, writes ?: emptyMap()))
            if (reply == null) {
                // Same rule as the reject path below: a board that has stopped
                // answering is a reason to say so, not a reason to stop
                // drawing. This one used to fall straight through to the sleep
                // and push nothing at all, which froze the screen for as long
                // as the USB read kept timing out — a second per attempt.
                repaint(boardOk = false)
                // Silence is two different things wearing the same face. The
                // machine asleep still owns its USB endpoint and is woken
                // deliberately — see [wakeBoard], which is the person's call,
                // not ours. But the board has also been seen to leave the bus
                // outright, and that one nothing but a fresh connection fixes;
                // before this, the poll loop read into a closed pipe for ever
                // and the only cure was the switch on the wall.
                val quiet = SystemClock.elapsedRealtime() - board.lastReplyMs
                if (quiet > SILENCE_MS &&
                    SystemClock.elapsedRealtime() - board.lastReacquireMs > REACQUIRE_MS) {
                    board.reacquire()
                }
                Thread.sleep(POLL_MS)
                continue
            }
            board.lastReplyMs = SystemClock.elapsedRealtime()

            // The board asking to be unlocked is not a dropped frame — it is a
            // request, and the only correct answer is to authenticate again.
            // Ignoring it costs everything: reads are refused too, so the HUD
            // goes quiet, every workout command is silently rejected, and the
            // console can still navigate while being unable to act.
            if (FitPro.isSecurityBlock(reply)) {
                board.boardLocked = true
                if (board.unlockAttempts == 0 || SystemClock.elapsedRealtime() - board.lastUnlockMs > UNLOCK_RETRY_MS) {
                    board.unlockAttempts++
                    board.lastUnlockMs = SystemClock.elapsedRealtime()
                    Log.w(TAG, "board locked (attempt ${board.unlockAttempts}) — authenticating again")
                    if (board.unlockWithRetries()) {
                        rejects = 0
                        board.unlockAttempts = 0
                    }
                }
                Thread.sleep(POLL_MS)
                continue
            }

            val why = FitPro.rejectReason(reply, READS)
            if (why != null) {
                // Log the first few and then every hundredth — a persistent
                // reject reason is a real signal, a lone one is just noise.
                if (rejects < 5 || rejects % 100 == 0) {
                    // Name what was sent: a refused write is only diagnosable
                    // if the log says which transition the board turned down.
                    val sent = writes?.entries?.joinToString(prefix = " sent {", postfix = "}") {
                        "${it.key.name}=${it.value}"
                    } ?: ""
                    Log.w(TAG, "dropped frame ($why)$sent: ${FitPro.hex(reply)}")
                }
                rejects++

                // The X22i refuses every speed write while paused, and a
                // paused belt is already stopped, so KPH=0 there has nothing
                // left to do. Retrying it stalled the queue for three seconds
                // after every STOP, and riding in one frame with
                // finishWorkout's GRADE=0 it took the deck-levelling command
                // down with it. Drop it and send whatever came with it alone.
                // Only on an actual refusal, so a board that accepts the write
                // in pause (the C1750) never gets here.
                if (why == "status:failed" && lastBoardMode == FitPro.Mode.PAUSE &&
                    queued != null && writes === queued &&
                    queued[FitPro.Field.KPH] == 0.0) {
                    val without = queued - FitPro.Field.KPH
                    Log.i(TAG, "board is paused and refuses speed writes; the belt is " +
                            "already stopped, so dropping KPH=0" +
                            if (without.isEmpty()) "" else
                                " and resending ${without.keys.joinToString { it.name }} alone")
                    pendingWrite = without.ifEmpty { null }
                    writeTries = 0
                    repaint(boardOk = false)
                    Thread.sleep(POLL_MS)
                    continue
                }

                // The X22i also refuses Pause -> Idle, so a paused board was
                // left paused between walks. It does accept Pause -> Results
                // -> Idle (probe experiment, 2026-12-08), which is
                // presumably ICON's own post-workout path. Take that detour,
                // only after an actual refusal, so a board that goes straight
                // to idle (the C1750) never sees a Results write. A KPH=0
                // riding along is dropped: the belt is stopped in all three
                // modes, and the paused board refuses it anyway.
                if (why == "status:failed" && lastBoardMode == FitPro.Mode.PAUSE &&
                    queued != null && writes === queued && queued.size == 1 &&
                    queued[FitPro.Field.WORKOUT_MODE] == FitPro.Mode.IDLE.toDouble()) {
                    val carried = (rest ?: emptyMap()).filterKeys { it != FitPro.Field.KPH }
                    Log.i(TAG, "board refuses idle from pause; going pause -> results -> idle")
                    afterResults = carried +
                        (FitPro.Field.WORKOUT_MODE to FitPro.Mode.IDLE.toDouble())
                    pendingWrite = mapOf(FitPro.Field.WORKOUT_MODE to FitPro.Mode.RESULTS.toDouble())
                    writeTries = 0
                    repaint(boardOk = false)
                    Thread.sleep(POLL_MS)
                    continue
                }

                // A write the board will never accept must not be retried for
                // ever. pendingWrite is deliberately kept until a frame lands,
                // so one dropped frame cannot spend a command — but if the
                // board is refusing this particular write, that same rule turns
                // into an infinite retry that blocks everything queued behind
                // it. On 2026-08-07 finishWorkout's {KPH 0, GRADE 0, PAUSE} was
                // refused the instant the deck finished levelling, and the
                // console spent twelve minutes retrying it at 5 Hz.
                if (queued != null && writes === queued) {
                    writeTries++
                    if (writeTries > WRITE_TRIES) {
                        Log.w(TAG, "giving up on a write the board keeps refusing ($why): " +
                                   queued.entries.joinToString { "${it.key.name}=${it.value}" } +
                                   " (board mode ${lastBoardMode?.let { FitPro.Mode.name(it) }})")
                        // A refused mode change must not take the rest of the
                        // command down with it. The speed still wants sending.
                        pendingWrite = rest
                        writeTries = 0
                    }
                }

                // Keep the screen alive. The HUD used to repaint only after a
                // good frame, so a board that refused everything froze the
                // console mid-render — buttons appeared dead, and the last
                // thing painted stayed up. The board being unhappy is worth
                // saying out loud; it is not a reason to stop drawing.
                repaint(boardOk = false)

                Thread.sleep(POLL_MS)
                continue
            }
            board.boardLocked = false
            writeTries = 0
            // Log the head of every run of refusals, not just the session's
            // first five: those were spent on the first STOP, which hid every
            // refusal after it.
            rejects = 0

            // Only now is the queued write known to have landed. Clearing it
            // before the exchange is what lost the deck-levelling command on
            // 31 July: finishWorkout queued {KPH 0, GRADE 0, PAUSE}, the very
            // next frame came back `status:failed`, and the write was already
            // gone — so the belt stopped (the decel ramp had it) and the deck
            // stayed at -3% until somebody noticed. One dropped USB frame
            // should not be able to spend a command.
            // When a mode change was split off, landing it promotes the rest of
            // the command rather than clearing the queue — the speed that was
            // asked for alongside it still has to be sent, on the very next
            // poll, now that the board is in a state that will accept it.
            if (queued != null && writes === queued) {
                pendingWrite = rest
                // The Results detour has landed: now the Idle it stood in for.
                val next = afterResults
                if (next != null &&
                    queued[FitPro.Field.WORKOUT_MODE] == FitPro.Mode.RESULTS.toDouble()) {
                    afterResults = null
                    pendingWrite = next
                }
            }

            val v = FitPro.parse(reply, READS).filter { (f, value) ->
                // Reject anything outside what the machine says it can do.
                when (f) {
                    FitPro.Field.ACTUAL_KPH, FitPro.Field.KPH ->
                        value >= 0.0 && value <= maxKph + 0.5
                    FitPro.Field.ACTUAL_INCLINE, FitPro.Field.GRADE ->
                        value >= minGrade - 0.5 && value <= maxGrade + 0.5
                    else -> true
                }
            }
            if (v.isEmpty()) { Thread.sleep(POLL_MS); continue }

            // Follow the board rather than our own idea of the target —
            // physical button presses never reach this app.
            //
            // But not straight away. A write takes a few polls to appear in the
            // board's own KPH field, and adopting the echo before it lands puts
            // the old value back: press + at 6.4, we write 6.5, the next frame
            // still says 6.4, and the target snaps back. Press again and the
            // step is added to a stale number, so the display dances and settles
            // somewhere that was never asked for — 6.4 + 0.1 arriving at 6.6 by
            // way of 5.2, which is the board's ramp being echoed into a target.
            //
            // So the board only gets to speak once ours has had time to land.
            // Physical presses still come through: they are not writes of ours,
            // so nothing is holding the window open.
            if (writes == null && SystemClock.elapsedRealtime() - lastWriteMs > FOLLOW_SETTLE_MS) {
                v[FitPro.Field.KPH]?.let {
                    val echo = quantise(it, KPH_STEP)
                    // A speed set on the treadmill's own keys is a hand on the
                    // belt exactly as the screen's SPEED buttons are. Until 28
                    // Nov 2026 only the screen counted: the owner slowed from
                    // 7.2 to 6.6 km/h on the console keys, the loop stayed on
                    // with no RESUME offered, and 130 s later it put the belt
                    // back to 7.2. Our own writes have landed by now (the
                    // settle window above), so a change here is not ours.
                    if (zoneAuto && session == Session.ACTIVE && !dmk && pendingWrite == null &&
                        ZoneControl.isHandEcho(echo, targetKph)) {
                        zoneTakenByHand(" on the treadmill's keys " +
                            "(${"%.1f".format(targetKph)} -> ${"%.1f".format(echo)} km/h)")
                    }
                    // The same press holds a HIIT ramp until the next phase.
                    if (hiitRampable() && session == Session.ACTIVE && !dmk && pendingWrite == null &&
                        ZoneControl.isHandEcho(echo, targetKph)) {
                        hiitRampHeld = true
                        Log.i(TAG, "hiit: ramp held on the treadmill's keys at " +
                            "${"%.1f".format(echo)} km/h until the next phase")
                    }
                    targetKph = echo
                }
                v[FitPro.Field.GRADE]?.let { targetGrade = it }
            }

            val snap = accumulate(v)
            lastSnap = snap
            guard.watchSlip(snap)
            ftms.update(snap)
            appTick()
            // Through repaint() rather than push(), so the session stamped on
            // the frame is the one that is true at the moment it is handed to
            // the page. A press lands on a WebView thread and can arrive
            // between accumulate() and here; pushing `snap` straight out would
            // then put the screen the person just left back for a fifth of a
            // second. One path, one answer to "which screen is this".
            repaint()
            coachTick(snap)
            speakSummary()

            sinceFan += POLL_MS
            if (sinceFan >= FAN_EVERY_MS) { sinceFan = 0; board.readFan() }

            sinceMqtt += POLL_MS
            if (sinceMqtt >= MQTT_EVERY_MS) {
                sinceMqtt = 0
                mqtt.publishState(snap)
                // Only while there is a workout to attribute. Publishing on the
                // welcome screen would zero whoever walked last.
                if (Session.isMoving(session) || session == Session.SUMMARY) {
                    cfg.person(walker)?.takeIf { it.publish }
                        ?.let { mqtt.publishPerson(it, snap) }
                }
            }
            sincePlanMqtt += POLL_MS
            if (sincePlanMqtt >= PLAN_MQTT_EVERY_MS) { sincePlanMqtt = 0; publishPlans() }
            Thread.sleep(POLL_MS)
        }
    }


    /** Fold one board reading into the session and return what to display. */
    private fun accumulate(v: Map<FitPro.Field, Double>): Snapshot {
        advancePhase()
        // WorkoutMode.Dmk — the dead man's key has been pulled.
        val boardMode = v[FitPro.Field.WORKOUT_MODE]?.toInt()
        // The board reports 8 only in bursts, dropping back to Pause(3) while the
        // key may still be out — so treat it as an edge and latch it. The banner
        // then stays up until acknowledged, and re-arms instantly if 8 recurs.
        val keyOut = boardMode == FitPro.Mode.DMK
        if (keyOut) dmkLatched = true
        val prevBoardMode = lastBoardMode
        if (boardMode != null && boardMode != lastBoardMode) {
            Log.i(TAG, "board WorkoutMode -> $boardMode (${FitPro.Mode.name(boardMode)})")
            lastBoardMode = boardMode
        }
        // Any mode but Sleep means the machine is up, however it got there —
        // our write, the physical START, or somebody's foot on the belt. The
        // wake is then over and a later tap starts a fresh one.
        if (boardMode != null && boardMode != FitPro.Mode.SLEEP) board.wakeAskedAt = 0L
        if (keyOut && !dmk) Log.w(TAG, "safety key removed")
        dmk = dmkLatched
        SessionRules.onKeyOut(keyOut, session)?.let { out ->
            accumulatedMs += SystemClock.elapsedRealtime() - activeSince
            // The warm-up *is* remembered: a key pulled during it leaves it as
            // unfinished as STOP does, and RESUME owes the walker the rest of
            // it. See holdWarmup.
            holdWarmup()
            session = Session.PAUSED
            pausedAt = SystemClock.elapsedRealtime()
            phaseEndsAt = 0L
            phaseTotalMs = 0L
            targetKph = out.targetKph
            // The pace, by contrast, is deliberately *not* remembered — see
            // [SessionRules.onKeyOut].
            pausedKph = out.pausedKph
            rampReason = ""
        }
        // The treadmill's own STOP key — see SessionRules.boardStopped. After
        // the key-out check, so a pulled key keeps its own rule (forget the
        // pace) rather than this one.
        if (boardMode != null && SessionRules.boardStopped(prevBoardMode, boardMode, session)) {
            val kph = maxOf(targetKph, lastFrameKph)
            enterPause(kph)
            // The belt runs down from where it was, and gets the time to:
            // a coasting belt after a stop is not a runaway (E12).
            guard.coast.commanded(SystemClock.elapsedRealtime(), kph)
            targetKph = 0.0
            rampReason = ""
            Log.i(TAG, "stop on the treadmill's keys (board ${FitPro.Mode.name(boardMode)}) " +
                    "— paused, RESUME returns to ${"%.1f".format(kph)} km/h")
        }
        // The treadmill's own START out of a pause — see
        // SessionRules.boardStarted. RESUME exactly as the screen does it;
        // it refuses with the safety key latched, and the belt guard then
        // stops the belt as before.
        if (boardMode != null && SessionRules.boardStarted(prevBoardMode, boardMode, session)) {
            Log.i(TAG, "start on the treadmill's keys (board ${FitPro.Mode.name(prevBoardMode ?: 0)} " +
                    "-> running) — resuming")
            bridge.resume()
        }
        // Only a pace worth returning to: the echo may reach zero a frame
        // before the mode does.
        if (targetKph > 0.0) lastFrameKph = targetKph

        val rawDistance = v[FitPro.Field.DISTANCE] ?: 0.0
        val rawCalories = v[FitPro.Field.CALORIES] ?: 0.0
        if (armBaseline) {
            baseDistance = rawDistance
            baseCalories = rawCalories
            armBaseline = false
            Log.i(TAG, "session baseline: d=$baseDistance c=$baseCalories")
        }

        val actual = v[FitPro.Field.ACTUAL_KPH] ?: 0.0
        lastActualKph = actual
        // Must come before the "confirmed stopped" check below, which is about
        // the belt rather than about ActualKph and has to see this frame's
        // verdict, not the previous one's.
        guard.idleBeltSpeed(rawDistance)
        // Both sources, because "stopped" has to be true of the belt and not
        // merely of the field that never populates. ActualKph reading zero was
        // enough to declare the belt stopped after a single nag, which retired
        // the nag counter without anything having stopped.
        if (guard.beltStillKph() < STOPPED_KPH && guard.stopNags > 0) {
            Log.i(TAG, "belt confirmed stopped after ${guard.stopNags} nag(s)")
            if (guard.coast.stopped()) {
                val ran = (SystemClock.elapsedRealtime() - guard.runawayAtUptime) / 1000
                val stamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date(guard.runawayAtWall))
                guard.recordIncident("belt stopped after ${ran}s unattended, " +
                        "peak ${"%.1f".format(guard.runawayPeakKph)} km/h, ${guard.stopNags} nag(s)")
                mqtt.publishRunaway(false, guard.runawayPeakKph, stamp, ran)
            } else {
                // Inside the grace a stopping belt is not an incident (E12).
                Log.i(TAG, "belt coasted to a stop inside its grace — no runaway")
            }
            guard.runawayPeakKph = 0.0
            guard.runawayKph = 0.0
            guard.stopNags = 0
        }
        val incline = v[FitPro.Field.ACTUAL_INCLINE] ?: 0.0
        lastActualGrade = incline
        if (guard.levelNags > 0 && Math.abs(incline) <= LEVEL_GRADE) {
            Log.i(TAG, "deck confirmed level after ${guard.levelNags} nag(s)")
            guard.levelNags = 0
        }

        // ActualKph reads 0.00 on this board at every speed — see beltSpeed().
        if (Session.isMoving(session) && targetKph > 0.0 && actual <= 0.0) {
            guard.missingSpeedPolls++
            if (guard.missingSpeedPolls > 25 && !guard.speedProbed) { guard.speedProbed = true; guard.probeSpeed() }
        } else if (actual > 0.0) {
            guard.missingSpeedPolls = 0
        }

        // The dial shows the setpoint. See Snapshot.speed for why, at length —
        // the short version is that the estimate below is built on a whole-metre
        // odometer, wanders by a few tenths whenever the deck tilts, and made a
        // 0.1 button press land two tenths away.
        //
        // The estimate is still computed, still corrected, and still allowed to
        // disagree; it just does not draw anything. It is carried as beltKph so
        // a belt that cannot reach the commanded pace still shows up — see
        // Snapshot.slipping — and so this stays diagnosable if the board ever
        // starts filling ActualKph in.
        val derived = guard.beltSpeed(rawDistance)
        val beltKph = when {
            actual > 0.0 -> actual          // if the board ever starts answering
            // Not "zero because no workout is running". This field answers
            // "what is the belt doing", and a belt turning in manual mode is
            // turning whether or not STRIDE calls it a session. idleBeltSpeed
            // is derived from the odometer for exactly this case, and it is
            // what an FTMS client is asking for when it asks a treadmill how
            // fast it is going.
            !Session.isMoving(session) -> guard.idleBeltKph
            derived != null -> derived      // model, corrected by the odometer
            else -> targetKph
        }
        val speed = if (Session.isMoving(session)) targetKph else 0.0

        val pulse = pulseNow(v[FitPro.Field.PULSE]?.toInt() ?: 0)

        if (Session.isMoving(session)) {
            /* The board restarts its odometer when it goes through Idle. A
               baseline taken before that (an App walk is chosen, and its
               baseline taken, while the board still shows the last walk's
               metres; the app's Start then leads with Idle) left everything
               after it below the baseline, and a walk of 58 s was recorded as
               0 m (2026-12-20). Counters going backwards mean a restart:
               rebase, keeping whatever this walk had already covered. */
            if (rawDistance + 0.5 < baseDistance + sessionDistance) {
                Log.i(TAG, "board restarted its odometer (${"%.0f".format(rawDistance)} m, baseline " +
                        "${"%.0f".format(baseDistance)} m) — rebasing, keeping ${"%.0f".format(sessionDistance)} m")
                baseDistance = rawDistance - sessionDistance
                baseCalories = rawCalories - sessionCalories
            }
            sessionDistance = (rawDistance - baseDistance).coerceAtLeast(0.0)
            sessionCalories = (rawCalories - baseCalories).coerceAtLeast(0.0)
            if (speed > maxSpeed) maxSpeed = speed
            // Outdoor terms while a route's flat offset is on the deck, so a
            // route's climb and inclines compare with the walks before the
            // offset was set (C-1, FlatOffset). The same as `incline` otherwise.
            val ground = outdoorGrade(incline)
            if (ground > maxIncline) maxIncline = ground
            // Uphill frames only — see climbingFrames for why averaging the
            // whole walk reported zero on every loop.
            if (ground > 0.0) {
                inclineSum += ground
                climbingFrames++
            }

            // Rise over run, against ground actually covered. Guarded against
            // the odometer jumping backwards, which it does when the board
            // resets its own counter mid-session.
            //
            // **Ascent, not net elevation change.** Summing the signed rise
            // gave "Local loop 5k" a climb of -1.5 m, because a loop comes back
            // down everything it went up; what the card says is CLIMBED, and
            // the answer for that walk is 34 m. Counting only the rises is also
            // the definition every other climb figure in the console already
            // uses — Route.outAndBack sums the absolute rise of every segment,
            // and it is what each route's stated `climb_m` was measured as.
            val ran = sessionDistance - lastClimbMetres
            if (ran > 0.0 && ran < 100.0 && ground > 0.0) {
                climbM += ran * ground / 100.0
            }
            lastClimbMetres = sessionDistance

            // Outside the `pulse > 0` branch below on purpose: a dropout is
            // part of the trace. The buffer records the gap as a zero and the
            // renderer breaks the line over it, which is the honest picture of
            // a strap that came off mid-walk — drawing straight through it
            // would invent the beats nobody measured.
            walkTrace.add(elapsedSec(), pulse, speed, incline)

            // The cool-down counts for nothing but the heart's recovery
            // (owner, 19 Dec 2026). Its clock is moving time past the frozen
            // run, so a key pull in the middle of it does not stretch the
            // curve.
            val frozen = runTotals
            if (session == Session.COOLDOWN && frozen != null) {
                recovery.add(elapsedSec() - frozen.elapsed, pulse)
            } else {
                runSplits.add(elapsedSec(), sessionDistance, pulse, climbM)
            }

            // Zero is "no reading", never "no pulse" — see pulseNow.
            if (pulse > 0) {
                if (pulse > maxPulse) maxPulse = pulse
                pulseSum += pulse
                pulseSamples++
                val floors = walkerZoneFloors
                if (floors.isNotEmpty()) {
                    val nowMs = SystemClock.elapsedRealtime()
                    // Only credit time we were actually reading through. A gap
                    // longer than a couple of polls is a strap dropout, and the
                    // seconds inside it belong to no zone.
                    if (lastZoneAt > 0L && nowMs - lastZoneAt < ZONE_MAX_GAP_MS) {
                        val z = HrZones.zoneOf(pulse, floors)
                        // -1 is "cannot say", and cannot be an array index. It
                        // only arrives here for a pulse of 0, which the branch
                        // above has already excluded, but the loop that drives
                        // the belt reads the same function and the two must not
                        // disagree about what an unknown zone is.
                        if (z >= 0) zoneSecs[z] += (nowMs - lastZoneAt) / 1000.0
                    }
                    lastZoneAt = nowMs
                }
            } else {
                lastZoneAt = 0L
            }
        }

        val elapsedNow = elapsedSec()
        /*
         * ACTIVE, not `isMoving`.
         *
         * `isMoving` is true through the cool-down as well, so the plan went on
         * driving the deck while the walk was winding down — and it re-commanded
         * the hill about a fifth of a second after `end()` had asked for level.
         * The deck therefore finished the walk on whatever grade the route
         * happened to reach, which is the opposite of what a cool-down is for.
         *
         * Nothing is lost by stopping here. A guided walk goes straight to
         * ACTIVE and has no warm-up to tick through; a route has one, but no
         * ground is covered in it — the route starts from zero metres when the
         * warm-up ends, see [beginWorkout]. And the cool-down draws the phase
         * countdown rather than the hero, so a plan frozen at its last segment
         * is not visible anywhere.
         */
        if (session == Session.ACTIVE) {
            // A route is ground, not a timetable — see routeTick.
            when {
                route != null -> routeTick(sessionDistance)
                hiitSteps.isNotEmpty() -> hiitTick(elapsedNow - hiitBaseSec, sessionDistance - hiitBaseM)
                else -> planTick(elapsedNow)
            }
        }
        // A casual run's target. WARMUP too, for the clock — see targetTick.
        if (session == Session.ACTIVE || session == Session.WARMUP) targetTick()
        stepWarnTick()

        // After the plan, so that on a guided walk the deck has already been
        // asked for this frame and driveZone sees the pendingWrite it must not
        // stamp on. Outside the ACTIVE branch because the loop samples the
        // pulse in every phase and decides only in one — see driveZone.
        driveZone(pulse)
        // The setpoint, not beltKph: the board reports 0.00 for its actual
        // speed, and the odometer estimate wanders by tenths whenever the deck
        // tilts — noise the model would read as the walker changing pace. The
        // setpoint follows physical presses too, through the board's echo.
        // The incline is the measured one: the deck takes seconds per percent
        // to get where it was told, and the heart answers the deck.
        // Outdoor grade while a route's flat offset is on the deck (C-1).
        feedHrModel(pulse, speed, outdoorGrade(incline))

        val step = currentStep()
        // Not during a plan day's warm-up: the console's own warm-up is on screen then.
        val hiitNow = if (stepIndex < 0) null else hiitSteps.getOrNull(stepIndex)

        // One answer to "which zone is this", computed where the floors are
        // cached and sent down, rather than five interfaces each dividing a
        // pulse by a maximum. -1 when the strap said nothing, and band() hands
        // back null for that rather than a band of zeros.
        val zoneNow = HrZones.zoneOf(pulse, walkerZoneFloors)
        val bandNow = HrZones.band(zoneNow, walkerZoneFloors, walkerAge, walkerMaxHr)

        return Snapshot(
            speed = speed,
            beltKph = beltKph,
            rpm = v[FitPro.Field.RPM] ?: 0.0,
            incline = incline,
            targetSpeed = targetKph,
            targetIncline = targetGrade,
            distance = sessionDistance,
            elapsed = elapsedSec(),
            calories = sessionCalories,
            pulse = pulse,
            fan = fanState,
            session = session,
            workout = workout,
            dmk = dmk,
            runawayKph = guard.runawayKph,
            ramping = rampReason,
            phaseLeft = phaseLeftSec(),
            pausedFor = pausedForSec(),
            phaseTotal = phaseTotalMs / 1000.0,
            boardMode = boardMode ?: -1,
            // Ground covered over time on the belt, not the average of a
            // sampled estimate. This is the one speed figure that can be
            // measured rather than modelled, and it is exact: both halves come
            // off counters the board keeps itself.
            avgSpeed = avgPace(),
            maxSpeed = maxSpeed,
            // Over the climbing frames, not the walk — see climbingFrames.
            avgIncline = if (climbingFrames > 0) inclineSum / climbingFrames else 0.0,
            maxIncline = maxIncline,
            avgPulse = if (pulseSamples > 0) (pulseSum / pulseSamples).toInt() else 0,
            maxPulse = maxPulse,
            units = cfg.units(),
            hrMax = walkerHrMax,
            zoneSecs = if (walkerHrMax > 0) zoneSecs.map { Math.round(it).toInt() }
                       else emptyList(),
            zone = zoneNow,
            zoneTarget = zoneTarget,
            zoneAuto = zoneAuto,
            zoneAtLimit = zoneControl.atLimit,
            zoneNoResponse = zoneAuto && zoneControl.noResponse,
            zoneWaiting = zoneAuto && zoneControl.waiting,
            hrPredicted = hrPredicted,
            zoneFloors = walkerZoneFloors.toList(),
            zoneFrom = bandNow?.first ?: 0,
            zoneTo = bandNow?.last ?: 0,
            achievements = earned,
            routeBestDelta = if (session == Session.ACTIVE) routeBestDelta else null,
            climbM = climbM,
            run = runOnly(),
            who = walker,
            whoId = cfg.person(walker)?.id ?: "",
            plan = planName,
            segment = if (step != null) stepIndex + 1 else 0,
            segments = planSteps.size,
            segmentLabel = step?.label ?: "",
            // Against plan time, not session time — on a circuit those differ
            // by however many laps have gone by.
            // Seconds on a template, **metres** on a route — the steps of a
            // route carry distance in the same fields, which is what let the
            // HUD render a 275 m opening stretch as "4:35 left". The UI is
            // told which it is rather than being left to guess.
            segmentLeft = when {
                step == null -> 0.0
                route != null -> (step.endSec - sessionDistance).coerceAtLeast(0.0)
                hiitMetres() != null -> hiitMetres()!!
                else -> (step.endSec - planElapsed).coerceAtLeast(0.0)
            },
            segmentLeftIsDistance = route != null || hiitMetres() != null,
            // On a circuit the "next" segment after the last one is the first
            // one again, because the ground comes round rather than running out.
            nextLabel = nextStep(stepIndex)?.label ?: "",
            nextIncline = nextStep(stepIndex)?.incline ?: 0.0,
            planTotalSec = planSteps.lastOrNull()?.endSec ?: 0.0,
            // A route's steps are in metres, so its ascent is real and
            // measurable. A template's are in seconds and its climb depends on
            // how fast it is walked, so it does not claim one.
            planClimbM = route?.climbM ?: 0.0,
            planPeakIncline = planSteps.maxOfOrNull { it.incline } ?: 0.0,
            summaryLine = summaryLine,
            app = appState(),
            appLine = appLine(),
            planElapsed = planElapsed,
            planLap = planLap,
            planLoops = planLoops,
            // No opinion until he has settled on a pace to be relative to.
            suggestPace = if (step != null && baselineKph > 0.0) {
                (baselineKph + step.paceDelta).coerceIn(minKph, maxKph)
            } else 0.0,
            inclineAuto = inclineAuto,
            boardLocked = board.boardLocked,
            hiit = hiitNow != null,
            phaseKph = hiitNow?.kph ?: 0.0,
            nextKph = hiitSteps.getOrNull(stepIndex + 1)?.kph ?: 0.0,
            phaseEndKph = hiitNow?.endKph ?: 0.0,
            phaseGrade = hiitNow?.grade ?: 0.0,
            phaseEndGrade = hiitNow?.endGrade ?: 0.0,
            hiitPlanKph = hiitNow?.let { hiitPlanKph(it) } ?: 0.0,
            hiitPlanGrade = hiitNow?.let { it.gradeAt(planElapsed).coerceIn(minGrade, maxGrade) } ?: 0.0,
            groupName = hiitNow?.groupName ?: "",
            round = hiitNow?.round ?: 0,
            rounds = hiitNow?.rounds ?: 0,
            groupLeft = if (hiitNow != null && hiitNow.rounds > 0)
                (Hiit.groupEndSec(hiitSteps, stepIndex) - planElapsed).coerceAtLeast(0.0) else 0.0,
            planDay = planRun != null,
        )
    }

    /** Everything the HUD needs to draw the path ahead. Sent once per plan. */
    private fun planJson(): String {
        val arr = org.json.JSONArray()
        val hs = hiitSteps
        planSteps.forEachIndexed { i, s ->
            val o = org.json.JSONObject()
                .put("start", Math.round(s.startSec))
                .put("end", Math.round(s.endSec))
                .put("incline", s.incline)
                .put("label", s.label)
            // A HIIT phase has a speed, and the HUD draws its bars by it.
            hs.getOrNull(i)?.let { h ->
                o.put("kph", h.kph).put("group", h.groupName).put("round", h.round).put("rounds", h.rounds)
                h.meters?.let { o.put("m", it) }
            }
            arr.put(o)
        }
        return org.json.JSONObject()
            .put("name", planName)
            .put("loops", planLoops)
            /* Which route this is, or "" for a template.
             *
             * The geometry a map needs — the track, the elevation samples —
             * is already on the page: it came down with `Stride.routes()` for
             * the picker and it is far too much to send again at plan rate. So
             * the plan carries the id and the page looks the rest up.
             *
             * It matters that this is sent rather than remembered: the page is
             * reloaded on a UI switch and on a crash, and `onPageFinished`
             * pushes the plan again. Without the id, a walk that survived a
             * reload would come back with its ground drawn and its map blank. */
            .put("routeId", route?.id ?: "")
            .put("routeLooped", route != null && routeLooped)
            // Route steps are metres, template steps are seconds. They share
            // the field names (`startSec`/`endSec`) for historical reasons, so
            // the drawing cannot tell them apart without being told — and it
            // has to, because only one of the two can be integrated into an
            // elevation profile. See profile() in stride-core.js.
            .put("byDistance", route != null)
            .put("hiit", hs.isNotEmpty())
            .put("steps", arr)
            .toString()
    }

    internal fun pushPlan() {
        val json = planJson()
        runOnUiThread { web.evaluateJavascript("window.plan($json)", null) }
    }

    /** Hand a state snapshot to the page. */
    private fun push(s: Snapshot) {
        val json = s.toJson()
        runOnUiThread { web.evaluateJavascript("window.render($json)", null) }
    }

    /**
     * Redraw now, on the strength of a button press, without waiting for the
     * board to answer.
     *
     * Which screen the console shows is decided entirely by our own session
     * state — but it only ever *changed* on the back of a good board frame,
     * because [pollLoop] is the only thing that pushed. So every screen
     * transition was queued behind a USB exchange, and when the board is slow
     * or unhappy that is not 200 ms. A dropped frame costs a poll; a board
     * that does not answer at all costs the full [FitProConnection] read
     * timeout, one second, every attempt; a board refusing frames repaints the
     * *previous* snapshot, which still says SUMMARY. Reported from the belt as
     * DONE taking ages to react, and it is the same wait behind PAUSE and STOP.
     *
     * The board owns the numbers. It does not get a vote on which screen the
     * person in front of it is looking at.
     *
     * The poll loop uses it too, with [boardOk] false, for the frames where
     * there is no new telemetry to draw. Those used to repaint [lastSnap]
     * verbatim, which meant a session change made on a WebView thread was
     * undone a fifth of a second later by a snapshot from before it.
     *
     * Deliberately does not write [lastSnap]: this runs on a WebView thread and
     * the poll thread owns that field. It is a repaint, not a state change —
     * the authoritative frame is along in a fifth of a second either way.
     */
    internal fun repaint(boardOk: Boolean = true) {
        val base = lastSnap ?: return
        val steps = planSteps
        push(base.copy(
            boardOk = boardOk,
            session = session,
            workout = workout,
            dmk = dmk,
            // Live, like dmk and the session: an alarm must not wait for the
            // next good board frame to appear or to clear.
            runawayKph = guard.runawayKph,
            plan = planName,
            segments = steps.size,
            // Same rule accumulate() uses, so a repaint between two polls
            // cannot show a segment number from the walk before this one.
            segment = if (steps.isEmpty() || stepIndex < 0) 0 else stepIndex + 1,
            summaryLine = summaryLine,
            app = appState(),
            appLine = appLine(),
            targetSpeed = targetKph,
            targetIncline = targetGrade,
            elapsed = elapsedSec(),
            phaseLeft = phaseLeftSec(),
            pausedFor = pausedForSec(),
            phaseTotal = phaseTotalMs / 1000.0,
            ramping = rampReason,
        ).withTarget())
    }

    /** The run target's countdown, onto the frame the HUD draws. */
    private fun Snapshot.withTarget(): Snapshot {
        val t = runTarget
        if (t == null || targetReached) return this
        val now = System.currentTimeMillis()
        val sec = targetWorkSec()
        val m = targetWorkM()
        return copy(
            target = t.kind.id,
            targetLeft = t.left(sec, m, now),
            targetTotal = t.total(targetArmedAt),
            targetWaiting = t.kind != RunTarget.Kind.CLOCK && sec == null,
        )
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        lifeLog("new intent ${intent?.action} ${intent?.categories ?: ""}")
    }

    /**
     * The back key asks the page first (summary v3, 20 Dec 2026): with a
     * summary view open full screen, back closes that view and leaves the
     * summary under it. Only when the page has nothing of its own to close
     * does back do what it always did. The answer comes back asynchronously,
     * on this thread, as the JSON text "true" or "false".
     */
    @Deprecated("Activity.onBackPressed is deprecated from API 33; the console is API 24")
    override fun onBackPressed() {
        if (duplicate || !::web.isInitialized) {
            @Suppress("DEPRECATION") super.onBackPressed()
            return
        }
        web.evaluateJavascript("!!(window.strideBack && window.strideBack())") { handled ->
            @Suppress("DEPRECATION")
            if (handled != "true" && !isFinishing) super.onBackPressed()
        }
    }

    override fun onStop() {
        lifeLog("stop")
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        lifeLog("resume")
        if (duplicate) return
        inFront = true
        stepWarn.hide()
    }

    override fun onPause() {
        lifeLog("pause")
        if (!duplicate) inFront = false
        super.onPause()
    }

    override fun onDestroy() {
        lifeLog("destroy finishing=$isFinishing config=$isChangingConfigurations")
        // A duplicate opened nothing, and must not close what the live one
        // is using: the connection and receivers below are per instance, but
        // the board and the radio are not.
        if (duplicate) { super.onDestroy(); return }
        if (live === this) live = null
        stepWarn.hide()
        running = false
        ftms.stop()
        appLink?.stop()
        voice.close()
        mqtt.close()
        conn.close()
        try { unregisterReceiver(permissionReceiver) } catch (_: IllegalArgumentException) {}
        super.onDestroy()
    }
}
