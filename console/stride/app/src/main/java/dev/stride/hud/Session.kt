package dev.stride.hud

/**
 * Where the *app* thinks we are in a workout.
 *
 * Deliberately not the board's `WorkoutMode`. The board's state machine is
 * one-way — it will go Idle → Running but refuses Running → Idle — so a workout
 * that has plainly finished still reports `running` for hours afterwards. Home
 * Assistant then believes the treadmill has been in use since breakfast, and the
 * elapsed counter never returns to zero.
 *
 * The user pressing START and END is the fact we can actually trust, so that is
 * what drives the HUD, the timer, and everything published to HA. The board's
 * mode is kept only for the two things it alone knows: the belt interlock and
 * the safety key.
 */
object Session {
    const val WELCOME = 0    // "what are we doing today?"
    const val WARMUP = 1     // easing in at walking pace, skippable
    const val ACTIVE = 2     // the workout proper
    const val PAUSED = 3     // belt stopped, timer held
    const val COOLDOWN = 4   // easing back down, skippable
    const val SUMMARY = 5    // post-workout recap

    fun name(v: Int) = when (v) {
        WELCOME -> "welcome"; WARMUP -> "warmup"; ACTIVE -> "running"
        PAUSED -> "paused"; COOLDOWN -> "cooldown"; SUMMARY -> "summary"
        else -> "unknown"
    }

    /** States in which the belt is live and the clock is running. */
    fun isMoving(v: Int) = v == WARMUP || v == ACTIVE || v == COOLDOWN
}

