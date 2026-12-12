package app.aaps.pump.combowatch.regulation

import app.aaps.core.objects.activity.ActivityPlanCalculator
import kotlin.math.roundToInt

/**
 * A walk or a sport session the owner entered on the watch, as the phone's "Activity v2" knows
 * it: a mode, a start, a duration, and a tail after it during which the effect fades.
 */
data class ActivityRecord(
    val startEpochMs: Long,
    val durationMinutes: Int,
    /** WALK or SPORT. */
    val mode: String,
    val tailMinutes: Int = ActivityPlanCalculator.tailMinutes(mode, durationMinutes)
) {

    /** 0.20 for a walk, 0.30 for sport: the share of the body's insulin need the activity covers. */
    val effectFraction: Double get() = ActivityPlanCalculator.effectPercent(mode) / 100.0
    val activeEndEpochMs: Long get() = startEpochMs + durationMinutes * 60_000L
    val tailEndEpochMs: Long get() = activeEndEpochMs + tailMinutes * 60_000L
}

/**
 * What an activity does to glucose and to the pump, as the phone's algorithm does it (its
 * ActivityManager for the manual activity and its forecast adjustment), so that the watch on
 * its own treats a sport session the way the phone would; walks it leaves out (see [current]). The numbers are the phone's: 20 and 30 per cent,
 * the hour before the start counted in full, a tail that fades linearly, and a glucose use per
 * five minutes made of an insulin equivalent and the movement itself.
 */
object ActivityEffect {

    /**
     * The sport session that matters now: the latest not yet over with its tail, and starting within six hours.
     *
     * A walk is never it. Walking is part of the day, not a load (the owner, 04.11.2026), and on 12.12.2026 he
     * asked for walks not to count at all. Three were entered on the watch that day, each holding insulin back
     * for two hours after it; at midday, the phone away, the watch kept basal at 80-90 % with no corrections
     * while glucose went from 101 to 169, and he gave 2.8 U with the pump's buttons to make up for it. A walk on
     * record, from the watch or from the phone, changes nothing the watch does; it is not drawn on the face either.
     */
    fun current(activities: List<ActivityRecord>, nowEpochMs: Long): ActivityRecord? = activities
        .filter { it.mode == "SPORT" }
        .filter { it.startEpochMs <= nowEpochMs + 6 * 60 * 60_000L && it.tailEndEpochMs >= nowEpochMs - 5 * 60_000L }
        .maxByOrNull { it.startEpochMs }

    /** One during the session, held for the first part of the tail and then fading to nothing; nothing before and after. */
    fun phaseAt(activity: ActivityRecord, epochMs: Long): Double = when {
        epochMs < activity.startEpochMs       -> 0.0
        epochMs <= activity.activeEndEpochMs  -> 1.0
        epochMs <= activity.tailEndEpochMs && activity.tailMinutes > 0 ->
            ActivityPlanCalculator.tailPhase(activity.mode, activity.tailMinutes, (epochMs - activity.activeEndEpochMs) / 60_000.0)
        else                                  -> 0.0
    }

    /** The movement's glucose use: one during the session, fading over the short tail only; see ActivityPlanCalculator.useTailMinutes. */
    fun usePhaseAt(activity: ActivityRecord, epochMs: Long): Double {
        val useTail = ActivityPlanCalculator.useTailMinutes(activity.mode, activity.durationMinutes)
        val useTailEnd = activity.activeEndEpochMs + useTail * 60_000L
        return when {
            epochMs < activity.startEpochMs      -> 0.0
            epochMs <= activity.activeEndEpochMs -> 1.0
            epochMs <= useTailEnd && useTail > 0 -> ((useTailEnd - epochMs).toDouble() / (useTail * 60_000L)).coerceIn(0.0, 1.0)
            else                                 -> 0.0
        }
    }

    /**
     * How much of the pump's rate the phone keeps for the session and the hour before it: its
     * "new insulin factor", never under 0.55. 0.8 for a walk, 0.7 for sport.
     */
    fun newInsulinFactor(activity: ActivityRecord, nowEpochMs: Long): Double {
        val startOffset = ((activity.startEpochMs - nowEpochMs) / 60_000.0).roundToInt()
        val phase = phaseAt(activity, nowEpochMs)
        val overlap = when {
            phase > 0.0             -> phase
            startOffset in 1..75    -> 1.0
            startOffset in 76..120  -> ((120 - startOffset).toDouble() / 45.0).coerceIn(0.0, 1.0)
            else                    -> 0.0
        }
        return (1.0 - activity.effectFraction * overlap).coerceIn(0.55, 1.0)
    }

    /** Insulin works this much better while the activity is on: 1.2 for a walk, 1.3 for sport, fading with the tail. */
    fun isfMultiplier(activity: ActivityRecord, nowEpochMs: Long): Double = 1.0 + activity.effectFraction * phaseAt(activity, nowEpochMs)

    /** Glucose the activity uses up every five minutes at full phase, mg/dL, the phone's formula and caps. */
    fun glucoseUsePer5m(activity: ActivityRecord, basalUph: Double, isfMgdlPerU: Double): Double {
        val insulinEquivalent = if (basalUph > 0.0 && isfMgdlPerU > 0.0) basalUph * isfMgdlPerU * activity.effectFraction / 12.0 else 0.0
        val sport = activity.mode == "SPORT"
        val movement = if (sport) 1.2 else 0.8
        val cap = if (sport) 5.0 else 3.5
        return (insulinEquivalent + movement).coerceIn(0.5, cap)
    }

    /**
     * A forecast, glucose now first and then every five minutes, with what the activity uses
     * taken off step by step - the phone's own adjustment of its predictions.
     */
    fun adjust(series: List<Int>, activity: ActivityRecord, nowEpochMs: Long, basalUph: Double, isfMgdlPerU: Double): List<Int> {
        val use = glucoseUsePer5m(activity, basalUph, isfMgdlPerU)
        var accumulated = 0.0
        return series.mapIndexed { index, value ->
            if (index == 0) value
            else {
                accumulated += use * usePhaseAt(activity, nowEpochMs + index * 300_000L)
                (value - accumulated).roundToInt()
            }
        }
    }

    fun name(mode: String): String = if (mode == "SPORT") "спорт" else "прогулка"
}
