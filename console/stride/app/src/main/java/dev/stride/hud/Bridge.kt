package dev.stride.hud

import dev.stride.hud.MainActivity.Companion.WORKOUT
import dev.stride.hud.MainActivity.Companion.TAG
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Exposed to the page as `Stride`. Every call lands on a WebView thread.
 *
 * Was an inner class of [MainActivity] until 12 Dec 2026. It moved out with no
 * change in behaviour: the bodies are the same, and reach the activity's
 * state through [a] where they used to reach it through the outer `this`.
 */
class Bridge(private val a: MainActivity) {

    private companion object {
        /** The most walks [history] hands the page in one go. */
        const val HISTORY_MAX = 100
    }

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
    /**
     * A walk driven by a training app through the FTMS bridge
     * (protocol/BRIDGE.md). Nothing moves here: the walk waits, paused at
     * 0:00, until the app connects and sends its Start, and AppMode takes it
     * from there.
     */
    @JavascriptInterface fun chooseApp() {
        if (a.dmk) return
        a.workout = WORKOUT
        a.clearPlan()
        a.kind = "app"
        a.planName = "Training app"
        a.resetSession()
        a.targetKph = 0.0
        a.pausedKph = 0.0
        a.session = Session.PAUSED
        a.pausedAt = SystemClock.elapsedRealtime()
        a.startAppWalk()
        a.repaint()
    }

    /** Offer the App choice only once a bridge could be accepted. */
    @JavascriptInterface fun appAvailable(): Boolean = a.cfg.appSecret().isNotEmpty()

    /** "Continue without app": the app walk becomes an ordinary walk. */
    @JavascriptInterface fun appContinue() { a.askDetachApp() }

    @JavascriptInterface fun choose() {
        if (a.dmk) return
        a.workout = WORKOUT
        a.clearPlan()
        a.kind = "casual"
        a.resetSession()
        // Straight to the warm-up pace, not a ramp towards it — see
        // [startKph]. The mode still travels on its own and ahead of the
        // speed: the board ignores a KPH write while the console is IDLE,
        // and the poll loop's split is what guarantees that order.
        a.beginWarmup()
        a.pendingWrite = mapOf(
            FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
            FitPro.Field.KPH to a.targetKph,
        )
        Log.i(TAG, "workout chosen — starting at ${"%.1f".format(a.targetKph)} km/h")
        a.repaint()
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
        if (a.dmk || a.workout != WORKOUT || a.route != null || a.planSteps.isNotEmpty()) return
        val now = System.currentTimeMillis()
        val t = RunTarget.parse(kind, value, now) ?: run {
            Log.w(TAG, "target: ignoring $kind=$value")
            return
        }
        a.runTarget = t
        a.targetArmedAt = now
        a.targetReached = false
        a.targetBaseSec = Double.NaN
        a.targetBaseM = Double.NaN
        // A warm-up already skipped by the time this lands (it cannot be,
        // the page calls straight after choose — but a direct ACTIVE start
        // must still count from somewhere).
        if (a.session == Session.ACTIVE) {
            a.targetBaseSec = a.elapsedSec()
            a.targetBaseM = a.sessionDistance
        }
        Log.i(TAG, "target: ${t.describe(a.cfg.metric())} set")
        a.repaint()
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
        if (a.dmk) return
        val template = Plan.byId(templateId) ?: run {
            Log.w(TAG, "no such template: $templateId")
            return
        }
        a.clearTarget()
        a.hiitSteps = emptyList()
        a.planLoops = minutes <= 0
        a.planLap = 1
        a.planElapsed = 0.0
        // Clamped against what this board actually reports, not what the
        // template hoped for.
        a.planSteps = Plan.resolve(template,
            if (a.planLoops) a.cfg.openLapMin() else minutes, a.minGrade, a.maxGrade)
        a.planName = template.name
        a.kind = "guided"
        a.routeKey = ""
        a.stepIndex = -1
        a.baselineKph = 0.0
        a.inclineAuto = true
        a.lastInclineMoveAt = 0L

        a.workout = WORKOUT
        a.planFinished = false
        a.resetSession()
        a.session = Session.ACTIVE
        a.activeSince = SystemClock.elapsedRealtime()
        a.phaseEndsAt = 0L
        a.phaseTotalMs = 0L
        a.targetKph = a.startKph()
        a.targetGrade = 0.0
        a.rampReason = ""
        a.pendingWrite = mapOf(
            FitPro.Field.GRADE to 0.0,
            FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
            FitPro.Field.KPH to a.targetKph,
        )
        Log.i(TAG, "guided walk: ${template.name}, " +
                (if (a.planLoops) "open (${a.cfg.openLapMin()} min circuit)" else "$minutes min") +
                ", ${a.planSteps.size} segments, grade clamped to ${a.minGrade}..${a.maxGrade}")
        // The ground is fixed for the whole walk — one lap of it, if this is
        // a circuit — so it goes over once rather than riding along with
        // every frame.
        a.pushPlan()
        a.repaint()
    }

    /**
     * One walker's recorded walks, newest first, for the History screen —
     * at most [HISTORY_MAX], which is twelve weeks of walking every day with
     * room over. The page draws it on its own: no session state is involved,
     * and a guest has nothing here (History does not record guests).
     */
    @JavascriptInterface fun history(who: String, limit: Int): String {
        val arr = JSONArray()
        if (who.isBlank()) return arr.toString()
        a.history.recent(who, limit.coerceIn(1, HISTORY_MAX)).forEach { arr.put(it.json()) }
        return arr.toString()
    }

    // --- Training Plans -----------------------------------------------------------
    //
    // The catalogue is open to anyone; everything about a walker's own plan
    // refuses a guest, who has not agreed to be remembered (see TrainingPlan).

    /** The walker's Person, or null for a guest. */
    private fun planPerson(): Settings.Person? = a.cfg.person(a.walker)

    private fun planToday(): Long? = a.planToday()

    /** The catalogue, as index.json lists it. */
    @JavascriptInterface fun planIndex(): String =
        JSONArray().apply { a.plans.index().forEach { put(PlanData.json(it)) } }.toString()

    /** One plan's file, or "null" for an id the catalogue does not hold. */
    @JavascriptInterface fun planGet(id: String): String = a.plans.text(id) ?: "null"

    /**
     * Everything the plan screens need about the current walker: whether
     * they can have a plan at all, today's date, the plan they are on and
     * where they are in it, and their paces.
     */
    @JavascriptInterface fun planState(): String = planStateJson().toString()

    private fun planStateJson(): JSONObject {
        val out = JSONObject()
        val p = planPerson()
        val today = planToday()
        out.put("guest", p == null).put("clock", today != null)
            .put("today", today?.let { TrainingPlan.iso(it) } ?: JSONObject.NULL)
        if (p == null) return out
        val st = a.planStore.state(p.id)
        val e = st.enrollment
        out.put("enrollment", e?.let { TrainingPlan.json(it) } ?: JSONObject.NULL)
            .put("pace", st.pace?.let { TrainingPlan.json(it) } ?: JSONObject.NULL)
            .put("past", st.past.size)
        val entry = e?.let { en -> a.plans.index().firstOrNull { it.id == en.planId } }
        out.put("plan", entry?.let { PlanData.json(it) } ?: JSONObject.NULL)
        val day = if (e != null && entry != null && today != null) TrainingPlan.dayFor(e, entry.weeks, today) else null
        out.put("day", day?.let { JSONObject().put("week", it.week).put("weekday", it.weekday) } ?: JSONObject.NULL)
        return out
    }

    /** Paces seeded from a recent race: `{ok, pace}` or `{ok:false, error}`. Saves nothing. */
    @JavascriptInterface fun planSeed(distanceM: Double, sec: Double): String =
        when (val r = TrainingPlan.seedFromRace(distanceM, sec)) {
            is TrainingPlan.Result.Ok -> JSONObject().put("ok", true).put("pace", TrainingPlan.json(r.value))
            is TrainingPlan.Result.Bad -> JSONObject().put("ok", false).put("error", r.why)
        }.toString()

