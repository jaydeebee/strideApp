package dev.stride.hud

import dev.stride.hud.MainActivity.Companion.WAKE_WAIT_MS
import dev.stride.hud.MainActivity.Companion.TAG
import dev.stride.hud.MainActivity.Companion.SLEEP_FIELDS
import dev.stride.hud.MainActivity.Companion.SILENCE_MS
import dev.stride.hud.MainActivity.Companion.LIMITS
import dev.stride.hud.MainActivity.Companion.FOLLOW_SETTLE_MS
import dev.stride.hud.MainActivity.Companion.FAN_READ
import dev.stride.hud.MainActivity.Companion.ACTION_USB_PERMISSION
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread

/**
 * The connection to the motor board: finding it and asking for permission,
 * which device id it answers to, the VerifySecurity unlock, waking it from
 * sleep and reacquiring it after a silence, and the one-off reads of its
 * limits, sleep settings and fan.
 *
 * Moved out of [MainActivity] on 12 Dec 2026 with no change in behaviour: the
 * bodies are the same, and reach the activity's state through [a]. The
 * lock, reply and wake bookkeeping that only these functions own moved with
 * them.
 */
class BoardLink(private val a: MainActivity) {

    /** True while the board is refusing traffic pending VerifySecurity. The
     *  HUD shows this rather than sitting silently unable to act. */
    @Volatile internal var boardLocked = false
    internal var unlockAttempts = 0
    internal var lastUnlockMs = 0L

    /** When the board last said anything at all — a refusal counts, silence
     *  does not. See [boardAwake] and the null branch of [pollLoop]. */
    @Volatile internal var lastReplyMs = 0L
    @Volatile internal var lastReacquireMs = 0L

    /** When somebody last asked for the machine to be woken, or 0 if nobody
     *  has since it was last awake. See [wakeState]. */
    @Volatile internal var wakeAskedAt = 0L

    /** Null until the board has answered a fan read once. Stays null on a board
     *  that does not report fan state, and the HUD keeps its local value. */
    internal var fanReadable: Boolean? = null

