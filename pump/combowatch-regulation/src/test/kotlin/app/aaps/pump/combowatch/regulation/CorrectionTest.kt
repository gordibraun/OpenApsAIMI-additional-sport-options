package app.aaps.pump.combowatch.regulation

import app.aaps.pump.combowatch.protocol.RegulationSnapshot.CarbsEaten
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The watch adding insulin on its own: the phone's arithmetic on the watch's forecast, under the
 * watch's caps. The forecast engine is the phone's; these check what the watch makes of it.
 */
class CorrectionTest {

    /** A meal entered on the watch a few minutes ago, glucose on its way up, nothing much on board. */
    private fun meal(bg: Double = 140.0, per5: Double = 6.0, cobG: Double = 40.0) = Fixture().apply {
        glucose(bg, per5)
        snapshot = snapshot(cob = cobG)
    }

    private fun Fixture.inputs(
        hour: Int = 12,
        carbs: List<CarbsRecord> = listOf(CarbsRecord(minutesAgo(10.0), 40)),
        activities: List<ActivityRecord> = emptyList(),
        smbGivenLastHourU: Double = 0.0,
        boluses: List<BolusRecord> = this.boluses
    ) = WatchRegulator.Inputs(
        nowEpochMs = now, readings = readings, snapshot = snapshot, pumpBasalUph = basal,
        delivery = DeliveryLog(tbrs, boluses, carbs, activities), hourOfDay = { hour }, smbGivenLastHourU = smbGivenLastHourU
    )

