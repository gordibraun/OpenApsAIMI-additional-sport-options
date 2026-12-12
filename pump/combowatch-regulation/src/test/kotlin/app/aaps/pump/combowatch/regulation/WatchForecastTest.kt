package app.aaps.pump.combowatch.regulation

import app.aaps.pump.combowatch.protocol.RegulationSnapshot
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The forecast is the phone's formula; what is tested here is what the watch feeds it - above all
 * that everything the pump did after the snapshot is counted once, and nothing twice.
 */
class WatchForecastTest {

    private fun forecast(fixture: Fixture): WatchForecast {
        val trend = GlucoseTrend.from(fixture.readings, fixture.now)!!
        return WatchForecast(fixture.snapshot!!, trend, DeliveryLog(fixture.tbrs, fixture.boluses), { 1.2 }, fixture.now)
    }

    @Test fun `with nothing on board and nothing done, glucose is forecast to stay where it is`() {
        val series = forecast(Fixture().glucose(120.0)).series(1.2)
        assertThat(series).hasSize(49)
        assertThat(series.toSet()).containsExactly(120)
    }

    @Test fun `less basal for half an hour raises the forecast, and only later`() {
        val forecast = forecast(Fixture().glucose(120.0))
        val normal = forecast.series(1.2)
        val stopped = forecast.series(0.0)
        // 0.6 U less at 50 mg/dL per unit is 30 mg/dL once it has all acted; most of it within four hours.
        assertThat(stopped.last() - normal.last()).isIn(15..30)
        assertThat(stopped[1] - normal[1]).isAtMost(1)
        for (step in 1 until stopped.size) assertThat(stopped[step]).isAtLeast(normal[step])
    }

    @Test fun `basal the watch already held back since the snapshot is in the forecast`() {
        val untouched = Fixture().glucose(120.0)
        untouched.snapshot = untouched.snapshot(ageMinutes = 40.0)
        val stopped = Fixture().glucose(120.0)
        stopped.snapshot = stopped.snapshot(ageMinutes = 40.0)
        stopped.tbrs = listOf(
            TbrSegment(stopped.minutesAgo(40.0), 0, 30, byWatch = true),
            TbrSegment(stopped.minutesAgo(10.0), 0, 30, byWatch = true)
        )
        val a = forecast(untouched).series(1.2)
        val b = forecast(stopped).series(1.2)
        // 40 minutes without 1.2 U/h is 0.8 U that will not act: up to 40 mg/dL at 50 per unit.
        assertThat(b.last() - a.last()).isIn(20..40)
    }

    @Test fun `a bolus given after the snapshot lowers the forecast, one given before it is already in the snapshot`() {
        val base = Fixture().glucose(160.0)
        base.snapshot = base.snapshot(ageMinutes = 20.0)
        val after = Fixture().glucose(160.0)
        after.snapshot = after.snapshot(ageMinutes = 20.0)
        after.boluses = listOf(BolusRecord(after.minutesAgo(10.0), 1.0))
        val before = Fixture().glucose(160.0)
        before.snapshot = before.snapshot(ageMinutes = 20.0)
        before.boluses = listOf(BolusRecord(before.minutesAgo(40.0), 1.0))

        val plain = forecast(base).series(1.2)
        val lowered = forecast(after).series(1.2)
        assertThat(plain.last() - lowered.last()).isIn(30..50)
        assertThat(forecast(before).series(1.2)).isEqualTo(plain)
    }

    @Test fun `a bolus in the minutes just before the snapshot is counted rather than risked`() {
        // The pump's clock and the phone's may differ by a couple of minutes either way.
        val base = Fixture().glucose(160.0)
        base.snapshot = base.snapshot(ageMinutes = 20.0)
        val close = Fixture().glucose(160.0)
        close.snapshot = close.snapshot(ageMinutes = 20.0)
        close.boluses = listOf(BolusRecord(close.minutesAgo(21.0), 1.0))
        assertThat(forecast(close).series(1.2).last()).isLessThan(forecast(base).series(1.2).last())
    }

    @Test fun `the rest of a temporary basal the snapshot counted on is taken out when a candidate replaces it`() {
        val counting = Fixture().glucose(140.0)
        counting.snapshot = counting.snapshot(
            ageMinutes = 2.0,
            assumedTbr = RegulationSnapshot.AssumedTbr(rateUph = 2.4, endsAtEpochMs = counting.now + 20 * 60_000L)
        )
        // The pump did run at 200 % since the snapshot, exactly as it assumed.
        counting.tbrs = listOf(TbrSegment(counting.minutesAgo(10.0), 200, 30, byWatch = false))
        val plain = Fixture().glucose(140.0)

        val replaced = forecast(counting).series(1.2)
        val reference = forecast(plain).series(1.2)
        // 1.2 U/h above profile for the 20 minutes that will not happen is 0.4 U: up to 20 mg/dL higher.
        assertThat(replaced.last() - reference.last()).isIn(8..20)
    }

