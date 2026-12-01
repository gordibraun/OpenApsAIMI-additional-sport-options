package app.aaps.pump.combowatch.regulation

import app.aaps.pump.combowatch.protocol.RegulationSnapshot.DaySchedule
import app.aaps.pump.combowatch.regulation.WatchRegulator.Action
import app.aaps.pump.combowatch.regulation.WatchRegulator.Rule
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The watch alone for longer than the phone's last run describes.
 *
 * 30.11.2026: the phone was left behind at 20:37 and came back at 10:29. Its last run was at 20:35. Until 00:35
 * the watch forecast, added three micro-doses and raised basal; after that it had no forecast at all - it could
 * stop basal and nothing else, gave 61 % of the basal over ten hours, and in the morning watched glucose go
 * from 141 to 254. Its own record of the pump held everything a forecast needs; what it lacked was the
 * sensitivity, the ratio and the target for an hour the run was not made in.
 */
class LongAloneTest {

    private fun forecast(fixture: Fixture, hour: Int = 12): WatchForecast {
        val trend = GlucoseTrend.from(fixture.readings, fixture.now)!!
        return WatchForecast(
            fixture.snapshot!!, trend, DeliveryLog(fixture.tbrs, fixture.boluses), { 1.2 }, fixture.now,
            Coefficients.at(fixture.snapshot!!, fixture.now) { hour }
        )
    }

    /** Alone for [hours], the phone having left a schedule - the same numbers around the clock unless [schedule] says otherwise. */
    private fun alone(hours: Double, bg: Double, per5: Double = 0.0, withSchedule: Boolean = true, schedule: (Fixture) -> DaySchedule = { it.day() }): Fixture {
        val fixture = Fixture().glucose(bg, per5)
        fixture.snapshot = fixture.snapshot(ageMinutes = hours * 60.0, schedule = if (withSchedule) schedule(fixture) else null)
        return fixture
    }

    // ---- the forecast -------------------------------------------------------------------------------------------------

    @Test fun `with the phone's schedule the forecast goes on past four hours, for a day and no longer`() {
        val f = Fixture()
        assertThat(WatchForecast.usable(f.snapshot(ageMinutes = 241.0), f.now)).isFalse()
        assertThat(WatchForecast.usable(f.snapshot(ageMinutes = 241.0, schedule = f.day()), f.now)).isTrue()
        assertThat(WatchForecast.usable(f.snapshot(ageMinutes = 14 * 60.0, schedule = f.day()), f.now)).isTrue()
        assertThat(WatchForecast.usable(f.snapshot(ageMinutes = 24 * 60.0 + 1.0, schedule = f.day()), f.now)).isFalse()
        // A schedule that is not sane is no schedule.
        assertThat(WatchForecast.usable(f.snapshot(ageMinutes = 300.0, schedule = f.day(target = { 0.0 })), f.now)).isFalse()
    }

    @Test fun `ten hours on with nothing done, glucose is forecast to stay where it is`() {
        val series = forecast(alone(10.0, 120.0)).series(1.2)
        assertThat(series).hasSize(49)
        assertThat(series.toSet()).containsExactly(120)
    }

    @Test fun `a dose given an hour ago is in the forecast however old the phone's run is`() {
        val plain = alone(10.0, 160.0)
        val dosed = alone(10.0, 160.0).apply { boluses = listOf(BolusRecord(minutesAgo(60.0), 1.0)) }
        // One unit at 50 mg/dL per unit, a little of it already acted.
        assertThat(forecast(plain).series(1.2).last() - forecast(dosed).series(1.2).last()).isIn(35..50)
        assertThat(forecast(dosed).iobNowU()).isWithin(0.15).of(0.92)
    }

