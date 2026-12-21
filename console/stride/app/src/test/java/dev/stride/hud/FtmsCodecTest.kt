package dev.stride.hud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** FTMS bytes, checked against what Runna sent and accepted on 2026-12-20. */
class FtmsCodecTest {

    private fun hex(b: ByteArray) = AppLink.hex(b)
    private fun cp(s: String) = FtmsCodec.decode(AppLink.unhex(s)!!)

    @Test fun featureIsWhatRunnaAcceptedPlusHeartRate() =
        assertEquals("0C14000003000000", hex(FtmsCodec.feature()))

    @Test fun rangesMatchTheX22i() {
        assertEquals("50008B070A00", hex(FtmsCodec.speedRange(0.8, 19.31)))
        assertEquals("C4FF90010500", hex(FtmsCodec.inclineRange(-6.0, 40.0)))
    }

    @Test fun treadmillDataMatchesTheFakeStride() =
        // 4.00 km/h, 1.0 %, 0 m, 0 s: what fake_stride.py sent while running.
        assertEquals("0C0490010000000A00FF7F0000", hex(FtmsCodec.treadmillData(4.0, 1.0, 0.0, 0)))

    @Test fun treadmillDataCarriesHeartRateOnlyWhenThereIsOne() {
        // Flag bit 8, and the byte between the ramp angle and the time.
        assertEquals("0C0590010000000A00FF7F8C0000", hex(FtmsCodec.treadmillData(4.0, 1.0, 0.0, 0, 140)))
        assertEquals("0C0490010000000A00FF7F0000", hex(FtmsCodec.treadmillData(4.0, 1.0, 0.0, 0, 0)))
    }

    @Test fun treadmillDataCarriesANegativeGrade() =
        assertEquals("C4FF", hex(FtmsCodec.treadmillData(0.0, -6.0, 0.0, 0)).substring(14, 18))

    @Test fun decodesRunnasCommands() {
        assertEquals(FtmsCodec.Command.Start, cp("07"))
        assertEquals(FtmsCodec.Command.SetSpeed(4.0), cp("029001"))
        assertEquals(FtmsCodec.Command.SetSpeed(1.0), cp("026400"))
        assertEquals(FtmsCodec.Command.SetIncline(0.0), cp("030000"))
        assertEquals(FtmsCodec.Command.SetIncline(1.0), cp("030A00"))
        assertEquals(FtmsCodec.Command.SetIncline(-3.0), cp("03E2FF"))
        assertEquals(FtmsCodec.Command.Stop, cp("0801"))
        assertEquals(FtmsCodec.Command.Pause, cp("0802"))
        assertEquals(FtmsCodec.Command.RequestControl, cp("00"))
    }

    @Test fun flagsWhatItCannotDecode() {
        val short = cp("02") as FtmsCodec.Command.Other
        assertTrue(short.invalid)
        val unknown = cp("11") as FtmsCodec.Command.Other
        assertEquals(0x11, unknown.op)
        assertTrue(!unknown.invalid)
    }

    @Test fun statusAndResponses() {
        assertEquals("0202", hex(FtmsCodec.statusPausedByUser()))
        assertEquals("0201", hex(FtmsCodec.statusStoppedByUser()))
        assertEquals("059001", hex(FtmsCodec.statusTargetSpeed(4.0)))
        assertEquals("060A00", hex(FtmsCodec.statusTargetIncline(1.0)))
        assertEquals("800701", hex(FtmsCodec.response(0x07, FtmsCodec.RESULT_SUCCESS)))
        assertEquals("000D", hex(FtmsCodec.trainingStatus(FtmsCodec.TRAINING_MANUAL)))
    }
}