    @Test fun `carbohydrates left at the snapshot go on being absorbed with time`() {
        val fresh = Fixture().glucose(120.0)
        fresh.snapshot = fresh.snapshot(ageMinutes = 2.0, cob = 30.0)
        val later = Fixture().glucose(120.0)
        later.snapshot = later.snapshot(ageMinutes = 90.0, cob = 30.0)
        assertThat(forecast(fresh).cobNowG).isWithin(1.5).of(30.0)
        assertThat(forecast(later).cobNowG).isLessThan(20.0)
        assertThat(forecast(fresh).series(1.2).last()).isGreaterThan(120)
    }

    @Test fun `the face's carbohydrates do not climb back when glucose turns`() {
        // 11.12.2026, the phone away: the figure the forecast works with takes its pace from the present trend and
        // applies it to the whole time since the snapshot - 6 g became 10 at 12:06 with nothing eaten. The face's own
        // figure goes at the model's steady pace: the same whatever the trend, and only ever down.
        fun at(ageMinutes: Double, per5: Double) = Fixture().glucose(150.0, per5).let { f ->
            f.snapshot = f.snapshot(ageMinutes = ageMinutes, cob = 30.0)
            forecast(f)
        }
        val rising = at(80.0, per5 = 8.0)
        val turned = at(85.0, per5 = -4.0)
        assertThat(turned.cobNowG).isGreaterThan(rising.cobNowG)
        assertThat(turned.cobSteadyG).isLessThan(rising.cobSteadyG)
        assertThat(at(80.0, per5 = -4.0).cobSteadyG).isEqualTo(rising.cobSteadyG)
        assertThat(at(2.0, per5 = 0.0).cobSteadyG).isWithin(1.5).of(30.0)
    }

    @Test fun `with carbohydrates on file the rise the sensor shows counts only when asked, and never lowers the forecast`() {
        // 11.12.2026, the phone away: a few grams of a meal on paper, glucose climbing by 10 every five minutes, and the
        // forecast of the grams on paper ending far below where glucose was going.
        val f = Fixture().glucose(186.0, 10.0)
        f.snapshot = f.snapshot(ageMinutes = 60.0, cob = 15.0, bolusUnits = 3.0, bolusAgeAtSnapshot = 60.0)
        val forecast = forecast(f)
        assertThat(forecast.riseUnseen).isTrue()
        val onFile = forecast.series(1.2)
        val withRise = forecast.series(1.2, countRise = true)
        for (step in onFile.indices) assertThat(withRise[step]).isAtLeast(onFile[step])
        assertThat(withRise.max()).isGreaterThan(onFile.max() + 10)
        assertThat(withRise.last()).isGreaterThan(onFile.last())
        // Either view on its own, never the two added up: no higher than the forecast of the rise alone.
        val riseAlone = Fixture().glucose(186.0, 10.0).also { it.snapshot = it.snapshot(ageMinutes = 60.0, cob = 0.0, bolusUnits = 3.0, bolusAgeAtSnapshot = 60.0) }
        val alone = forecast(riseAlone).series(1.2)
        for (step in withRise.indices) assertThat(withRise[step]).isEqualTo(maxOf(onFile[step], alone[step]))
    }

    @Test fun `without carbohydrates on file, or with glucose falling, counting the rise changes nothing`() {
        // Without grams on paper the engine already carries the rise on; falling, there is no rise to carry.
        val none = Fixture().glucose(186.0, 10.0)
        none.snapshot = none.snapshot(bolusUnits = 3.0, bolusAgeAtSnapshot = 60.0)
        forecast(none).let {
            assertThat(it.riseUnseen).isFalse()
            assertThat(it.series(1.2, countRise = true)).isEqualTo(it.series(1.2))
        }
        val falling = Fixture().glucose(186.0, -6.0)
        falling.snapshot = falling.snapshot(cob = 15.0, bolusUnits = 3.0, bolusAgeAtSnapshot = 60.0)
        forecast(falling).let {
            assertThat(it.riseUnseen).isFalse()
            assertThat(it.series(1.2, countRise = true)).isEqualTo(it.series(1.2))
        }
    }

    @Test fun `a snapshot is used for a forecast only while it can support one`() {
        val fixture = Fixture()
        assertThat(WatchForecast.usable(fixture.snapshot(ageMinutes = 2.0), fixture.now)).isTrue()
        assertThat(WatchForecast.usable(fixture.snapshot(ageMinutes = 239.0), fixture.now)).isTrue()
        assertThat(WatchForecast.usable(fixture.snapshot(ageMinutes = 241.0), fixture.now)).isFalse()
        assertThat(WatchForecast.usable(fixture.snapshot(sensitivity = 0.0), fixture.now)).isFalse()
        assertThat(WatchForecast.usable(fixture.snapshot(carbRatio = 0.0), fixture.now)).isFalse()
        assertThat(WatchForecast.usable(fixture.snapshot().copy(insulinRemaining = Fixture.CURVE.take(97)), fixture.now)).isFalse()
        assertThat(WatchForecast.usable(fixture.snapshot().copy(insulinActivity = emptyList()), fixture.now)).isFalse()
        assertThat(WatchForecast.usable(fixture.snapshot().copy(insulinActivity = listOf(Double.NaN)), fixture.now)).isFalse()
    }

