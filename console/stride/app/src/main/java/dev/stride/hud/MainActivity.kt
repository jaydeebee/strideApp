package dev.stride.hud

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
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
        const val ACTION_USB_PERMISSION = "dev.stride.hud.USB_PERMISSION"
        const val POLL_MS = 200L

        /** Where treadmill fields may live, in the order they are tried. */
        val DEVICE_CANDIDATES = listOf(
            FitPro.Dev.TREADMILL, FitPro.Dev.INCLINE_TRAINER, FitPro.Dev.MAIN,
        )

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

    private val conn by lazy { FitProConnection(this) }
    private val mqtt = MqttPublisher()
    private val cfg by lazy { Settings(this) }
    /* The strap hunt is held off while an FTMS client is subscribed: this
       console's radio cannot scan as a central and hold a peripheral link at
       the same time. See HeartRate.seek. */
    private val strap by lazy {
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
    private val ftms by lazy { Ftms(this) }
    private val voice by lazy { CoachVoice(this) }
    private val coach = Coach()

    @Volatile private var running = false
    @Volatile private var deviceId: Byte = FitPro.Dev.TREADMILL
    @Volatile private var targetKph = 0.0
    @Volatile private var targetGrade = 0.0
    @Volatile private var fanState = 0
    @Volatile private var pendingWrite: Map<FitPro.Field, Double>? = null
    /** What to queue once a detour through WorkoutMode=Results has landed:
     *  the Idle it stands in for, plus anything that rode with it. */
    private var afterResults: Map<FitPro.Field, Double>? = null

    /** True while the board is refusing traffic pending VerifySecurity. The
     *  HUD shows this rather than sitting silently unable to act. */
    @Volatile private var boardLocked = false
    private var unlockAttempts = 0
    private var lastUnlockMs = 0L

    /** When the board last said anything at all — a refusal counts, silence
     *  does not. See [boardAwake] and the null branch of [pollLoop]. */
    @Volatile private var lastReplyMs = 0L
    @Volatile private var lastReacquireMs = 0L

    /** When somebody last asked for the machine to be woken, or 0 if nobody
     *  has since it was last awake. See [wakeState]. */
    @Volatile private var wakeAskedAt = 0L

    /** When we last wrote a target. Until this settles, our value outranks the
     *  board's echo of it — see the follow block in [pollLoop]. */
    private var lastWriteMs = 0L
    private var sinceFan = 0L
    private var fanStopping = false
    private var fanOffNags = 0

    /** Consecutive rejections of the same queued write, and the last snapshot
     *  that came off a good frame — what the HUD keeps showing while the board
     *  is refusing. */
    private var writeTries = 0
    @Volatile private var lastSnap: Snapshot? = null
    /** Null until the board has answered a fan read once. Stays null on a board
     *  that does not report fan state, and the HUD keeps its local value. */
    private var fanReadable: Boolean? = null

    /** Snap to a step grid, killing float drift like 6.500000000000001. */
    private fun quantise(v: Double, step: Double) = Math.round(v / step) * step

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
    private fun paceKph(kph: Double): Double =
        kph.coerceAtMost(maxKph).coerceAtLeast(minKph)

    /** The pace a walk opens at. */
    private fun startKph(): Double = paceKph(cfg.warmupKph())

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
    @Volatile private var pausedKph = 0.0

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
    @Volatile private var pausedInWarmup = false
    @Volatile private var pausedWarmupLeftMs = 0L
    @Volatile private var pausedWarmupTotalMs = 0L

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
    @Volatile private var rampReason = ""

    /** Deadline for a timed phase (warm-up / cool-down), on the elapsedRealtime clock. */
    @Volatile private var phaseEndsAt = 0L

    /**
     * How long the running timed phase was set to last, ms, or 0.
     *
     * The countdown alone cannot say how far through a phase you are, and the
     * HUD's progress bar was filling against a hardcoded two minutes — so a
     * five-minute cool-down sat at empty for three minutes and then raced. The
     * phase knows its own length; it just never told anyone.
     */
    @Volatile private var phaseTotalMs = 0L

    // --- session (ours, not the board's) ------------------------------------
    @Volatile private var session = Session.WELCOME
    @Volatile private var workout = "none"
    @Volatile private var dmk = false

    /**
     * Whose walk this is. Set from the welcome screen, defaulting to whoever
     * Settings names — which is nobody on a fresh install, so the screen asks.
     */
    @Volatile private var walker = ""

    /**
     * The current walker's maximum heart rate, or 0 if they have not given a
     * birthday. Cached rather than looked up per frame: reading it means
     * parsing the whole person list out of JSON in SharedPreferences, and the
     * poll loop builds a Snapshot five times a second. Refreshed wherever
     * [walker] is set, which is the only thing that can change the answer
     * mid-walk.
     */
    @Volatile private var walkerHrMax = 0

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
    @Volatile private var walkerZoneFloors: IntArray = IntArray(0)

    /**
     * The walker's own age and resting rate, cached for the same reason.
     *
     * Kept so the summary can offer a VO2 max without going back to
     * SharedPreferences at the moment the belt stops, and so a guest who was
     * asked for an age at the start of a quick-play walk gets zones for the
     * walk they are on — see [guestAge], which is where that age lives, since
     * a guest is by definition not in the person list.
     */
    @Volatile private var walkerAge = 0
    @Volatile private var walkerRhr = 0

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
    @Volatile private var walkerMaxHr = 0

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
    @Volatile private var guestAge = 0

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
    @Volatile private var guestAgeAssumed = false

    private fun refreshWalkerZones() {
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
    @Volatile private var planName = ""
    /**
     * The route being walked, if this is a route rather than a template.
     *
     * Held alongside `planSteps` rather than replacing it: the HUD's sparkline
     * and segment counter read the steps, so a route fills both — the steps for
     * anything that wants to draw the ground, and this for the thing that
     * decides which part of it you are standing on.
     */
    @Volatile private var route: Route? = null

    /**
     * Whether this walk is the route out and then home again.
     *
     * The out-and-back is resolved into [route] before the walk starts — twice
     * the segments, the second half reversed and inverted — so nothing that
     * drives the deck needs to know. The map does: the return leg has no
     * coordinates of its own, and the only way to place a dot on it is to know
     * that metre `2d - x` is standing where metre `x` was.
     */
    @Volatile private var routeLooped = false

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
    @Volatile private var planFinished = false

    /**
     * A casual run's Target, or null for a standard one — see [RunTarget].
     * Set by [Bridge.chooseTarget] straight after [Bridge.choose]; dropped by
     * [clearPlan] and by the other two ways of starting a walk.
     */
    @Volatile private var runTarget: RunTarget? = null
    /** Moving seconds and metres at the moment the warm-up ended. NaN until it
     *  has, which is how the target knows it is still warming up. */
    @Volatile private var targetBaseSec = Double.NaN
    @Volatile private var targetBaseM = Double.NaN
    /** Wall clock when the target was set, for a clock target's progress bar. */
    @Volatile private var targetArmedAt = 0L
    /** Met once and gone: RESUME out of the cool-down it started runs on open,
     *  the way it does past the end of a plan or a route. */
    @Volatile private var targetReached = false

    @Volatile private var planSteps: List<Plan.Step> = emptyList()
    @Volatile private var stepIndex = -1

    /**
     * A HIIT workout being run, or empty — see [Hiit] and [hiitTick].
     *
     * [planSteps] carries the same phases at the same times, so the segment
     * counter, the coach, the sparkline and [driveIncline] treat it as a
     * timetable like any other. This list adds what a template does not
     * have: a commanded belt speed per phase, and the group and round each
     * phase is in.
     */
    @Volatile private var hiitSteps: List<Hiit.Step> = emptyList()
    /** The phase has changed and its speed has not been written yet; held
     *  until no other write is queued, because the board takes one per poll. */
    @Volatile private var hiitSpeedDue = false

    /**
     * An open-ended route: walk until you decide to stop, and the ground goes
     * round again rather than being invented. The template becomes a circuit
     * one [OPEN_LOOP_MIN] lap long, and nothing ever ends the walk except the
     * person on it.
     */
    @Volatile private var planLoops = false
    @Volatile private var planLap = 1
    /** Plan time, wrapped into the current lap. Equals elapsed when not looping. */
    @Volatile private var planElapsed = 0.0

    /**
     * The pace Sam settled at during the opening segment. Every suggestion is
     * relative to this, so a plan adapts to the day instead of assuming a number
     * that was true whenever the template was written.
     */
    @Volatile private var baselineKph = 0.0

    /**
     * Cleared the moment he touches INCLINE, and only restored at the next
     * segment. A plan that argues with the person on the treadmill about the
     * hill they are standing on is a plan that feels possessed.
     */
    @Volatile private var inclineAuto = false
    private var lastInclineMoveAt = 0L

    /**
     * The zone the belt is steering towards, 1-5, or 0 for "not steering".
     *
     * The switch for the whole feature. Off is the default and off is what
     * every walk starts as — see [resetSession] — because a console that
     * remembered it was driving the belt last Tuesday and resumed doing so
     * under somebody who did not ask is the exact failure the safety
     * documents were rewritten to be honest about.
     */
    @Volatile private var zoneTarget = 0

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
    @Volatile private var zoneAuto = false

    /** The loop itself. Pure, unit-tested, and it owns the waits. */
    private val zoneControl = ZoneControl()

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
    @Volatile private var summaryLine = ""

    /** Its audio, held back until the summary is actually on screen. */
    @Volatile private var summaryUrl = ""
    @Volatile private var summarySpoken = false

    /** Last speed the *board* reported, as opposed to what we asked for. */
    @Volatile private var lastActualKph = 0.0
    /** The grade the board last reported, for enforceLevel. */
    @Volatile private var lastActualGrade = 0.0

    /**
     * How fast the belt is turning while no workout is running, from the
     * odometer. See [idleBeltSpeed] — this is what [enforceStopped] actually
     * runs on, because [lastActualKph] is zero on this board at every speed.
     */
    @Volatile private var idleBeltKph = 0.0
    /** Odometer anchor for [idleBeltSpeed]; negative means "not anchored yet". */
    private var idleOdoMetres = -1.0
    private var idleOdoAt = 0L

    /** How many times we have had to re-command a stop. Reset when it takes. */
    @Volatile private var stopNags = 0

    /**
     * The speed a runaway belt is turning at, for [Snapshot.runawayKph]. Zero
     * when there is no runaway.
     *
     * Held separately from [runawayPeakKph], which is the worst seen and is for
     * the incident record. This one is what the alarm on screen is reading, so
     * it has to be *now* rather than the high-water mark — a belt that has been
     * commanded down to a crawl should say so.
     */
    @Volatile private var runawayKph = 0.0

    /** Wall clock and uptime at which the current runaway was first seen. */
    private var runawayAtWall = 0L
    private var runawayAtUptime = 0L
    private var runawayPeakKph = 0.0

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
    private fun recordIncident(line: String) {
        try {
            val f = java.io.File(filesDir, "incidents.log")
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
    private fun watchSlip(s: Snapshot) {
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

    /** True while the deck is being walked back to level after a workout. */
    @Volatile private var levelling = false
    @Volatile private var levelNags = 0
    /** The grade at the last levelling nag, and how many nags it has held. */
    private var levelLastGrade = Double.NaN
    private var levelStalled = 0

    /** Wall time is unusable here — the console's clock is years out and may
     *  jump if NTP ever reaches it. elapsedRealtime() only ever moves forward. */
    @Volatile private var activeSince = 0L
    @Volatile private var accumulatedMs = 0L

    /** The board's counters are lifetime-ish, so a session is a delta from
     *  wherever they happened to be when START was pressed. */
    @Volatile private var armBaseline = false
    @Volatile private var baseDistance = 0.0
    @Volatile private var baseCalories = 0.0
    @Volatile private var sessionDistance = 0.0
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
    private val walkTrace = HrTrace()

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
    @Volatile private var runTotals: RunTotals? = null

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

    @Volatile private var maxKph = 19.0
    @Volatile private var minKph = 1.6
    @Volatile private var maxGrade = 12.0
    @Volatile private var minGrade = -3.0

    // Speed-probe bookkeeping — see probeSpeed().
    /** Last board mode we logged, so transitions are visible without spam. */
    @Volatile private var lastBoardMode: Int? = null

    /** Sticky safety-key alarm — see accumulate(). Cleared only by acknowledging. */
    @Volatile private var dmkLatched = false

    private var missingSpeedPolls = 0
    private var speedProbed = false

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

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            if (granted && device != null) start(device) else Log.w(TAG, "usb permission denied")
        }
    }

    /** Exposed to the page as `Stride`. Every call lands on a WebView thread. */
    inner class Bridge {

        /**
         * Welcome screen → straight into a warm-up, the way iFit did it:
         * choosing a workout *is* starting it, and the belt goes to the
         * warm-up pace rather than waiting for a separate START press.
         *
         * The belt moves as a direct result of this tap, so the welcome screen
         * says so.
         *
         * Took a `type` of "walk" or "run" until 2026-09-07. Nothing downstream
         * did anything with it but change a word, and the screen that asked for
         * it sold the choice on a speed ceiling no code enforced — see flow()
         * in stride-core.js. It is a workout.
         */
        @JavascriptInterface fun choose() {
            if (dmk) return
            workout = WORKOUT
            clearPlan()
            resetSession()
            // Straight to the warm-up pace, not a ramp towards it — see
            // [startKph]. The mode still travels on its own and ahead of the
            // speed: the board ignores a KPH write while the console is IDLE,
            // and the poll loop's split is what guarantees that order.
            beginWarmup()
            pendingWrite = mapOf(
                FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
                FitPro.Field.KPH to targetKph,
            )
            Log.i(TAG, "workout chosen — starting at ${"%.1f".format(targetKph)} km/h")
            repaint()
        }

        /**
         * A target for the casual run [choose] has just started — the page
         * calls the two back to back. [choose] clears any old target first,
         * so a run picked as "standard" never inherits the last one.
         *
         * @param kind   "time", "distance" or "clock"
         * @param value  seconds of moving time, metres, or the wall-clock end
         *               in epoch ms. The page converts mi/km and 12-hour time;
         *               Kotlin only ever sees seconds, metres and instants.
         */
        @JavascriptInterface fun chooseTarget(kind: String, value: Double) {
            if (dmk || workout != WORKOUT || route != null || planSteps.isNotEmpty()) return
            val now = System.currentTimeMillis()
            val t = RunTarget.parse(kind, value, now) ?: run {
                Log.w(TAG, "target: ignoring $kind=$value")
                return
            }
            runTarget = t
            targetArmedAt = now
            targetReached = false
            targetBaseSec = Double.NaN
            targetBaseM = Double.NaN
            // A warm-up already skipped by the time this lands (it cannot be,
            // the page calls straight after choose — but a direct ACTIVE start
            // must still count from somewhere).
            if (session == Session.ACTIVE) {
                targetBaseSec = elapsedSec()
                targetBaseM = sessionDistance
            }
            Log.i(TAG, "target: ${t.describe(cfg.metric())} set")
            repaint()
        }

        /**
         * Start a guided walk.
         *
         * Goes straight to ACTIVE rather than through the two-minute WARMUP
         * phase: every template opens with its own flat settle segment, and
         * having both would mean warming up twice. A route has no such segment
         * and does warm up — see [chooseRoute].
         *
         * The plan's stated duration is therefore the whole walk at this end,
         * closing segment included, which is what a duration selector implies.
         * Not at the other end: running the timetable out now eases down
         * through the cool-down rather than stopping dead, so the walk is
         * `cooldown_min` longer than the number on the selector. That is the
         * same arithmetic COOL DOWN has always added to a walk ended by hand,
         * and the closing segment is a settle rather than a cool-down — it
         * takes the hill off and leaves the pace where it was.
         */
        /**
         * @param minutes  the walk's length, or **0 for an open-ended route** —
         *                 a [OPEN_LOOP_MIN] circuit walked until STOP, with the
         *                 hills coming round again rather than running out.
         */
        @JavascriptInterface fun chooseGuided(templateId: String, minutes: Int) {
            if (dmk) return
            val template = Plan.byId(templateId) ?: run {
                Log.w(TAG, "no such template: $templateId")
                return
            }
            clearTarget()
            hiitSteps = emptyList()
            planLoops = minutes <= 0
            planLap = 1
            planElapsed = 0.0
            // Clamped against what this board actually reports, not what the
            // template hoped for.
            planSteps = Plan.resolve(template,
                if (planLoops) cfg.openLapMin() else minutes, minGrade, maxGrade)
            planName = template.name
            stepIndex = -1
            baselineKph = 0.0
            inclineAuto = true
            lastInclineMoveAt = 0L

            workout = WORKOUT
            planFinished = false
            resetSession()
            session = Session.ACTIVE
            activeSince = SystemClock.elapsedRealtime()
            phaseEndsAt = 0L
            phaseTotalMs = 0L
            targetKph = startKph()
            targetGrade = 0.0
            rampReason = ""
            pendingWrite = mapOf(
                FitPro.Field.GRADE to 0.0,
                FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
                FitPro.Field.KPH to targetKph,
            )
            Log.i(TAG, "guided walk: ${template.name}, " +
                    (if (planLoops) "open (${cfg.openLapMin()} min circuit)" else "$minutes min") +
                    ", ${planSteps.size} segments, grade clamped to $minGrade..$maxGrade")
            // The ground is fixed for the whole walk — one lap of it, if this is
            // a circuit — so it goes over once rather than riding along with
            // every frame.
            pushPlan()
            repaint()
        }

        /** Every HIIT workout on this console, presets first — see [Hiit.Store]. */
        @JavascriptInterface fun hiitList(): String = hiitStore.json()

        /**
         * Insert or replace a HIIT workout. Answers
         * `{ok, error, id, workouts}` so the editor can say why a save was
         * refused rather than losing what was typed.
         */
        @JavascriptInterface fun hiitSave(json: String): String {
            val r = try { Hiit.parse(JSONObject(json)) } catch (e: Exception) {
                Hiit.Result.Bad("not readable")
            }
            val out = JSONObject()
            when (r) {
                is Hiit.Result.Bad -> {
                    Log.w(TAG, "hiit: save refused — ${r.why}")
                    out.put("ok", false).put("error", r.why)
                }
                is Hiit.Result.Ok -> {
                    val saved = hiitStore.save(r.workout)
                    Log.i(TAG, "hiit: saved \"${saved.name}\" (${saved.id}), " +
                        "${saved.phases.size} phases, ${saved.totalSec} s")
                    out.put("ok", true).put("id", saved.id)
                }
            }
            return out.put("workouts", JSONArray(hiitStore.json())).toString()
        }

        /** Remove a workout for everybody. Presets refuse; see [hiitRestore]. */
        @JavascriptInterface fun hiitDelete(id: String): String {
            hiitStore.delete(id)
            Log.i(TAG, "hiit: deleted $id")
            return hiitStore.json()
        }

        /** Put a preset back as it shipped. */
        @JavascriptInterface fun hiitRestore(id: String): String {
            hiitStore.restore(id)
            Log.i(TAG, "hiit: restored $id to its default")
            return hiitStore.json()
        }

        /**
         * Start a HIIT workout.
         *
         * Straight to ACTIVE with no warm-up, and it ends at the summary with
         * no cool-down. Both are the owner's choice (6 Dec 2026): the run is
         * exactly the phases, and the presets carry their own warm-up and
         * cool-down phases.
         *
         * Zone targeting is off for the whole run, and [Bridge.setZoneTarget]
         * refuses. Intervals of 30 s to 2 min end long before the loop's first
         * answer (HEART_RATE_ZONES.md), and two things writing the belt speed
         * is one too many.
         */
        @JavascriptInterface fun chooseHiit(id: String) {
            if (dmk) return
            val w = hiitStore.byId(id) ?: run {
                Log.w(TAG, "hiit: no such workout: $id")
                return
            }
            val steps = Hiit.expand(w, minKph, maxKph, minGrade, maxGrade)
            if (steps.isEmpty()) return
            clearPlan()
            hiitSteps = steps
            hiitSpeedDue = false
            planSteps = steps.map { Plan.Step(it.startSec, it.endSec, it.grade, 0.0, it.label, "") }
            planName = w.name
            stepIndex = 0
            planElapsed = 0.0
            inclineAuto = true
            lastInclineMoveAt = 0L

            workout = WORKOUT
            planFinished = false
            resetSession()
            session = Session.ACTIVE
            activeSince = SystemClock.elapsedRealtime()
            phaseEndsAt = 0L
            phaseTotalMs = 0L
            targetKph = paceKph(steps[0].kph)
            targetGrade = 0.0
            rampReason = ""
            pendingWrite = mapOf(
                FitPro.Field.GRADE to 0.0,
                FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
                FitPro.Field.KPH to targetKph,
            )
            Log.i(TAG, "hiit: \"${w.name}\", ${steps.size} phases, " +
                "${"%.0f".format(steps.last().endSec)} s, starting at " +
                "${"%.1f".format(targetKph)} km/h; speed clamped to $minKph..$maxKph, " +
                "grade to $minGrade..$maxGrade")
            pushPlan()
            repaint()
        }

        /**
         * The routes cached on this console, for the picker.
         *
         * Read from disk at boot, so this answers whether or not there is a
         * network — which is the whole reason [Routes] writes a file.
         */
        @JavascriptInterface fun routes(): String = routes.json()

        /**
         * Go and read the route folder now.
         *
         * Returns immediately; the fetch is on its own thread and the picker
         * re-reads [routes] the next time it is opened. The settings screen
         * polls [routeSyncStatus] to say how it went.
         */
        @JavascriptInterface fun syncRoutes() {
            routeSync.refresh("routes: asked for on the settings screen")
        }

        /** What the last fetch did, in words, for the settings screen. */
        @JavascriptInterface fun routeSyncStatus(): String = JSONObject()
            .put("status", routeSync.status)
            .put("count", routes.count())
            .put("ready", cfg.routeFetchReady())
            .toString()

        /**
         * Start a walk on a recorded route.
         *
         * No `minutes`, unlike [chooseGuided], and that is deliberate rather
         * than an omission: a route has its own length. Cutting it to fit a
         * time slot means never reaching the summit, which is the reason for
         * walking it again.
         *
         * @param loop walk it out and then walk it home — see [Route.outAndBack].
         *             A property of *this* walk, chosen on the picker, not of
         *             the route: the same 30-minute one-way walk is the right
         *             length some mornings and half a walk on others.
         */
        @JavascriptInterface fun chooseRoute(id: String, loop: Boolean) {
            if (dmk) return
            val found = routes.byId(id) ?: run {
                Log.w(TAG, "no such route: $id")
                return
            }
            val r = if (loop) found.outAndBack() else found

            clearTarget()
            hiitSteps = emptyList()
            route = r
            routeLooped = loop
            planLoops = false
            planLap = 1
            planElapsed = 0.0
            // Steps carry the same ground so the HUD can draw it, expressed in
            // metres. Nothing reads them as seconds while a route is active —
            // routeTick owns the position — but the sparkline and the segment
            // counter both want the shape.
            planSteps = r.segments.map {
                Plan.Step(startSec = it.startM, endSec = it.endM,
                          incline = it.incline.coerceIn(minGrade, maxGrade),
                          paceDelta = 0.0, label = r.name, note = "")
            }
            planName = r.name
            stepIndex = -1
            baselineKph = 0.0
            inclineAuto = true
            lastInclineMoveAt = 0L

            workout = WORKOUT
            planFinished = false
            resetSession()
            // A route gets the warm-up a manual walk gets, and the same one:
            // same length, same pace, same SKIP, and [beginWorkout] asking the
            // same [Settings.carryWarmup] question at the end of it — see
            // [beginWarmup], which both callers share so the two cannot drift.
            //
            // Not the reasoning [chooseGuided] gives for skipping it. A
            // template opens with a flat settle segment of its own, so warming
            // up as well would be warming up twice; a route's first segment is
            // the actual ground at the trailhead, and on a real route that can
            // be the steepest part of the walk.
            //
            // The route itself starts from zero metres when the warm-up ends,
            // so it is walked in full rather than beginning wherever the
            // warm-up's metres had got to — again [beginWorkout].
            beginWarmup()
            targetGrade = 0.0
            pendingWrite = mapOf(
                FitPro.Field.GRADE to 0.0,
                FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
                FitPro.Field.KPH to targetKph,
            )
            Log.i(TAG, "route: ${r.name}, ${"%.2f".format(r.distanceM / 1000)} km, " +
                    "${"%.0f".format(r.climbM)} m climb, ${r.segments.size} segments" +
                    if (loop) " (looped)" else "")
            pushPlan()
            repaint()
        }

        /** Straight to the workout proper, keeping whatever pace is set. */
        @JavascriptInterface fun skipWarmup() {
            if (session != Session.WARMUP) return
            beginWorkout("warm-up skipped")
            repaint()
        }

        /** Cool-down is the last thing standing between here and the summary. */
        @JavascriptInterface fun skipCooldown() {
            if (session != Session.COOLDOWN) return
            requestFinish()
            repaint()
        }

        /** Belt to a halt, timer held. The board's own Pause is the legal exit
         *  from Running — writing Idle while running is silently ignored. */
        @JavascriptInterface fun pause() {
            if (Session.isMoving(session)) {
                accumulatedMs += SystemClock.elapsedRealtime() - activeSince
                // Before the phase is torn down, because it is the phase that
                // is being remembered — see holdWarmup.
                holdWarmup()
                session = Session.PAUSED
                phaseEndsAt = 0L
                phaseTotalMs = 0L
            }
            // Remember the pace so RESUME can go straight back to it. Taken
            // before the stop zeroes it.
            if (targetKph > 0.0) pausedKph = targetKph
            stopBelt("stop pressed")
            repaint()
        }

        /**
         * Pressing RESUME means "I want to keep going", so it goes back to the
         * pace you left — at once, not over the next several seconds.
         *
         * This used to climb at RAMP_KPH_PER_SEC from wherever the belt was.
         * The console is not the thing that eases a treadmill up: the board
         * runs its own motor ramp under whatever setpoint it is handed, and a
         * setpoint crawling towards a target while that ramp chases it is two
         * ramps for one press. Handing over the number lets the machine do
         * the easing once.
         */
        @JavascriptInterface fun resume() {
            if (dmk) return
            // A cool-down is now a phase you can change your mind out of, not
            // just a countdown to the summary — COOL DOWN is the button that
            // starts it, and the screen it puts up offers the way back. From a
            // cool-down the belt is still turning, so this is a ramp back up to
            // the pace rather than a start from a standstill; the branch below
            // already handles both.
            if (session != Session.PAUSED && session != Session.COOLDOWN) return
            val fromCooldown = session == Session.COOLDOWN
            // Changed their mind about finishing: the cool-down so far becomes
            // part of the workout, and the next one freezes afresh.
            if (fromCooldown) runTotals = null
            val now = SystemClock.elapsedRealtime()
            /*
             * Back into the warm-up, with what was left of it, if that is what
             * was interrupted — see [holdWarmup].
             *
             * Whichever phase this is coming out of. RESUME inside a cool-down
             * does mean "I have changed my mind about finishing", but what it
             * goes back to is only *the workout* if the workout had started;
             * from a cool-down that interrupted the warm-up there is nothing
             * yet to go back to, and dropping into ACTIVE there is what left a
             * route starting 13 m along with the warm-up charged to it.
             *
             * No guard on the session needed: this is only reached from PAUSED
             * or COOLDOWN, and `pausedInWarmup` is false unless a warm-up was
             * genuinely interrupted.
             */
            val toWarmup = pausedInWarmup
            val warmLeftMs = pausedWarmupLeftMs
            /*
             * Bank the time already served before restarting the clock.
             *
             * Out of a PAUSED there is nothing to bank — [pause] did it on the
             * way in, and the session has not been moving since. Out of a
             * COOLDOWN the clock never stopped, so `activeSince = now` alone
             * discards everything from the start of the walk to this press.
             *
             * Which it did. On 2026-09-12 a walk of 49 s — warm-up, COOL DOWN
             * at 15 s, RESUME at 18 s, ended at 49 s — was summarised as
             * "63 m in 31 s": the 31 s being the interval after the RESUME and
             * the 63 m being all of it, since the distance is a board counter
             * and was never in doubt. A summary at odds with itself, claiming a
             * 7.3 km/h average off a belt that never passed 4.8.
             */
            if (Session.isMoving(session)) accumulatedMs += now - activeSince
            session = if (toWarmup) Session.WARMUP else Session.ACTIVE
            activeSince = now
            phaseEndsAt = if (toWarmup) now + warmLeftMs else 0L
            phaseTotalMs = if (toWarmup) pausedWarmupTotalMs else 0L
            forgetHeldWarmup()
            rampReason = ""
            // A HIIT run goes back to the speed of the phase it is in, not to
            // whatever the belt was doing at the press: the interval decides.
            val phaseKph = if (!toWarmup) hiitSteps.getOrNull(stepIndex)?.kph else null
            if (phaseKph != null) { hiitSpeedDue = false; inclineAuto = true }
            targetKph = paceKph(phaseKph ?: if (pausedKph > 0.0) pausedKph else cfg.warmupKph())
            // Mode first, speed behind it — the board ignores a KPH write from
            // a console it does not think is running, and coming back from a
            // pause is exactly that case. The poll loop's split is what puts
            // them in that order.
            pendingWrite = mapOf(
                FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
                FitPro.Field.KPH to targetKph,
            )
            Log.i(TAG, "resuming at ${"%.1f".format(targetKph)} km/h" +
                    when {
                        toWarmup && fromCooldown ->
                            " (out of the cool-down and back into the warm-up, " +
                                    "${warmLeftMs / 1000}s left)"
                        toWarmup -> " (back into the warm-up, ${warmLeftMs / 1000}s left)"
                        fromCooldown -> " (out of the cool-down)"
                        else -> ""
                    })
            repaint()
        }

        /**
         * COOL DOWN, and then END on the screen it puts up.
         *
         * One button, two jobs, decided by where the walk already is. From a
         * walk in progress this *starts* the cool-down: the belt eases to
         * [Settings.cooldownKph] and the configured cool-down runs down to
         * zero, at which point [advancePhase] finishes through [requestFinish].
         * Pressed again from inside that cool-down it means "I have had enough
         * of this bit" and finishes immediately.
         *
         * That second case used to fall through to the code below and set
         * `session = COOLDOWN` all over again — so END on the cool-down screen
         * restarted the very countdown it was trying to skip, and the only way
         * out was to wait it out or press SKIP on a HUD hidden behind the
         * overlay.
         */
        @JavascriptInterface fun end() {
            if (session == Session.SUMMARY) return
            if (session == Session.COOLDOWN) {
                Log.i(TAG, "cool-down ended early")
                requestFinish()
                repaint()
                return
            }
            // Ending from a pause means the belt is already stopped. Running a
            // cool-down from there spins it back up to 2 km/h only to walk it
            // down again, which is disconcerting and faintly alarming — the
            // workout was over the moment STOP was pressed.
            if (session == Session.PAUSED) {
                Log.i(TAG, "ended from a pause — no cool-down, belt already stopped")
                // The plan is deliberately left standing: the summary is a
                // summary *of* it, and clearing it here is what used to put
                // "manual walk" at the top of a guided walk's recap. It goes on
                // the way out of the summary — see home().
                finishWorkout()
                repaint()
                return
            }
            // HIIT has no cool-down (owner, 6 Dec 2026): the workout's own
            // phases are the cool-down, and ending early means ending.
            if (hiitSteps.isNotEmpty()) {
                Log.i(TAG, "hiit: ended by hand")
                finishWorkout()
                repaint()
                return
            }
            beginCooldown("cool down pressed")
            repaint()
        }

        /**
         * Summary → welcome.
         *
         * The belt is commanded to a stop here as well as at the end of the
         * workout. It should already be stopped, and on 31 July it was not —
         * the console went back to the welcome screen with the belt still
         * running. `enforceStopped` is the thing that actually guarantees it;
         * this is the cheap second attempt at the moment the screen changes.
         */
        @JavascriptInterface fun home() {
            session = Session.WELCOME
            // The guest's age was for the walk that just ended. The next person
            // on the belt gets asked for their own.
            guestAge = 0
            guestAgeAssumed = false
            refreshWalkerZones()
            workout = "none"
            summaryLine = ""
            summaryUrl = ""
            summarySpoken = false
            clearPlan()
            resetSession()
            // The belt was stopped when the workout ended and the deck was
            // parked with it — see finishWorkout — so there is nothing to
            // chase here. This is the transition back to Idle, which is the
            // state the belt interlock expects the next walk to start from.
            //
            // No GRADE: an incline set by hand on the summary screen is a
            // choice about the next walk, and DONE is not the moment to throw
            // it away.
            targetKph = 0.0
            pendingWrite = mapOf(
                FitPro.Field.WORKOUT_MODE to FitPro.Mode.IDLE.toDouble(),
                FitPro.Field.KPH to 0.0,
            )
            repaint()
        }

        @JavascriptInterface fun speed(delta: Double) {
            if (!Session.isMoving(session) || dmk) return
            // A hand on the belt outranks the zone loop, permanently. Before
            // the clamping below, so that a press refused by the board's own
            // limits still counts as taking it back: the walker pressed, and
            // what they meant was "stop steering", not "add a tenth".
            zoneTakenByHand()
            var next = targetKph + delta
            // Below the machine's minimum there is no "slow", only stopped —
            // so stepping down out of the bottom of the range means stop, and
            // stepping up out of zero jumps straight to the minimum.
            next = if (next < minKph) { if (delta > 0) minKph else 0.0 } else next
            targetKph = next.coerceIn(0.0, maxKph)
            pendingWrite = mapOf(FitPro.Field.KPH to targetKph)
        }

        /**
         * Take the coach's suggested pace, by tapping it.
         *
         * The suggestion was previously read-only — "try 6.8 km/h" and then you
         * held the + button until you got there. Accepting an offer should be
         * one tap.
         *
         * Still a suggestion: this only runs because somebody touched it. The
         * plan never sets the belt speed on its own, which is the rule the
         * whole guided walk is built on.
         */
        @JavascriptInterface fun setSpeed(kph: Double) {
            if (!Session.isMoving(session) || dmk) return
            // Taking the coach's suggested pace is a hand on the belt too, and
            // it is the one that would otherwise be quietly undone twenty
            // seconds later by a loop that disagreed with the suggestion.
            zoneTakenByHand()
            targetKph = if (kph < minKph) 0.0 else kph.coerceIn(0.0, maxKph)
            pendingWrite = mapOf(FitPro.Field.KPH to targetKph)
            Log.i(TAG, "pace: took the suggestion, ${"%.1f".format(targetKph)} km/h")
        }

        /** Incline has no interlock — the board services it in any state. */
        @JavascriptInterface fun incline(delta: Double) {
            // Touching the hill takes it back from the plan until the next
            // segment. Same rule as speed abandoning its ramp: the person on the
            // treadmill outranks the schedule.
            if (inclineAuto) {
                inclineAuto = false
                Log.i(TAG, "guided: incline taken over by hand for this segment")
            }
            // A hand on the incline outranks the levelling nag, exactly as it
            // outranks the plan. Otherwise setting a slope from the summary
            // screen would be undone a fifth of a second later.
            if (levelling) {
                levelling = false
                Log.i(TAG, "levelling abandoned — incline set by hand")
            }
            targetGrade = (targetGrade + delta).coerceIn(minGrade, maxGrade)
            pendingWrite = mapOf(FitPro.Field.GRADE to targetGrade)
        }

        /**
         * Point the belt at a heart-rate zone, or switch the loop off.
         *
         * `0` is off and so is any zone outside 1..[HrZones.TOP]; the page is
         * not trusted to have validated its own buttons. Switching on also
         * hands the belt back, because choosing a zone *is* asking the console
         * to steer — a walker who picks zone 3 after overriding should not
         * have to press RESUME as well to make anything happen.
         *
         * Refused outright when the walker has no zone ladder. Without an age
         * or a measured maximum there are no boundaries, and the console does
         * not invent them — least of all with a motor attached. The page hides
         * the control in that state; this is the second lock on the same door.
         */
        @JavascriptInterface fun setZoneTarget(zone: Int) {
            if (hiitSteps.isNotEmpty()) {
                Log.i(TAG, "zone: refused — a HIIT workout sets its own speeds")
                return
            }
            if (walkerZoneFloors.isEmpty()) {
                Log.i(TAG, "zone: refused — this walker has no zones to steer to")
                return
            }
            val z = if (zone in 1..HrZones.TOP) zone else 0
            zoneTarget = z
            zoneAuto = z > 0
            zoneControl.reset(SystemClock.elapsedRealtime())
            Log.i(TAG, if (z > 0) "zone: targeting zone $z (${HrZones.ZONE_NAMES[z]})"
                       else "zone: targeting off")
        }

        /**
         * Hand the belt back to the loop after taking it by hand.
         *
         * Does nothing unless a zone is actually targeted, so the button is
         * inert rather than surprising if it is ever left on screen in a state
         * the page did not expect. [ZoneControl.reset] means the walker gets a
         * full dwell at the speed they chose before anything moves: pressing
         * RESUME is not felt through the belt.
         */
        @JavascriptInterface fun zoneResume() {
            if (zoneTarget < 1) return
            zoneAuto = true
            zoneControl.reset(SystemClock.elapsedRealtime())
            Log.i(TAG, "zone: belt handed back to the loop, target zone $zoneTarget")
        }

        /** Off → Low → Medium → High → Auto → Off */
        @JavascriptInterface fun fan() {
            fanState = (fanState + 1) % 5
            pendingWrite = mapOf(FitPro.Field.FAN_STATE to fanState.toDouble())
        }

        @JavascriptInterface fun setFan(level: Int) {
            fanState = level.coerceIn(0, 4)
            pendingWrite = mapOf(FitPro.Field.FAN_STATE to fanState.toDouble())
        }

        @JavascriptInterface fun setWalker(name: String) {
            walker = name
            // A named walker brings their own birthday, so anything a guest
            // typed before them is not theirs and must not survive the tap.
            guestAge = 0
            guestAgeAssumed = false
            refreshWalkerZones()
            Log.i(TAG, "walker: $name")
        }

        /**
         * An age for somebody who is not in the person list, good for this
         * walk only.
         *
         * A guest has nowhere to keep a birthday and should not be made to
         * create a profile to get zones, so the quick-play flow asks once, in
         * one tap-and-done prompt, and the answer lives in memory until the
         * walk ends. Nothing is written to Settings: tapping GUEST is not
         * agreeing to be remembered.
         *
         * Zero is a complete answer and not a failure: it leaves [walkerHrMax]
         * at 0, the page falls back to the average-and-peak summary that needs
         * nobody's age, and the walk starts either way.
         *
         * [assumed] is the SKIP path — nobody said, so the console proceeds on
         * [HrZones.ASSUMED_AGE] rather than blocking a walk over a form. It is
         * carried as a flag rather than folded into the number because
         * everything that draws a zone built on it has to be able to say so:
         * an assumed maximum is the one place this console knowingly shows a
         * figure nobody gave it, and the deal is that it never presents that
         * figure as though somebody had.
         *
         * Refused once the belt is moving. Zone boundaries that shift mid-walk
         * would retroactively re-file the seconds already counted against them,
         * and with the targeting loop running they would move the belt.
         */
        @JavascriptInterface fun setGuestAge(age: Int, assumed: Boolean): Boolean {
            if (Session.isMoving(session)) {
                Log.i(TAG, "guest age: refused, belt is moving")
                return false
            }
            guestAge = if (age in HrZones.AGE_RANGE) age else 0
            guestAgeAssumed = assumed && guestAge > 0
            refreshWalkerZones()
            Log.i(TAG, "guest age: " + when {
                guestAge == 0 -> "not given"
                guestAgeAssumed -> "$guestAge, assumed"
                else -> "$guestAge"
            })
            return true
        }

        /**
         * The walker's zones as the page needs them: the bpm each starts at,
         * the maximum, and whether Karvonen or percent-of-max drew them.
         *
         * `floors` is empty when there is no age, which is the page's signal to
         * draw the HUD without zone colouring at all rather than to colour
         * everything grey. See ZONES in stride-core.js for the other half.
         */
        @JavascriptInterface fun hrZones(): String = JSONObject()
            .put("floors", JSONArray().apply { walkerZoneFloors.forEach { put(it) } })
            .put("max", walkerHrMax)
            .put("age", walkerAge)
            .put("resting", walkerRhr)
            .put("karvonen", walkerRhr in HrZones.RHR_RANGE)
            // True when the maximum is one the walker measured rather than one
            // Tanaka guessed from their birthday. Not a caveat to display —
            // a measured maximum is the better number — but the settings
            // screen says which it is drawing, so it has to know.
            .put("maxMeasured", walkerMaxHr > 0)
            // True when the age was typed at the welcome screen rather than
            // stored, so the page can label the zones as an assumption.
            .put("guest", guestAge > 0 && cfg.person(walker) == null)
            // Zones built on an age nobody gave. Draw them, and say so.
            .put("assumed", guestAgeAssumed)
            .toString()

        /**
         * The walk's heart rate and pace so far, as points a graph can draw:
         * `{"bucket":5,"samples":[[elapsedSec, bpm, kph], ...]}`.
         *
         * Asked for rather than pushed. The [Snapshot] goes out five times a
         * second and the trace only gains a point every [HrTrace.bucketSec],
         * so sending it on the frame would make the largest thing crossing the
         * bridge the one thing that had not changed. The page pulls it once a
         * second instead.
         *
         * A `bpm` of 0 is a gap and not a beat — the strap was off or the
         * board's grip field was reading its usual nothing. Whatever draws
         * this has to break the line there rather than joining across it.
         *
         * `bucket` is how much walk each point covers. It starts at five
         * seconds and doubles as the walk outgrows the buffer, which is worth
         * knowing for anything that wants to say what it is showing.
         */
        @JavascriptInterface fun hrTrace(): String {
            val pts = JSONArray()
            for (s in walkTrace.samples()) {
                pts.put(JSONArray().apply {
                    put(Math.round(s.at * 10.0) / 10.0)
                    put(s.bpm)
                    put(Math.round(s.kph * 10.0) / 10.0)
                })
            }
            return JSONObject()
                .put("bucket", walkTrace.bucketSec)
                .put("samples", pts)
                .toString()
        }

        /** "I've put the key back." If it is still out, the next poll re-raises. */
        @JavascriptInterface fun ackDmk() {
            dmkLatched = false
            dmk = false
            repaint()
        }

        /**
         * Dismiss the coach: shut it up mid-sentence and drop anything still in
         * flight. Silencing the speaker is the point of the tap — clearing the
         * words while the audio played on would be the worst of both.
         */
        @JavascriptInterface fun hushCoach() {
            voice.stop()
            coach.hush()
        }

        /**
         * Switch to another interface.
         *
         * Reloads the WebView rather than swapping the DOM about. Simpler, and a
         * 2 GB device would much rather parse one document than hold five. The
         * session survives it untouched — Kotlin owns all of that and repaints
         * the new page at the next poll, 200 ms later — and [onPageFinished]
         * re-sends the plan, which is the one thing that goes over only once.
         *
         * Refused while the belt is moving. The reload takes a beat, and during
         * that beat there is no STOP button on a running treadmill.
         */
        @JavascriptInterface fun setUi(name: String) = switchUi(name)

        @JavascriptInterface fun currentUi(): String = chosenUi()

        /** Only the ones actually in this build, so the settings screen cannot
         *  offer a blank page. */
        @JavascriptInterface fun availableUis(): String =
            org.json.JSONArray(available()).toString()

        // --- settings -------------------------------------------------------
        //
        // The settings screen is one shared document (assets/ui/stride-settings.js)
        // rendered into whichever interface is up, so all of this is read and
        // written through here rather than through five copies of it.

        @JavascriptInterface fun settingsJson(): String = cfg.json().toString()

        /**
         * Who Home Assistant knows about, minus anyone already added here.
         *
         * Filtered on the console rather than in the settings screen so the
         * "already added" test uses the same `haPerson` link the rest of the
         * app does, instead of matching names in JavaScript.
         */
        @JavascriptInterface fun haPeople(): String {
            val linked = cfg.people().map { it.haPerson }.filter { it.isNotEmpty() }.toSet()
            val taken = cfg.people().map { it.name.lowercase() }.toSet()
            val out = JSONArray()
            try {
                val arr = JSONArray(haPersons)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    if (o.optString("entity_id") in linked) continue
                    if (o.optString("first").lowercase() in taken) continue
                    out.put(o)
                }
            } catch (e: Exception) {
                Log.w(TAG, "persons: cannot parse (${e.message})")
            }
            return out.toString()
        }

        /** Everything arrives as a string; [Settings.set] types it by key. */
        @JavascriptInterface fun saveSetting(key: String, value: String) {
            cfg.set(key, value)
            Log.i(TAG, "settings: $key = ${if (key == Settings.MQTT_PASS) "***" else value}")
            applySetting(key)
        }

        @JavascriptInterface fun addPerson(name: String): String {
            cfg.addPerson(name)?.let { Log.i(TAG, "settings: added ${it.name} (${it.id})") }
            return cfg.json().toString()
        }

        /** Add somebody from Home Assistant, linked rather than merely named. */
        @JavascriptInterface fun addHaPerson(entityId: String, first: String): String {
            cfg.addPerson(first, entityId)?.let {
                Log.i(TAG, "settings: added ${it.name} linked to $entityId")
            }
            return cfg.json().toString()
        }

        @JavascriptInterface fun removePerson(name: String): String {
            cfg.savePeople(cfg.people().filterNot { it.name == name })
            // Whoever is mid-walk keeps walking; only the list changed.
            Log.i(TAG, "settings: removed $name")
            return cfg.json().toString()
        }

        @JavascriptInterface fun setPersonFlag(name: String, flag: String, on: Boolean): String {
            cfg.savePeople(cfg.people().map {
                if (it.name != name) it
                else if (flag == "coached") it.copy(coached = on) else it.copy(publish = on)
            })
            return cfg.json().toString()
        }

        /**
         * Set or clear somebody's birthday, as `yyyy-MM-dd`.
         *
         * Anything that is not a date the console can read clears it back to
         * "has not said", which is a supported state and not an error. An
         * empty string is the settings screen's way of saying exactly that, so
         * it takes the same path rather than being rejected.
         *
         * Validated here as well as in the page. The page is the only caller
         * today, but a bridge method is reachable from anything running in the
         * WebView, and a birthday in 2387 would hand the zone loop a negative
         * heart-rate reserve.
         *
         * See Settings.Person.birthday.
         */
        @JavascriptInterface fun setPersonBirthday(name: String, birthday: String): String {
            val clean = if (HrZones.ageOn(birthday) in HrZones.AGE_RANGE) birthday else ""
            cfg.savePeople(cfg.people().map {
                if (it.name == name) it.copy(birthday = clean) else it
            })
            // The walker may be the person just edited, and the zones both the
            // coach and the targeting loop use come off a cached copy.
            refreshWalkerZones()
            Log.i(TAG, "settings: birthday for $name -> " +
                if (clean.isNotEmpty()) "$clean (age ${HrZones.ageOn(clean)})" else "not given")
            return cfg.json().toString()
        }

        /**
         * Set or clear somebody's resting heart rate.
         *
         * Zero, or anything outside what a resting rate plausibly is, clears
         * it — the walker then gets percent-of-max zones instead of Karvonen
         * ones, which is a working console and not a degraded one. See
         * HrZones.RHR_RANGE for why a bad resting rate is worse than none.
         */
        @JavascriptInterface fun setPersonRhr(name: String, rhr: Int): String {
            val clean = if (rhr in HrZones.RHR_RANGE) rhr else 0
            cfg.savePeople(cfg.people().map {
                if (it.name == name) it.copy(restingHr = clean) else it
            })
            refreshWalkerZones()
            Log.i(TAG, "settings: resting hr for $name -> " +
                if (clean > 0) "$clean bpm" else "not given")
            return cfg.json().toString()
        }

        /**
         * Set or clear somebody's own maximum heart rate.
         *
         * Zero, or anything outside what a maximum plausibly is, goes back to
         * the formula — see HrZones.MAX_RANGE. That is not a degraded console,
         * it is the ordinary one: Tanaka is what everybody starts on.
         *
         * Refused once the belt is moving, for the same reason setGuestAge is.
         * Under Karvonen every boundary is a share of `max − resting`, so this
         * moves all five at once, and the seconds already counted against them
         * would be retroactively re-filed — with the Phase 3 loop running it
         * would move the belt as well.
         */
        @JavascriptInterface fun setPersonMaxHr(name: String, bpm: Int): String {
            if (Session.isMoving(session)) {
                Log.i(TAG, "settings: max hr refused, belt is moving")
                return cfg.json().toString()
            }
            val clean = if (bpm in HrZones.MAX_RANGE) bpm else 0
            cfg.savePeople(cfg.people().map {
                if (it.name == name) it.copy(maxHr = clean) else it
            })
            refreshWalkerZones()
            Log.i(TAG, "settings: max hr for $name -> " +
                if (clean > 0) "$clean bpm, measured" else "formula")
            return cfg.json().toString()
        }

        /**
         * Set the fastest the zone loop may take somebody's belt, km/h; 0 or
         * anything under the board's minimum clears it.
         *
         * Refused once the belt is moving, like [setPersonMaxHr]: a ceiling
         * that changed under a walk the loop is steering would move the
         * goalposts mid-climb. Kept within the board's range, because a
         * ceiling above what the machine can do means nothing.
         */
        @JavascriptInterface fun setPersonMaxAutoKph(name: String, kph: Double): String {
            if (Session.isMoving(session)) {
                Log.i(TAG, "settings: max auto speed refused, belt is moving")
                return cfg.json().toString()
            }
            val clean = if (kph.isNaN() || kph < minKph) 0.0
                        else Math.round(kph.coerceAtMost(maxKph) * 10.0) / 10.0
            cfg.savePeople(cfg.people().map {
                if (it.name == name) it.copy(maxAutoKph = clean) else it
            })
            refreshWalkerZones()
            Log.i(TAG, "settings: max auto speed for $name -> " +
                if (clean > 0.0) "${"%.1f".format(clean)} km/h" else "the board's maximum")
            return cfg.json().toString()
        }

        /**
         * Forget what the console has learned about somebody's heart.
         *
         * Refused once the belt is moving, like [setPersonMaxHr]: the walk in
         * progress was built on the stored model and will merge into it at the
         * end, and a model that vanished from under it mid-walk would come
         * back at the summary as if nothing had been asked.
         */
        @JavascriptInterface fun resetPersonHrModel(name: String): String {
            if (Session.isMoving(session)) {
                Log.i(TAG, "settings: heart model reset refused, belt is moving")
                return cfg.json().toString()
            }
            cfg.person(name)?.let {
                cfg.setHrModel(it.id, null)
                Log.i(TAG, "settings: heart model for $name reset to the textbook prior")
            }
            return cfg.json().toString()
        }

        // --- heart rate strap ---
        @JavascriptInterface fun hrScan() {
            // Asking is asynchronous: the dialog is still on screen when this
            // returns. Scanning through it is the documented way to get an
            // empty list that looks exactly like "no straps here", so the scan
            // waits for the answer — see onRequestPermissionsResult.
            if (ensureScanPermission()) strap.scan()
        }

        @JavascriptInterface fun hrFound(): String = JSONArray().apply {
            strap.found().forEach {
                put(JSONObject().put("address", it.address)
                    .put("name", it.name).put("rssi", it.rssi))
            }
        }.toString()

        /**
         * Remember one more monitor and go and look for it.
         *
         * Adds rather than replaces: two people walk on this machine, and with
         * one slot the second has to delete the first's monitor to pair their
         * own. Nothing records whose is whose — only one of them is worn at a
         * time, so the console hunts for all of them and takes whichever is
         * advertising.
         */
        @JavascriptInterface fun hrPair(address: String, name: String) {
            strap.stopScan()
            cfg.addStrap(address, name)
            Log.i(TAG, "hr: pairing with $name — " +
                    "${cfg.knownStraps().size} monitor(s) known")
            applyStrap()
        }

        /** Forget one monitor, leaving everybody else's alone. */
        @JavascriptInterface fun hrForget(address: String, name: String) {
            cfg.forgetStrap(address, name)
            Log.i(TAG, "hr: forgot ${name.ifBlank { address }} — " +
                    "${cfg.knownStraps().size} left")
            // Reconnect against what is left rather than simply dropping the
            // link: forgetting hers while he is mid-walk should leave his
            // pulse alone, and the one being forgotten may not be the one
            // currently connected.
            strap.disconnect()
            applyStrap()
        }

        @JavascriptInterface fun hrStatus(): String = JSONObject()
            .put("available", strap.available)
            .put("scanning", strap.scanning)
            .put("connected", strap.connected)
            .put("bpm", strap.bpm())
            .put("battery", strap.battery)
            // Every monitor known, and which one is live. The screen lists them
            // all so that forgetting is per monitor rather than all-or-nothing.
            .put("straps", JSONArray().apply {
                cfg.knownStraps().forEach {
                    put(JSONObject()
                        .put("address", it.addr)
                        .put("name", it.name)
                        .put("live", strap.connected && strap.currentName == it.name))
                }
            })
            .put("name", cfg.hrName())
            .put("address", cfg.hrAddr())
            .toString()

        /**
         * Connect with whatever is currently saved and say what happened.
         *
         * Runs off the UI thread — Paho's connect blocks for up to the
         * connection timeout, and five seconds of frozen console is not a
         * diagnostic. The screen polls [mqttStatus] for the answer.
         */
        /**
         * What the map has taken off the console's disk.
         *
         * Bytes and a count; the settings screen chooses the units. It used to
         * send megabytes, computed as `bytes / 1024 / 1024` on a Long, which
         * reported a real cache of 336 KB as "0 MB" — the arithmetic was right
         * and the unit was wrong.
         */
        @JavascriptInterface fun tileCache(): String {
            val (count, bytes) = tiles.cacheUsage()
            return JSONObject()
                .put("tiles", count)
                .put("bytes", bytes)
                .put("cap_mb", cfg.mapCacheMb())
                .toString()
        }

        /** Throws the cached tiles away. Costs the next walk a re-fetch. */
        @JavascriptInterface fun clearTileCache() {
            tiles.clearCache()
            Log.i(TAG, "tile cache cleared")
        }

        @JavascriptInterface fun mqttTest() {
            Thread {
                applyMqttSettings()
                Log.i(TAG, "settings: mqtt test — ${if (mqtt.connected) "connected" else "failed"}")
            }.start()
        }

        @JavascriptInterface fun mqttStatus(): String = JSONObject()
            .put("enabled", cfg.haEnabled())
            .put("connected", mqtt.connected)
            .put("broker", cfg.mqttHost())
            .toString()

        /** What the board says it can do. Reported, never set — see Settings. */
        @JavascriptInterface fun boardLimits(): String = JSONObject()
            .put("minGrade", minGrade).put("maxGrade", maxGrade)
            .put("minKph", minKph).put("maxKph", maxKph)
            .toString()

        @JavascriptInterface fun about(): String = JSONObject()
            .put("version", BuildConfig.VERSION_NAME)
            .put("build", BuildConfig.VERSION_CODE)
            .put("board", "FitPro · device 0x%02x".format(deviceId))
            .put("android", android.os.Build.VERSION.RELEASE)
            .toString()

        @JavascriptInterface fun resetSettings(): String {
            cfg.resetSettings()
            applySetting("")
            Log.i(TAG, "settings: reset to defaults")
            return cfg.json().toString()
        }

        /** Screen sleep. The panel is the only light in the room at 6am. */
        @JavascriptInterface fun dim(on: Boolean) {
            runOnUiThread {
                window.attributes = window.attributes.apply {
                    screenBrightness = if (on) 0.02f else
                        WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }
        }

        /**
         * "awake" | "asleep" | "waking" | "unreachable".
         *
         * The sleep screen asks this on the tap that woke it, and keeps asking
         * while a wake is in flight. "awake" is the ordinary answer and means
         * the tap was the whole gesture — the question is only put when there
         * is something to ask about.
         */
        @JavascriptInterface fun wakeState(): String = this@MainActivity.wakeState()

        /** The second, deliberate half of the tap. See [wakeBoard]. */
        @JavascriptInterface fun wakeBoard() = this@MainActivity.wakeBoard()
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
    private fun applyMqttSettings() {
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
    private fun applySetting(key: String) {
        when (key) {
            Settings.HA_ENABLED, Settings.MQTT_HOST, Settings.MQTT_PORT,
            Settings.MQTT_USER, Settings.MQTT_PASS, Settings.MQTT_TLS,
            Settings.MQTT_PREFIX -> Thread { applyMqttSettings() }.start()

            Settings.BRIGHTNESS -> applyBrightness()

            Settings.HR_SOURCE, Settings.HR_ADDR -> applyStrap()

            // A reset changes everything at once.
            "" -> {
                Thread { applyMqttSettings() }.start()
                applyBrightness()
                applyStrap()
            }
        }
    }

    private fun applyBrightness() = runOnUiThread {
        window.attributes = window.attributes.apply { screenBrightness = cfg.brightness() }
    }

    /** Hold a connection only when a strap could actually be used. */
    private fun applyStrap() {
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
    private fun ensureScanPermission(): Boolean {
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
    private fun available(): List<String> {
        val present = try {
            assets.list("ui")?.toSet() ?: emptySet()
        } catch (e: java.io.IOException) {
            Log.w(TAG, "ui: cannot list assets/ui (${e.message})")
            emptySet<String>()
        }
        return if (present.contains(UI_DOC)) UIS else emptyList()
    }

    /** Whatever was chosen last, if it still exists in this build. */
    private fun chosenUi(): String {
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
    private fun switchUi(name: String) {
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
        runOnUiThread { web.loadUrl(uiUrl) }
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
    private val routes by lazy { Routes(this) }

    /** HIIT workouts, console-wide: everybody's, in `hiit.json` beside the routes. */
    private val hiitStore by lazy { Hiit.Store(java.io.File(filesDir, "hiit.json")) }

    /**
     * Reads the route folder off Home Assistant and converts it here.
     *
     * The deck limits go in as a lambda rather than a pair because this is
     * constructed before the board has said what they are — see [RouteSync].
     */
    private val routeSync by lazy { RouteSync(cfg, routes) { Pair(minGrade, maxGrade) } }

    /** Answers the map's tile requests. Idle unless a route view asks. */
    private val tiles by lazy { Tiles(this, cfg) }

    /** Every walk this console has recorded — see History. */
    private val history by lazy { History(this) }

    /** The session's average pulse so far, or 0 if nothing ever read. */
    private fun avgPulseNow(): Int =
        if (pulseSamples > 0) (pulseSum / pulseSamples).toInt() else 0

    @Volatile private var haPersons: String = "[]"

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
    private fun stopBelt(why: String) {
        targetKph = 0.0
        rampReason = ""
        pendingWrite = mapOf(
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
    private fun requestFinish() = finishWorkout()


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
    private fun beltStillKph(): Double = maxOf(lastActualKph, idleBeltKph)

    private fun enforceStopped(actualKph: Double): Map<FitPro.Field, Double>? {
        if (Session.isMoving(session)) return null
        if (actualKph < STOPPED_KPH) return null
        stopNags++
        runawayKph = actualKph
        runawayPeakKph = maxOf(runawayPeakKph, actualKph)
        if (stopNags == 1) {
            runawayAtWall = System.currentTimeMillis()
            runawayAtUptime = SystemClock.elapsedRealtime()
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(runawayAtWall))
            recordIncident("BELT RUNNING UNATTENDED at ${"%.1f".format(actualKph)} km/h " +
                    "(session=${Session.name(session)}, boardMode=$lastBoardMode) " +
                    "— commanding stop")
            mqtt.publishRunaway(true, actualKph, stamp, 0L)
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
        if (stopNags < CRAWL_AFTER_NAGS || minKph <= 0.0) 0.0 else minKph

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
    private fun enforceLevel(actualGrade: Double): Map<FitPro.Field, Double>? {
        if (!levelling) return null
        /* Abandoned when a walk proper is running, because then the grade
         * belongs to the plan or to whoever is pressing the incline keys.
         * **Not** during the cool-down: that is where levelling is now asked
         * for, and testing `isMoving` here cancelled it on the very next poll
         * after `end()` set it. */
        if (session == Session.WARMUP || session == Session.ACTIVE) {
            levelling = false
            return null
        }
        if (Math.abs(actualGrade) <= LEVEL_GRADE) { levelling = false; return null }
        /* A deck that has stopped moving short of level will not be argued
         * there. The X22i, paused, parked at 0.5% and was told "level" at 5 Hz
         * for minutes; since this outranks queued writes, the walk's
         * Results -> Idle sat behind it the whole time. */
        if (actualGrade == levelLastGrade) levelStalled++ else levelStalled = 0
        levelLastGrade = actualGrade
        if (levelStalled >= LEVEL_STALL_POLLS) {
            Log.w(TAG, "deck stuck at ${"%.1f".format(actualGrade)}% after " +
                    "$levelNags nag(s) — giving up on levelling")
            levelling = false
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
    private fun enforceFanOff(): Map<FitPro.Field, Double>? {
        if (!fanStopping) return null
        if (Session.isMoving(session)) { fanStopping = false; return null }
        // Confirmed off by the board, where the board will say.
        if (fanReadable == true && fanState == 0) {
            fanStopping = false
            Log.i(TAG, "fan: confirmed off")
            return null
        }
        fanOffNags++
        if (fanOffNags > FAN_OFF_NAGS) {
            fanStopping = false
            // Not readable means not confirmable — say so rather than claim it.
            if (fanReadable == true) Log.w(TAG, "fan: still on after $fanOffNags attempts")
            else Log.i(TAG, "fan: off commanded (board does not report fan state)")
            return null
        }
        fanState = 0
        return mapOf(FitPro.Field.FAN_STATE to 0.0)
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
        val est = Vo2Estimate.estimate(walkTrace.samples(), run.elapsed,
            walkerRhr, walkerHrMax, m.tauUp, m.theta)
        Log.i(TAG, if (est != null)
            "vo2: estimate ${"%.1f".format(est.vo2max)} from ${"%.0f".format(est.seconds)} s " +
                "(rest $walkerRhr, max $walkerHrMax, tau ${"%.0f".format(m.tauUp)})"
            else "vo2: no estimate (rest $walkerRhr, max $walkerHrMax)")
        return if (est != null) run.copy(vo2max = est.vo2max) else run
    }

    private fun finishWorkout() {
        // Taken before the clock is banked below: elapsedSec() and avgPace()
        // add the live stretch while the session is still moving, so reading
        // them after the bank would count that stretch twice. Pinned into
        // runTotals so every summary frame shows the same figures.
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
        ))
        publishLastRun(run, whole)
        if (earned.isNotEmpty()) Log.i(TAG, "achievements: ${earned.joinToString("; ")}")
        // Park the deck and the fan, then put the stop in front of them.
        // parkDeckAndFan queues the grade; stopBelt replaces that queue, which
        // is fine and deliberate — `levelling` is set, so enforceLevel commands
        // the deck every poll until the board agrees, and the belt must not
        // wait behind a deck that moves one percent every three seconds.
        parkDeckAndFan()
        stopBelt("workout ended")
    }

    /**
     * Put the deck back to level and the fan off, and keep asking until the
     * board agrees on both — [enforceLevel] and [enforceFanOff] do the asking.
     *
     * Split out of [finishWorkout] because it does not always run there: a
     * workout can end while the belt is still winding down, and everything in
     * here has to wait until it has stopped.
     */
    private fun parkDeckAndFan() {
        targetGrade = 0.0
        pendingWrite = mapOf(FitPro.Field.GRADE to 0.0)
        levelling = true
        levelNags = 0
        levelStalled = 0
        levelLastGrade = Double.NaN
        // The fan goes off with everything else. It was running on after the
        // walk ended because nothing here ever told it to stop.
        fanStopping = true
        fanOffNags = 0
    }

    /** The segment after [idx], wrapping on a circuit and null at the end. */
    private fun nextStep(idx: Int): Plan.Step? {
        val steps = planSteps
        if (steps.isEmpty() || idx < 0) return null
        if (idx + 1 < steps.size) return steps[idx + 1]
        return if (planLoops) steps.firstOrNull() else null
    }

    private fun clearTarget() {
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

    private fun clearPlan() {
        clearTarget()
        route = null
        routeLooped = false
        planFinished = false
        planName = ""
        planSteps = emptyList()
        hiitSteps = emptyList()
        hiitSpeedDue = false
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
        driveIncline(r.inclineAt(metres))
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
    private fun hiitTick(elapsed: Double) {
        val steps = hiitSteps
        if (steps.isEmpty()) return
        val total = steps.last().endSec
        planElapsed = elapsed.coerceAtMost(total)
        val idx = Hiit.indexAt(steps, elapsed)
        if (idx < 0) {
            if (!planFinished) {
                planFinished = true
                Log.i(TAG, "hiit: workout complete")
                finishWorkout()
            }
            return
        }
        if (idx != stepIndex) {
            stepIndex = idx
            inclineAuto = true
            hiitSpeedDue = true
            val st = steps[idx]
            Log.i(TAG, "hiit: phase ${idx + 1}/${steps.size} — ${st.label}" +
                (if (st.rounds > 0) " (${st.groupName}, round ${st.round}/${st.rounds})" else "") +
                ", ${"%.1f".format(st.kph)} km/h at ${"%.1f".format(st.grade)}%")
        }
        val step = steps[stepIndex]
        if (hiitSpeedDue && pendingWrite == null && !dmk) {
            hiitSpeedDue = false
            targetKph = paceKph(step.kph)
            pendingWrite = mapOf(FitPro.Field.KPH to targetKph)
            return
        }
        driveIncline(step.grade)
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
            zoneFlatKph = HillPace.flat(targetKph, targetGrade, gain.kRun, gain.kgsRun)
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
        val belt = paceKph(HillPace.belt(zoneFlatKph, targetGrade, gain.kRun, gain.kgsRun, ceiling))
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
    private fun zoneTakenByHand(how: String = "") {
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
                if (hiitSteps.isNotEmpty()) Log.i(TAG, "zone: model end of walk, HIIT — not merged")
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
            !dmk && kph > 0.0 && hiitSteps.isEmpty()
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
            HrPredictor.predictedEq(model.fit(), model.recentHr(), targetKph, targetGrade) else 0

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
    private fun beginWarmup() {
        session = Session.WARMUP
        activeSince = SystemClock.elapsedRealtime()
        phaseEndsAt = activeSince + cfg.warmupMs()
        phaseTotalMs = cfg.warmupMs()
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
    private fun holdWarmup() {
        if (session == Session.WARMUP) {
            pausedInWarmup = true
            pausedWarmupLeftMs =
                (phaseEndsAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            pausedWarmupTotalMs = phaseTotalMs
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
    /** The pace of the last poll the walk was moving at, for [followConsoleKeys]. */
    private var movingKph = 0.0

    /**
     * Follow the treadmill's own STOP and START keys.
     *
     * They act on the board directly, like its speed and incline keys: on the
     * X22i (2026-12-13) STOP took the board Running -> Pause and START took it
     * Pause -> Running at 1.6 km/h, with no write of ours. The walk carried on
     * as if moving, clock and averages running over a stopped belt.
     *
     * So a pause the board went into by itself is a pause of the walk, kept
     * the way [Bridge.pause] keeps one, and the pace is remembered for an
     * on-screen RESUME. Our own pauses never get here: [Bridge.pause] and
     * [finishWorkout] leave the walk before their Pause is written. A START
     * on the console resumes the walk at whatever speed the board chose; no
     * write, the board already has the belt. Not with the safety-key banner
     * up, for the same reason [Bridge.resume] refuses then.
     */
    private fun followConsoleKeys(prev: Int?, now: Int?, keyOut: Boolean) {
        if (Session.isMoving(session) && targetKph > 0.0) movingKph = targetKph
        if (now == null || now == prev || keyOut) return
        if (prev == FitPro.Mode.RUNNING && now == FitPro.Mode.PAUSE &&
            Session.isMoving(session)) {
            accumulatedMs += SystemClock.elapsedRealtime() - activeSince
            holdWarmup()
            session = Session.PAUSED
            phaseEndsAt = 0L
            phaseTotalMs = 0L
            pausedKph = movingKph
            targetKph = 0.0
            rampReason = ""
            Log.i(TAG, "board paused from the treadmill's STOP key — pausing the walk " +
                    "(pace ${"%.1f".format(pausedKph)} km/h kept for RESUME)")
        } else if (prev == FitPro.Mode.PAUSE && now == FitPro.Mode.RUNNING &&
                   session == Session.PAUSED) {
            if (dmk) {
                Log.w(TAG, "board started from the treadmill's START key with the " +
                        "safety-key banner up — not resuming the walk")
                return
            }
            val nowMs = SystemClock.elapsedRealtime()
            val toWarmup = pausedInWarmup
            session = if (toWarmup) Session.WARMUP else Session.ACTIVE
            activeSince = nowMs
            phaseEndsAt = if (toWarmup) nowMs + pausedWarmupLeftMs else 0L
            phaseTotalMs = if (toWarmup) pausedWarmupTotalMs else 0L
            forgetHeldWarmup()
            rampReason = ""
            Log.i(TAG, "board started from the treadmill's START key — resuming the walk" +
                    if (toWarmup) " (back into the warm-up)" else "")
        }
    }

    private fun forgetHeldWarmup() {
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
    private fun beginCooldown(why: String) {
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
        // Frozen before anything below changes the session or restarts the
        // clock: out of a pause elapsedSec() is still the held figure. Kept if
        // already set — a second COOL DOWN path must not move the line.
        if (runTotals == null) runTotals = liveTotals()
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
        levelNags = 0
        levelStalled = 0
        levelLastGrade = Double.NaN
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
    private fun beginWorkout(how: String) {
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
            Session.COOLDOWN -> requestFinish()
        }
    }

    private fun phaseLeftSec(): Double {
        if (phaseEndsAt == 0L) return 0.0
        return ((phaseEndsAt - SystemClock.elapsedRealtime()) / 1000.0).coerceAtLeast(0.0)
    }

    private fun resetSession() {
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

    private fun elapsedSec(): Double {
        val live = if (Session.isMoving(session))
            SystemClock.elapsedRealtime() - activeSince else 0L
        return (accumulatedMs + live) / 1000.0
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
            addJavascriptInterface(Bridge(), "Stride")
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
            loadUrl(uiUrl)
        }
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

        acquireBoard()
    }

    /**
     * Wait for the control board to show up on the USB bus.
     *
     * It is not always there: it has been seen to drop off the bus entirely and
     * only re-enumerate after a console reboot. Failing once and giving up left
     * the HUD looking alive but permanently disconnected, so keep looking.
     */
    private fun acquireBoard() {
        thread(name = "usb-wait") {
            var announced = false
            while (running.not() && !isFinishing) {
                val device = conn.findDevice()
                if (device == null) {
                    if (!announced) {
                        Log.e(TAG, "control board not on the USB bus — waiting. " +
                                "(is com.ifit.eru enabled again? does the console need a reboot?)")
                        announced = true
                    }
                    Thread.sleep(5000)
                    continue
                }
                if (conn.hasPermission(device)) {
                    runOnUiThread { start(device) }
                    return@thread
                }
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0
                val pi = PendingIntent.getBroadcast(
                    this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags
                )
                runOnUiThread {
                    (getSystemService(Context.USB_SERVICE) as UsbManager)
                        .requestPermission(device, pi)
                }
                return@thread
            }
        }
    }

    private fun start(device: UsbDevice) {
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
        if (!resolveDeviceId()) { Log.e(TAG, "board did not answer on any of $DEVICE_CANDIDATES"); return }
        // Before anything else. A locked board refuses reads too, so limits,
        // telemetry and every workout command all depend on this.
        unlockWithRetries()
        readLimits()
        readSleepConfig()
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
        mqtt.onMessage(mqtt.coachTopic, ::onCoachLine)
        mqtt.onMessage(mqtt.uiTopic, ::onUiCommand)
        mqtt.onMessage(mqtt.personsTopic, ::onPersons)
        mqtt.onMessage(mqtt.routesTopic, ::onRoutesTopic)
        applyMqttSettings()
        mqtt.publishUi(chosenUi())

        var sinceMqtt = 0L
        var rejects = 0
        while (running) {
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
            if (queued != null && queued.size > 1 &&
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
            val writes = enforceStopped(beltStillKph())
                ?: (if (modeQueued) queued else null)
                ?: enforceLevel(lastActualGrade)
                ?: enforceFanOff()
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
                val quiet = SystemClock.elapsedRealtime() - lastReplyMs
                if (quiet > SILENCE_MS &&
                    SystemClock.elapsedRealtime() - lastReacquireMs > REACQUIRE_MS) {
                    reacquire()
                }
                Thread.sleep(POLL_MS)
                continue
            }
            lastReplyMs = SystemClock.elapsedRealtime()

            // The board asking to be unlocked is not a dropped frame — it is a
            // request, and the only correct answer is to authenticate again.
            // Ignoring it costs everything: reads are refused too, so the HUD
            // goes quiet, every workout command is silently rejected, and the
            // console can still navigate while being unable to act.
            if (FitPro.isSecurityBlock(reply)) {
                boardLocked = true
                if (unlockAttempts == 0 || SystemClock.elapsedRealtime() - lastUnlockMs > UNLOCK_RETRY_MS) {
                    unlockAttempts++
                    lastUnlockMs = SystemClock.elapsedRealtime()
                    Log.w(TAG, "board locked (attempt $unlockAttempts) — authenticating again")
                    if (unlockWithRetries()) {
                        rejects = 0
                        unlockAttempts = 0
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
            boardLocked = false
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
                    targetKph = echo
                }
                v[FitPro.Field.GRADE]?.let { targetGrade = it }
            }

            val snap = accumulate(v)
            lastSnap = snap
            watchSlip(snap)
            ftms.update(snap)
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
            if (sinceFan >= FAN_EVERY_MS) { sinceFan = 0; readFan() }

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
        if (boardMode != null && boardMode != FitPro.Mode.SLEEP) wakeAskedAt = 0L
        if (keyOut && !dmk) Log.w(TAG, "safety key removed")
        dmk = dmkLatched
        if (keyOut && Session.isMoving(session)) {
            accumulatedMs += SystemClock.elapsedRealtime() - activeSince
            // The warm-up *is* remembered: a key pulled during it leaves it as
            // unfinished as STOP does, and RESUME owes the walker the rest of
            // it. See holdWarmup.
            holdWarmup()
            session = Session.PAUSED
            phaseEndsAt = 0L
            phaseTotalMs = 0L
            targetKph = 0.0
            // The pace, by contrast, is deliberately *not* remembered. Someone
            // pulled the safety key; whatever happens next should start from a
            // standstill and be asked for explicitly.
            pausedKph = 0.0
            rampReason = ""
        }
        followConsoleKeys(prevBoardMode, boardMode, keyOut)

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
        idleBeltSpeed(rawDistance)
        // Both sources, because "stopped" has to be true of the belt and not
        // merely of the field that never populates. ActualKph reading zero was
        // enough to declare the belt stopped after a single nag, which retired
        // the nag counter without anything having stopped.
        if (beltStillKph() < STOPPED_KPH && stopNags > 0) {
            Log.i(TAG, "belt confirmed stopped after $stopNags nag(s)")
            val ran = (SystemClock.elapsedRealtime() - runawayAtUptime) / 1000
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(runawayAtWall))
            recordIncident("belt stopped after ${ran}s unattended, " +
                    "peak ${"%.1f".format(runawayPeakKph)} km/h, $stopNags nag(s)")
            mqtt.publishRunaway(false, runawayPeakKph, stamp, ran)
            runawayPeakKph = 0.0
            runawayKph = 0.0
            stopNags = 0
        }
        val incline = v[FitPro.Field.ACTUAL_INCLINE] ?: 0.0
        lastActualGrade = incline
        if (levelNags > 0 && Math.abs(incline) <= LEVEL_GRADE) {
            Log.i(TAG, "deck confirmed level after $levelNags nag(s)")
            levelNags = 0
        }

        // ActualKph reads 0.00 on this board at every speed — see beltSpeed().
        if (Session.isMoving(session) && targetKph > 0.0 && actual <= 0.0) {
            missingSpeedPolls++
            if (missingSpeedPolls > 25 && !speedProbed) { speedProbed = true; probeSpeed() }
        } else if (actual > 0.0) {
            missingSpeedPolls = 0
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
        val derived = beltSpeed(rawDistance)
        val beltKph = when {
            actual > 0.0 -> actual          // if the board ever starts answering
            // Not "zero because no workout is running". This field answers
            // "what is the belt doing", and a belt turning in manual mode is
            // turning whether or not STRIDE calls it a session. idleBeltSpeed
            // is derived from the odometer for exactly this case, and it is
            // what an FTMS client is asking for when it asks a treadmill how
            // fast it is going.
            !Session.isMoving(session) -> idleBeltKph
            derived != null -> derived      // model, corrected by the odometer
            else -> targetKph
        }
        val speed = if (Session.isMoving(session)) targetKph else 0.0

        val pulse = pulseNow(v[FitPro.Field.PULSE]?.toInt() ?: 0)

        if (Session.isMoving(session)) {
            sessionDistance = (rawDistance - baseDistance).coerceAtLeast(0.0)
            sessionCalories = (rawCalories - baseCalories).coerceAtLeast(0.0)
            if (speed > maxSpeed) maxSpeed = speed
            if (incline > maxIncline) maxIncline = incline
            // Uphill frames only — see climbingFrames for why averaging the
            // whole walk reported zero on every loop.
            if (incline > 0.0) {
                inclineSum += incline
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
            if (ran > 0.0 && ran < 100.0 && incline > 0.0) {
                climbM += ran * incline / 100.0
            }
            lastClimbMetres = sessionDistance

            // Outside the `pulse > 0` branch below on purpose: a dropout is
            // part of the trace. The buffer records the gap as a zero and the
            // renderer breaks the line over it, which is the honest picture of
            // a strap that came off mid-walk — drawing straight through it
            // would invent the beats nobody measured.
            walkTrace.add(elapsedSec(), pulse, speed, incline)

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
                hiitSteps.isNotEmpty() -> hiitTick(elapsedNow)
                else -> planTick(elapsedNow)
            }
        }
        // A casual run's target. WARMUP too, for the clock — see targetTick.
        if (session == Session.ACTIVE || session == Session.WARMUP) targetTick()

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
        feedHrModel(pulse, speed, incline)

        val step = currentStep()
        val hiitNow = hiitSteps.getOrNull(stepIndex.coerceAtLeast(0))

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
            runawayKph = runawayKph,
            ramping = rampReason,
            phaseLeft = phaseLeftSec(),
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
                else -> (step.endSec - planElapsed).coerceAtLeast(0.0)
            },
            segmentLeftIsDistance = route != null,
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
            planElapsed = planElapsed,
            planLap = planLap,
            planLoops = planLoops,
            // No opinion until he has settled on a pace to be relative to.
            suggestPace = if (step != null && baselineKph > 0.0) {
                (baselineKph + step.paceDelta).coerceIn(minKph, maxKph)
            } else 0.0,
            inclineAuto = inclineAuto,
            boardLocked = boardLocked,
            hiit = hiitNow != null,
            phaseKph = hiitNow?.kph ?: 0.0,
            nextKph = hiitSteps.getOrNull(stepIndex + 1)?.kph ?: 0.0,
            groupName = hiitNow?.groupName ?: "",
            round = hiitNow?.round ?: 0,
            rounds = hiitNow?.rounds ?: 0,
            groupLeft = if (hiitNow != null && hiitNow.rounds > 0)
                (Hiit.groupEndSec(hiitSteps, stepIndex) - planElapsed).coerceAtLeast(0.0) else 0.0,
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
    private fun beltSpeed(rawDistance: Double): Double? {
        val now = SystemClock.elapsedRealtime()
        if (!Session.isMoving(session)) {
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
            return (modelKph + trimKph).coerceIn(0.0, maxKph)
        }
        lastEstimateAt = now
        val dt = gap / 1000.0

        // Predict: the belt chases what it was told, no faster than a belt can.
        val up = BELT_UP_KPH_PER_SEC * dt
        val down = BELT_DOWN_KPH_PER_SEC * dt
        modelKph += (targetKph - modelKph).coerceIn(-down, up)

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
        val arrived = Math.abs(targetKph - modelKph) <= TRIM_ARRIVED_KPH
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

        return (modelKph + trimKph).coerceIn(0.0, maxKph)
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
    private fun idleBeltSpeed(rawDistance: Double) {
        if (Session.isMoving(session)) {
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
    private fun probeSpeed() {
        Log.i(TAG, "--- speed probe: ActualKph reads 0 while the belt is moving ---")
        for (dev in DEVICE_CANDIDATES + FitPro.Dev.SPEED) {
            val reply = conn.exchange(FitPro.readWrite(dev, SPEED_PROBE))
            if (reply == null) { Log.i(TAG, "  dev $dev: no reply"); continue }
            val why = FitPro.rejectReason(reply, SPEED_PROBE)
            if (why != null) { Log.i(TAG, "  dev $dev: rejected ($why) ${FitPro.hex(reply)}"); continue }
            val p = FitPro.parse(reply, SPEED_PROBE)
            Log.i(TAG, "  dev $dev: rpm=${p[FitPro.Field.RPM]} " +
                    "actualKph=${p[FitPro.Field.ACTUAL_KPH]}  raw=${FitPro.hex(reply)}")
            Thread.sleep(100)
        }
        Log.i(TAG, "--- end speed probe (target was ${"%.1f".format(targetKph)} km/h) ---")
    }

    private fun pushPlan() {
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
    private fun repaint(boardOk: Boolean = true) {
        val base = lastSnap ?: return
        val steps = planSteps
        push(base.copy(
            boardOk = boardOk,
            session = session,
            workout = workout,
            dmk = dmk,
            // Live, like dmk and the session: an alarm must not wait for the
            // next good board frame to appear or to clear.
            runawayKph = runawayKph,
            plan = planName,
            segments = steps.size,
            // Same rule accumulate() uses, so a repaint between two polls
            // cannot show a segment number from the walk before this one.
            segment = if (steps.isEmpty() || stepIndex < 0) 0 else stepIndex + 1,
            summaryLine = summaryLine,
            targetSpeed = targetKph,
            targetIncline = targetGrade,
            elapsed = elapsedSec(),
            phaseLeft = phaseLeftSec(),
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

    /**
     * Find the device address the board answers treadmill fields on.
     *
     * TREADMILL (4) on the C1750; INCLINE_TRAINER (5) on the X22i, which
     * answers 4 with devNotSupported. MAIN (2) is the last resort.
     *
     * Runs before [unlockWithRetries], and a locked board answers every read
     * with securityBlock — so a well-formed securityBlock counts as "this is
     * the device". An address the board does not serve says devNotSupported
     * instead, so this cannot pick the wrong one.
     *
     * Two things learned on the X22i:
     *  - Right after the board appears on USB the first writes can fail
     *    outright. That once skipped 4 and 5 and settled on 2, so a candidate
     *    with no reply gets one more try before it is passed over.
     *  - MAIN (2) is an alias there: a request to 2 is answered with device
     *    byte 5. A good reply names the device that actually answered, and
     *    that is the one adopted.
     */
    private fun resolveDeviceId(): Boolean {
        val probe = listOf(FitPro.Field.ACTUAL_KPH)
        for (candidate in DEVICE_CANDIDATES) {
            var reply = conn.exchange(FitPro.readWrite(candidate, probe))
            if (reply == null) {
                Log.i(TAG, "device $candidate: no reply — retrying once")
                Thread.sleep(500)
                reply = conn.exchange(FitPro.readWrite(candidate, probe))
            }
            if (reply != null) {
                val why = FitPro.rejectReason(reply, probe)
                val locked = FitPro.isValid(reply) &&
                    (reply[3].toInt() and 0xFF) == FitPro.Status.SECURITY_BLOCK
                if (why == null || locked) {
                    val answered = reply[0]
                    deviceId = if (answered in DEVICE_CANDIDATES) answered else candidate
                    Log.i(TAG, "board answers on device $deviceId" +
                            (if (deviceId != candidate) " (asked $candidate)" else "") +
                            if (locked) " (locked: securityBlock)" else "")
                    return true
                }
                Log.i(TAG, "device $candidate: rejected ($why)")
            } else {
                Log.i(TAG, "device $candidate: no reply")
            }
            Thread.sleep(200)
        }
        return false
    }

    /**
     * Authenticate with the board.
     *
     * A locked board answers *every* ReadWriteData with securityBlock — reads
     * included — so this must succeed before the poll loop can do anything at
     * all. It is not one-off setup: the board re-locks on its own schedule,
     * across power cycles and idle days, and ICON's console re-runs the same
     * sequence every time it sees a securityBlock.
     *
     * Identity comes off the board itself rather than being configured, so a
     * different machine needs no changes: DeviceInfo gives the serial number,
     * SystemInfo the model and part number, VersionInfo the library version
     * that seeds the secret key.
     *
     * Returns true if the board accepted the challenge.
     */
    private fun unlockBoard(): Boolean {
        val dev = FitPro.Dev.MAIN

        val idReply = conn.exchange(FitPro.command(dev, FitPro.Cmd.DEVICE_INFO))
        val id = idReply?.let { FitPro.parseDeviceInfo(it) }
        if (id == null) { Log.w(TAG, "unlock: no DeviceInfo from the board"); return false }

        // ICON only unlocks above software version 75; below that the board has
        // no security to satisfy and VerifySecurity is not supported.
        if (id.softwareVersion <= 75) {
            Log.i(TAG, "unlock: board sw ${id.softwareVersion} predates security — nothing to do")
            boardLocked = false
            return true
        }

        val sysReply = conn.exchange(FitPro.command(dev, FitPro.Cmd.SYSTEM_INFO, byteArrayOf(0, 0)))
        val sys = sysReply?.let { FitPro.parseSystemInfo(it) }
        if (sys == null) { Log.w(TAG, "unlock: no SystemInfo from the board"); return false }

        val verReply = conn.exchange(FitPro.command(dev, FitPro.Cmd.VERSION_INFO, byteArrayOf(0, 0)))
        val mlv = verReply?.let { FitPro.parseMasterLibraryVersion(it) }
        if (mlv == null) { Log.w(TAG, "unlock: no VersionInfo from the board"); return false }

        val hash = FitPro.securityHash(id.serialNumber, sys.partNumber, sys.model)
        val reply = conn.exchange(FitPro.verifySecurity(dev, hash, mlv))
        if (reply == null || !FitPro.isValid(reply)) {
            Log.w(TAG, "unlock: no answer to VerifySecurity"); return false
        }
        val status = reply[3].toInt() and 0xFF
        val ok = status == FitPro.Status.DONE
        boardLocked = !ok
        // The serial, part and model ARE the unlock secret — with the public
        // hash algorithm, those three numbers authenticate this specific board.
        // So the log confirms they were read (non-zero) without printing them;
        // the identity never leaves the device. If you need the raw values for
        // debugging, read them off the board yourself, do not paste a log.
        val gotIdentity = id.serialNumber != 0 && sys.partNumber != 0 && sys.model != 0
        Log.i(TAG, "unlock: identity ${if (gotIdentity) "read" else "MISSING"}, " +
                   "mlv=$mlv -> ${FitPro.Status.name(status)}")
        return ok
    }

    /**
     * Unlock, retrying a few times before giving up on this attempt.
     *
     * The board can answer a command with nothing at all while it is settling
     * after a power cycle, and one silent frame should not cost a walk.
     */
    private fun unlockWithRetries(attempts: Int = 3): Boolean {
        for (i in 1..attempts) {
            if (unlockBoard()) {
                if (i > 1) Log.i(TAG, "unlock: succeeded on attempt $i")
                return true
            }
            Thread.sleep(300)
        }
        Log.w(TAG, "unlock: failed after $attempts attempts")
        return false
    }

    /**
     * Read the fan back off the board, so the physical buttons show on screen.
     *
     * FAN_STATE is writable and we have been writing it since the fan tile
     * existed, but it was never in the read list — so pressing the console's
     * own fan button changed the machine and the HUD never found out. The soft
     * tile and the hardware disagreed, and the tile was the one that was wrong.
     *
     * Deliberately its own exchange rather than another entry in TELEMETRY.
     * FAN_STATE is field 98, which widens the read bitmask from 4 bytes to 13,
     * and if this board turns out not to report it then a sentinel or a length
     * mismatch would reject *every* frame — losing speed, incline and the whole
     * HUD to a cosmetic feature. Today already showed what a board refusing
     * every frame looks like. On its own exchange the worst case is a fan tile
     * that does not track, which is exactly where we are now.
     */
    private fun readFan() {
        if (fanReadable == false) return
        val reply = conn.exchange(FitPro.readWrite(deviceId, FAN_READ)) ?: return
        val why = FitPro.rejectReason(reply, FAN_READ)
        if (why != null) {
            if (fanReadable == null) {
                fanReadable = false
                Log.i(TAG, "fan: board will not report FAN_STATE ($why) — tile stays local")
            }
            return
        }
        val v = FitPro.parse(reply, FAN_READ)[FitPro.Field.FAN_STATE] ?: return
        if (fanReadable == null) {
            fanReadable = true
            Log.i(TAG, "fan: board reports FAN_STATE — tile now follows the hardware")
        }
        // Same settle rule as speed: our own write owns the value until it lands.
        if (SystemClock.elapsedRealtime() - lastWriteMs <= FOLLOW_SETTLE_MS) return
        val level = v.toInt().coerceIn(0, 4)
        if (level != fanState) {
            fanState = level
            Log.i(TAG, "fan: board says $level")
        }
    }

    /* ---------------------------------------------------------------- *
     * Sleep
     * ---------------------------------------------------------------- *
     *
     * Two things on this console sleep, and only one of them was ever ours.
     *
     * The panel dims itself after five idle minutes and comes back on a tap —
     * each UI owns that, since each owns its own sleep screen. The control
     * board runs a separate idle timer that STRIDE neither sets nor is told
     * about, and when it expires the machine goes dormant: [FitPro.Mode.SLEEP].
     * Come back after a week away and the Android side is perfectly fine, the
     * HUD draws, every button answers — and the belt will not move for
     * anything, because the hardware behind it is asleep. Until now the only
     * known cure was the switch on the wall.
     *
     * iFit's own console had the step this restores. A tap woke the display,
     * and then it asked, separately and deliberately, whether to wake the
     * machine as well. That separation is the right one and not just history:
     * waking the board spins a motor controller up in a dark room, and
     * somebody walking past to read the clock has not asked for that.
     */

    /**
     * True when the board is up and talking.
     *
     * Both halves matter and they fail differently. A board that has stopped
     * answering may be asleep or may be off the bus; a board that answers
     * [FitPro.Mode.SLEEP] is plainly asleep and saying so.
     */
    private fun boardAwake(): Boolean =
        lastReplyMs > 0L &&
        SystemClock.elapsedRealtime() - lastReplyMs < SILENCE_MS &&
        lastBoardMode != FitPro.Mode.SLEEP

    /** Where the wake step has got to, for the page that is asking. */
    private fun wakeState(): String = when {
        boardAwake() -> "awake"
        wakeAskedAt == 0L -> "asleep"
        SystemClock.elapsedRealtime() - wakeAskedAt < WAKE_WAIT_MS -> "waking"
        else -> "unreachable"
    }

    /**
     * Ask the machine to come back.
     *
     * Writing [FitPro.Mode.IDLE] is the transition ICON's own console makes to
     * bring a board out of any state that is not idle, and idle is the state a
     * workout starts from — so this both wakes the machine and leaves it where
     * the START button expects to find it.
     *
     * Queued rather than sent from here: one thread owns the USB pipe (see
     * FitProConnection.exchange), and the mode is queued alone because the
     * board rejects a whole frame over one field it will not accept. The
     * enforcers that outrank a queued write are all about a belt or a deck
     * that is doing something it should not be, and a sleeping machine is
     * doing nothing at all, so none of them can starve this.
     */
    private fun wakeBoard() {
        wakeAskedAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "wake: asked for the machine — board is ${
            if (lastBoardMode == null) "not answering" else FitPro.Mode.name(lastBoardMode!!)
        }")
        // Somebody is standing in front of it: worth an attempt at the
        // transport now rather than at the end of the retry gap.
        lastReacquireMs = 0L
        pendingWrite = mapOf(FitPro.Field.WORKOUT_MODE to FitPro.Mode.IDLE.toDouble())
    }

    /**
     * Rebuild the connection to the board without restarting the console.
     *
     * [acquireBoard] runs once, at startup, and stops the moment the poll loop
     * starts — so a board that left the bus afterwards was never looked for
     * again. This is that same search, from the poll thread, rate-limited by
     * [REACQUIRE_MS].
     *
     * Note the order: find the device *before* closing what we have. A board
     * that is merely asleep is still enumerated, and throwing away a working
     * handle to go looking for one would be the more expensive mistake.
     */
    private fun reacquire(): Boolean {
        lastReacquireMs = SystemClock.elapsedRealtime()
        val device = conn.findDevice()
        if (device == null) {
            Log.w(TAG, "board silent and not on the USB bus — waiting for it to re-enumerate")
            return false
        }
        if (!conn.hasPermission(device)) {
            Log.w(TAG, "board is back on the bus but USB permission is gone — needs a relaunch")
            return false
        }
        conn.close()
        val err = conn.open(device)
        if (err != null) { Log.w(TAG, "board silent — reopen failed: $err"); return false }
        if (!resolveDeviceId()) {
            Log.w(TAG, "board silent — reopened, but it answers on none of $DEVICE_CANDIDATES")
            return false
        }
        Log.i(TAG, "board is answering again on device $deviceId")
        lastReplyMs = SystemClock.elapsedRealtime()
        // A board that has been away has usually re-locked while it was gone.
        unlockWithRetries()
        return true
    }

    /**
     * What the board's own idle timer is set to, read once and logged.
     *
     * Nothing reads these back: they are here because the machine going to
     * sleep is a decision the hardware makes on its own, and this is the only
     * account of that decision we can get. All three are writable on the board
     * and none of them is written — waking is a mode change, and changing how
     * long the machine stays awake is a different question that nobody has
     * asked.
     *
     * One exchange each, the way [readFan] is. The board rejects a whole frame
     * over a single field it does not support, and one missing value should
     * not take the other two down with it.
     */
    private fun readSleepConfig() {
        for (f in SLEEP_FIELDS) {
            val one = listOf(f)
            val reply = conn.exchange(FitPro.readWrite(deviceId, one))
            if (reply == null) { Log.i(TAG, "sleep: no answer for ${f.name}"); continue }
            val why = FitPro.rejectReason(reply, one)
            if (why != null) { Log.i(TAG, "sleep: board will not report ${f.name} ($why)"); continue }
            Log.i(TAG, "sleep: ${f.name} = ${FitPro.parse(reply, one)[f]}")
        }
    }

    private fun readLimits() {
        val reply = conn.exchange(FitPro.readWrite(deviceId, LIMITS)) ?: return
        val v = FitPro.parse(reply, LIMITS)
        v[FitPro.Field.MAX_KPH]?.let { if (it > 0) maxKph = it }
        v[FitPro.Field.MIN_KPH]?.let { if (it > 0) minKph = it }
        v[FitPro.Field.MAX_GRADE]?.let { if (it != 0.0) maxGrade = it }
        v[FitPro.Field.MIN_GRADE]?.let { minGrade = it }
        Log.i(TAG, "limits: $minKph..$maxKph km/h, $minGrade..$maxGrade %")
        strap.logRadioCapabilities()
        ftms.start()
    }

    override fun onDestroy() {
        running = false
        ftms.stop()
        voice.close()
        mqtt.close()
        conn.close()
        try { unregisterReceiver(permissionReceiver) } catch (_: IllegalArgumentException) {}
        super.onDestroy()
    }
}
