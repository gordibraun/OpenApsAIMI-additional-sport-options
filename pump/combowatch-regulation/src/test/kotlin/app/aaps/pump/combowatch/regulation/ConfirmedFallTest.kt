package app.aaps.pump.combowatch.regulation

import app.aaps.pump.combowatch.regulation.WatchRegulator.Action
import app.aaps.pump.combowatch.regulation.WatchRegulator.Rule
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * A basal stop decided on the trend alone waits, above 100, for two readings in a row going down (owner's word,
 * 01.12.2026). The night of 30.11 the watch stopped basal thirteen times; six of the stops were followed by
 * nothing lower than 100, four of those on a single reading down after one that was level or rising.
 * Over November 1235 readings stopped basal by their trend and 82 % of them were followed by no low; with the
 * second reading asked for, and the pace of both taken from 160 up, it is a quarter fewer, and 35 of the 36
 * lows of the month are still stopped for beforehand - an hour ahead at the median, against 65 minutes.
 */
class ConfirmedFallTest {

    private fun fixture(vararg mgdlNewestFirst: Double) = Fixture().apply {
        readings = mgdlNewestFirst.mapIndexed { index, value -> GlucoseReading(minutesAgo(index * 5.0), value) }
    }

    @Test fun `one reading seven lower after a rise does not stop basal`() {
        // 01.12.2026 07:50: 133 after 140 after 131. Basal was stopped for half an hour; glucose went on to 194.
        val d = fixture(133.0, 140.0, 131.0, 131.0, 131.0, 131.0, 131.0).decide()
        assertThat(d.rule).isEqualTo(Rule.ALL_CLEAR)
        assertThat(d.action).isEqualTo(Action.Leave)
    }

    @Test fun `the second reading down does`() {
        val d = fixture(126.0, 133.0, 140.0, 131.0, 131.0, 131.0, 131.0).decide()
        assertThat(d.rule).isEqualTo(Rule.FAST_FALL)
        assertThat(d.action).isEqualTo(Action.SetTbr(0, WatchRegulator.REDUCTION_MINUTES))
    }

    @Test fun `a fall already under way is stopped for at its first fast reading`() {
        // 30.11.2026 23:05: 155 after 174 after 176 - glucose was already going down, and went on to 63.
        val d = fixture(155.0, 174.0, 176.0, 180.0, 188.0, 188.0).decide()
        assertThat(d.rule).isEqualTo(Rule.FAST_FALL)
        assertThat(d.action).isEqualTo(Action.SetTbr(0, WatchRegulator.REDUCTION_MINUTES))
    }

    @Test fun `from 160 up one reading far lower than the trend before it is carried forward at the pace of both`() {
        // 01.12.2026 08:55: 175 after 194 after 197. Down by 3, then by 19; basal was stopped, and glucose went to 254.
        val d = fixture(175.0, 194.0, 197.0, 194.0, 192.0, 184.0, 158.0).decide()
        assertThat(d.action).isEqualTo(Action.Leave)
        assertThat(d.wantedPercent).isEqualTo(100)
    }

    @Test fun `a real fall from high up is two fast readings, and stops basal as before`() {
        // 200, 188, 176: twelve and twelve. 176 - 12 * 6 = 104, under the target of 117.
        val d = fixture(176.0, 188.0, 200.0, 204.0, 206.0, 206.0).decide()
        assertThat(d.rule).isEqualTo(Rule.FAST_FALL)
        assertThat(d.action).isEqualTo(Action.SetTbr(0, WatchRegulator.REDUCTION_MINUTES))
        assertThat(d.explanation).contains("за 30 мин опустится до 104")
    }

    @Test fun `under 160 the steeper of the last change and the quarter-hour's average still sets the pace`() {
        // 155 after 158 after 159: down by one, then by three - nothing. 150 after 158 after 160: by two, then by eight - a stop.
        assertThat(fixture(155.0, 158.0, 159.0, 159.0, 159.0, 159.0).decide().action).isEqualTo(Action.Leave)
        val d = fixture(150.0, 158.0, 160.0, 160.0, 160.0, 160.0).decide()
        assertThat(d.rule).isEqualTo(Rule.FAST_FALL)
    }

    @Test fun `from 100 down nothing waits for a second reading`() {
        // 98 after 104 after 103: one reading down, but this near to low the trend acts at once, as it always did.
        val d = fixture(98.0, 104.0, 103.0, 103.0, 103.0, 103.0).decide()
        assertThat(d.wantedPercent).isEqualTo(0)
        assertThat(d.action).isEqualTo(Action.SetTbr(0, WatchRegulator.REDUCTION_MINUTES))
    }

    @Test fun `when the reading before is missing the fall is taken as a fall`() {
        val f = Fixture()
        f.readings = listOf(
            GlucoseReading(f.minutesAgo(0.0), 133.0), GlucoseReading(f.minutesAgo(10.0), 147.0),
            GlucoseReading(f.minutesAgo(15.0), 147.0), GlucoseReading(f.minutesAgo(20.0), 147.0)
        )
        assertThat(GlucoseTrend.from(f.readings, f.now)!!.previousDelta).isNull()
        assertThat(f.decide().rule).isEqualTo(Rule.FAST_FALL)
    }

    @Test fun `the forecast still sees the reading as it is - with insulin enough for a low, basal is held back at once`() {
        val f = fixture(133.0, 140.0, 131.0, 131.0, 131.0, 131.0, 131.0)
        f.snapshot = f.snapshot(ageMinutes = 50.0)
        f.boluses = listOf(BolusRecord(f.minutesAgo(40.0), 3.0))
        val d = f.decide()
        assertThat(d.rule).isEqualTo(Rule.FORECAST_LOW)
        assertThat(d.wantedPercent).isEqualTo(0)
    }

    @Test fun `nothing is added on the reading that went down, confirmed or not`() {
        val d = fixture(180.0, 187.0, 180.0, 176.0, 172.0, 168.0).decide()
        assertThat(d.rule).isEqualTo(Rule.ALL_CLEAR)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.wantedPercent).isEqualTo(100)
    }

    @Test fun `without a forecast the same holds - a single reading down is waited out, the second stops basal`() {
        // Hours after the phone's last run with no schedule from it: the trend is all the watch has.
        val single = fixture(133.0, 140.0, 131.0, 131.0, 131.0, 131.0, 131.0)
        single.snapshot = single.snapshot(ageMinutes = 600.0)
        assertThat(single.decide().action).isEqualTo(Action.Leave)

        val second = fixture(126.0, 133.0, 140.0, 131.0, 131.0, 131.0, 131.0)
        second.snapshot = second.snapshot(ageMinutes = 600.0)
        assertThat(second.decide().action).isEqualTo(Action.SetTbr(0, WatchRegulator.REDUCTION_MINUTES))
    }
}
