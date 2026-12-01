package app.aaps.pump.combowatch.regulation

import app.aaps.pump.combowatch.protocol.RegulationSnapshot

/**
 * The three numbers a dose is worked out from, as they stand at a moment: how far a unit lowers
 * glucose, how many grams a unit covers, and where glucose should be.
 *
 * For the hours right after the phone's last loop run they are that run's own numbers - the watch
 * then works exactly as it did before there was a schedule. Once the run is older than
 * [RUN_SERVES_MS] they are the schedule's for the hour of the day it now is: the run's numbers
 * described an evening, and it is four in the morning.
 *
 * Without a schedule from the phone there is nothing to take their place, and the run's numbers
 * stay; the forecast itself then ends at that age (see [WatchForecast.usable]).
 */
class Coefficients(
    val sensitivityMgdlPerU: Double,
    val carbRatioGPerU: Double,
    val targetMgdl: Double,
    /** True when these are the schedule's numbers for the hour, false when they are the last run's own. */
    val fromSchedule: Boolean
) {

    companion object {

        /** For this long the numbers of the phone's last run are taken as the present. */
        const val RUN_SERVES_MS = 4 * 60 * 60_000L

        /** The last run's own numbers, whatever its age. */
        fun ofRun(snapshot: RegulationSnapshot) =
            Coefficients(snapshot.sensitivityMgdlPerU, snapshot.carbRatioGPerU, snapshot.targetMgdl, fromSchedule = false)

        /**
         * For a meal dose worked out on the watch: the numbers of the hour the meal is eaten in, whatever the age
         * of the phone's last run - what the phone's own wizard would take at that hour (owner's word, 01.12.2026:
         * «должны давать нормально, сколько надо»). The phone left behind in the evening, breakfast entered on the
         * watch: 30 g by the evening's 7.8 g/U are 3.8 U, by the morning's 6.3 they are 4.8.
         * Without a schedule: the last run's ratio and target, and the sensitivity its wizard corrects by - as before.
         */
        fun forMeal(snapshot: RegulationSnapshot, nowEpochMs: Long, hourOfDay: (Long) -> Int): Coefficients {
            val schedule = snapshot.schedule?.takeIf { it.isWellFormed }
                ?: return Coefficients(snapshot.foodSensitivityMgdlPerU ?: snapshot.sensitivityMgdlPerU, snapshot.carbRatioGPerU, snapshot.targetMgdl, fromSchedule = false)
            val hour = hourOfDay(nowEpochMs).coerceIn(0, RegulationSnapshot.DaySchedule.HOURS - 1)
            return Coefficients(schedule.sensitivityMgdlPerU[hour], schedule.carbRatioGPerU[hour], schedule.targetMgdl[hour], fromSchedule = true)
        }

        /** @param hourOfDay the hour of the pump's day at a moment; the schedule is indexed by it */
        fun at(snapshot: RegulationSnapshot, nowEpochMs: Long, hourOfDay: (Long) -> Int): Coefficients {
            val schedule = snapshot.schedule?.takeIf { it.isWellFormed }
            if (schedule == null || nowEpochMs - snapshot.madeAtEpochMs <= RUN_SERVES_MS) return ofRun(snapshot)
            val hour = hourOfDay(nowEpochMs).coerceIn(0, RegulationSnapshot.DaySchedule.HOURS - 1)
            return Coefficients(schedule.sensitivityMgdlPerU[hour], schedule.carbRatioGPerU[hour], schedule.targetMgdl[hour], fromSchedule = true)
        }
    }
}