    @Test fun `a dose from four and a half hours ago still has its tail counted, one older than the curve nothing`() {
        // Before 01.12.2026 a dose older than four hours fell out of the watch's count whole.
        val plain = alone(10.0, 160.0)
        assertThat(forecast(plain).iobNowU()).isWithin(1e-9).of(0.0)
        // 3 U with 15 % of the test insulin still to act.
        val tail = alone(10.0, 160.0).apply { boluses = listOf(BolusRecord(minutesAgo(270.0), 3.0)) }
        assertThat(forecast(tail).iobNowU()).isWithin(0.08).of(0.46)

        val gone = alone(10.0, 160.0).apply { boluses = listOf(BolusRecord(minutesAgo(8.5 * 60.0), 3.0)) }
        assertThat(forecast(gone).iobNowU()).isWithin(1e-9).of(0.0)
        assertThat(forecast(gone).series(1.2)).isEqualTo(forecast(plain).series(1.2))
    }

    @Test fun `basal the watch held back in the last hour raises the forecast, a stop nine hours ago does not`() {
        val plain = alone(10.0, 120.0)
        val stopped = alone(10.0, 120.0).apply {
            tbrs = listOf(TbrSegment(minutesAgo(60.0), 0, 30, byWatch = true), TbrSegment(minutesAgo(30.0), 0, 30, byWatch = true))
        }
        // An hour without 1.2 U/h: 1.2 U that will not act, up to 60 mg/dL.
        assertThat(forecast(stopped).series(1.2).last() - forecast(plain).series(1.2).last()).isIn(35..60)
        assertThat(forecast(stopped).iobNowU()).isLessThan(-0.8)

        val longAgo = alone(10.0, 120.0).apply { tbrs = listOf(TbrSegment(minutesAgo(9 * 60.0), 0, 30, byWatch = true)) }
        assertThat(forecast(longAgo).series(1.2)).isEqualTo(forecast(plain).series(1.2))
    }

    @Test fun `the forecast after hours is worked out with the schedule's sensitivity for the hour`() {
        val weak = alone(10.0, 160.0) { it.day(sensitivity = { 100.0 }) }.apply { boluses = listOf(BolusRecord(minutesAgo(60.0), 1.0)) }
        val usual = alone(10.0, 160.0).apply { boluses = listOf(BolusRecord(minutesAgo(60.0), 1.0)) }
        val dropWeak = 160 - forecast(weak).series(1.2).last()
        val dropUsual = 160 - forecast(usual).series(1.2).last()
        assertThat(dropWeak).isIn((2 * dropUsual - 4)..(2 * dropUsual + 4))
    }

    // ---- what the watch does with it ----------------------------------------------------------------------------------

    @Test fun `six hours alone by day, glucose high and rising - the watch adds a micro-dose and basal, as in the first four hours`() {
        // 01.12.2026 08:30: 184 and rising by 26, ten hours after the phone's last run. The watch did nothing.
        val d = alone(6.0, 170.0, per5 = 5.0).decide(hour = 9)
        assertThat(d.rule).isEqualTo(Rule.CORRECTION)
        assertThat(d.smbTenthsIU).isIn(1..5)
        assertThat(d.wantedPercent).isIn(110..150)
        assertThat(d.forecastMinMgdl).isNotNull()
        assertThat(d.iobNowU).isNotNull()
        assertThat(d.explanation).contains("микродоза")
    }

