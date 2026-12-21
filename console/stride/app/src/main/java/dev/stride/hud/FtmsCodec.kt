package dev.stride.hud

import kotlin.math.roundToInt

/**
 * The bytes of Bluetooth FTMS (Fitness Machine Service), for [AppMode].
 *
 * [Ftms] encodes much the same telemetry for the console's own radio, but
 * keeps it private to that peripheral and leaves the Control Point out on
 * purpose. The bridge needs both directions, so this is the codec on its own:
 * pure functions over byte arrays, tested in FtmsCodecTest.
 *
 * Everything is little-endian, as the spec has it. What is claimed in
 * [feature] must agree with what [treadmillData] sends, field for field: see
 * the note on [Ftms]'s FEATURES about Zwift hanging up on a machine that
 * contradicted itself.
 */
object FtmsCodec {

    // ---- UUIDs (16-bit) -----------------------------------------------------
    const val FEATURE = 0x2ACC
    const val TREADMILL_DATA = 0x2ACD
    const val TRAINING_STATUS = 0x2AD3
    const val SPEED_RANGE = 0x2AD4
    const val INCLINE_RANGE = 0x2AD5
    const val CONTROL_POINT = 0x2AD9
    const val MACHINE_STATUS = 0x2ADA

    // ---- Control Point op codes ---------------------------------------------
    const val OP_REQUEST_CONTROL = 0x00
    const val OP_RESET = 0x01
    const val OP_SET_SPEED = 0x02
    const val OP_SET_INCLINE = 0x03
    const val OP_START = 0x07
    const val OP_STOP = 0x08
    const val OP_RESPONSE = 0x80

    const val RESULT_SUCCESS = 0x01
    const val RESULT_NOT_SUPPORTED = 0x02
    const val RESULT_INVALID = 0x03
    const val RESULT_FAILED = 0x04
    const val RESULT_NOT_PERMITTED = 0x05

    /** Training Status values. */
    const val TRAINING_IDLE = 0x01
    const val TRAINING_MANUAL = 0x0D

    /**
     * Fitness Machine Feature: total distance (bit 2), inclination (bit 3),
     * heart rate (bit 10), elapsed time (bit 12); and as targets, speed
     * (bit 0) and inclination (bit 1). Without heart rate, the claim the fake
     * STRIDE made, which Runna read as "Read Data, Speed Control, Incline
     * Control".
     */
    private const val FEATURES = (1 shl 2) or (1 shl 3) or (1 shl 10) or (1 shl 12)
    private const val TARGETS = (1 shl 0) or (1 shl 1)

    /** Treadmill Data flags: bit 0 clear (speed present), total distance (2),
     *  inclination and ramp angle (3), elapsed time (10), and heart rate (8)
     *  in a frame that has one. Agrees with FEATURES. */
    private const val FLAGS = (1 shl 2) or (1 shl 3) or (1 shl 10)
    private const val FLAG_HR = 1 shl 8

    fun feature(): ByteArray = ByteArray(8).also { le32(it, 0, FEATURES); le32(it, 4, TARGETS) }

    /** Supported Speed Range: min, max, step, all km/h at 0.01. */
    fun speedRange(minKph: Double, maxKph: Double, stepKph: Double = 0.1): ByteArray =
        ByteArray(6).also {
            le16(it, 0, (minKph * 100).roundToInt())
            le16(it, 2, (maxKph * 100).roundToInt())
            le16(it, 4, (stepKph * 100).roundToInt())
        }

    /** Supported Inclination Range: min, max (signed), step, all percent at 0.1. */
    fun inclineRange(minGrade: Double, maxGrade: Double, stepGrade: Double = 0.5): ByteArray =
        ByteArray(6).also {
            le16(it, 0, (minGrade * 10).roundToInt())
            le16(it, 2, (maxGrade * 10).roundToInt())
            le16(it, 4, (stepGrade * 10).roundToInt())
        }

    fun trainingStatus(status: Int): ByteArray = byteArrayOf(0x00, status.toByte())

