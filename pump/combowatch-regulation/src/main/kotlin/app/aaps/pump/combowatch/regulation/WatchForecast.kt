package app.aaps.pump.combowatch.regulation

import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.plugins.aps.openAPSAIMI.pkpd.AdvancedPredictionEngine
import app.aaps.plugins.aps.openAPSAIMI.pkpd.CarbAbsorptionModel
import app.aaps.plugins.aps.openAPSAIMI.pkpd.ForecastCarbImpact
import app.aaps.plugins.aps.openAPSAIMI.pkpd.PlannedInsulinAction
import app.aaps.pump.combowatch.protocol.RegulationSnapshot
import kotlin.math.roundToInt

/**
 * The phone's forecast, continued on the watch.
 *
 * The formula is the phone's own (the shared prediction engine). What goes into it:
 *
 * - glucose and its rate of change, from the watch's sensor readings;
 * - how the insulin given before the snapshot will act, from the snapshot;
 * - what the pump delivered since the snapshot differently from what the snapshot assumed -
 *   boluses, and every minute of basal above or below the assumed rate - from the watch's own
 *   record of the pump, turned into an effect by the insulin curve the phone sent;
 * - what is left of the carbohydrates, from the snapshot, absorbed further by the phone's model
 *   for the time that has passed;
 * - how much better glucose is doing right now than the insulin at work explains, which the
 *   phone's forecast carries on for a while as food still arriving. It is worked out here by the
 *   phone's own function from the watch's readings.
 *
 * What it cannot know is anything that happened without the pump or the sensor: food eaten and
 * not entered, insulin from a pen. The phone guesses at food nobody entered from more than the
 * sensor - the time of day, its meal modes, the last hour - and lets a rise count for more when
 * it is confident. The watch has none of that and takes the cautious end of that scale: a rise
 * counts for what the sensor shows of it and no more.
 *
 * While carbohydrates are on file the shared engine draws only their curve and sets the rise the
 * sensor shows aside, so a meal bigger or slower than entered goes unseen until the last gram is
 * absorbed on paper. For how much to add (and only for that) [series] can also be asked for the
 * forecast the rise alone makes, without the carbohydrates on file, and gives the higher of the
 * two at every step: either view on its own, never the two added up, so the grams entered are not
 * counted twice. Everything that holds insulin back keeps the forecast of the carbohydrates on file.
 *
 * Since 01.12.2026 the forecast does not end four hours after the phone's last run. Nothing in it
 * needs the phone once that run's insulin has acted: the insulin since is in the watch's own record
 * of the pump, with the curve the phone sent, and the carbohydrates are the ones entered on the
 * watch. What the run cannot give for an hour it was not made in are the sensitivity, the
 * carbohydrate ratio and the target - those come as [coefficients], from the phone's schedule for
 * the day (see [Coefficients]).
 */