    /**
     * Start a plan: `{planId, startDate | raceDate, pace}`. Replaces the
     * walker's current plan, which moves to their past plans.
     */
    @JavascriptInterface fun planEnroll(json: String): String {
        val out = JSONObject().put("ok", false)
        val p = planPerson() ?: return out.put("error", "guests do not keep a plan").toString()
        val today = planToday() ?: return out.put("error", "the console's clock is not set").toString()
        val o = try { JSONObject(json) } catch (_: Exception) { return out.put("error", "not readable").toString() }
        val entry = a.plans.index().firstOrNull { it.id == o.optString("planId") }
        if (entry == null || a.plans.plan(entry.id) == null) return out.put("error", "no such plan").toString()
        val pace = TrainingPlan.parseProfile(o.optJSONObject("pace"))
            ?: return out.put("error", "a pace is out of range").toString()
        fun opt(k: String) = if (o.isNull(k)) null else o.optString(k, "").ifBlank { null }
        return when (val r = TrainingPlan.enroll(entry, today, opt("startDate"), opt("raceDate"))) {
            is TrainingPlan.Result.Bad -> out.put("error", r.why).toString()
            is TrainingPlan.Result.Ok -> {
                a.planStore.enroll(p.id, r.value, pace)
                Log.i(TAG, "plan: ${p.id} enrolled on ${entry.id} v${entry.version}, week 1 from ${r.value.startDate}" +
                    (r.value.raceDate?.let { ", race $it" } ?: ""))
                planStateJson().put("ok", true).toString()
            }
        }
    }

    /**
     * The walker's plan, at the version they are pinned to, with the day
     * [week]/[weekday] in it built at their paces. Null when any of that is
     * missing.
     */
    private fun planDayBuilt(week: Int, weekday: Int): Triple<PlanData.Plan, TrainingPlan.Store.State, PlanWorkout.Built?>? {
        val p = planPerson() ?: return null
        val st = a.planStore.state(p.id)
        val e = st.enrollment ?: return null
        val pace = st.pace ?: return null
        val plan = a.plans.plan(e.planId, e.planVersion) ?: return null
        val day = plan.weeks.getOrNull(week - 1)?.days?.getOrNull(weekday) ?: return null
        return Triple(plan, st, PlanWorkout.build(day, pace, PlanData.dayName(plan, week, weekday)))
    }

    /** The walker, their plan and its file, or why not. */
    private class PlanCtx(val person: Settings.Person, val e: TrainingPlan.Enrollment, val plan: PlanData.Plan,
                          val file: JSONObject, val today: Long?)

    private fun planCtx(out: JSONObject): PlanCtx? {
        val p = planPerson() ?: run { out.put("error", "guests do not keep a plan"); return null }
        val e = a.planStore.state(p.id).enrollment ?: run { out.put("error", "no plan"); return null }
        val plan = a.plans.plan(e.planId, e.planVersion)
        val text = a.plans.text(e.planId, e.planVersion)
        if (plan == null || text == null) { out.put("error", "no such plan"); return null }
        return PlanCtx(p, e, plan, JSONObject(text), planToday())
    }

    private fun dayJson(c: PlanCtx, week: Int, weekday: Int): JSONObject? =
        c.file.optJSONArray("weeks")?.optJSONObject(week - 1)?.optJSONArray("days")?.optJSONObject(weekday)

    private fun dateOf(c: PlanCtx, week: Int, weekday: Int): Long =
        TrainingPlan.epochDay(c.e.startDate)!! + (week - 1) * 7L + weekday

    /** What the page shows of a session: its figures, never the workout or segments. */
    private fun sessionBrief(s: TrainingPlan.Session): JSONObject {
        fun opt(v: Any?) = v ?: JSONObject.NULL
        return JSONObject().put("source", s.source).put("status", s.status).put("date", s.date)
            .put("m", opt(s.actualM)).put("sec", opt(s.actualSec))
            .put("share", opt(TrainingPlan.share(s.planned, s.actualM, s.actualSec)))
            .put("avgHr", opt(s.avgHr)).put("effort", opt(s.effort)).put("notes", opt(s.notes))
            .put("edited", s.edited).put("swapped", s.swapped)
    }

    /**
     * One week of the walker's plan as a calendar: `{ok, week, weeks,
     * today, share, days}`. Each day carries the plan file's own entry
     * (from the version they enrolled on, so it is the day [planDay]
     * builds), its status, its sessions, and the runs moved onto it.
     */
    @JavascriptInterface fun planCalendar(week: Int): String {
        val out = JSONObject().put("ok", false)
        val c = planCtx(out) ?: return out.toString()
        val wk = c.plan.weeks.getOrNull(week - 1) ?: return out.put("error", "no such week").toString()
        val sessions = a.planStore.sessions(c.person.id, c.e)
        // With the clock unset nothing has gone by yet, so nothing reads as skipped.
        val today = c.today ?: (TrainingPlan.epochDay(c.e.startDate)!! - 1)
        fun statusOf(w: Int, d: Int): TrainingPlan.DayStatus? {
            val entry = c.plan.weeks.getOrNull(w - 1)?.days?.getOrNull(d)?.entry ?: return null
            return TrainingPlan.dayStatus(entry, dateOf(c, w, d), today,
                sessions.filter { it.week == w && it.weekday == d })
        }
        val statuses = (0..6).map { statusOf(week, it)!! }
        val days = JSONArray()
        for (d in 0..6) {
            val date = dateOf(c, week, d)
            val st = statuses[d]
            val movedIn = JSONArray()
            sessions.filter { it.status == "moved" && it.date == TrainingPlan.iso(date) }
                .distinctBy { it.week to it.weekday }
                .filter { statusOf(it.week, it.weekday)?.movedTo == it.date }
                .forEach { m ->
                    movedIn.put(JSONObject().put("week", m.week).put("weekday", m.weekday)
                        .put("type", dayJson(c, m.week, m.weekday)?.optString("type") ?: ""))
                }
            days.put(JSONObject()
                .put("date", TrainingPlan.iso(date))
                .put("entry", dayJson(c, week, d) ?: JSONObject())
                .put("status", st.status)
                .put("share", st.share ?: JSONObject.NULL)
                .put("movedTo", st.movedTo ?: JSONObject.NULL)
                .put("movedIn", movedIn)
                .put("sessions", JSONArray(sessions.filter { it.week == week && it.weekday == d && it.status != "moved" }
                    .map { sessionBrief(it) })))
        }
        return out.put("ok", true).put("week", week).put("weeks", c.plan.weeks.size)
            .put("today", c.today?.let { TrainingPlan.iso(it) } ?: JSONObject.NULL)
            .put("share", TrainingPlan.weekShare(wk.days.map { it.entry }, statuses) ?: JSONObject.NULL)
            .put("days", days).toString()
    }

    private fun entryType(e: PlanData.Entry): String = when (e) {
        is PlanData.Entry.Steady -> e.type
        is PlanData.Entry.Walk -> "walk"
        is PlanData.Entry.Interval -> "interval"
        is PlanData.Entry.Tempo -> "tempo"
        is PlanData.Entry.Benchmark -> e.type
        is PlanData.Entry.Off -> e.type
    }

    /**
     * A plan run against the last one like it (PlanMetrics.compareJson), or
     * "null". [walkId] empty asks for the run just finished, for the live
     * summary; a History walk's id for that walk's own session.
     */
    @JavascriptInterface fun planCompare(walkId: String): String {
        if (walkId.isEmpty()) return a.lastPlanCompare?.toString() ?: "null"
        val p = planPerson() ?: return "null"
        val all = a.planStore.sessions(p.id)
        val s = all.firstOrNull { it.walkRecordId == walkId } ?: return "null"
        return PlanMetrics.compareJson(s, all, planToday())?.toString() ?: "null"
    }