    /**
     * Wait for the control board to show up on the USB bus.
     *
     * It is not always there: it has been seen to drop off the bus entirely and
     * only re-enumerate after a console reboot. Failing once and giving up left
     * the HUD looking alive but permanently disconnected, so keep looking.
     */
    internal fun acquireBoard() {
        thread(name = "usb-wait") {
            var announced = false
            while (a.running.not() && !a.isFinishing) {
                val device = a.conn.findDevice()
                if (device == null) {
                    if (!announced) {
                        Log.e(TAG, "control board not on the USB bus — waiting. " +
                                "(is com.ifit.eru enabled again? does the console need a reboot?)")
                        announced = true
                    }
                    Thread.sleep(5000)
                    continue
                }
                if (a.conn.hasPermission(device)) {
                    a.runOnUiThread { a.start(device) }
                    return@thread
                }
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0
                val pi = PendingIntent.getBroadcast(
                    a, 0, Intent(ACTION_USB_PERMISSION).setPackage(a.packageName), flags
                )
                a.runOnUiThread {
                    (a.getSystemService(Context.USB_SERVICE) as UsbManager)
                        .requestPermission(device, pi)
                }
                return@thread
            }
        }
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
    internal fun resolveDeviceId(): Boolean {
        val probe = listOf(FitPro.Field.ACTUAL_KPH)
        for (candidate in MainActivity.DEVICE_CANDIDATES) {
            var reply = a.conn.exchange(FitPro.readWrite(candidate, probe))
            if (reply == null) {
                Log.i(TAG, "device $candidate: no reply — retrying once")
                Thread.sleep(500)
                reply = a.conn.exchange(FitPro.readWrite(candidate, probe))
            }
            if (reply != null) {
                val why = FitPro.rejectReason(reply, probe)
                if (why == null || FitPro.isSecurityBlock(reply)) {
                    val answered = reply[0]
                    a.deviceId = if (answered in MainActivity.DEVICE_CANDIDATES) answered else candidate
                    Log.i(TAG, "board answers on device ${a.deviceId}" +
                            (if (a.deviceId != candidate) " (asked $candidate)" else "") +
                            if (why != null) " (locked: securityBlock)" else "")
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

        val idReply = a.conn.exchange(FitPro.command(dev, FitPro.Cmd.DEVICE_INFO))
        val id = idReply?.let { FitPro.parseDeviceInfo(it) }
        if (id == null) { Log.w(TAG, "unlock: no DeviceInfo from the board"); return false }

        // ICON only unlocks above software version 75; below that the board has
        // no security to satisfy and VerifySecurity is not supported.
        if (id.softwareVersion <= 75) {
            Log.i(TAG, "unlock: board sw ${id.softwareVersion} predates security — nothing to do")
            boardLocked = false
            return true
        }

        val sysReply = a.conn.exchange(FitPro.command(dev, FitPro.Cmd.SYSTEM_INFO, byteArrayOf(0, 0)))
        val sys = sysReply?.let { FitPro.parseSystemInfo(it) }
        if (sys == null) { Log.w(TAG, "unlock: no SystemInfo from the board"); return false }

        val verReply = a.conn.exchange(FitPro.command(dev, FitPro.Cmd.VERSION_INFO, byteArrayOf(0, 0)))
        val mlv = verReply?.let { FitPro.parseMasterLibraryVersion(it) }
        if (mlv == null) { Log.w(TAG, "unlock: no VersionInfo from the board"); return false }

        val hash = FitPro.securityHash(id.serialNumber, sys.partNumber, sys.model)
        val reply = a.conn.exchange(FitPro.verifySecurity(dev, hash, mlv))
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
    internal fun unlockWithRetries(attempts: Int = 3): Boolean {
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
    internal fun readFan() {
        if (fanReadable == false) return
        val reply = a.conn.exchange(FitPro.readWrite(a.deviceId, FAN_READ)) ?: return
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
        if (SystemClock.elapsedRealtime() - a.lastWriteMs <= FOLLOW_SETTLE_MS) return
        val level = v.toInt().coerceIn(0, 4)
        if (level != a.fanState) {
            a.fanState = level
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
        a.lastBoardMode != FitPro.Mode.SLEEP

    /** Where the wake step has got to, for the page that is asking. */
    internal fun wakeState(): String = when {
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
    internal fun wakeBoard() {
        wakeAskedAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "wake: asked for the machine — board is ${
            if (a.lastBoardMode == null) "not answering" else FitPro.Mode.name(a.lastBoardMode!!)
        }")
        // Somebody is standing in front of it: worth an attempt at the
        // transport now rather than at the end of the retry gap.
        lastReacquireMs = 0L
        a.pendingWrite = mapOf(FitPro.Field.WORKOUT_MODE to FitPro.Mode.IDLE.toDouble())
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
    internal fun reacquire(): Boolean {
        lastReacquireMs = SystemClock.elapsedRealtime()
        val device = a.conn.findDevice()
        if (device == null) {
            Log.w(TAG, "board silent and not on the USB bus — waiting for it to re-enumerate")
            return false
        }
        if (!a.conn.hasPermission(device)) {
            Log.w(TAG, "board is back on the bus but USB permission is gone — needs a relaunch")
            return false
        }
        a.conn.close()
        val err = a.conn.open(device)
        if (err != null) { Log.w(TAG, "board silent — reopen failed: $err"); return false }
        if (!resolveDeviceId()) {
            Log.w(TAG, "board silent — reopened, but it answers on none of ${MainActivity.DEVICE_CANDIDATES}")
            return false
        }
        Log.i(TAG, "board is answering again on device ${a.deviceId}")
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
    internal fun readSleepConfig() {
        for (f in SLEEP_FIELDS) {
            val one = listOf(f)
            val reply = a.conn.exchange(FitPro.readWrite(a.deviceId, one))
            if (reply == null) { Log.i(TAG, "sleep: no answer for ${f.name}"); continue }
            val why = FitPro.rejectReason(reply, one)
            if (why != null) { Log.i(TAG, "sleep: board will not report ${f.name} ($why)"); continue }
            Log.i(TAG, "sleep: ${f.name} = ${FitPro.parse(reply, one)[f]}")
        }
    }

    internal fun readLimits() {
        val reply = a.conn.exchange(FitPro.readWrite(a.deviceId, LIMITS)) ?: return
        val v = FitPro.parse(reply, LIMITS)
        v[FitPro.Field.MAX_KPH]?.let { if (it > 0) a.maxKph = it }
        v[FitPro.Field.MIN_KPH]?.let { if (it > 0) a.minKph = it }
        v[FitPro.Field.MAX_GRADE]?.let { if (it != 0.0) a.maxGrade = it }
        v[FitPro.Field.MIN_GRADE]?.let { a.minGrade = it }
        Log.i(TAG, "limits: ${a.minKph}..${a.maxKph} km/h, ${a.minGrade}..${a.maxGrade} %")
        a.strap.logRadioCapabilities()
        a.ftms.start()
    }
}