internal class WatchForecast(
    private val snapshot: RegulationSnapshot,
    private val trend: GlucoseTrend,
    private val delivery: DeliveryLog,
    /** What the pump delivers at 100 % at a given moment, U/h. */
    private val pumpBasalUphAt: (Long) -> Double,
    private val nowEpochMs: Long,
    /** The sensitivity, carbohydrate ratio and target to forecast with; the last run's own unless the caller knows better. */
    private val coefficients: Coefficients = Coefficients.ofRun(snapshot)
) {

    private val insulin = SampledInsulin(snapshot.insulinRemaining)
    private val action = PlannedInsulinAction.from(insulin, diaHours = insulin.dia, horizonMinutes = insulin.horizonMinutes)

    /** How many five-minute steps of effect the insulin curve can be asked for at once. */
    private val reach = (snapshot.insulinRemaining.size - 1) / 2

    private val minutesSinceSnapshot = (nowEpochMs - snapshot.madeAtEpochMs) / 60_000.0

    /** What the snapshot's insulin curve took for granted the pump would deliver at a moment, U/h. */
    private fun assumedRateUphAt(epochMs: Long): Double =
        snapshot.assumedTbr?.takeIf { epochMs < it.endsAtEpochMs }?.rateUph ?: pumpBasalUphAt(epochMs)

    private fun deliveredRateUphAt(epochMs: Long): Double = pumpBasalUphAt(epochMs) * delivery.percentAt(epochMs) / 100.0

    /**
     * Units of insulin action in each coming five-minute step that the snapshot's curve does not
     * contain: negative where the pump gave less than the snapshot assumed, positive where more.
     */
    private val unaccounted: DoubleArray = DoubleArray(STEPS).also { total ->
        fun add(effects: DoubleArray, startedStepsAgo: Int) {
            for (step in 0 until STEPS) total[step] += effects.getOrElse(startedStepsAgo + step) { 0.0 }
        }

        // Boluses the snapshot was made too early to know about. A bolus from the minutes just
        // before it may be counted twice, because the pump's clock and the phone's differ by up
        // to a couple of minutes; counting it twice errs toward less basal, missing it would not.
        // The curve is asked for as far as it reaches and no further: what lies beyond the phone's
        // eight hours of it has all acted, so a dose older than four hours still has its tail
        // counted, and one older than the curve nothing.
        //
        // Nor does a snapshot know a bolus the watch learned of after it was made, however much earlier it was
        // given: the phone hears of the pump's boluses only from the watch. One given with the pump's buttons
        // while the watch had no reason to connect is read at the next connection - the 1.8 U of 12:40 on
        // 12.12.2026 at 13:00 - and every figure of the phone's made in between went without it.
        for (bolus in delivery.boluses) {
            val snapshotMissedIt = bolus.atEpochMs > snapshot.madeAtEpochMs - CLOCK_TOLERANCE_MS || bolus.learnedAtEpochMs > snapshot.madeAtEpochMs
            if (!snapshotMissedIt || bolus.atEpochMs > nowEpochMs) continue
            val stepsAgo = ((nowEpochMs - bolus.atEpochMs) / 300_000.0).roundToInt().coerceAtLeast(0)
            if (stepsAgo >= reach) continue
            add(action.effectsPer5Minutes(bolus.units, 0.0, 0, minOf(stepsAgo + STEPS, reach)), stepsAgo)
        }

        // Basal since the snapshot, five minutes at a time: what was delivered against what the
        // snapshot assumed would be. After a night without the phone the snapshot is many hours
        // old; the slices older than the curve reaches have all acted and are passed over.
        var sliceStart = snapshot.madeAtEpochMs
        val oldestThatMatters = nowEpochMs - reach * 300_000L
        if (sliceStart < oldestThatMatters) sliceStart += ((oldestThatMatters - sliceStart + 299_999L) / 300_000L) * 300_000L
        while (sliceStart < nowEpochMs) {
            val sliceEnd = minOf(sliceStart + 300_000L, nowEpochMs)
            val middle = (sliceStart + sliceEnd) / 2
            val differenceUph = deliveredRateUphAt(middle) - assumedRateUphAt(middle)
            val minutes = ((sliceEnd - sliceStart) / 60_000.0).roundToInt()
            val stepsAgo = ((nowEpochMs - sliceStart) / 300_000.0).roundToInt()
            if (kotlin.math.abs(differenceUph) > 1e-6 && minutes > 0 && stepsAgo < reach)
                add(action.effectsPer5Minutes(0.0, differenceUph, minutes, minOf(stepsAgo + STEPS, reach)), stepsAgo)
            sliceStart = sliceEnd
        }

        // A candidate rate replaces whatever runs now, so the rest of the temporary basal the
        // snapshot counted on will not happen. The engine below adds the candidate relative to
        // profile basal; this takes the assumed remainder out.
        snapshot.assumedTbr?.takeIf { it.endsAtEpochMs > nowEpochMs }?.let { assumed ->
            val minutes = ((assumed.endsAtEpochMs - nowEpochMs) / 60_000.0).roundToInt()
            val differenceUph = pumpBasalUphAt(nowEpochMs) - assumed.rateUph
            if (minutes > 0 && kotlin.math.abs(differenceUph) > 1e-6)
                add(action.effectsPer5Minutes(0.0, differenceUph, minutes, STEPS), 0)
        }
    }

    /** Insulin activity from the snapshot at a moment, units per minute; nothing is left past its end. */
    private fun snapshotActivityAt(epochMs: Long): Double {
        val position = (epochMs - snapshot.madeAtEpochMs) / 300_000.0
        val points = snapshot.insulinActivity
        if (position < 0 || points.isEmpty() || position > points.lastIndex) return 0.0
        val lower = position.toInt()
        if (lower == points.lastIndex) return points[lower]
        return points[lower] + (points[lower + 1] - points[lower]) * (position - lower)
    }

    /**
     * Carbohydrates still to be absorbed now: the snapshot's amount, absorbed on by the phone's
     * model, plus what the owner entered on the watch that the snapshot's amount does not hold -
     * the phone knows nothing of those until it is back. What the phone had on file when it sent
     * the snapshot is in its amount and is not added again; see [OwnCarbs].
     */
    val cobNowG: Double = snapshot.cobG.coerceAtLeast(0.0) *
        CarbAbsorptionModel.remainingFraction(elapsedMinutes = minutesSinceSnapshot, selectedFoodType = null, delta = trend.delta) +
        OwnCarbs.missingFrom(snapshot, delivery.carbs, CLOCK_TOLERANCE_MS)
            .filter { it.atEpochMs <= nowEpochMs }
            .sumOf { it.grams * CarbAbsorptionModel.remainingFraction((nowEpochMs - it.atEpochMs) / 60_000.0, selectedFoodType = null, delta = trend.delta) }

    /**
     * The same carbohydrates for the face: absorbed at the model's own pace, whatever glucose is doing this minute.
     * [cobNowG] takes its pace from the present trend and applies it to the whole time since the snapshot, so a turn of
     * the trend moves it back up with nothing eaten - 11.12.2026 with the phone away: 6 g became 10 at 12:06, 0 became
     * 3 at 12:56. On the face carbohydrates only go down, and up only with food. The forecast keeps its own figure.
     */
    val cobSteadyG: Double = snapshot.cobG.coerceAtLeast(0.0) *
        CarbAbsorptionModel.remainingFraction(elapsedMinutes = minutesSinceSnapshot, selectedFoodType = null, delta = 0.0) +
        OwnCarbs.missingFrom(snapshot, delivery.carbs, CLOCK_TOLERANCE_MS)
            .filter { it.atEpochMs <= nowEpochMs }
            .sumOf { it.grams * CarbAbsorptionModel.remainingFraction((nowEpochMs - it.atEpochMs) / 60_000.0, selectedFoodType = null, delta = 0.0) }

    /** What the insulin at work is doing to glucose right now, units per minute, net of profile basal. */
    private val activityNow: Double = snapshotActivityAt(nowEpochMs) + unaccounted[0] / 5.0

    /** Glucose rising faster, or falling slower, than that insulin explains; nothing while the trend is not known. */
    private val carbImpact: ForecastCarbImpact? = if (!trend.known) null else ForecastCarbImpact.calculate(
        minDelta = minOf(trend.delta, trend.shortAvgDelta),
        insulinActivity = activityNow,
        decisionIsf = coefficients.sensitivityMgdlPerU,
        csf = coefficients.sensitivityMgdlPerU / coefficients.carbRatioGPerU,
        cobG = cobNowG,
        sensitivityRatio = 1.0,
        remainingCarbsCap = REMAINING_CARBS_CAP_G
    )

    /** The walk or sport session that matters now, if the owner entered one on the watch. */
    private val activity: ActivityRecord? = ActivityEffect.current(delivery.activities, nowEpochMs)

    /** Insulin works better during an activity; the phone multiplies its sensitivity the same way. */
    private val sensitivity: Double = coefficients.sensitivityMgdlPerU * (activity?.let { ActivityEffect.isfMultiplier(it, nowEpochMs) } ?: 1.0)

    private val profile = profileForForecast(coefficients.carbRatioGPerU, sensitivity, coefficients.targetMgdl)

    /** Whether the rise the sensor shows is more than the carbohydrates on file let the forecast see; see [series]. */
    val riseUnseen: Boolean get() = cobNowG > 0.0 && (carbImpact?.observedMgdlPer5m ?: 0.0) > 0.0

    /**
     * Glucose every five minutes for the next four hours if the pump runs at [rateUph] for
     * [minutes] and at profile basal afterwards. The first value is glucose now.
     *
     * With [countRise] and carbohydrates on file, every step is the higher of this forecast and
     * the one the rise the sensor shows makes without them - the engine's own forecast for no
     * carbohydrates on file, in which that rise is carried on, fading within the hour. Either view
     * on its own, never the two added up. 11.12.2026, the phone away from 10:43 and a meal of 10:16
     * on file: glucose went from 144 at 11:25 to 206 at 12:25 while the forecast, 4-19 g of it on
     * paper and the rise set aside, ended at 131-142 throughout.
     */
    fun series(rateUph: Double, minutes: Int = 30, smbU: Double = 0.0, countRise: Boolean = false): List<Int> {
        // The engine reads, for the step ending k * 5 minutes from now, the entry at that time.
        val entries = Array(STEPS + 1) { index ->
            val at = nowEpochMs + index * 300_000L
            val extra = if (index == 0) 0.0 else unaccounted[index - 1] / 5.0
            IobTotal(time = at, activity = snapshotActivityAt(at) + extra)
        }
        val basalNow = pumpBasalUphAt(nowEpochMs)
        fun predict(cobG: Double) = AdvancedPredictionEngine.predict(
            currentBG = trend.mgdl,
            iobArray = entries,
            finalSensitivity = sensitivity,
            cobG = cobG,
            profile = profile,
            delta = trend.delta,
            plannedSmbU = smbU,
            plannedRateUph = rateUph,
            profileBasalUph = basalNow,
            plannedDurationMin = minutes,
            observedCarbImpactMgdlPer5m = carbImpact?.observedMgdlPer5m ?: 0.0,
            remainingCiPeakMgdlPer5m = carbImpact?.remainingPeakMgdlPer5m ?: 0.0,
            // No confidence in food nobody entered beyond what the sensor shows; see above.
            uamConfidence = 0.0,
            targetBG = coefficients.targetMgdl,
            plannedInsulinAction = action
        )
        val onFile = predict(cobNowG)
        val predicted = (if (countRise && riseUnseen) onFile.zip(predict(0.0)) { a, b -> maxOf(a, b) } else onFile).map { it.roundToInt() }
        // What the activity uses comes off afterwards, as the phone takes it off its predictions.
        return activity?.let { ActivityEffect.adjust(predicted, it, nowEpochMs, basalNow, coefficients.sensitivityMgdlPerU) } ?: predicted
    }

    /**
     * Insulin on board now, in units: what is left of the insulin the snapshot knew of, plus what
     * the pump has given since, net of what the snapshot assumed - the forecast's own corrections,
     * summed instead of spread over the coming hours. For the face; nothing is decided on it.
     */
    fun iobNowU(): Double {
        var left = 0.0
        val end = snapshot.madeAtEpochMs + snapshot.insulinActivity.lastIndex * 300_000L
        var at = nowEpochMs
        while (at <= end) {
            left += snapshotActivityAt(at) * 5.0
            at += 300_000L
        }
        return left + unaccounted.sum()
    }

    companion object {

        /** Four hours in five-minute steps, the horizon of the phone's forecast. */
        const val STEPS = 48

        /** The algorithm's own limit on carbohydrates it assumes are still to come. */
        const val REMAINING_CARBS_CAP_G = 90

        /** How far the pump's clock and the phone's are allowed to differ. */
        const val CLOCK_TOLERANCE_MS = 3 * 60_000L

        /**
         * Past this age the numbers of the phone's last run no longer describe the hour. Without the phone's
         * schedule for the day the forecast ends here, as it always did.
         */
        const val MAX_SNAPSHOT_AGE_MS = Coefficients.RUN_SERVES_MS

        /** With the schedule the forecast goes on for as long as the watch may act on the snapshot at all: a day. */
        const val MAX_SCHEDULE_AGE_MS = 24 * 60 * 60_000L

        fun usable(snapshot: RegulationSnapshot, nowEpochMs: Long): Boolean =
            nowEpochMs >= snapshot.madeAtEpochMs - CLOCK_TOLERANCE_MS &&
                (nowEpochMs - snapshot.madeAtEpochMs <= MAX_SNAPSHOT_AGE_MS ||
                    (snapshot.schedule?.isWellFormed == true && nowEpochMs - snapshot.madeAtEpochMs <= MAX_SCHEDULE_AGE_MS)) &&
                snapshot.sensitivityMgdlPerU.isFinite() && snapshot.sensitivityMgdlPerU > 0.0 &&
                snapshot.carbRatioGPerU.isFinite() && snapshot.carbRatioGPerU > 0.0 &&
                snapshot.insulinActivity.isNotEmpty() && snapshot.insulinActivity.all { it.isFinite() } &&
                snapshot.insulinRemaining.size >= SampledInsulin.MIN_SAMPLES &&
                // Enough of the curve to place what the pump did since the snapshot.
                (snapshot.insulinRemaining.size - 1) / 2 >= 2 * STEPS
    }
}