    @Test fun `a meal under way with the forecast above the target gets a microbolus and basal above profile`() {
        val d = WatchRegulator().decide(meal().inputs())
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.CORRECTION)
        assertThat(d.insulinReqU).isGreaterThan(0.0)
        assertThat(d.smbTenthsIU).isIn(1..5)
        assertThat(d.wantedPercent).isIn(110..150)
        assertThat(d.action).isEqualTo(WatchRegulator.Action.SetTbr(d.wantedPercent, WatchRegulator.REDUCTION_MINUTES))
        assertThat(d.explanation).contains("микродоза")
    }

    @Test fun `at night the same meal gets basal above profile but no microbolus`() {
        val d = WatchRegulator().decide(meal().inputs(hour = 2))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.CORRECTION)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.wantedPercent).isGreaterThan(100)
    }

    @Test fun `the hourly cap on microboluses holds while basal still goes up`() {
        val d = WatchRegulator().decide(meal().inputs(smbGivenLastHourU = WatchRegulator.MAX_SMB_PER_HOUR_U))
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.wantedPercent).isGreaterThan(100)
    }

    @Test fun `a bolus given minutes ago postpones the microbolus`() {
        val f = meal()
        val d = WatchRegulator().decide(f.inputs(boluses = listOf(BolusRecord(f.minutesAgo(2.0), 0.3))))
        assertThat(d.smbTenthsIU).isEqualTo(0)
    }

    // ---- after a dose the owner gave himself (29.11.2026) ----------------------------------------------------------

    @Test fun `for half an hour after the owner's own dose the watch adds nothing - no microbolus and no basal above profile`() {
        // 21.11.2026 15:34: eleven minutes after his 1.5 U for 10 g the watch gave 0.3 U and raised basal to 150 %.
        val f = meal()
        val d = WatchRegulator().decide(f.inputs(boluses = listOf(BolusRecord(f.minutesAgo(11.0), 1.5))))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.AFTER_OWNERS_BOLUS)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.wantedPercent).isEqualTo(100)
        assertThat(d.insulinReqU).isNull()
        assertThat(d.action).isEqualTo(WatchRegulator.Action.Leave)
        assertThat(d.explanation).contains("ваша доза была 11 мин назад: часы ничего не добавляют 30 мин после неё")
    }

    @Test fun `half an hour after his dose the watch corrects again`() {
        val f = meal()
        val before = WatchRegulator().decide(f.inputs(boluses = listOf(BolusRecord(f.minutesAgo(29.0), 1.5))))
        assertThat(before.rule).isEqualTo(WatchRegulator.Rule.AFTER_OWNERS_BOLUS)
        val after = WatchRegulator().decide(f.inputs(boluses = listOf(BolusRecord(f.minutesAgo(30.0), 1.5))))
        assertThat(after.rule).isEqualTo(WatchRegulator.Rule.CORRECTION)
        assertThat(after.smbTenthsIU).isGreaterThan(0)
    }

    @Test fun `the loop's own micro-dose is not the owner's dose - after the usual five minutes the next one may follow`() {
        val f = meal()
        val d = WatchRegulator().decide(f.inputs(boluses = listOf(BolusRecord(f.minutesAgo(6.0), 0.3, smb = true))))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.CORRECTION)
        assertThat(d.smbTenthsIU).isGreaterThan(0)
    }

    @Test fun `a basal the watch had raised is brought back down once the owner doses himself`() {
        val f = meal()
        f.tbrs = listOf(TbrSegment(f.minutesAgo(10.0), percent = 150, durationMinutes = 30, byWatch = true))
        val d = WatchRegulator().decide(f.inputs(boluses = listOf(BolusRecord(f.minutesAgo(3.0), 2.0))))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.AFTER_OWNERS_BOLUS)
        assertThat(d.action).isEqualTo(WatchRegulator.Action.SetTbr(WatchRegulator.NEAR_PROFILE_PERCENT, WatchRegulator.RESUME_MINUTES))
    }

    // ---- the watch's own raise runs its course (11.12.2026) ----------------------------------------------------------

    /** Glucose a little above the target and steady, nothing on board: a little insulin is wanted, too little to start a correction. */
    private fun aLittleAbove() = Fixture().apply { glucose(128.0, 0.0) }

    @Test fun `too little wanted to start a correction - none is started`() {
        val d = WatchRegulator().decide(aLittleAbove().inputs(carbs = emptyList()))
        assertThat(d.rule).isNotEqualTo(WatchRegulator.Rule.CORRECTION)
        assertThat(d.insulinReqU).isNull()
        assertThat(d.action).isEqualTo(WatchRegulator.Action.Leave)
    }

    @Test fun `a raise the watch set itself runs on while a little insulin is still wanted`() {
        // 11.12.2026 11:25-12:15: each raise to 150 % went back to 90 % a minute or five later, its micro-dose having
        // brought what was wanted under the third of a unit it takes to start a correction.
        val f = aLittleAbove()
        f.tbrs = listOf(TbrSegment(f.minutesAgo(5.0), percent = 150, durationMinutes = 30, byWatch = true))
        val d = WatchRegulator().decide(f.inputs(carbs = emptyList()))
        assertThat(d.action).isEqualTo(WatchRegulator.Action.Leave)
        assertThat(d.holdText).contains("прибавка дорабатывает")
    }

    @Test fun `the watch's own raise is taken back once nothing is wanted`() {
        val f = Fixture().apply { glucose(110.0, 0.0) }
        f.tbrs = listOf(TbrSegment(f.minutesAgo(5.0), percent = 150, durationMinutes = 30, byWatch = true))
        val d = WatchRegulator().decide(f.inputs(carbs = emptyList()))
        assertThat(d.action).isEqualTo(WatchRegulator.Action.SetTbr(WatchRegulator.NEAR_PROFILE_PERCENT, WatchRegulator.RESUME_MINUTES))
    }

    @Test fun `the watch's own raise is taken back when glucose turns down`() {
        val f = Fixture().apply { glucose(150.0, -3.0) }
        f.tbrs = listOf(TbrSegment(f.minutesAgo(5.0), percent = 150, durationMinutes = 30, byWatch = true))
        val d = WatchRegulator().decide(f.inputs(carbs = emptyList()))
        assertThat(d.action).isEqualTo(WatchRegulator.Action.SetTbr(WatchRegulator.NEAR_PROFILE_PERCENT, WatchRegulator.RESUME_MINUTES))
    }

    @Test fun `a raise the phone left behind is not kept on the watch's account`() {
        // What runs is not the watch's: the forecast alone decides whether it may stay, as before.
        val f = aLittleAbove()
        f.tbrs = listOf(TbrSegment(f.minutesAgo(5.0), percent = 150, durationMinutes = 30, byWatch = false))
        val d = WatchRegulator().decide(f.inputs(carbs = emptyList()))
        assertThat(d.holdText.orEmpty()).doesNotContain("дорабатывает")
    }

    @Test fun `after his dose the watch still stops basal when glucose falls`() {
        val f = Fixture().apply { glucose(92.0, -4.0) }
        val d = WatchRegulator().decide(f.inputs(carbs = emptyList(), boluses = listOf(BolusRecord(f.minutesAgo(10.0), 2.0))))
        assertThat(d.wantedPercent).isLessThan(100)
        assertThat(d.rule).isNotEqualTo(WatchRegulator.Rule.AFTER_OWNERS_BOLUS)
    }

    // ---- a walk set aside while glucose is high and rising (29.11.2026) ------------------------------------------

    /** Lunch an hour ago and a walk entered half an hour ago, now in its tail - the middle of 23.11 and of 28.11. */
    private fun afterLunchWalk(bg: Double, per5: Double) = Fixture().apply {
        // Half an hour of readings: a rise of 14 per reading carried further back would start from a low, and a rise
        // out of a low is another story (see LongAloneTest).
        glucose(bg, per5, count = 6)
        // The phone names what was eaten: lunch forty minutes ago, of which its books have 15 g left.
        snapshot = snapshot(cob = 15.0).copy(carbsEaten = listOf(CarbsEaten(minutesAgo(40.0), 40.0, "balanced")))
    }

    private fun Fixture.walkInItsTail() = listOf(ActivityRecord(minutesAgo(45.0), 30, "WALK"))

    @Test fun `in a walk's tail at 170 and rising the watch adds what its forecast wants, the walk counted in it`() {
        // 12.12.2026, 11:40-12:55, the watch alone in the tail of a walk: glucose from 101 to 169 with the pump at
        // 80-90 % and nothing added; the owner gave 1.0 and 1.8 U on the pump himself. His word the same evening:
        // no rule of its own for a walk - it bends the forecast, and what the forecast then wants is given in full.
        val f = afterLunchWalk(170.0, 8.0)
        val withWalk = WatchRegulator().decide(f.inputs(activities = f.walkInItsTail()))
        val withoutWalk = WatchRegulator().decide(f.inputs(activities = emptyList()))
        assertThat(withWalk.rule).isEqualTo(WatchRegulator.Rule.CORRECTION)
        assertThat(withWalk.smbTenthsIU).isGreaterThan(0)
        assertThat(withWalk.wantedPercent).isAtLeast(100)
        // Insulin works better through the tail, so the same glucose wants less of it than without the walk.
        assertThat(checkNotNull(withWalk.insulinReqU)).isLessThan(checkNotNull(withoutWalk.insulinReqU))
        assertThat(withWalk.explanation).contains("прогулка учтена в прогнозе")
        assertThat(withWalk.explanation).doesNotContain("прогулка не в счёт")
    }

    @Test fun `from a phone that does not name what was eaten the walk holds additions back, as before`() {
        // Without the entries the carbohydrates at work are the phone's figure aged from the last entry - more than
        // is left of them; the forecast runs high, and adding by it through a walk would be adding too much.
        val f = afterLunchWalk(170.0, 8.0).apply { snapshot = checkNotNull(snapshot).copy(carbsEaten = null) }
        val d = WatchRegulator().decide(f.inputs(activities = f.walkInItsTail()))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.ACTIVITY)
        assertThat(d.wantedPercent).isAtMost(90)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.explanation).doesNotContain("прогулка учтена в прогнозе")
    }

    @Test fun `what holds an addition back in a walk's tail is said beside the walk's own line`() {
        val f = afterLunchWalk(170.0, 8.0)
        val d = WatchRegulator().decide(f.inputs(activities = f.walkInItsTail(), boluses = listOf(BolusRecord(f.minutesAgo(10.0), 1.0))))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.ACTIVITY)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.wantedPercent).isAtMost(90)
        assertThat(d.explanation).contains("прогулка")
        assertThat(d.explanation).contains("ваша доза была 10 мин назад")
    }

    @Test fun `at 184 and rising by 14 the walk no longer counts - the watch corrects as without it`() {
        // 28.11.2026 12:34: «сахар 184, изменение +14 за 5 мин: нагрузка (прогулка 30 мин, хвост) — базал 80 %», then 249.
        val f = afterLunchWalk(184.0, 14.0)
        val withWalk = WatchRegulator().decide(f.inputs(activities = f.walkInItsTail()))
        val withoutWalk = WatchRegulator().decide(f.inputs(activities = emptyList()))
        assertThat(withWalk.rule).isEqualTo(WatchRegulator.Rule.CORRECTION)
        assertThat(withWalk.rule).isEqualTo(withoutWalk.rule)
        assertThat(withWalk.wantedPercent).isEqualTo(withoutWalk.wantedPercent)
        assertThat(withWalk.smbTenthsIU).isEqualTo(withoutWalk.smbTenthsIU)
        assertThat(withWalk.forecastMinMgdl).isEqualTo(withoutWalk.forecastMinMgdl)
        assertThat(withWalk.smbTenthsIU).isGreaterThan(0)
        assertThat(withWalk.explanation).contains("прогулка не в счёт: сахар от 180 и растёт")
        assertThat(withoutWalk.explanation).doesNotContain("прогулка")
    }

    @Test fun `high but no longer rising, the walk is in the forecast again - and what that wants is given`() {
        val f = afterLunchWalk(230.0, 0.0)
        val withWalk = WatchRegulator().decide(f.inputs(activities = f.walkInItsTail()))
        val withoutWalk = WatchRegulator().decide(f.inputs(activities = emptyList()))
        assertThat(withWalk.rule).isEqualTo(WatchRegulator.Rule.CORRECTION)
        assertThat(checkNotNull(withWalk.insulinReqU)).isLessThan(checkNotNull(withoutWalk.insulinReqU))
        assertThat(withWalk.explanation).contains("прогулка учтена в прогнозе")
        assertThat(withWalk.explanation).doesNotContain("не в счёт")
    }

    @Test fun `a sport session is never set aside`() {
        val f = afterLunchWalk(200.0, 10.0)
        val d = WatchRegulator().decide(f.inputs(activities = listOf(ActivityRecord(f.minutesAgo(45.0), 30, "SPORT"))))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.ACTIVITY)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.explanation).doesNotContain("не в счёт")
    }

    @Test fun `without a meal, high and rising glucose gets a microbolus, high and steady only basal`() {
        val rising = WatchRegulator().decide(Fixture().apply { glucose(170.0, 5.0) }.inputs(carbs = emptyList()))
        assertThat(rising.rule).isEqualTo(WatchRegulator.Rule.CORRECTION)
        assertThat(rising.smbTenthsIU).isGreaterThan(0)
        val steady = WatchRegulator().decide(Fixture().apply { glucose(170.0, 0.0) }.inputs(carbs = emptyList()))
        assertThat(steady.smbTenthsIU).isEqualTo(0)
        assertThat(steady.wantedPercent).isGreaterThan(100)
    }

    @Test fun `a fast fall gets no correction`() {
        val d = WatchRegulator().decide(meal(bg = 180.0, per5 = -10.0).inputs())
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.wantedPercent).isAtMost(100)
    }

    @Test fun `a walk under way is in the forecast, and what the forecast still wants is given`() {
        val f = meal().apply { snapshot = checkNotNull(snapshot).copy(carbsEaten = listOf(CarbsEaten(minutesAgo(10.0), 40.0, "balanced"))) }
        val withWalk = WatchRegulator().decide(f.inputs(activities = listOf(ActivityRecord(f.minutesAgo(10.0), 30, "WALK"))))
        val withoutWalk = WatchRegulator().decide(f.inputs())
        assertThat(withWalk.rule).isEqualTo(WatchRegulator.Rule.CORRECTION)
        // What the walk uses is off the forecast, and a unit does more: less is wanted than without it.
        assertThat(checkNotNull(withWalk.forecastEndMgdl)).isLessThan(checkNotNull(withoutWalk.forecastEndMgdl))
        assertThat(checkNotNull(withWalk.insulinReqU)).isLessThan(checkNotNull(withoutWalk.insulinReqU))
        assertThat(withWalk.smbTenthsIU).isAtMost(withoutWalk.smbTenthsIU)
        assertThat(withWalk.explanation).contains("прогулка учтена в прогнозе")
    }

    @Test fun `a walk under way with nothing more wanted keeps basal at 80 per cent`() {
        val f = Fixture().apply { glucose(118.0, 0.0); snapshot = snapshot().copy(carbsEaten = emptyList()) }
        val d = WatchRegulator().decide(f.inputs(carbs = emptyList(), activities = listOf(ActivityRecord(f.minutesAgo(10.0), 30, "WALK"))))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.ACTIVITY)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.wantedPercent).isEqualTo(80)
    }

    @Test fun `a walk after sport does not lift what sport holds back`() {
        val f = afterLunchWalk(170.0, 8.0)
        val sportThenWalk = listOf(ActivityRecord(f.minutesAgo(180.0), 40, "SPORT"), ActivityRecord(f.minutesAgo(45.0), 30, "WALK"))
        val d = WatchRegulator().decide(f.inputs(activities = sportThenWalk))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.ACTIVITY)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.wantedPercent).isAtMost(100)
        assertThat(d.explanation).doesNotContain("прогулка учтена в прогнозе")
    }

    @Test fun `a raise the watch set in a walk's tail is taken back once nothing more is wanted, and runs on while a little still is`() {
        // An hour and twenty minutes after a half-hour walk its cap is about 91 %: by itself not worth a connection.
        fun late(bg: Double) = Fixture().apply {
            glucose(bg, 0.0)
            snapshot = snapshot().copy(carbsEaten = emptyList())
            tbrs = listOf(TbrSegment(minutesAgo(10.0), 150, 30, byWatch = true))
        }
        fun Fixture.walked() = listOf(ActivityRecord(minutesAgo(110.0), 30, "WALK"))
        val nothingWanted = late(112.0).let { WatchRegulator().decide(it.inputs(carbs = emptyList(), activities = it.walked())) }
        assertThat(nothingWanted.rule).isEqualTo(WatchRegulator.Rule.ACTIVITY)
        assertThat(nothingWanted.wantedPercent).isIn(90..95)
        assertThat(nothingWanted.action).isEqualTo(WatchRegulator.Action.SetTbr(90, 15))
        val aLittleWanted = late(128.0).let { WatchRegulator().decide(it.inputs(carbs = emptyList(), activities = it.walked())) }
        assertThat(aLittleWanted.rule).isEqualTo(WatchRegulator.Rule.ACTIVITY)
        assertThat(aLittleWanted.smbTenthsIU).isEqualTo(0)
        assertThat(aLittleWanted.action).isEqualTo(WatchRegulator.Action.Leave)
        assertThat(aLittleWanted.holdText).contains("прибавка дорабатывает")
        // The phone's own raise left behind is not the watch's to judge: as before.
        val phones = late(112.0).apply { tbrs = listOf(TbrSegment(minutesAgo(10.0), 150, 30, byWatch = false)) }
            .let { WatchRegulator().decide(it.inputs(carbs = emptyList(), activities = it.walked())) }
        assertThat(phones.action).isEqualTo(WatchRegulator.Action.Leave)
    }

    @Test fun `sport under way holds additions back as before`() {
        val f = meal()
        val d = WatchRegulator().decide(f.inputs(activities = listOf(ActivityRecord(f.minutesAgo(10.0), 30, "SPORT"))))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.ACTIVITY)
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.wantedPercent).isAtMost(70)
    }

    @Test fun `insulin on board up to the cap leaves nothing to add`() {
        val f = Fixture().apply {
            glucose(150.0, 3.0)
            snapshot = snapshot(cob = 40.0, bolusUnits = 7.0, bolusAgeAtSnapshot = 5.0)
        }
        val d = WatchRegulator().decide(f.inputs())
        assertThat(d.smbTenthsIU).isEqualTo(0)
        assertThat(d.wantedPercent).isAtMost(100)
    }

    @Test fun `the owner's resistance mode widens the caps, never past the ceilings`() {
        val f = Fixture().apply { glucose(250.0, 5.0) }
        fun with(factor: Double) = WatchRegulator().decide(
            WatchRegulator.Inputs(
                nowEpochMs = f.now, readings = f.readings, snapshot = f.snapshot, pumpBasalUph = f.basal,
                delivery = DeliveryLog(), hourOfDay = { 12 }, resistanceFactor = factor
            )
        )
        val plain = with(1.0)
        assertThat(plain.wantedPercent).isEqualTo(WatchRegulator.MAX_RAISE_PERCENT)
        assertThat(plain.smbTenthsIU).isEqualTo(5)
        val resistant = with(1.3)
        assertThat(resistant.wantedPercent).isEqualTo(190)
        assertThat(resistant.smbTenthsIU).isEqualTo(6)
        assertThat(resistant.explanation).contains("сопротивление +30 %")
        // The factor is clamped: nothing beyond the ceilings however large it is.
        val absurd = with(5.0)
        assertThat(absurd.wantedPercent).isAtMost(WatchRegulator.MAX_RAISE_RESISTANT_PERCENT)
        assertThat(absurd.smbTenthsIU).isAtMost((WatchRegulator.MAX_SMB_RESISTANT_U * 10).toInt())
    }

    // ---- a rise beyond the carbohydrates on file (owner's "давай", 11.12.2026) ---------------------------------------

    /** A few grams of a meal on paper an hour after it, and glucose climbing by 10 every five minutes. */
    private fun riseBeyondCarbs() = Fixture().apply {
        glucose(186.0, 10.0)
        snapshot = snapshot(ageMinutes = 60.0, cob = 15.0, bolusUnits = 3.0, bolusAgeAtSnapshot = 60.0)
    }

    @Test fun `a rise beyond the carbohydrates on file is dosed for, under the same caps`() {
        val f = riseBeyondCarbs()
        val d = WatchRegulator().decide(f.inputs(carbs = emptyList()))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.CORRECTION)
        assertThat(d.explanation).contains("с подъёмом сверх записанных углеводов")
        // The forecast the face and the journal show stays that of the carbohydrates on file; what it alone asks for:
        val onFile = d.forecastMgdl!!
        val onFileReq = (minOf(onFile.drop(WatchRegulator.PEAK_STEPS_WITH_CARBS).min(), onFile.last()) - 117.0) / 50.0
        assertThat(d.insulinReqU!!).isGreaterThan(onFileReq + 0.3)
        assertThat(d.smbTenthsIU).isAtMost((WatchRegulator.MAX_SMB_U * 10).toInt())
        assertThat(d.wantedPercent).isAtMost(WatchRegulator.MAX_RAISE_PERCENT)
    }

    @Test fun `what holds insulin back keeps the forecast of the carbohydrates on file`() {
        // A big dose half an hour ago and a strong rise: by the rise glucose stays up, by the grams on paper it goes
        // under the floor. Basal is held back all the same, and nothing is added.
        val f = Fixture().apply {
            glucose(170.0, 12.0)
            snapshot = snapshot(ageMinutes = 10.0, cob = 3.0, bolusUnits = 4.0, bolusAgeAtSnapshot = 30.0)
        }
        val forecast = WatchForecast(f.snapshot!!, GlucoseTrend.from(f.readings, f.now)!!, DeliveryLog(), { 1.2 }, f.now)
        assertThat(forecast.series(1.2).min()).isLessThan(WatchRegulator.FLOOR_MGDL.toInt())
        assertThat(forecast.series(1.2, countRise = true).min()).isAtLeast(WatchRegulator.FLOOR_MGDL.toInt())
        val d = WatchRegulator().decide(f.inputs(carbs = emptyList()))
        assertThat(d.rule).isEqualTo(WatchRegulator.Rule.FORECAST_LOW)
        assertThat(d.wantedPercent).isLessThan(100)
        assertThat(d.smbTenthsIU).isEqualTo(0)
    }

    @Test fun `a planned microbolus lowers the forecast the plan is checked against`() {
        val f = meal()
        val forecast = WatchForecast(f.snapshot!!, GlucoseTrend.from(f.readings, f.now)!!, DeliveryLog(), { 1.2 }, f.now)
        assertThat(forecast.series(1.2, 30, 0.5).last()).isLessThan(forecast.series(1.2, 30, 0.0).last())
    }
}
