package app.aaps.pump.combowatch.executor

import app.aaps.pump.combowatch.protocol.BolusKind
import app.aaps.pump.combowatch.protocol.BolusReceipt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.GregorianCalendar

/**
 * 27.11.2026, 18:45: a microbolus of 0.3 U worked out at 18:45:27, the owner's 2.5 U on the pump's buttons at
 * 18:45:41, and the microbolus delivered on top of it at 18:46:19 by the connection that had just read the 2.5 U
 * out of the pump's history.
 */
class UncountedBolusTest {

    /** A time of that day by the clock of whoever runs the test: the text is written in the watch's own time. */
    private fun at(hour: Int, minute: Int, second: Int = 0): Long =
        GregorianCalendar().apply { clear(); set(2026, Calendar.NOVEMBER, 27, hour, minute, second) }.timeInMillis

    private val onThePump = BolusReceipt(bolusId = 972611, timestampEpochMs = at(18, 45, 41), tenthsIU = 25)

    @Test fun `a microbolus is withheld when the connection's reading of the history shows a bolus nobody counted`() {
        val why = UncountedBolus.withhold(BolusKind.SMB, listOf(onThePump))
        assertEquals("микродоза не подана: на помпе в 18:45 введён болюс 2,5 ЕД, которого не было в расчёте", why)
    }

    @Test fun `with nothing new in the history the microbolus goes ahead`() {
        assertNull(UncountedBolus.withhold(BolusKind.SMB, emptyList()))
    }

    @Test fun `a dose the owner asked for himself is not held back`() {
        assertNull(UncountedBolus.withhold(BolusKind.NORMAL, listOf(onThePump)))
        assertNull(UncountedBolus.withhold(BolusKind.PRIMING, listOf(onThePump)))
        assertNull(UncountedBolus.withhold(null, listOf(onThePump)))
    }

    @Test fun `a quick bolus from the pump's buttons counts like any other`() {
        val quick = BolusReceipt(bolusId = 972612, timestampEpochMs = at(13, 41, 59), tenthsIU = 8, quick = true)
        assertEquals("микродоза не подана: на помпе в 13:41 введён болюс 0,8 ЕД, которого не было в расчёте", UncountedBolus.withhold(BolusKind.SMB, listOf(quick)))
    }

    @Test fun `several boluses are all named, oldest first`() {
        val first = BolusReceipt(1, at(13, 41, 32), 15)
        val second = BolusReceipt(2, at(13, 41, 59), 8, quick = true)
        val why = UncountedBolus.withhold(BolusKind.SMB, listOf(second, first))!!
        assertEquals("микродоза не подана: на помпе введены болюсы, которых не было в расчёте — 1,5 ЕД в 13:41, 0,8 ЕД в 13:41", why)
    }

    @Test fun `the reason begins the same way whatever was found`() {
        assertTrue(UncountedBolus.withhold(BolusKind.SMB, listOf(onThePump))!!.startsWith(UncountedBolus.PREFIX))
        assertTrue(UncountedBolus.withhold(BolusKind.SMB, listOf(onThePump, onThePump.copy(bolusId = 3)))!!.startsWith(UncountedBolus.PREFIX))
    }
}