    /**
     * The plan so far, for the progress view (PlanProgress): `{ok, weeks,
     * series, benchmarks, finished}`. [withOutdoor] puts runs logged from
     * outside on the trends; tests and races run outside are on either way.
     */
    @JavascriptInterface fun planProgress(withOutdoor: Boolean): String {
        val out = JSONObject().put("ok", false)
        val c = planCtx(out) ?: return out.toString()
        val sessions = a.planStore.sessions(c.person.id, c.e)
        val start = TrainingPlan.epochDay(c.e.startDate)!!
        // With the clock unset nothing has begun, so every week reads as ahead.
        val today = c.today ?: (start - 1)
        return out.put("ok", true)
            .put("weeks", JSONArray(PlanProgress.weeks(c.plan, start, today, sessions).map { PlanProgress.json(it) }))
            .put("series", JSONArray(PlanProgress.series(sessions, withOutdoor).map { PlanProgress.json(it) }))
            .put("benchmarks", JSONArray(PlanProgress.benchmarks(sessions).map { PlanProgress.json(it) }))
            .put("finished", c.today != null && PlanProgress.finished(c.plan, start, c.today, sessions))
            .toString()
    }

    /** The end-of-plan report (PlanProgress.report), or `{ok:false}` while the plan is still running. */
    @JavascriptInterface fun planReport(): String {
        val out = JSONObject().put("ok", false)
        val c = planCtx(out) ?: return out.toString()
        val today = c.today ?: return out.put("error", "the console's clock is not set").toString()
        val sessions = a.planStore.sessions(c.person.id, c.e)
        val start = TrainingPlan.epochDay(c.e.startDate)!!
        if (!PlanProgress.finished(c.plan, start, today, sessions)) return out.put("error", "the plan is still running").toString()
        return PlanProgress.json(PlanProgress.report(c.plan, start, today, sessions)).put("ok", true)
            .put("startDate", c.e.startDate).put("raceDate", c.e.raceDate ?: JSONObject.NULL).toString()
    }

    /**
     * New paces suggested by the walker's latest whole test or race, or
     * "null": `{from, current, proposed}` in km/h. Nothing is changed until
     * [planProposalAnswer] says so.
     */
    @JavascriptInterface fun planProposal(): String {
        val out = JSONObject()
        val c = planCtx(out) ?: return "null"
        val st = a.planStore.state(c.person.id)
        val p = PlanProgress.proposal(a.planStore.sessions(c.person.id, c.e), a.planStore.answered(c.person.id), st.pace)
        return p?.let { PlanProgress.json(it).toString() } ?: "null"
    }

    /**
     * Answer the proposal: `{id, apply}`. The paces applied are worked out
     * again here from the stored session, never taken from the page, so what
     * is saved is exactly what PlanProgress proposes.
     */
    @JavascriptInterface fun planProposalAnswer(json: String): String {
        val out = JSONObject().put("ok", false)
        val c = planCtx(out) ?: return out.toString()
        val o = try { JSONObject(json) } catch (_: Exception) { return out.put("error", "not readable").toString() }
        val st = a.planStore.state(c.person.id)
        val p = PlanProgress.proposal(a.planStore.sessions(c.person.id, c.e), a.planStore.answered(c.person.id), st.pace)
        if (p == null || p.from.sessionId != o.optString("id")) return out.put("error", "nothing to answer").toString()
        val apply = o.optBoolean("apply", false)
        a.planStore.answer(c.person.id, p.from.sessionId, if (apply) p.proposed else null)
        Log.i(TAG, "plan: ${c.person.id} ${if (apply) "applied" else "kept their paces over"} the paces from " +
            "the week ${p.from.week} ${p.from.type} (${"%.0f".format(p.from.m)} m in ${"%.0f".format(p.from.sec)} s)")
        return planStateJson().put("ok", true).toString()
    }

    /** A strength or cross-training day ticked off by hand: `{week, weekday, notes?}`. */
    @JavascriptInterface fun planCheckOff(json: String): String {
        val out = JSONObject().put("ok", false)
        val c = planCtx(out) ?: return out.toString()
        val today = c.today ?: return out.put("error", "the console's clock is not set").toString()
        val o = try { JSONObject(json) } catch (_: Exception) { return out.put("error", "not readable").toString() }
        val week = o.optInt("week", 0); val weekday = o.optInt("weekday", -1)
        val entry = c.plan.weeks.getOrNull(week - 1)?.days?.getOrNull(weekday)?.entry
            ?: return out.put("error", "no such plan day").toString()
        if (!(entry is PlanData.Entry.Off && entry.type != "rest")) return out.put("error", "only strength and cross-training are ticked off").toString()
        if (dateOf(c, week, weekday) > today) return out.put("error", "that day has not come yet").toString()
        val notes = o.optString("notes", "").trim().take(TrainingPlan.MAX_NOTES).ifBlank { null }
        a.planStore.addSession(c.person.id, TrainingPlan.Session(
            id = java.util.UUID.randomUUID().toString().take(8),
            planId = c.e.planId, planVersion = c.e.planVersion, planStart = c.e.startDate, enrollmentId = c.e.id,
            week = week, weekday = weekday, date = TrainingPlan.iso(today),
            source = "check_off", status = "done", planned = TrainingPlan.Planned(0.0, 0.0, false),
            actualM = null, actualSec = null, notes = notes, at = System.currentTimeMillis()))
        Log.i(TAG, "plan: ${c.person.id} ticked off week $week day ${weekday + 1}")
        return out.put("ok", true).toString()
    }

    /** Move a run day to another date, today or later: `{week, weekday, date}`. */
    @JavascriptInterface fun planMove(json: String): String {
        val out = JSONObject().put("ok", false)
        val c = planCtx(out) ?: return out.toString()
        val today = c.today ?: return out.put("error", "the console's clock is not set").toString()
        val o = try { JSONObject(json) } catch (_: Exception) { return out.put("error", "not readable").toString() }
        val week = o.optInt("week", 0); val weekday = o.optInt("weekday", -1)
        val entry = c.plan.weeks.getOrNull(week - 1)?.days?.getOrNull(weekday)?.entry
            ?: return out.put("error", "no such plan day").toString()
        if (!PlanWorkout.onTreadmill(entry)) return out.put("error", "only a run day moves").toString()
        val to = o.optString("date", "")
        TrainingPlan.checkMove(c.e, c.plan.weeks.size, today, to)?.let { return out.put("error", it).toString() }
        a.planStore.addSession(c.person.id, TrainingPlan.Session(
            id = java.util.UUID.randomUUID().toString().take(8),
            planId = c.e.planId, planVersion = c.e.planVersion, planStart = c.e.startDate, enrollmentId = c.e.id,
            week = week, weekday = weekday, date = to, source = "move", status = "moved",
            planned = TrainingPlan.Planned(0.0, 0.0, false), actualM = null, actualSec = null,
            at = System.currentTimeMillis()))
        Log.i(TAG, "plan: ${c.person.id} moved week $week day ${weekday + 1} to $to")
        return out.put("ok", true).toString()
    }