    @Test fun `the same without a schedule from the phone is what it was before - no forecast, nothing added`() {
        val d = alone(6.0, 170.0, per5 = 5.0, withSchedule = false).decide(hour = 9)
        assertThat(d.rule).isEqualTo(Rule.ALL_CLEAR)
        assertThat(d.action).isEqualTo(Action.Leave)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.forecastMinMgdl).isNull()
        assertThat(d.iobNowU).isNull()
    }

    @Test fun `at night there is still no micro-dose, only basal above profile`() {
        val d = alone(6.0, 170.0, per5 = 5.0).decide(hour = 3)
        assertThat(d.rule).isEqualTo(Rule.CORRECTION)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.wantedPercent).isEqualTo(WatchRegulator.MAX_RAISE_PERCENT)
    }

    @Test fun `the caps on what the watch adds are the same after hours`() {
        val d = alone(12.0, 260.0, per5 = 8.0).decide(hour = 14)
        assertThat(d.smbTenthsIU).isAtMost((WatchRegulator.MAX_SMB_U * 10).toInt())
        assertThat(d.wantedPercent).isAtMost(WatchRegulator.MAX_RAISE_PERCENT)
        // And the hourly cap, and the owner's own dose, hold as they did.
        val f = alone(12.0, 260.0, per5 = 8.0)
        val capped = WatchRegulator().decide(
            WatchRegulator.Inputs(f.now, f.readings, f.snapshot, f.basal, DeliveryLog(), { 14 }, smbGivenLastHourU = WatchRegulator.MAX_SMB_PER_HOUR_U)
        )
        assertThat(capped.smbTenthsIU).isEqualTo(0)
        f.boluses = listOf(BolusRecord(f.minutesAgo(10.0), 1.5))
        assertThat(f.decide(hour = 14).rule).isEqualTo(Rule.AFTER_OWNERS_BOLUS)
    }

    @Test fun `the target is the schedule's for the hour - 108 at night where the evening's run had 117`() {
        val nightTarget: (Fixture) -> DaySchedule = { f -> f.day(target = { hour -> if (hour < 7) 108.0 else 117.0 }) }
        // 125 and steady: 17 above the night's target is a third of a unit, 8 above the day's is not worth a connection.
        val night = alone(6.0, 125.0, schedule = nightTarget).decide(hour = 3)
        assertThat(night.rule).isEqualTo(Rule.CORRECTION)
        assertThat(night.explanation).contains("цель 108")
        val day = alone(6.0, 125.0, schedule = nightTarget).decide(hour = 12)
        assertThat(day.rule).isEqualTo(Rule.ALL_CLEAR)
    }

    @Test fun `the dose is sized by the schedule's sensitivity after four hours and by the run's own before`() {
        val weaker: (Fixture) -> DaySchedule = { f -> f.day(sensitivity = { 100.0 }) }
        // 53 above the target: half a unit at 100 mg/dL per unit, a whole one at the run's 50.
        val after = alone(6.0, 170.0, schedule = weaker).decide(hour = 12)
        assertThat(after.insulinReqU!!).isWithin(0.08).of(0.53)
        val before = alone(3.0, 170.0, schedule = weaker).decide(hour = 12)
        assertThat(before.insulinReqU!!).isWithin(0.12).of(1.06)
    }

    @Test fun `a forecast low is seen again after hours, where the watch used to be blind`() {
        // His own 3 U on the pump's buttons at 130 and steady, seven hours after the phone left.
        fun dosed(withSchedule: Boolean) = alone(7.0, 130.0, withSchedule = withSchedule).apply { boluses = listOf(BolusRecord(minutesAgo(40.0), 3.0)) }
        val seen = dosed(true).decide(hour = 1)
        assertThat(seen.rule).isEqualTo(Rule.FORECAST_LOW)
        assertThat(seen.wantedPercent).isEqualTo(0)
        assertThat(seen.forecastMinMgdl!!).isLessThan(80)
        assertThat(seen.iobNowU!!).isGreaterThan(2.0)
        // Grams for the face, by the phone's own rule.
        assertThat(seen.carbsToTargetG).isNotNull()

        val blind = dosed(false).decide(hour = 1)
        assertThat(blind.rule).isEqualTo(Rule.ALL_CLEAR)
        assertThat(blind.carbsToTargetG).isNull()
    }

    // ---- after a low ---------------------------------------------------------------------------------------------------

    /** Down to 67, 9 g of glucose eaten and entered on the watch, and now 113 and rising by 13; the last reading under 80 was 15 minutes ago. */
    private fun outOfALow(hoursAlone: Double): Fixture {
        val f = alone(hoursAlone, 113.0)
        f.readings = listOf(113.0, 100.0, 89.0, 75.0, 71.0, 67.0, 79.0, 84.0, 90.0).mapIndexed { index, value -> GlucoseReading(f.minutesAgo(index * 5.0), value) }
        return f
    }

    @Test fun `for an hour after a low the watch adds nothing to the rise out of it, what was eaten against the low notwithstanding`() {
        // 01.12.2026 03:05, replayed: 113 and rising by 13, twenty-five minutes after 67 and 9 g of glucose.
        // The watch would have raised basal to 150 %.
        val f = outOfALow(6.5)
        val inputs = WatchRegulator.Inputs(
            f.now, f.readings, f.snapshot, f.basal, DeliveryLog(carbs = listOf(CarbsRecord(f.minutesAgo(29.0), 9))), { 3 }
        )
        val d = WatchRegulator().decide(inputs)
        assertThat(d.rule).isEqualTo(Rule.AFTER_LOW)
        assertThat(d.wantedPercent).isEqualTo(100)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.insulinReqU).isNull()
        assertThat(d.action).isEqualTo(Action.Leave)
        assertThat(d.explanation).contains("15 мин назад сахар был ниже 80: после низкого часы ничего не добавляют 60 мин")
    }

    @Test fun `it holds in the first hours without the phone as well, and by day`() {
        val f = outOfALow(1.0)
        val d = WatchRegulator().decide(
            WatchRegulator.Inputs(f.now, f.readings, f.snapshot, f.basal, DeliveryLog(carbs = listOf(CarbsRecord(f.minutesAgo(29.0), 9))), { 15 })
        )
        assertThat(d.rule).isEqualTo(Rule.AFTER_LOW)
        assertThat(d.smbTenthsIU).isEqualTo(0)
    }

    @Test fun `a basal the watch had raised is not kept up on the rise out of a low`() {
        val f = outOfALow(6.5)
        f.tbrs = listOf(TbrSegment(f.minutesAgo(8.0), percent = 150, durationMinutes = 30, byWatch = true))
        val d = WatchRegulator().decide(
            WatchRegulator.Inputs(f.now, f.readings, f.snapshot, f.basal, DeliveryLog(f.tbrs, carbs = listOf(CarbsRecord(f.minutesAgo(29.0), 9))), { 3 })
        )
        assertThat(d.rule).isEqualTo(Rule.AFTER_LOW)
        assertThat(d.wantedPercent).isEqualTo(100)
        assertThat(d.action).isEqualTo(Action.SetTbr(WatchRegulator.NEAR_PROFILE_PERCENT, WatchRegulator.RESUME_MINUTES))
    }

    @Test fun `an hour after the low the watch corrects again`() {
        val f = alone(6.5, 150.0, per5 = 3.0)
        f.readings = f.readings.take(11) + GlucoseReading(f.minutesAgo(61.0), 72.0)
        assertThat(f.decide(hour = 3).rule).isEqualTo(Rule.CORRECTION)

        val within = alone(6.5, 150.0, per5 = 3.0)
        within.readings = within.readings.take(11) + GlucoseReading(within.minutesAgo(59.0), 72.0)
        assertThat(within.decide(hour = 3).rule).isEqualTo(Rule.AFTER_LOW)
    }

    @Test fun `basal the watch stopped for nothing is given back once glucose is steady above the target`() {
        // 01.12.2026 03:00-08:15: 64 % of the basal at 100-142, and nothing to give it back with.
        val f = alone(8.0, 135.0).apply {
            tbrs = listOf(TbrSegment(minutesAgo(90.0), 0, 30, byWatch = true), TbrSegment(minutesAgo(60.0), 50, 15, byWatch = true), TbrSegment(minutesAgo(40.0), 0, 30, byWatch = true))
        }
        val d = f.decide(hour = 5)
        assertThat(d.rule).isEqualTo(Rule.CORRECTION)
        assertThat(d.wantedPercent).isGreaterThan(100)
        assertThat(d.smbTenthsIU).isEqualTo(0)
    }
}