    /**
     * One Treadmill Data notification, in the order [FLAGS] promises.
     *
     * [bpm]: the walker's heart rate from STRIDE's own strap or watch, or 0
     * for none, in which case the field is left out rather than sent as 0:
     * an app would draw a zero as a reading.
     */
    fun treadmillData(kph: Double, grade: Double, metres: Double, elapsedSec: Long, bpm: Int = 0): ByteArray {
        val hr = bpm in 1..255
        val b = ByteArray(if (hr) 14 else 13)
        le16(b, 0, if (hr) FLAGS or FLAG_HR else FLAGS)
        le16(b, 2, (kph * 100).roundToInt().coerceIn(0, 0xFFFF))
        val m = metres.toInt().coerceIn(0, 0xFFFFFF)
        b[4] = m.toByte(); b[5] = (m shr 8).toByte(); b[6] = (m shr 16).toByte()
        le16(b, 7, (grade * 10).roundToInt().coerceIn(-32768, 32767))
        le16(b, 9, 0x7FFF)                       // ramp angle: not known
        var i = 11
        if (hr) b[i++] = bpm.toByte()            // after incline, before time: the spec's order
        le16(b, i, elapsedSec.toInt().coerceIn(0, 0xFFFF))
        return b
    }

    // ---- Fitness Machine Status ---------------------------------------------
    fun statusStoppedByUser(): ByteArray = byteArrayOf(0x02, 0x01)
    fun statusPausedByUser(): ByteArray = byteArrayOf(0x02, 0x02)
    fun statusSafetyKey(): ByteArray = byteArrayOf(0x03)
    fun statusStartedByUser(): ByteArray = byteArrayOf(0x04)
    fun statusTargetSpeed(kph: Double): ByteArray =
        ByteArray(3).also { it[0] = 0x05; le16(it, 1, (kph * 100).roundToInt()) }
    fun statusTargetIncline(grade: Double): ByteArray =
        ByteArray(3).also { it[0] = 0x06; le16(it, 1, (grade * 10).roundToInt()) }

    /** A Fitness Machine Status, in words, for the log. */
    fun statusName(b: ByteArray): String {
        val u = { at: Int -> (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) }
        return when (b[0].toInt() and 0xFF) {
            0x02 -> if (b.size > 1 && b[1].toInt() == 2) "paused by user" else "stopped by user"
            0x03 -> "safety key"
            0x04 -> "started by user"
            0x05 -> if (b.size >= 3) "speed ${"%.2f".format(u(1) / 100.0)} km/h" else "speed"
            0x06 -> if (b.size >= 3) "incline ${"%.1f".format(u(1).toShort() / 10.0)}%" else "incline"
            else -> AppLink.hex(b)
        }
    }

    /** Control Point response: 0x80, the op it answers, the result. */
    fun response(op: Int, result: Int): ByteArray =
        byteArrayOf(OP_RESPONSE.toByte(), op.toByte(), result.toByte())

    // ---- Control Point, decoded ---------------------------------------------

    sealed class Command(val op: Int) {
        object RequestControl : Command(OP_REQUEST_CONTROL) { override fun toString() = "RequestControl" }
        object Reset : Command(OP_RESET) { override fun toString() = "Reset" }
        data class SetSpeed(val kph: Double) : Command(OP_SET_SPEED)
        data class SetIncline(val grade: Double) : Command(OP_SET_INCLINE)
        object Start : Command(OP_START) { override fun toString() = "Start" }
        object Stop : Command(OP_STOP) { override fun toString() = "Stop" }
        object Pause : Command(OP_STOP) { override fun toString() = "Pause" }
        /** Anything else, or a known op with the wrong length. */
        class Other(op: Int, val invalid: Boolean) : Command(op) {
            override fun toString() = "Other(op ${"%02X".format(op)})"
        }
    }

    fun decode(b: ByteArray): Command {
        val op = b[0].toInt() and 0xFF
        return when (op) {
            OP_REQUEST_CONTROL -> Command.RequestControl
            OP_RESET -> Command.Reset
            OP_SET_SPEED ->
                if (b.size >= 3) Command.SetSpeed(u16(b, 1) / 100.0) else Command.Other(op, true)
            OP_SET_INCLINE ->
                if (b.size >= 3) Command.SetIncline(s16(b, 1) / 10.0) else Command.Other(op, true)
            OP_START -> Command.Start
            OP_STOP -> when (if (b.size >= 2) b[1].toInt() and 0xFF else 1) {
                1 -> Command.Stop
                2 -> Command.Pause
                else -> Command.Other(op, true)
            }
            else -> Command.Other(op, false)
        }
    }

    private fun u16(b: ByteArray, at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
    private fun s16(b: ByteArray, at: Int) = u16(b, at).toShort().toInt()

    private fun le16(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte()
    }

    private fun le32(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte()
        b[at + 2] = (v shr 16).toByte(); b[at + 3] = (v shr 24).toByte()
    }
}