    /**
     * A run done away from the treadmill, typed in: `{week, weekday, date,
     * distanceM, sec, avgHr?, repSecs?, tempoSec?, effort?, notes?}`.
     * Blank (null) stays null. Measured against the day as the plan builds
     * it at the walker's paces, the same as a treadmill run of it.
     */
    @JavascriptInterface fun planOutdoor(json: String): String {
        val out = JSONObject().put("ok", false)
        val c = planCtx(out) ?: return out.toString()
        val today = c.today ?: return out.put("error", "the console's clock is not set").toString()
        val o = try { JSONObject(json) } catch (_: Exception) { return out.put("error", "not readable").toString() }
        val week = o.optInt("week", 0); val weekday = o.optInt("weekday", -1)
        val (_, _, built) = planDayBuilt(week, weekday) ?: return out.put("error", "no such plan day").toString()
        built ?: return out.put("error", "nothing to run on this day").toString()
        fun d(k: String): Double? = if (!o.has(k) || o.isNull(k)) null else o.optDouble(k, Double.NaN)
        fun i(k: String): Int? = if (!o.has(k) || o.isNull(k)) null else o.optInt(k)
        val reps = o.optJSONArray("repSecs")?.let { r -> (0 until r.length()).map { if (r.isNull(it)) null else r.optDouble(it, Double.NaN) } } ?: emptyList()
        val distanceM = d("distanceM"); val sec = d("sec"); val avgHr = i("avgHr"); val effort = i("effort"); val tempo = d("tempoSec")
        TrainingPlan.checkOutdoor(distanceM, sec, avgHr, effort, reps, tempo)?.let { return out.put("error", it).toString() }
        val date = TrainingPlan.epochDay(o.optString("date", "")) ?: return out.put("error", "not a date").toString()
        if (date > today) return out.put("error", "that day has not come yet").toString()
        if (date < TrainingPlan.epochDay(c.e.startDate)!!) return out.put("error", "that is before the plan began").toString()
        val planned = TrainingPlan.planned(built)
        val status = TrainingPlan.runStatus(planned, distanceM, sec)
        val entry = c.plan.weeks[week - 1].days[weekday].entry
        val metrics = PlanMetrics.ofOutdoor(PlanMetrics.keyFor(entry), entryType(entry), distanceM!!, sec!!, avgHr, reps)
        a.planStore.addSession(c.person.id, TrainingPlan.Session(
            id = java.util.UUID.randomUUID().toString().take(8),
            planId = c.e.planId, planVersion = c.e.planVersion, planStart = c.e.startDate, enrollmentId = c.e.id,
            week = week, weekday = weekday, date = TrainingPlan.iso(date),
            source = "outdoor_manual", status = status, planned = planned,
            actualM = distanceM, actualSec = sec, avgHr = avgHr, repSecs = reps, tempoSec = tempo,
            effort = effort, notes = o.optString("notes", "").trim().take(TrainingPlan.MAX_NOTES).ifBlank { null },
            at = System.currentTimeMillis(), metrics = metrics))
        Log.i(TAG, "plan: ${c.person.id} logged an outdoor run for week $week day ${weekday + 1} as $status")
        return out.put("ok", true).put("status", status).toString()
    }

    /**
     * A plan day as the HIIT editor takes it: `{ok, workout, warmupSec}`,
     * `workout` null for a rest, strength or cross-training day. Built fresh
     * from the plan and today's paces; nothing is saved.
     */
    @JavascriptInterface fun planDay(week: Int, weekday: Int): String {
        val out = JSONObject().put("ok", false)
        val (_, _, built) = planDayBuilt(week, weekday) ?: return out.put("error", "no such plan day").toString()
        out.put("ok", true)
        if (built == null) return out.put("workout", JSONObject.NULL).toString()
        return out.put("workout", Hiit.toJson(built.workout))
            .put("warmupSec", built.warmupSec)
            .put("plannedM", PlanWorkout.plannedMeters(built.workout))
            .put("planned", TrainingPlan.json(TrainingPlan.planned(built)))
            .toString()
    }

    /**
     * Run a plan day: `{week, weekday, workout?, swapped?}`. Without
     * `workout` it runs as built. With it, it runs that instead (edited on
     * the editor, or one of the walker's own when `swapped`), and the run
     * still belongs to that day. Warm-up and cool-down are the console's
     * (Settings); a tempo day's easy opening is its warm-up, not a second one.
     */
    @JavascriptInterface fun choosePlanDay(json: String): String {
        val out = JSONObject().put("ok", false)
        if (a.dmk) return out.put("error", "the safety key is out").toString()
        val o = try { JSONObject(json) } catch (_: Exception) { return out.put("error", "not readable").toString() }
        val week = o.optInt("week", 0)
        val weekday = o.optInt("weekday", -1)
        val (plan, st, built) = planDayBuilt(week, weekday) ?: return out.put("error", "no such plan day").toString()
        built ?: return out.put("error", "nothing to run on this day").toString()
        val swapped = o.optBoolean("swapped", false)
        val w = if (o.has("workout") && !o.isNull("workout")) {
            when (val r = Hiit.parse(o.getJSONObject("workout").put("name", built.workout.name))) {
                is Hiit.Result.Bad -> return out.put("error", r.why).toString()
                is Hiit.Result.Ok -> r.workout
            }
        } else built.workout
        val edited = !swapped && Hiit.toJson(w).getJSONArray("items").toString() !=
            Hiit.toJson(built.workout).getJSONArray("items").toString()
        val run = TrainingPlan.Run(
            planPerson()!!.id, plan.id, plan.version, week, weekday,
            edited = edited, swapped = swapped, teaches = built.teaches && !edited && !swapped,
            planStart = st.enrollment!!.startDate, enrollmentId = st.enrollment.id, planned = TrainingPlan.planned(built),
            workout = Hiit.toJson(w),
            type = entryType(plan.weeks[week - 1].days[weekday].entry),
            key = PlanMetrics.keyFor(plan.weeks[week - 1].days[weekday].entry),
        )
        val warm = maxOf(a.cfg.warmupMs(), if (swapped) 0L else built.warmupSec * 1000L)
        Log.i(TAG, "plan: ${run.personId} runs ${plan.id} week $week day ${weekday + 1}" +
            (if (swapped) ", swapped for their own workout" else if (edited) ", edited" else "") +
            (if (run.teaches) "" else "; will not teach the HR model"))
        return out.put("ok", startHiit(w, warm, run)).toString()
    }

    /** Change the walker's paces: `{easy, fast, tempo, interval, recovery, walk}` in km/h. */
    @JavascriptInterface fun planSavePace(json: String): String {
        val p = planPerson() ?: return JSONObject().put("ok", false).put("error", "guests do not keep a plan").toString()
        val pace = try { TrainingPlan.parseProfile(JSONObject(json)) } catch (_: Exception) { null }
            ?: return JSONObject().put("ok", false).put("error", "a pace is out of range").toString()
        a.planStore.savePace(p.id, pace)
        Log.i(TAG, "plan: ${p.id} paces saved")
        return planStateJson().put("ok", true).toString()
    }

    /** Stop the walker's plan. It is kept with their past plans, not deleted. */
    @JavascriptInterface fun planStop(): String {
        val p = planPerson() ?: return planState()
        a.planStore.stop(p.id)
        Log.i(TAG, "plan: ${p.id} stopped their plan")
        return planState()
    }

