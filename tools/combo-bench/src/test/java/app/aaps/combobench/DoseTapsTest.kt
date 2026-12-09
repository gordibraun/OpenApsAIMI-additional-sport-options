package app.aaps.combobench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A dose on the watch is confirmed by three quick taps - always three - and only while its calculation is fresh. */
class DoseTapsTest {

    @Test fun theThirdOfThreeQuickTapsConfirms() {
        val taps = DoseTaps()
        assertFalse(taps.tap(10_000))
        assertEquals(1, taps.open(10_100))
        assertFalse(taps.tap(10_300))
        assertEquals(2, taps.open(10_400))
        assertTrue(taps.tap(10_600))
        assertEquals(0, taps.open(10_600))
    }

    @Test fun eachTapHasASecondFromTheOneBeforeNotFromTheFirst() {
        val taps = DoseTaps()
        assertFalse(taps.tap(20_000))
        assertFalse(taps.tap(20_900))
        // 1.8 s after the first, 0.9 s after the second.
        assertTrue(taps.tap(21_800))
    }

    @Test fun aPauseStartsTheCountAgain() {
        val taps = DoseTaps()
        assertFalse(taps.tap(30_000))
        assertFalse(taps.tap(30_400))
        assertEquals(2, taps.open(31_400))
        assertEquals(0, taps.open(31_401))
        // The tap after the pause is the first of a new series, not the third of the old one.
        assertFalse(taps.tap(31_500))
        assertEquals(1, taps.open(31_500))
        assertFalse(taps.tap(31_800))
        assertTrue(taps.tap(32_100))
    }

    @Test fun twoTapsNeverConfirmHoweverTheyAreSpaced() {
        // The rule this replaces dropped a second press that came sooner than 1.5 s, and took one that came later.
        for (gap in listOf(100L, 600L, 1_000L, 1_600L, 5_000L, 25_000L)) {
            val taps = DoseTaps()
            assertFalse(taps.tap(40_000))
            assertFalse("a second tap $gap ms after the first", taps.tap(40_000 + gap))
        }
    }

    @Test fun afterAConfirmationTheCountIsEmpty() {
        val taps = DoseTaps()
        taps.tap(50_000); taps.tap(50_200)
        assertTrue(taps.tap(50_400))
        // A fourth tap right behind is the first of a new series.
        assertFalse(taps.tap(50_600))
        assertEquals(1, taps.open(50_600))
    }

    @Test fun clearedTapsDoNotCountTowardsTheNextQuestion() {
        val taps = DoseTaps()
        taps.tap(60_000); taps.tap(60_200)
        taps.clear()
        assertEquals(0, taps.open(60_300))
        assertFalse(taps.tap(60_400))
        assertFalse(taps.tap(60_600))
        assertTrue(taps.tap(60_800))
    }

    @Test fun theQuestionStandsForThreeMinutes() {
        assertFalse(DoseQuestion.stale(askedAtElapsedMs = 100_000, nowElapsedMs = 100_000))
        assertFalse(DoseQuestion.stale(askedAtElapsedMs = 100_000, nowElapsedMs = 100_000 + DoseQuestion.VALID_MS - 1))
        assertTrue(DoseQuestion.stale(askedAtElapsedMs = 100_000, nowElapsedMs = 100_000 + DoseQuestion.VALID_MS))
        // 09.12.2026: worked out at 08:38:53, still offering its 6.8 U ten minutes later, after 6.3 U from the pump's buttons.
        assertTrue(DoseQuestion.stale(askedAtElapsedMs = 0, nowElapsedMs = 10 * 60_000L))
    }

    @Test fun theButtonNamesTheDoseAndThenCountsDown() {
        assertEquals("Подать 6,8 ЕД и записать 30 г", DoseQuestion.buttonText("6,8", 30, manual = false, noInsulin = false, counted = 0))
        assertEquals("Ещё два нажатия: 6,8 ЕД", DoseQuestion.buttonText("6,8", 30, manual = false, noInsulin = false, counted = 1))
        assertEquals("Ещё одно нажатие: 6,8 ЕД", DoseQuestion.buttonText("6,8", 30, manual = false, noInsulin = false, counted = 2))
        assertEquals("Подать 2,0 ЕД", DoseQuestion.buttonText("2,0", 0, manual = true, noInsulin = false, counted = 0))
        assertEquals("Ещё два нажатия: 2,0 ЕД", DoseQuestion.buttonText("2,0", 0, manual = true, noInsulin = false, counted = 1))
    }

    @Test fun carbohydratesWithoutInsulinAreOnePressAndSayNothingOfThree() {
        assertEquals("Записать 12 г без инсулина", DoseQuestion.buttonText("0,0", 12, manual = false, noInsulin = true, counted = 0))
        assertEquals("", DoseQuestion.hint(noInsulin = true, counted = 0))
    }

    @Test fun theLineOverTheButtonCountsWithIt() {
        assertEquals("Три быстрых нажатия", DoseQuestion.hint(noInsulin = false, counted = 0))
        assertEquals("Ещё два…", DoseQuestion.hint(noInsulin = false, counted = 1))
        assertEquals("Ещё одно…", DoseQuestion.hint(noInsulin = false, counted = 2))
    }
}