/** One frame of everything both the HUD and Home Assistant need. */
data class Snapshot(
    /**
     * The pace the console is holding, km/h — the setpoint, not a measurement.
     *
     * This is the number on the dial, and it is the commanded speed on purpose.
     * `ActualKph` never populates on this board (see BeltGuard.beltSpeed), so
     * the only alternative is an estimate built from a whole-metre odometer, and
     * showing that estimate is what made the readout wander. On 17 August 2026 a
     * steady walk rendered nineteen different speeds in thirty-six seconds while
     * the deck was tilting — 7.9, 7.7, 7.6, 7.5, 7.4, 7.5, 7.6, 7.7, 7.6 … — and
     * pressing − at 7.6 landed on 7.4 because the drift was larger than the step.
     *
     * A belt is a closed loop that reaches what it is told within a second or
     * two, so the setpoint is both the honest answer and the stable one, and it
     * makes the buttons exact by construction: 7.6 − 0.1 is 7.5, always. The
     * estimate is still computed, and still allowed to disagree — it is carried
     * as [beltKph] and watched, rather than being put on the dial.
     */
    val speed: Double,
    /**
     * What the odometer says the belt is actually doing, km/h.
     *
     * Diagnosis only: nothing draws this. It exists so a belt that cannot reach
     * the commanded pace is still detectable — see [slipping] — now that the
     * dial no longer shows it.
     *
     * Published to Home Assistant since 8 September 2026, so the recorder keeps
     * a trace of it. Reconstructing that walk's belt speed afterwards meant
     * differencing the whole-metre distance sensor, because this — the number
     * the console had already worked out — was going nowhere.
     */
    val beltKph: Double = 0.0,
    /**
     * The board's own `RPM` field, raw and unscaled.
     *
     * Read on the chance that it is a *different* sensor from the one behind
     * `DISTANCE`. If it is, the two disagreeing is the only signal this console
     * could ever have for a belt slipping over the drive roller: the odometer
     * counts the roller, so it and [beltKph] both sit upstream of that slip and
     * neither can see it. See [slipping] for why that matters.
     *
     * May well read a flat zero, as `ACTUAL_KPH` does on this board. It is
     * recorded rather than trusted, and nothing is built on it until a walk has
     * shown what it does.
     */
    val rpm: Double = 0.0,
    val incline: Double,
    val targetSpeed: Double,
    val targetIncline: Double,
    val distance: Double,
    val elapsed: Double,
    val calories: Double,
    val pulse: Int,
    val fan: Int,
    val session: Int,
    val workout: String,
    val dmk: Boolean,

    /**
     * The belt is turning and no workout is running, km/h. Zero when all is well.
     *
     * A number rather than a flag because the interfaces say it out loud, and
     * "the belt is moving" is a different sentence from "the belt is moving at
     * 4.3 km/h". It is also the difference between a coasting deck and a
     * hazard.
     *
     * This exists because on 2026-09-12 a belt ran at 4.3 km/h for two minutes
     * after a workout ended, through six hundred stop commands, one of which
     * the board accepted and reported as `Pause` before ignoring it. The
     * console knew throughout and said so only in logcat — which is not where
     * somebody standing on a moving belt is looking. No write sequence is a
     * remedy for a board that lies about its own motor; telling the person is.
     */
    val runawayKph: Double,
    /** "stopping" while the belt is being eased to a halt, empty otherwise.
     *  Every other speed the console asks for it asks for at once, so there is
     *  no ramp left to report. See MainActivity.paceKph. */
    val ramping: String,
    /** Seconds left in a timed phase (warm-up / cool-down); 0 otherwise. */
    val phaseLeft: Double,
    /** Seconds the walk has been paused, 0 when it is not. The HUD dims at
     *  10 min and says when the walk will end itself — see
     *  [SessionRules.pauseAction]. */
    val pausedFor: Double = 0.0,
    /**
     * How long that phase is in total, seconds; 0 when none is running.
     *
     * Only a progress bar needs this, and every interface was drawing one
     * against a hardcoded 120 s — right for the default two-minute phases and
     * wrong for every other setting. Sent rather than assumed.
     */
    val phaseTotal: Double = 0.0,
    /** The board's own WorkoutMode, carried purely for diagnosis. 8 = safety key out. */
    val boardMode: Int,
    val avgSpeed: Double,
    val maxSpeed: Double,
    /**
     * Mean grade over the stretches that were **uphill**, not over the walk.
     *
     * Averaged across the whole walk it is zero on any route that ends where it
     * started, which is what a GPX loop always is: the descents cancel the
     * ascents exactly, and the steeper the route the more emphatically they do
     * it. "Local loop 5k" — 5 km with 34 m of climbing in it — came out at
     * -0.03% and was drawn as `-0.0`. The figure was right and told nobody
     * anything.
     *
     * So this answers "how steep were the hills", a question a descent has no
     * part in. Zero means the deck never climbed, which on a flat walk is the
     * true answer rather than a cancelled one. See MainActivity.climbingFrames.
     */
    val avgIncline: Double,
    val maxIncline: Double,
    /** Averaged over the frames that had a reading, not over the walk — a
     *  strap that connected late or dropped out must not drag the number
     *  towards zero. Both are 0 when nothing ever read. */
    val avgPulse: Int = 0,
    val maxPulse: Int = 0,
    /**
     * The *walker's* maximum heart rate, or 0 when they have not given an age.
     *
     * Not [maxPulse], which is the highest beat seen during this walk. This one
     * is a property of the person and the reason zones can be spoken about at
     * all — see Settings.Person.age. Zero is the ordinary case and means the
     * coach falls back to comparing against the session's own average.
     */
    val hrMax: Int = 0,
    /**
     * Seconds spent in each heart-rate zone, indexed 1-5; index 0 is everything
     * below zone 1 and is counted but rarely interesting.
     *
     * Empty when [hrMax] is 0 — without a maximum there are no zones, and a
     * console that invented some would be dressing a guess as physiology. The
     * summary falls back to average and peak, which need nobody's age.
     */
    val zoneSecs: List<Int> = emptyList(),
    /**
     * Which zone [pulse] is in right now, or **-1 when there is no reading**.
     *
     * -1 and not 0, and the distinction is the one [HrZones.zoneOf] exists to
     * keep: zone 0 is a real answer meaning "below the bottom of zone 1", and
     * a pulse of 0 is the strap saying nothing. Sent rather than derived on
     * the page so that the HUD, the summary and — from Phase 3 — the loop that
     * drives the belt are all reading one answer computed in one place. The
     * page has the arithmetic too, and uses it for the people it is not
     * walking with; for the walker in front of it, this is the number.
     */
    val zone: Int = -1,
    /**
     * The bpm each zone starts at, indexed 0-5, or empty when the walker has
     * no age to build them on.
     *
     * The whole ladder rather than the one zone, because the live graph draws
     * every boundary it crosses and the colour has to change at the crossing
     * point, not at the sample after it. Empty is the page's signal to draw
     * the HUD with no zone colouring at all — see [hrMax].
     */
    val zoneFloors: List<Int> = emptyList(),
    /**
     * The band [zone] occupies, in bpm. Both 0 when there is no reading.
     *
     * [zoneTo] is [hrMax] for zone 5, which is the one boundary that is a
     * promise rather than a threshold — people go past their formula maximum
     * routinely, and a reading above it is a reading. Anything drawing the top
     * band should treat it as open-ended.
     */
    val zoneFrom: Int = 0,
    val zoneTo: Int = 0,
    /**
     * The zone the belt is being steered towards, 1-5, or 0 when nothing is
     * steering it.
     *
     * Distinct from [zone], which is where the walker *is*. The HUD needs
     * both: the gap between them is the whole state of the feature, and a
     * screen that showed only one of them would leave the walker unable to
     * tell "holding zone 3" from "climbing towards zone 3".
     */
    val zoneTarget: Int = 0,
    /**
     * True while the loop actually has the belt; false once a hand on SPEED
     * has taken it back, and until RESUME gives it up again.
     *
     * The single most important boolean on this screen. Whether the treadmill
     * will change speed underneath somebody in the next twenty seconds is not
     * a thing to make them infer, so it is sent as its own fact rather than
     * derived on the page from [zoneTarget] and a guess.
     */
    val zoneAuto: Boolean = false,
    /**
     * True when the loop wants to move the belt and the board's own range will
     * not let it — at the top of the range still short of the zone, or at the
     * bottom still over it.
     *
     * Sent so the HUD can say the machine has run out of room. Otherwise a
     * walker who asked for zone 5 on a gentle setting watches a belt that
     * never changes and concludes the feature does not work.
     */
    val zoneAtLimit: Boolean = false,
    /**
     * True when the loop has stopped climbing because the pulse did not
     * answer 1.5 km/h of it — see [ZoneControl.noResponse]. Drawn as NO
     * RESPONSE: a strap on somebody else, or a reading stuck low.
     */
    val zoneNoResponse: Boolean = false,
    /**
     * True while the pulse is outside the hold band and the loop is waiting
     * for the heart to answer its last move — see [ZoneControl.waiting]. The
     * legend says "settling", because nothing is about to happen to the belt.
     */
    val zoneWaiting: Boolean = false,
    /**
     * The pulse the current setpoint and grade will settle at, from this
     * walker's learned heart model, or 0 for "cannot say" — no strap, or no
     * model tied to this walk yet. See [HrPredictor.predictedEq].
     *
     * Sent and never drawn. It is on the frame so it can be checked from the
     * page's console against the pulse. The revised phase 2 (24 Nov 2026)
     * withdrew the planned HUD marker: it missed by 12–19 bpm at running
     * effort, and a wrong number on screen is worse than none.
     */
    val hrPredicted: Int = 0,
    /**
     * What this walk did that previous walks did not — see History.
     *
     * Computed once, when the belt stops, against this walker's own recorded
     * sessions. Empty on the way round; empty too for a first walk, which has
     * nothing to beat and should not be told it set five records.
     */
    val achievements: List<String> = emptyList(),
    /** Seconds behind this walker's best on this route at the same point of
     *  the ground, negative when ahead; null when there is no best to race.
     *  See [RouteBests]. */
    val routeBestDelta: Double? = null,
    /** Who tapped their name on the welcome screen. */
    val who: String = "",
    /**
     * The walker's stable profile id, or empty for a guest.
     *
     * Sent to Home Assistant alongside [who] so the coach can tell whose walk
     * this is without matching on a display name. The prompt keys every personal
     * figure — weight, blood pressure, sleep — off this, and attaches none of
     * them when it is empty. A guest on the belt gets coaching about the walk
     * and nothing about anybody's body. See Settings.Person.id.
     */
    val whoId: String = "",
    /** Guided walk, or empty on a casual one. */
    val plan: String = "",
    val segment: Int = 0,
    val segments: Int = 0,
    val segmentLabel: String = "",
    val segmentLeft: Double = 0.0,
    /** True when [segmentLeft] is metres rather than seconds — a route is
     *  driven by distance, so "how much of this stretch is left" is a distance
     *  too. See MainActivity.routeTick. */
    val segmentLeftIsDistance: Boolean = false,
    /** The segment after this one, so the coach can warn before it arrives. */
    val nextLabel: String = "",
    val nextIncline: Double = 0.0,
    /** Total plan length in seconds — one lap on a circuit. */
    val planTotalSec: Double = 0.0,
    /** Total ascent of the plan in metres, when it is known — a route carries
     *  its own, measured from the walk it came from. Zero for templates, whose
     *  climb depends on how fast you take them. */
    val planClimbM: Double = 0.0,
    /** The steepest gradient anywhere in the plan. */
    val planPeakIncline: Double = 0.0,
    /** The coach's closing line, ready before the summary appears. */
    val summaryLine: String = "",
    /** An app-driven walk's state (AppMode.State, lower case), or "" for any
     *  other walk; and the line the screen shows for it. */
    val app: String = "",
    val appLine: String = "",
    /** Plan time wrapped into the current lap. Equals elapsed unless looping. */
    val planElapsed: Double = 0.0,
    /** A casual run's target — "time", "distance" or "clock" — or "" for none,
     *  and also "" once it has been met (RESUME past it runs on open). */
    val target: String = "",
    /** Seconds (time, clock) or metres (distance) still to go. */
    val targetLeft: Double = 0.0,
    /** The whole target in the same units, for a progress bar. */
    val targetTotal: Double = 0.0,
    /** True until the warm-up ends: time and distance have not started. */
    val targetWaiting: Boolean = false,
    /** Which lap of an open-ended circuit; 1 for an ordinary walk. */
    val planLap: Int = 1,
    /** True when the route is a circuit with no end but STOP. */
    val planLoops: Boolean = false,
    /** True on a HIIT workout — see [Hiit]. The fields below are only meaningful then. */
    val hiit: Boolean = false,
    /** The current phase's speed and the next phase's, km/h. nextKph is 0 on the last phase. */
    val phaseKph: Double = 0.0,
    val nextKph: Double = 0.0,
    /** A ramped phase's ends: the speed it ramps to (= phaseKph when steady),
     *  and its incline at the start and the end. */
    val phaseEndKph: Double = 0.0,
    val phaseGrade: Double = 0.0,
    val phaseEndGrade: Double = 0.0,
    /**
     * What the workout itself wants now (fork-merge D9), for the HUD's
     * "plan 7.0 · +0.5" when a hand has moved the belt or the deck off it.
     * The speed is the console's own intention, not the raw ramp, so a ramp
     * the belt is following never reads as an override.
     */
    val hiitPlanKph: Double = 0.0,
    val hiitPlanGrade: Double = 0.0,
    /** The group the current phase is in, "" when none, and which round of how many. */
    val groupName: String = "",
    val round: Int = 0,
    val rounds: Int = 0,
    /** Seconds until the group's last round ends. */
    val groupLeft: Double = 0.0,
    /**
     * A Training Plan day is running. It is HIIT underneath, but it has the
     * console's cool-down at the end, so END reads COOL DOWN again.
     */
    val planDay: Boolean = false,
    /** Pace the plan is suggesting, km/h. 0 when it has no opinion. */
    val suggestPace: Double = 0.0,
    /** False once a manual incline press has taken the deck back for this segment. */
    val inclineAuto: Boolean = false,
    /** False while the board is refusing frames. The numbers here are then the
     *  last good ones rather than current, and the page can say so instead of
     *  presenting stale values as live. The console keeps drawing either way:
     *  repainting only after a good frame froze the HUD mid-render on
     *  2026-08-07 and made every button look dead. */
    val boardOk: Boolean = true,
    /** True while the board is refusing everything pending VerifySecurity. A
     *  different thing from [boardOk] being false, and worth saying differently:
     *  one is "the board is not answering", the other is "the board wants us to
     *  authenticate and we are doing it". */
    val boardLocked: Boolean = false,
    /** User-facing distance and speed units; treadmill protocol stays metric. */
    val units: String = "km",
    /** Metres climbed so far, ascent only — the live figure, cool-down and all. */
    val climbM: Double = 0.0,
    /**
     * The workout without its cool-down: frozen when the cool-down began, or
     * the live totals when there has not been one. The summary screen and
     * History use this — see [RunTotals]. Null only in frames built before a
     * session exists.
     */
    val run: RunTotals? = null,
) {
    val mode: String get() = Session.name(session)

    /**
     * True when the ground says the belt is well short of what was asked for.
     *
     * The dial shows the setpoint, which is right almost always and wrong in
     * exactly one case: a belt that physically cannot reach the pace. This is
     * how that case still gets noticed. Deliberately a wide band — the estimate
     * behind it is coarse, and a threshold tight enough to catch a small
     * shortfall would fire on the estimator's own noise.
     *
     * **What this cannot catch.** It compares the setpoint against [beltKph],
     * and [beltKph] comes off the odometer, which counts the *drive roller*.
     * Both numbers therefore sit on the same side of a belt that is slipping
     * over that roller: the motor holds its speed, the odometer reports it
     * faithfully, and the belt surface under the walker sags and then catches
     * up without either number moving. On 8 September 2026 exactly that was
     * felt at the top of the last climb, and a second-by-second reconstruction
     * of the whole descent showed the roller never left 10.0 km/h. This flag
     * would not have fired, and did not.
     *
     * So it is a motor-cannot-reach-pace detector, not a slip detector, and the
     * name is a promise it only half keeps. [rpm] is the candidate for the
     * other half. Until that proves out, the honest record of a slip is the
     * walker saying so.
     */
    val slipping: Boolean
        get() = Session.isMoving(session) && speed > 0.5 && beltKph > 0.0 &&
                speed - beltKph > 0.8

    /**
     * JSON string escaping, for the fields that carry text somebody else wrote.
     *
     * [summaryLine] and the coach's lines come from a language model, plan and
     * segment labels come from a route file, and names are typed in by hand.
     * Any of them may contain a quote or a backslash, and one of those dropped
     * raw into this object produces JSON the HUD cannot parse — a blank screen
     * for the rest of the walk, from one apostrophe.
     */
    private fun esc(s: String): String = buildString(s.length) {
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
    }

    fun toJson(): String = buildString {
        append("{")
        append("\"speed\":${"%.1f".format(speed)},")
        append("\"units\":\"${if (units == "mi") "mi" else "km"}\",")
        append("\"beltKph\":${"%.1f".format(beltKph)},")
        append("\"rpm\":${"%.0f".format(rpm)},")
        append("\"slipping\":$slipping,")
        append("\"incline\":${"%.1f".format(incline)},")
        append("\"targetSpeed\":${"%.1f".format(targetSpeed)},")
        append("\"targetIncline\":${"%.1f".format(targetIncline)},")
        append("\"distance\":${"%.0f".format(distance)},")
        append("\"elapsed\":${"%.0f".format(elapsed)},")
        append("\"calories\":${"%.0f".format(calories)},")
        append("\"pulse\":$pulse,")
        append("\"fan\":$fan,")
        append("\"workout\":\"${esc(workout)}\",")
        append("\"dmk\":$dmk,")
        append("\"runawayKph\":${"%.1f".format(runawayKph)},")
        append("\"ramping\":\"${esc(ramping)}\",")
        append("\"phaseLeft\":${"%.0f".format(phaseLeft)},")
        append("\"pausedFor\":${"%.0f".format(pausedFor)},")
        append("\"phaseTotal\":${"%.0f".format(phaseTotal)},")
        append("\"boardMode\":$boardMode,")
        append("\"boardOk\":$boardOk,")
        append("\"boardLocked\":$boardLocked,")
        append("\"avgSpeed\":${"%.1f".format(avgSpeed)},")
        append("\"maxSpeed\":${"%.1f".format(maxSpeed)},")
        append("\"avgIncline\":${"%.1f".format(avgIncline)},")
        append("\"maxIncline\":${"%.1f".format(maxIncline)},")
        append("\"avgPulse\":$avgPulse,")
        append("\"maxPulse\":$maxPulse,")
        append("\"hrMax\":$hrMax,")
        append("\"zoneSecs\":${zoneSecs.joinToString(",", "[", "]")},")
        append("\"zone\":$zone,")
        append("\"zoneFloors\":${zoneFloors.joinToString(",", "[", "]")},")
        append("\"zoneFrom\":$zoneFrom,")
        append("\"zoneTo\":$zoneTo,")
        append("\"zoneTarget\":$zoneTarget,")
        append("\"zoneAuto\":$zoneAuto,")
        append("\"zoneAtLimit\":$zoneAtLimit,")
        append("\"zoneNoResponse\":$zoneNoResponse,")
        append("\"zoneWaiting\":$zoneWaiting,")
        append("\"hrPredicted\":$hrPredicted,")
        append("\"routeBestDelta\":${routeBestDelta?.let { "%.1f".format(java.util.Locale.US, it) } ?: "null"},")
        append("\"achievements\":${
            achievements.joinToString(",", "[", "]") { "\"${esc(it)}\"" }
        },")
        append("\"who\":\"${esc(who)}\",")
        append("\"whoId\":\"${esc(whoId)}\",")
        append("\"plan\":\"${esc(plan)}\",")
        append("\"segment\":$segment,")
        append("\"segments\":$segments,")
        append("\"segmentLabel\":\"${esc(segmentLabel)}\",")
        append("\"segmentLeft\":${"%.0f".format(segmentLeft)},")
        append("\"segmentLeftIsDistance\":$segmentLeftIsDistance,")
        append("\"nextLabel\":\"${esc(nextLabel)}\",")
        append("\"nextIncline\":${"%.1f".format(nextIncline)},")
        append("\"planTotalSec\":${"%.0f".format(planTotalSec)},")
        append("\"planClimbM\":${"%.0f".format(planClimbM)},")
        append("\"planPeakIncline\":${"%.1f".format(planPeakIncline)},")
        append("\"summaryLine\":\"${esc(summaryLine)}\",")
        append("\"app\":\"${esc(app)}\",")
        append("\"appLine\":\"${esc(appLine)}\",")
        append("\"planElapsed\":${"%.0f".format(planElapsed)},")
        append("\"target\":\"${esc(target)}\",")
        append("\"targetLeft\":${"%.0f".format(targetLeft)},")
        append("\"targetTotal\":${"%.0f".format(targetTotal)},")
        append("\"targetWaiting\":$targetWaiting,")
        append("\"planLap\":$planLap,")
        append("\"planLoops\":$planLoops,")
        append("\"suggestPace\":${"%.1f".format(suggestPace)},")
        append("\"hiit\":$hiit,")
        append("\"phaseKph\":${"%.2f".format(phaseKph)},")
        append("\"nextKph\":${"%.2f".format(nextKph)},")
        append("\"phaseEndKph\":${"%.2f".format(phaseEndKph)},")
        append("\"phaseGrade\":${"%.1f".format(phaseGrade)},")
        append("\"phaseEndGrade\":${"%.1f".format(phaseEndGrade)},")
        append("\"hiitPlanKph\":${"%.2f".format(hiitPlanKph)},")
        append("\"hiitPlanGrade\":${"%.1f".format(hiitPlanGrade)},")
        append("\"groupName\":\"${esc(groupName)}\",")
        append("\"round\":$round,")
        append("\"rounds\":$rounds,")
        append("\"groupLeft\":${"%.0f".format(groupLeft)},")
        append("\"planDay\":$planDay,")
        append("\"inclineAuto\":$inclineAuto,")
        append("\"climbM\":${RunTotals.f1(climbM)},")
        // Minutes per mile or kilometre, per [units], for Home Assistant. The
        // HUD keeps its own formatting; this is a number a graph can draw.
        append("\"pace\":${RunTotals.f2(RunTotals.pace(speed, units))},")
        run?.let { append("\"run\":${it.toJson()},") }
        append("\"mode\":\"$mode\"")
        append("}")
    }
}