    /** Every HIIT workout on this console, presets first — see [Hiit.Store]. */
    @JavascriptInterface fun hiitList(): String = a.hiitStore.json()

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
                val saved = a.hiitStore.save(r.workout)
                Log.i(TAG, "hiit: saved \"${saved.name}\" (${saved.id}), " +
                    "${saved.phases.size} phases, ${saved.totalSec} s")
                out.put("ok", true).put("id", saved.id)
            }
        }
        return out.put("workouts", JSONArray(a.hiitStore.json())).toString()
    }

    /** Remove a workout for everybody. Presets refuse; see [hiitRestore]. */
    @JavascriptInterface fun hiitDelete(id: String): String {
        a.hiitStore.delete(id)
        Log.i(TAG, "hiit: deleted $id")
        return a.hiitStore.json()
    }

    /** Put a preset back as it shipped. */
    @JavascriptInterface fun hiitRestore(id: String): String {
        a.hiitStore.restore(id)
        Log.i(TAG, "hiit: restored $id to its default")
        return a.hiitStore.json()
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
    /**
     * NEXT on the HIIT hero (fork-merge D8): end the current phase now. Only
     * while a HIIT workout is running and the belt is moving; the poll loop
     * does the skip, see [MainActivity.hiitTick].
     */
    @JavascriptInterface fun hiitNext() {
        if (a.hiitSteps.isEmpty() || a.dmk || a.session != Session.ACTIVE) return
        a.hiitSkipAsked = true
    }

    @JavascriptInterface fun chooseHiit(id: String) {
        if (a.dmk) return
        val w = a.hiitStore.byId(id) ?: run {
            Log.w(TAG, "hiit: no such workout: $id")
            return
        }
        startHiit(w)
    }

    /**
     * Run a workout straight from the editor, as edited, without saving it
     * (fork-merge D10). Parsed and refused exactly as [hiitSave] would, and
     * never written to hiit.json. History records it under the name it was
     * run with. Answers {"ok":true} or {"ok":false,"error":…} so the editor
     * can say why.
     */
    @JavascriptInterface fun chooseHiitJson(json: String): String {
        val out = JSONObject()
        if (a.dmk) return out.put("ok", false).put("error", "the safety key is out").toString()
        val r = try { Hiit.parse(JSONObject(json)) } catch (e: Exception) {
            Hiit.Result.Bad("not readable")
        }
        when (r) {
            is Hiit.Result.Bad -> {
                Log.w(TAG, "hiit: unsaved start refused — ${r.why}")
                out.put("ok", false).put("error", r.why)
            }
            is Hiit.Result.Ok -> {
                Log.i(TAG, "hiit: starting \"${r.workout.name}\" as edited, not saved")
                out.put("ok", startHiit(r.workout))
            }
        }
        return out.toString()
    }

    /**
     * "Draw over other apps" for the HIIT warning (fork-merge D11). Answers
     * "granted", or with [ask] opens Android's own screen for it and answers
     * "asked". "blocked" if this console's Android will not open that screen,
     * in which case Settings shows the adb command that grants it instead.
     */
    @JavascriptInterface fun overlayAccess(ask: Boolean): String {
        if (a.stepWarn.canDraw()) return "granted"
        if (!ask) return "missing"
        return try {
            val i = android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:" + a.packageName))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            if (i.resolveActivity(a.packageManager) == null) "blocked"
            else { a.runOnUiThread { try { a.startActivity(i) } catch (e: Exception) {
                Log.w(TAG, "overlay: could not open the permission screen: ${e.message}") } }; "asked" }
        } catch (e: Exception) {
            Log.w(TAG, "overlay: ${e.message}")
            "blocked"
        }
    }

    /**
     * What the coach is told about a plan day: the day, and the last flat
     * run like it with its age. Null when the plan file cannot be read, which
     * leaves the coach as it is on any HIIT run.
     */
    private fun planCoachContext(run: TrainingPlan.Run): PlanTalk.Context? = try {
        val entry = a.plans.plan(run.planId, run.planVersion)?.weeks?.getOrNull(run.week - 1)
            ?.days?.getOrNull(run.weekday)?.entry
        entry?.let {
            PlanTalk.context(run.week, run.weekday, it, run.key, a.planStore.sessions(run.personId),
                a.planToday(), a.cfg.units() == "mi")
        }
    } catch (e: Exception) {
        Log.w(TAG, "plan: no coach context: ${e.message}")
        null
    }

    /** Would [hiitSave] or [chooseHiitJson] take this? Changes nothing. */
    @JavascriptInterface fun hiitCheck(json: String): String {
        val r = try { Hiit.parse(JSONObject(json)) } catch (e: Exception) {
            Hiit.Result.Bad("not readable")
        }
        val out = JSONObject()
        return when (r) {
            is Hiit.Result.Bad -> out.put("ok", false).put("error", r.why)
            is Hiit.Result.Ok -> out.put("ok", true)
        }.toString()
    }

    /**
     * Start [w]; false if it expands to nothing on this board.
     *
     * @param warmupMs  null for HIIT from the list, which is only its phases
     *                  (owner, 6 Dec 2026); a plan day's warm-up otherwise,
     *                  the console's own, after which [MainActivity.beginWorkout]
     *                  starts phase 1
     * @param run       the plan day this is, carried until it is recorded
     */
    private fun startHiit(w: Hiit.Workout, warmupMs: Long? = null, run: TrainingPlan.Run? = null): Boolean {
        val steps = Hiit.expand(w, a.minKph, a.maxKph, a.minGrade, a.maxGrade)
        if (steps.isEmpty()) return false
        a.clearPlan()
        a.planRun = run
        if (run != null) a.coach.plan = planCoachContext(run)
        a.hiitSteps = steps
        a.hiitSpeedDue = false
        a.planSteps = a.hiitPlanSteps(steps)
        a.planName = w.name
        a.kind = if (run != null) "plan" else "hiit"
        a.planElapsed = 0.0
        a.lastInclineMoveAt = 0L

        a.workout = WORKOUT
        a.planFinished = false
        a.resetSession()
        if (warmupMs != null) {
            // Phase 1 waits for the warm-up: stepIndex stays -1 until
            // beginWorkout, and the warm-up is the casual walk's own.
            a.inclineAuto = false
            a.beginWarmup(warmupMs)
            a.pendingWrite = mapOf(
                FitPro.Field.GRADE to 0.0,
                FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
                FitPro.Field.KPH to a.targetKph,
            )
        } else {
            a.stepIndex = 0
            a.inclineAuto = true
            a.session = Session.ACTIVE
            a.activeSince = SystemClock.elapsedRealtime()
            a.phaseEndsAt = 0L
            a.phaseTotalMs = 0L
            a.targetKph = a.paceKph(steps[0].kph)
            a.targetGrade = 0.0
            a.rampReason = ""
            a.pendingWrite = mapOf(
                FitPro.Field.GRADE to 0.0,
                FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
                FitPro.Field.KPH to a.targetKph,
            )
        }
        Log.i(TAG, (if (run != null) "plan: " else "hiit: ") + "\"${w.name}\", ${steps.size} phases, " +
            "${"%.0f".format(steps.last().endSec)} s" +
            (if (warmupMs != null) " after a ${warmupMs / 1000} s warm-up" else "") +
            ", starting at ${"%.1f".format(a.targetKph)} km/h; speed clamped to ${a.minKph}..${a.maxKph}, " +
            "grade to ${a.minGrade}..${a.maxGrade}")
        a.pushPlan()
        a.repaint()
        return true
    }

    /**
     * The routes cached on this console, for the picker.
     *
     * Read from disk at boot, so this answers whether or not there is a
     * network — which is the whole reason [Routes] writes a file.
     */
    @JavascriptInterface fun routes(): String = a.routes.json()

    /**
     * Go and read the route folder now.
     *
     * Returns immediately; the fetch is on its own thread and the picker
     * re-reads [routes] the next time it is opened. The settings screen
     * polls [routeSyncStatus] to say how it went.
     */
    @JavascriptInterface fun syncRoutes() {
        a.routeSync.refresh("routes: asked for on the settings screen")
    }

    /** What the last fetch did, in words, for the settings screen. */
    @JavascriptInterface fun routeSyncStatus(): String = JSONObject()
        .put("status", a.routeSync.status)
        .put("count", a.routes.count())
        .put("ready", a.cfg.routeFetchReady())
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
        if (a.dmk) return
        val found = a.routes.byId(id) ?: run {
            Log.w(TAG, "no such route: $id")
            return
        }
        val r = if (loop) found.outAndBack() else found

        a.clearTarget()
        a.hiitSteps = emptyList()
        a.route = r
        a.routeLooped = loop
        a.planLoops = false
        a.planLap = 1
        a.planElapsed = 0.0
        // Steps carry the same ground so the HUD can draw it, expressed in
        // metres. Nothing reads them as seconds while a route is active —
        // routeTick owns the position — but the sparkline and the segment
        // counter both want the shape.
        a.planSteps = r.segments.map {
            Plan.Step(startSec = it.startM, endSec = it.endM,
                      incline = it.incline.coerceIn(a.minGrade, a.maxGrade),
                      paceDelta = 0.0, label = r.name, note = "")
        }
        a.planName = r.name
        a.kind = "route"
        a.routeKey = if (loop) found.id + ":loop" else found.id
        a.forgetRouteBest()
        a.routeBest = a.routeBests.best(a.walker, a.routeKey)
        a.routeBest?.let {
            Log.i(TAG, "route: racing a best of ${RouteBests.clock(it.finishSec)}")
        }
        a.stepIndex = -1
        a.baselineKph = 0.0
        a.inclineAuto = true
        a.lastInclineMoveAt = 0L
        // Read once per walk: changing it in Settings mid-walk is not a jolt
        // of the deck under somebody's feet.
        a.routeFlatOffset = a.cfg.routeFlatOffset()
        if (a.routeFlatOffset > 0.0) Log.i(TAG, "route: flat offset +${a.routeFlatOffset}% on the deck")

        a.workout = WORKOUT
        a.planFinished = false
        a.resetSession()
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
        a.beginWarmup()
        a.targetGrade = 0.0
        a.pendingWrite = mapOf(
            FitPro.Field.GRADE to 0.0,
            FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
            FitPro.Field.KPH to a.targetKph,
        )
        Log.i(TAG, "route: ${r.name}, ${"%.2f".format(r.distanceM / 1000)} km, " +
                "${"%.0f".format(r.climbM)} m climb, ${r.segments.size} segments" +
                if (loop) " (looped)" else "")
        a.pushPlan()
        a.repaint()
    }

    /** Straight to the workout proper, keeping whatever pace is set. */
    @JavascriptInterface fun skipWarmup() {
        if (a.session != Session.WARMUP) return
        a.beginWorkout("warm-up skipped")
        a.repaint()
    }

    /** Cool-down is the last thing standing between here and the summary. */
    @JavascriptInterface fun skipCooldown() {
        if (a.session != Session.COOLDOWN) return
        a.guard.requestFinish()
        a.repaint()
    }

    /** Belt to a halt, timer held. The board's own Pause is the legal exit
     *  from Running — writing Idle while running is silently ignored. */
    @JavascriptInterface fun pause() {
        // Remember the pace so RESUME can go straight back to it. Taken
        // before the stop zeroes it.
        a.enterPause(a.targetKph)
        a.guard.stopBelt("stop pressed")
        a.repaint()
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
        // A ramped phase resumes at the ramp's current point, not its start.
        val r = SessionRules.onResume(a.dmk, a.session, a.pausedInWarmup,
            a.hiitSteps.getOrNull(a.stepIndex)?.let { a.quantise(it.kphAt(a.planElapsed), MainActivity.KPH_STEP) },
            a.pausedKph, a.cfg.warmupKph()) ?: return
        // A cool-down is now a phase you can change your mind out of, not
        // just a countdown to the summary — COOL DOWN is the button that
        // starts it, and the screen it puts up offers the way back. From a
        // cool-down the belt is still turning, so this is a ramp back up to
        // the pace rather than a start from a standstill; the branch below
        // already handles both.
        val fromCooldown = r.fromCooldown
        // Changed their mind about finishing: the cool-down so far becomes
        // part of the workout, and the next one freezes afresh.
        if (fromCooldown) {
            a.runTotals = null
            a.runTrace = null
            a.recovery.clear()
        }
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
        val toWarmup = r.toWarmup
        val warmLeftMs = a.pausedWarmupLeftMs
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
        if (r.bank) a.accumulatedMs += now - a.activeSince
        a.session = r.session
        a.pausedAt = 0L
        a.activeSince = now
        a.phaseEndsAt = if (toWarmup) now + warmLeftMs else 0L
        a.phaseTotalMs = if (toWarmup) a.pausedWarmupTotalMs else 0L
        a.forgetHeldWarmup()
        a.rampReason = ""
        // A HIIT run goes back to the speed of the phase it is in, not to
        // whatever the belt was doing at the press: the interval decides.
        if (r.hiitPhase) { a.hiitSpeedDue = false; a.inclineAuto = true }
        a.targetKph = a.paceKph(r.kph)
        // A ramp carries on from here; a hold from before the pause is spent.
        if (r.hiitPhase) { a.hiitRampHeld = false; a.hiitRampKph = a.targetKph }
        // Mode first, speed behind it — the board ignores a KPH write from
        // a console it does not think is running, and coming back from a
        // pause is exactly that case. The poll loop's split is what puts
        // them in that order.
        a.pendingWrite = mapOf(
            FitPro.Field.WORKOUT_MODE to FitPro.Mode.RUNNING.toDouble(),
            FitPro.Field.KPH to a.targetKph,
        )
        Log.i(TAG, "resuming at ${"%.1f".format(a.targetKph)} km/h" +
                when {
                    toWarmup && fromCooldown ->
                        " (out of the cool-down and back into the warm-up, " +
                                "${warmLeftMs / 1000}s left)"
                    toWarmup -> " (back into the warm-up, ${warmLeftMs / 1000}s left)"
                    fromCooldown -> " (out of the cool-down)"
                    else -> ""
                })
        a.repaint()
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
        // A walk the training app drives ends at once, with no cool-down of
        // STRIDE's: the app has its own, and STRIDE's would carry on at a pace
        // the app never asked for. One that never started has nothing to
        // summarise.
        a.appMode?.let { m ->
            when (m.state) {
                AppMode.State.WAITING, AppMode.State.READY -> {
                    Log.i(TAG, "app walk ended before it started")
                    home()
                    return
                }
                AppMode.State.RUNNING, AppMode.State.HELD, AppMode.State.LOST -> {
                    Log.i(TAG, "app walk ended on the screen")
                    a.finishWorkout()
                    a.repaint()
                    return
                }
                else -> {}
            }
        }
        // A plan day is HIIT underneath but ends in the cool-down like a walk.
        when (SessionRules.onEnd(a.session, a.hiitSteps.isNotEmpty() && a.planRun == null)) {
            SessionRules.End.IGNORE -> return
            SessionRules.End.FINISH_COOLDOWN_CUT -> {
                Log.i(TAG, "cool-down ended early")
                a.guard.requestFinish()
            }
            // Ending from a pause means the belt is already stopped. Running a
            // cool-down from there spins it back up to 2 km/h only to walk it
            // down again, which is disconcerting and faintly alarming — the
            // workout was over the moment STOP was pressed.
            SessionRules.End.FINISH_FROM_PAUSE -> {
                Log.i(TAG, "ended from a pause — no cool-down, belt already stopped")
                // The plan is deliberately left standing: the summary is a
                // summary *of* it, and clearing it here is what used to put
                // "manual walk" at the top of a guided walk's recap. It goes on
                // the way out of the summary — see home().
                a.finishWorkout()
            }
            // HIIT has no cool-down (owner, 6 Dec 2026): the workout's own
            // phases are the cool-down, and ending early means ending.
            SessionRules.End.FINISH_HIIT -> {
                Log.i(TAG, "hiit: ended by hand")
                a.finishWorkout()
            }
            SessionRules.End.START_COOLDOWN -> a.beginCooldown("cool down pressed")
        }
        a.repaint()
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
        a.session = Session.WELCOME
        a.appMode = null
        // The guest's age was for the walk that just ended. The next person
        // on the belt gets asked for their own.
        a.guestAge = 0
        a.guestAgeAssumed = false
        a.refreshWalkerZones()
        a.workout = "none"
        a.summaryLine = ""
        a.summaryUrl = ""
        a.summarySpoken = false
        a.clearPlan()
        a.resetSession()
        // The belt was stopped when the workout ended and the deck was
        // parked with it — see finishWorkout — so there is nothing to
        // chase here. This is the transition back to Idle, which is the
        // state the belt interlock expects the next walk to start from.
        //
        // No GRADE: an incline set by hand on the summary screen is a
        // choice about the next walk, and DONE is not the moment to throw
        // it away.
        a.targetKph = 0.0
        a.pendingWrite = mapOf(
            FitPro.Field.WORKOUT_MODE to FitPro.Mode.IDLE.toDouble(),
            FitPro.Field.KPH to 0.0,
        )
        a.repaint()
    }

    @JavascriptInterface fun speed(delta: Double) {
        if (!Session.isMoving(a.session) || a.dmk) return
        // A hand on the belt outranks the zone loop, permanently. Before
        // the clamping below, so that a press refused by the board's own
        // limits still counts as taking it back: the walker pressed, and
        // what they meant was "stop steering", not "add a tenth".
        a.zoneTakenByHand()
        // And a HIIT ramp, until the next phase (fork-merge D7).
        if (a.hiitRampable()) { a.hiitRampHeld = true; Log.i(TAG, "hiit: ramp held by hand until the next phase") }
        var next = a.targetKph + delta
        // Below the machine's minimum there is no "slow", only stopped —
        // so stepping down out of the bottom of the range means stop, and
        // stepping up out of zero jumps straight to the minimum.
        next = if (next < a.minKph) { if (delta > 0) a.minKph else 0.0 } else next
        a.targetKph = next.coerceIn(0.0, a.maxKph)
        a.pendingWrite = mapOf(FitPro.Field.KPH to a.targetKph)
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
        if (!Session.isMoving(a.session) || a.dmk) return
        // Taking the coach's suggested pace is a hand on the belt too, and
        // it is the one that would otherwise be quietly undone twenty
        // seconds later by a loop that disagreed with the suggestion.
        a.zoneTakenByHand()
        a.targetKph = if (kph < a.minKph) 0.0 else kph.coerceIn(0.0, a.maxKph)
        a.pendingWrite = mapOf(FitPro.Field.KPH to a.targetKph)
        Log.i(TAG, "pace: took the suggestion, ${"%.1f".format(a.targetKph)} km/h")
    }

    /** Incline has no interlock — the board services it in any state. */
    @JavascriptInterface fun incline(delta: Double) {
        // Touching the hill takes it back from the plan until the next
        // segment. Same rule as speed abandoning its ramp: the person on the
        // treadmill outranks the schedule.
        if (a.inclineAuto) {
            a.inclineAuto = false
            Log.i(TAG, "guided: incline taken over by hand for this segment")
        }
        // A hand on the incline outranks the levelling nag, exactly as it
        // outranks the plan. Otherwise setting a slope from the summary
        // screen would be undone a fifth of a second later.
        if (a.levelling) {
            a.levelling = false
            Log.i(TAG, "levelling abandoned — incline set by hand")
        }
        a.targetGrade = (a.targetGrade + delta).coerceIn(a.minGrade, a.maxGrade)
        a.pendingWrite = mapOf(FitPro.Field.GRADE to a.targetGrade)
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
        if (a.hiitSteps.isNotEmpty()) {
            Log.i(TAG, "zone: refused — a HIIT workout sets its own speeds")
            return
        }
        if (a.walkerZoneFloors.isEmpty()) {
            Log.i(TAG, "zone: refused — this walker has no zones to steer to")
            return
        }
        val z = if (zone in 1..HrZones.TOP) zone else 0
        a.zoneTarget = z
        a.zoneAuto = z > 0
        a.zoneControl.reset(SystemClock.elapsedRealtime())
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
        if (a.zoneTarget < 1) return
        a.zoneAuto = true
        a.zoneControl.reset(SystemClock.elapsedRealtime())
        Log.i(TAG, "zone: belt handed back to the loop, target zone ${a.zoneTarget}")
    }

    /** Off → Low → Medium → High → Auto → Off */
    @JavascriptInterface fun fan() {
        a.fanState = (a.fanState + 1) % 5
        a.pendingWrite = mapOf(FitPro.Field.FAN_STATE to a.fanState.toDouble())
    }

    @JavascriptInterface fun setFan(level: Int) {
        a.fanState = level.coerceIn(0, 4)
        a.pendingWrite = mapOf(FitPro.Field.FAN_STATE to a.fanState.toDouble())
    }

    @JavascriptInterface fun setWalker(name: String) {
        a.walker = name
        // A named walker brings their own birthday, so anything a guest
        // typed before them is not theirs and must not survive the tap.
        a.guestAge = 0
        a.guestAgeAssumed = false
        a.refreshWalkerZones()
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
        if (Session.isMoving(a.session)) {
            Log.i(TAG, "guest age: refused, belt is moving")
            return false
        }
        a.guestAge = if (age in HrZones.AGE_RANGE) age else 0
        a.guestAgeAssumed = assumed && a.guestAge > 0
        a.refreshWalkerZones()
        Log.i(TAG, "guest age: " + when {
            a.guestAge == 0 -> "not given"
            a.guestAgeAssumed -> "${a.guestAge}, assumed"
            else -> "${a.guestAge}"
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
        .put("floors", JSONArray().apply { a.walkerZoneFloors.forEach { put(it) } })
        .put("max", a.walkerHrMax)
        .put("age", a.walkerAge)
        .put("resting", a.walkerRhr)
        .put("karvonen", a.walkerRhr in HrZones.RHR_RANGE)
        // True when the maximum is one the walker measured rather than one
        // Tanaka guessed from their birthday. Not a caveat to display —
        // a measured maximum is the better number — but the settings
        // screen says which it is drawing, so it has to know.
        .put("maxMeasured", a.walkerMaxHr > 0)
        // True when the age was typed at the welcome screen rather than
        // stored, so the page can label the zones as an assumption.
        .put("guest", a.guestAge > 0 && a.cfg.person(a.walker) == null)
        // Zones built on an age nobody gave. Draw them, and say so.
        .put("assumed", a.guestAgeAssumed)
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
    @JavascriptInterface fun hrTrace(): String =
        traceJson(a.walkTrace.bucketSec, a.traceNow(), a.keptNow())

    /**
     * A recorded walk's trace, in the same shape as [hrTrace] so the page
     * draws a past walk with the code that draws the live one. Empty samples
     * for a walk with none — recorded before 14 Dec 2026, or not [who]'s.
     */
    @JavascriptInterface fun historyTrace(who: String, id: String): String {
        val t = if (who.isBlank()) null else a.history.trace(who, id)
        return traceJson(t?.bucketSec ?: HrTrace.BASE_BUCKET_SEC, t?.samples ?: emptyList(),
            t?.kept ?: RunDetail.Kept.NONE)
    }

    /** The grade rides along as the fourth figure since 19 Dec 2026, for the
     *  incline under the summary's heart graph; splits and recovery beside
     *  the samples. */
    private fun traceJson(bucket: Double, samples: List<HrTrace.Sample>, kept: RunDetail.Kept): String {
        val pts = JSONArray()
        for (s in samples) {
            pts.put(JSONArray().apply {
                put(Math.round(s.at * 10.0) / 10.0)
                put(s.bpm)
                put(Math.round(s.kph * 10.0) / 10.0)
                put(Math.round(s.grade * 10.0) / 10.0)
            })
        }
        return kept.into(JSONObject()
            .put("bucket", bucket)
            .put("samples", pts))
            .toString()
    }

    /** "I've put the key back." If it is still out, the next poll re-raises. */
    @JavascriptInterface fun ackDmk() {
        a.dmkLatched = false
        a.dmk = false
        a.repaint()
    }

    /**
     * Dismiss the coach: shut it up mid-sentence and drop anything still in
     * flight. Silencing the speaker is the point of the tap — clearing the
     * words while the audio played on would be the worst of both.
     */
    @JavascriptInterface fun hushCoach() {
        a.voice.stop()
        a.coach.hush()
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
    @JavascriptInterface fun setUi(name: String) = a.switchUi(name)

    @JavascriptInterface fun currentUi(): String = a.chosenUi()

    /** "1280x800" or "1920x1080", read by the resolution script at the top of
     *  hud.html before anything is drawn. Synchronous for the same reason
     *  [currentUi] is. */
    @JavascriptInterface fun resolution(): String = a.cfg.resolution()

    /** Only the ones actually in this build, so the settings screen cannot
     *  offer a blank page. */
    @JavascriptInterface fun availableUis(): String =
        org.json.JSONArray(a.available()).toString()

    // --- settings -------------------------------------------------------
    //
    // The settings screen is one shared document (assets/ui/stride-settings.js)
    // rendered into whichever interface is up, so all of this is read and
    // written through here rather than through five copies of it.

    @JavascriptInterface fun settingsJson(): String = a.cfg.json().toString()

    /**
     * Who Home Assistant knows about, minus anyone already added here.
     *
     * Filtered on the console rather than in the settings screen so the
     * "already added" test uses the same `haPerson` link the rest of the
     * app does, instead of matching names in JavaScript.
     */
    @JavascriptInterface fun haPeople(): String {
        val linked = a.cfg.people().map { it.haPerson }.filter { it.isNotEmpty() }.toSet()
        val taken = a.cfg.people().map { it.name.lowercase() }.toSet()
        val out = JSONArray()
        try {
            val arr = JSONArray(a.haPersons)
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
        a.cfg.set(key, value)
        val secret = key == Settings.MQTT_PASS || key == Settings.APP_SECRET || key == "ha_token"
        Log.i(TAG, "settings: $key = ${if (secret) "***" else value}")
        a.applySetting(key)
    }

    @JavascriptInterface fun addPerson(name: String): String {
        a.cfg.addPerson(name)?.let { Log.i(TAG, "settings: added ${it.name} (${it.id})") }
        return a.cfg.json().toString()
    }

    /** Add somebody from Home Assistant, linked rather than merely named. */
    @JavascriptInterface fun addHaPerson(entityId: String, first: String): String {
        a.cfg.addPerson(first, entityId)?.let {
            Log.i(TAG, "settings: added ${it.name} linked to $entityId")
        }
        return a.cfg.json().toString()
    }

    @JavascriptInterface fun removePerson(name: String): String {
        a.cfg.savePeople(a.cfg.people().filterNot { it.name == name })
        // Whoever is mid-walk keeps walking; only the list changed.
        Log.i(TAG, "settings: removed $name")
        return a.cfg.json().toString()
    }

    @JavascriptInterface fun setPersonFlag(name: String, flag: String, on: Boolean): String {
        a.cfg.savePeople(a.cfg.people().map {
            if (it.name != name) it
            else if (flag == "coached") it.copy(coached = on) else it.copy(publish = on)
        })
        return a.cfg.json().toString()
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
        a.cfg.savePeople(a.cfg.people().map {
            if (it.name == name) it.copy(birthday = clean) else it
        })
        // The walker may be the person just edited, and the zones both the
        // coach and the targeting loop use come off a cached copy.
        a.refreshWalkerZones()
        Log.i(TAG, "settings: birthday for $name -> " +
            if (clean.isNotEmpty()) "$clean (age ${HrZones.ageOn(clean)})" else "not given")
        return a.cfg.json().toString()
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
        a.cfg.savePeople(a.cfg.people().map {
            if (it.name == name) it.copy(restingHr = clean) else it
        })
        a.refreshWalkerZones()
        Log.i(TAG, "settings: resting hr for $name -> " +
            if (clean > 0) "$clean bpm" else "not given")
        return a.cfg.json().toString()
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
        if (Session.isMoving(a.session)) {
            Log.i(TAG, "settings: max hr refused, belt is moving")
            return a.cfg.json().toString()
        }
        val clean = if (bpm in HrZones.MAX_RANGE) bpm else 0
        a.cfg.savePeople(a.cfg.people().map {
            if (it.name == name) it.copy(maxHr = clean) else it
        })
        a.refreshWalkerZones()
        Log.i(TAG, "settings: max hr for $name -> " +
            if (clean > 0) "$clean bpm, measured" else "formula")
        return a.cfg.json().toString()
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
        if (Session.isMoving(a.session)) {
            Log.i(TAG, "settings: max auto speed refused, belt is moving")
            return a.cfg.json().toString()
        }
        val clean = if (kph.isNaN() || kph < a.minKph) 0.0
                    else Math.round(kph.coerceAtMost(a.maxKph) * 10.0) / 10.0
        a.cfg.savePeople(a.cfg.people().map {
            if (it.name == name) it.copy(maxAutoKph = clean) else it
        })
        a.refreshWalkerZones()
        Log.i(TAG, "settings: max auto speed for $name -> " +
            if (clean > 0.0) "${"%.1f".format(clean)} km/h" else "the board's maximum")
        return a.cfg.json().toString()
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
        if (Session.isMoving(a.session)) {
            Log.i(TAG, "settings: heart model reset refused, belt is moving")
            return a.cfg.json().toString()
        }
        a.cfg.person(name)?.let {
            a.cfg.setHrModel(it.id, null)
            Log.i(TAG, "settings: heart model for $name reset to the textbook prior")
        }
        return a.cfg.json().toString()
    }

    // --- heart rate strap ---
    @JavascriptInterface fun hrScan() {
        // Asking is asynchronous: the dialog is still on screen when this
        // returns. Scanning through it is the documented way to get an
        // empty list that looks exactly like "no straps here", so the scan
        // waits for the answer — see onRequestPermissionsResult.
        if (a.ensureScanPermission()) a.strap.scan()
    }

    @JavascriptInterface fun hrFound(): String = JSONArray().apply {
        a.strap.found().forEach {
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
        a.strap.stopScan()
        a.cfg.addStrap(address, name)
        Log.i(TAG, "hr: pairing with $name — " +
                "${a.cfg.knownStraps().size} monitor(s) known")
        a.applyStrap()
    }

    /** Forget one monitor, leaving everybody else's alone. */
    @JavascriptInterface fun hrForget(address: String, name: String) {
        a.cfg.forgetStrap(address, name)
        Log.i(TAG, "hr: forgot ${name.ifBlank { address }} — " +
                "${a.cfg.knownStraps().size} left")
        // Reconnect against what is left rather than simply dropping the
        // link: forgetting hers while he is mid-walk should leave his
        // pulse alone, and the one being forgotten may not be the one
        // currently connected.
        a.strap.disconnect()
        a.applyStrap()
    }

    @JavascriptInterface fun hrStatus(): String = JSONObject()
        .put("available", a.strap.available)
        .put("scanning", a.strap.scanning)
        .put("connected", a.strap.connected)
        .put("bpm", a.strap.bpm())
        .put("battery", a.strap.battery)
        // Every monitor known, and which one is live. The screen lists them
        // all so that forgetting is per monitor rather than all-or-nothing.
        .put("straps", JSONArray().apply {
            a.cfg.knownStraps().forEach {
                put(JSONObject()
                    .put("address", it.addr)
                    .put("name", it.name)
                    .put("live", a.strap.connected && a.strap.currentName == it.name))
            }
        })
        .put("name", a.cfg.hrName())
        .put("address", a.cfg.hrAddr())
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
        val (count, bytes) = a.tiles.cacheUsage()
        return JSONObject()
            .put("tiles", count)
            .put("bytes", bytes)
            .put("cap_mb", a.cfg.mapCacheMb())
            .toString()
    }

    /** Throws the cached tiles away. Costs the next walk a re-fetch. */
    @JavascriptInterface fun clearTileCache() {
        a.tiles.clearCache()
        Log.i(TAG, "tile cache cleared")
    }

    @JavascriptInterface fun mqttTest() {
        Thread {
            a.applyMqttSettings()
            Log.i(TAG, "settings: mqtt test — ${if (a.mqtt.connected) "connected" else "failed"}")
        }.start()
    }

    @JavascriptInterface fun mqttStatus(): String = JSONObject()
        .put("enabled", a.cfg.haEnabled())
        .put("connected", a.mqtt.connected)
        .put("broker", a.cfg.mqttHost())
        .toString()

    /** What the board says it can do. Reported, never set — see Settings. */
    @JavascriptInterface fun boardLimits(): String = JSONObject()
        .put("minGrade", a.minGrade).put("maxGrade", a.maxGrade)
        .put("minKph", a.minKph).put("maxKph", a.maxKph)
        .toString()

    @JavascriptInterface fun about(): String = JSONObject()
        .put("version", BuildConfig.VERSION_NAME)
        .put("build", BuildConfig.VERSION_CODE)
        .put("board", "FitPro · device 0x%02x".format(a.deviceId))
        .put("android", android.os.Build.VERSION.RELEASE)
        .toString()

    @JavascriptInterface fun resetSettings(): String {
        a.cfg.resetSettings()
        a.applySetting("")
        Log.i(TAG, "settings: reset to defaults")
        return a.cfg.json().toString()
    }

    /** Screen sleep. The panel is the only light in the room at 6am. */
    @JavascriptInterface fun dim(on: Boolean) {
        a.runOnUiThread {
            a.window.attributes = a.window.attributes.apply {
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
    @JavascriptInterface fun wakeState(): String = a.board.wakeState()

    /** The second, deliberate half of the tap. See [wakeBoard]. */
    @JavascriptInterface fun wakeBoard() = a.board.wakeBoard()
}
