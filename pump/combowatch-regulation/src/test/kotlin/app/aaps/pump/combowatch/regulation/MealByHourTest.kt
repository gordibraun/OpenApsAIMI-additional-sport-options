package app.aaps.pump.combowatch.regulation

import app.aaps.pump.combowatch.protocol.RegulationSnapshot.DaySchedule
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * A meal dose worked out on the watch is worked out with the numbers of the hour the meal is eaten in (owner's
 * word, 01.12.2026: «должны давать нормально, сколько надо»). Until then it used the ratio of the phone's last
 * run whatever the hour: the phone left behind in the evening, and breakfast was dosed by the evening's ratio.
 */
class MealByHourTest {

    /** The owner's day as the phone sent it on 01.12.2026: 6.3 g/U in the morning, 7.8 in the evening, 7.2 otherwise; target 108 until seven. */
    private fun day(f: Fixture): DaySchedule = f.day(
        sensitivity = { 49.4 },
        carbRatio = { hour -> when (hour) { in 6..10 -> 6.3; in 16..20 -> 7.8; else -> 7.2 } },
        target = { hour -> if (hour < 7) 108.0 else 117.0 }
    )

    private fun eveningRunThenAlone(hours: Double, bg: Double, withSchedule: Boolean = true): Fixture {
        val f = Fixture().glucose(bg)
        f.snapshot = f.snapshot(ageMinutes = hours * 60.0, sensitivity = 50.8, carbRatio = 7.8, target = 117.0, schedule = if (withSchedule) day(f) else null)
        return f
    }

    @Test fun `breakfast after a night without the phone is dosed by the morning's ratio, not the evening's`() {
        // 30 g at 6.3 g/U are 4.8 U; at the evening's 7.8 they were 3.8.
        val advice = WatchRegulator().adviseBolus(eveningRunThenAlone(12.0, 117.0).inputs(hour = 8), 30, 100)
        assertThat(advice.refusal).isNull()
        assertThat(advice.carbsU).isWithin(0.005).of(30 / 6.3)
        assertThat(advice.correctionU).isWithin(1e-9).of(0.0)
        assertThat(advice.tenthsIU).isEqualTo(47)
        assertThat(advice.lines.first()).containsMatch("Углеводы 30 г ÷ 6[.,]3 г/ЕД")
    }

    @Test fun `the hour decides from the first hour without the phone, not from the fifth`() {
        val advice = WatchRegulator().adviseBolus(eveningRunThenAlone(1.0, 117.0).inputs(hour = 8), 30, 100)
        assertThat(advice.tenthsIU).isEqualTo(47)
        val evening = WatchRegulator().adviseBolus(eveningRunThenAlone(1.0, 117.0).inputs(hour = 19), 30, 100)
        assertThat(evening.tenthsIU).isEqualTo(38)
    }

    @Test fun `the correction is towards the target of the hour, by the sensitivity the phone's wizard corrects by`() {
        // Three in the morning, 140: the night's target is 108. (140 - 108) / 49.4 = 0.65 U, and 10 g at 7.2 g/U are 1.39.
        val advice = WatchRegulator().adviseBolus(eveningRunThenAlone(6.0, 140.0).inputs(hour = 3), 10, 100)
        assertThat(advice.correctionU).isWithin(0.005).of((140.0 - 108.0) / 49.4)
        assertThat(advice.carbsU).isWithin(0.005).of(10 / 7.2)
        assertThat(advice.tenthsIU).isEqualTo(20)
        assertThat(advice.lines.any { it.contains("цель 108") && it.contains("ISF еды 49") }).isTrue()
    }

    @Test fun `from a phone that sends no schedule the last run's ratio and target stand, as before`() {
        val advice = WatchRegulator().adviseBolus(eveningRunThenAlone(12.0, 117.0, withSchedule = false).inputs(hour = 8), 30, 100)
        assertThat(advice.carbsU).isWithin(0.005).of(30 / 7.8)
        assertThat(advice.tenthsIU).isEqualTo(38)
    }

    @Test fun `the owner's limit cuts the dose whatever the hour's ratio makes of it`() {
        val advice = WatchRegulator().adviseBolus(eveningRunThenAlone(12.0, 117.0).inputs(hour = 8), 60, 70)
        assertThat(advice.tenthsIU).isEqualTo(70)
        assertThat(advice.limitedToTenths).isEqualTo(70)
    }

    @Test fun `insulin on board and carbohydrates at work are still counted off the watch's own record`() {
        val f = eveningRunThenAlone(12.0, 117.0)
        f.boluses = listOf(BolusRecord(f.minutesAgo(30.0), 1.0))
        val advice = WatchRegulator().adviseBolus(f.inputs(hour = 8), 30, 100)
        // Of the unit given half an hour ago, what will act within the four hours the forecast looks ahead.
        assertThat(advice.iobU).isWithin(0.05).of(0.82)
        assertThat(advice.tenthsIU).isEqualTo(39)
    }
}
