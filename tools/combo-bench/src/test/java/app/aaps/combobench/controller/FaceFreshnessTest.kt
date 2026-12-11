package app.aaps.combobench.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceFreshnessTest {

    private val now = 1_800_000_000_000L
    private fun min(m: Int) = m * 60_000L

    @Test fun ownForecastStandsForAQuarterOfAnHour() {
        assertTrue(FaceFreshness.ownUsable(now, now - min(10)))
        assertFalse(FaceFreshness.ownUsable(now, now - min(20)))
        assertFalse(FaceFreshness.ownUsable(now, now - 14 * 60 * min(60)))
        assertFalse(FaceFreshness.ownUsable(now, 0L))
    }

    @Test fun phoneForecastStandsHalfAnHourItsInsulinFourHours() {
        assertTrue(FaceFreshness.phoneForecastUsable(now, now - min(25)))
        assertFalse(FaceFreshness.phoneForecastUsable(now, now - min(40)))
        assertTrue(FaceFreshness.phoneIobUsable(now, now - min(40)))
        assertFalse(FaceFreshness.phoneIobUsable(now, now - min(5 * 60)))
    }

    @Test fun aFigureStampedSlightlyAheadOfTheWatchClockIsFresh() {
        assertTrue(FaceFreshness.ownUsable(now, now + min(1)))
        assertFalse(FaceFreshness.ownUsable(now, now + min(10)))
    }

    @Test fun aBolusStillBeingDeliveredWhenThePhonesLoopRanIsAddedToItsFigure() {
        // The pump dates a bolus from its first drop; the watch reads it half a minute later. A loop run of the
        // phone in between is newer than the bolus by the pump's time, and still knows nothing of it.
        val learned = now - 20_000L
        assertTrue(FaceFreshness.bolusMissingFromFigure(learned, figureAtEpochMs = now - 40_000L, byPhone = true, reportPending = false))
        // A loop run after the watch reported it has counted it.
        assertFalse(FaceFreshness.bolusMissingFromFigure(learned, figureAtEpochMs = now - 5_000L, byPhone = true, reportPending = false))
    }

    @Test fun aBolusGivenByHandOnThePumpIsAddedUntilThePhoneHasHeardOfIt() {
        // Given six minutes ago on the pump itself, read by the watch just now; the phone's figure is two minutes old.
        assertTrue(FaceFreshness.bolusMissingFromFigure(now, figureAtEpochMs = now - min(2), byPhone = true, reportPending = false))
        // The report has not got through: the phone cannot have it, however new its figure.
        assertTrue(FaceFreshness.bolusMissingFromFigure(now - min(10), figureAtEpochMs = now - min(1), byPhone = true, reportPending = true))
    }

    // ---- carbohydrates on the face (07.12.2026) ---------------------------------------------------------------------

    @Test fun aloneTheFaceShowsTheWatchsOwnCountOfCarbohydratesAndWhatWasEnteredAfterIt() {
        // 06.12.2026 14:56-17:13: five meals entered on the watch with the phone away, and the face showed none of them.
        assertEquals(9.4, FaceFreshness.carbsOnBoardG(ownFigure = true, ownCobG = 9.4, enteredSinceOwnG = 0, phoneCobG = null, enteredSincePhoneG = 16)!!, 1e-9)
        // Entered a minute ago, after the watch's last forecast: on the face at once, not at the next reading.
        assertEquals(15.4, FaceFreshness.carbsOnBoardG(ownFigure = true, ownCobG = 9.4, enteredSinceOwnG = 6, phoneCobG = null, enteredSincePhoneG = 22)!!, 1e-9)
        assertEquals(6.0, FaceFreshness.carbsOnBoardG(ownFigure = true, ownCobG = 0.0, enteredSinceOwnG = 6, phoneCobG = 40.0, enteredSincePhoneG = 6)!!, 1e-9)
    }

    @Test fun aForecastFromBeforeTheWatchCountedCarbohydratesShowsNoneRatherThanAGuess() {
        // The file an older build left has no count in it; JSON reads that as not-a-number.
        assertNull(FaceFreshness.carbsOnBoardG(ownFigure = true, ownCobG = null, enteredSinceOwnG = 6, phoneCobG = 12.0, enteredSincePhoneG = 6))
        assertNull(FaceFreshness.carbsOnBoardG(ownFigure = true, ownCobG = Double.NaN, enteredSinceOwnG = 6, phoneCobG = 12.0, enteredSincePhoneG = 6))
    }

    @Test fun withThePhoneLeadingItsCountStandsPlusWhatTheWatchHasNotToldItYet() {
        assertEquals(22.0, FaceFreshness.carbsOnBoardG(ownFigure = false, ownCobG = 3.0, enteredSinceOwnG = 0, phoneCobG = 15.0, enteredSincePhoneG = 7)!!, 1e-9)
        assertNull(FaceFreshness.carbsOnBoardG(ownFigure = false, ownCobG = 3.0, enteredSinceOwnG = 0, phoneCobG = null, enteredSincePhoneG = 7))
    }

    // ---- a bolus added to an insulin figure, with what is left of it ----------------------------------------------

    /** Five hours of action, falling evenly; a sample every two and a half minutes, as the phone sends it. */
    private val curve = List(121) { 1.0 - it / 120.0 }

    @Test fun aBolusAddedToAFigureCountsForWhatIsLeftOfIt() {
        assertEquals(1.0, FaceFreshness.leftOfBolus(0L, curve), 1e-9)
        assertEquals(1.0, FaceFreshness.leftOfBolus(-min(2), curve), 1e-9)
        assertEquals(0.98, FaceFreshness.leftOfBolus(min(6), curve), 1e-9)
        assertEquals(0.5, FaceFreshness.leftOfBolus(min(150), curve), 1e-9)
        assertEquals(0.0, FaceFreshness.leftOfBolus(min(300), curve), 1e-9)
        assertEquals(0.0, FaceFreshness.leftOfBolus(min(11 * 60), curve), 1e-9)
        // Between two samples: a straight line.
        assertEquals(1.0 - 3.75 / 300.0, FaceFreshness.leftOfBolus(225_000L, curve), 1e-9)
    }

    @Test fun withoutACurveTheWholeBolusStandsAsItDid() {
        assertEquals(1.0, FaceFreshness.leftOfBolus(min(200), emptyList()), 1e-9)
    }

    @Test fun thePhoneBackAfterAnAfternoonAwayDoesNotPutFourHoursOfBolusesOnTheFaceInFull() {
        // 06.12.2026 19:02: 13.4 U of boluses from 15:08 on, none of them in the phone's first figure, were added whole
        // and the face read 13.4 with 3.4 on board. Minutes before now, units:
        val boluses = listOf(234 to 1.5, 231 to 1.0, 227 to 1.5, 221 to 1.5, 208 to 1.5, 146 to 1.0, 117 to 2.0, 35 to 1.5, 11 to 1.0, 5 to 0.5)
        val whole = boluses.sumOf { it.second }
        val left = boluses.sumOf { (minutesAgo, units) -> units * FaceFreshness.leftOfBolus(min(minutesAgo), curve) }
        assertEquals(13.0, whole, 1e-9)
        // By this straight five-hour curve 6.3 U are left; by the phone's real one, which acts sooner, it was 3.4.
        assertEquals(6.29, left, 0.01)
    }

    @Test fun theWatchsOwnForecastHoldsEveryBolusItHadReadByThen() {
        assertFalse(FaceFreshness.bolusMissingFromFigure(now - min(3), figureAtEpochMs = now - min(1), byPhone = false, reportPending = true))
        assertTrue(FaceFreshness.bolusMissingFromFigure(now - 10_000L, figureAtEpochMs = now - min(1), byPhone = false, reportPending = false))
    }

    @Test fun aBolusIsInThePhonesFigureOnlyOnceThePhoneHadFiledIt() {
        // 11.12.2026 13:17: a micro-dose of 0.4 U, learned by the watch at 13:17:56; the phone's run at 13:18:06 did not
        // have it yet, and the face showed 2.7 U instead of 3.1 for two minutes.
        val learned = now - 30_000L
        val filed = now - 15_000L
        assertTrue(FaceFreshness.bolusMissingFromFigure(learned, figureAtEpochMs = learned + 10_000L, byPhone = true, reportPending = false, phoneFiledAtEpochMs = filed))
        assertFalse(FaceFreshness.bolusMissingFromFigure(learned, figureAtEpochMs = filed + 1_000L, byPhone = true, reportPending = false, phoneFiledAtEpochMs = filed))
        // Not known when the phone filed it (the watch restarted since): the older rule.
        assertFalse(FaceFreshness.bolusMissingFromFigure(learned, figureAtEpochMs = learned + 10_000L, byPhone = true, reportPending = false, phoneFiledAtEpochMs = null))
        // Not reported yet: missing whatever the figure's time.
        assertTrue(FaceFreshness.bolusMissingFromFigure(learned, figureAtEpochMs = now, byPhone = true, reportPending = true, phoneFiledAtEpochMs = null))
    }

    @Test fun theWatchsOwnFiguresStandUntilThePhoneHasNewerOnes() {
        // 11.12.2026 13:16: the phone back after two and a half hours, its first snapshot that of its run at 10:43.
        val own = now - min(1)
        assertTrue(FaceFreshness.ownStands(alone = true, ownAtEpochMs = own, phoneMadeAtEpochMs = now))
        assertTrue(FaceFreshness.ownStands(alone = false, ownAtEpochMs = own, phoneMadeAtEpochMs = now - min(153)))
        assertFalse(FaceFreshness.ownStands(alone = false, ownAtEpochMs = own, phoneMadeAtEpochMs = now - 10_000L))
        assertTrue(FaceFreshness.ownStands(alone = false, ownAtEpochMs = own, phoneMadeAtEpochMs = null))
    }

    @Test fun thePhonesInsulinFigureIsCarriedOnByItsOwnCurve() {
        val madeAt = now - min(25)
        // 0.02 U a minute for the 25 minutes since the run: half a unit has acted.
        assertEquals(6.5, FaceFreshness.phoneIobNow(7.0, madeAt, now, List(48) { 0.02 }), 1e-9)
        // Part of a five-minute step counts for its part.
        assertEquals(6.94, FaceFreshness.phoneIobNow(7.0, now - min(3), now, List(48) { 0.02 }), 1e-9)
        // Below nothing after a stop of basal, the figure comes back up as that shortfall wears off.
        assertEquals(-0.25, FaceFreshness.phoneIobNow(-0.5, madeAt, now, List(48) { -0.01 }), 1e-9)
        // Nothing to go by: the figure as it is.
        assertEquals(7.0, FaceFreshness.phoneIobNow(7.0, madeAt, now, emptyList()), 1e-9)
        assertEquals(7.0, FaceFreshness.phoneIobNow(7.0, madeAt, now, List(48) { Double.NaN }), 1e-9)
        assertEquals(7.0, FaceFreshness.phoneIobNow(7.0, now + 5_000L, now, List(48) { 0.02 }), 1e-9)
        // Past the end of the curve nothing more acts.
        assertEquals(7.0 - 0.02 * 5 * 48, FaceFreshness.phoneIobNow(7.0, now - min(5 * 60), now, List(48) { 0.02 }), 1e-9)
    }
}