    @Test fun `carbohydrates entered on the watch after the snapshot lift the forecast`() {
        val fixture = Fixture().glucose(100.0)
        fixture.snapshot = fixture.snapshot(bolusUnits = 2.0, bolusAgeAtSnapshot = 10.0)
        val without = WatchForecast(fixture.snapshot!!, GlucoseTrend.from(fixture.readings, fixture.now)!!, DeliveryLog(), { 1.2 }, fixture.now)
        val with = WatchForecast(
            fixture.snapshot!!, GlucoseTrend.from(fixture.readings, fixture.now)!!,
            DeliveryLog(carbs = listOf(CarbsRecord(fixture.minutesAgo(1.0), 30))), { 1.2 }, fixture.now
        )
        assertThat(with.cobNowG).isGreaterThan(without.cobNowG + 25.0)
        assertThat(with.series(1.2).minOrNull()!!).isGreaterThan(without.series(1.2).minOrNull()!!)

        // Entered before the snapshot: the phone's figure already holds them.
        val earlier = WatchForecast(
            fixture.snapshot!!, GlucoseTrend.from(fixture.readings, fixture.now)!!,
            DeliveryLog(carbs = listOf(CarbsRecord(fixture.minutesAgo(30.0), 30))), { 1.2 }, fixture.now
        )
        assertThat(earlier.cobNowG).isEqualTo(without.cobNowG)
    }

    @Test fun `carbohydrates the phone has filed are in its figure and are not counted a second time`() {
        // 09.12.2026: 8 g entered on the watch a minute after the phone's run. The phone filed them and sent its
        // figure anew, 8 g, under the stamp of that run; the watch added its own 8 on top and worked with 16
        // for the half hour the phone was then away - 0.9 U too much in the meal dose it advised.
        val fixture = Fixture().glucose(120.0)
        val entered = CarbsRecord(fixture.minutesAgo(1.0), 8)
        fun cob(snapshot: RegulationSnapshot) =
            WatchForecast(snapshot, GlucoseTrend.from(fixture.readings, fixture.now)!!, DeliveryLog(carbs = listOf(entered)), { 1.2 }, fixture.now).cobNowG

        val phoneHasThem = fixture.snapshot(ageMinutes = 2.0, cob = 8.0).copy(watchCarbsOnFile = listOf(entered.atEpochMs))
        assertThat(cob(phoneHasThem)).isWithin(0.5).of(8.0)

        // The phone left before it heard of them: its figure is of other food, and the watch's entry goes on top.
        val phoneHasNot = fixture.snapshot(ageMinutes = 2.0, cob = 8.0).copy(watchCarbsOnFile = emptyList())
        assertThat(cob(phoneHasNot)).isWithin(1.0).of(16.0)

        // A phone that does not say is taken as before.
        assertThat(cob(fixture.snapshot(ageMinutes = 2.0, cob = 8.0))).isEqualTo(cob(phoneHasNot))
    }

    @Test fun `an entry made just before the phone's run is counted once when the phone names it`() {
        // The allowance for the two clocks let such an entry in on top of a run that had already counted it.
        val fixture = Fixture().glucose(120.0)
        val entered = CarbsRecord(fixture.minutesAgo(4.0), 30)
        fun cob(snapshot: RegulationSnapshot) =
            WatchForecast(snapshot, GlucoseTrend.from(fixture.readings, fixture.now)!!, DeliveryLog(carbs = listOf(entered)), { 1.2 }, fixture.now).cobNowG

        val counted = fixture.snapshot(ageMinutes = 2.0, cob = 30.0)
        assertThat(cob(counted.copy(watchCarbsOnFile = listOf(entered.atEpochMs)))).isWithin(1.5).of(30.0)
        assertThat(cob(counted)).isGreaterThan(55.0)
    }

    @Test fun `a bolus the watch learned of after the snapshot counts, however long before it was given`() {
        // 12.12.2026: 1.8 U on the pump's buttons at 12:40, read by the watch only at 13:00; every figure of the
        // phone's made in between went without it.
        val f = Fixture().glucose(170.0)
        f.snapshot = f.snapshot(ageMinutes = 5.0)
        val nothing = forecast(f).iobNowU()
        f.boluses = listOf(BolusRecord(f.minutesAgo(20.0), 1.8, learnedAtEpochMs = f.minutesAgo(0.5)))
        assertThat(forecast(f).iobNowU() - nothing).isGreaterThan(1.0)
        // Learned before the snapshot was made, it is in the phone's figure already and is not counted twice.
        f.boluses = listOf(BolusRecord(f.minutesAgo(20.0), 1.8, learnedAtEpochMs = f.minutesAgo(15.0)))
        assertThat(forecast(f).iobNowU()).isWithin(1e-9).of(nothing)
    }
}
