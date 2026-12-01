package app.aaps.pump.combowatch.regulation

import app.aaps.core.data.iob.InMemoryGlucoseValue
import app.aaps.plugins.aps.openAPS.DeltaCalculator
import kotlin.math.abs

/** One sensor reading as the watch received it. */
data class GlucoseReading(val atEpochMs: Long, val mgdl: Double)

/**
 * Where glucose is and which way it is going, from the watch's own sensor readings.
 *
 * The three rates of change are worked out by the phone's own calculator, so "falling by five"
 * means on the watch exactly what it means in the algorithm.
 */
data class GlucoseTrend(
    val mgdl: Double,
    val atEpochMs: Long,
    /** Change per five minutes, from the last reading or two. Zero when [known] is false. */
    val delta: Double,
    /** Change per five minutes, averaged over the last quarter of an hour. */
    val shortAvgDelta: Double,
    /** Change per five minutes, averaged over the twenty-five minutes before that. */
    val longAvgDelta: Double,
    /**
     * False when no earlier reading is close enough to say which way glucose is going, or when
     * the change is more than a body can do in five minutes and so is the sensor's doing.
     */
    val known: Boolean,
    /** The fall over about the last half hour as mg/dL per hour, positive when falling; null without a reading that old. */
    val fallPerHour: Double?,
    /**
     * The change per five minutes as it stood one reading earlier, by the same calculator on the readings
     * without the newest. Null when there is no reading five minutes back, or it had no neighbour of its own.
     */
    val previousDelta: Double? = null
) {

    /**
     * The newest reading is lower than the one before it, and that one was not on its way down: a fall
     * one reading old. The sensor's own flutter looks exactly like this - one reading 6 or 19 lower, the
     * next back up - so a basal stop decided on the trend alone waits for the second reading (owner's
     * word, 01.12.2026). Of 1235 readings in November that stopped basal by their trend, 82 % were followed
     * by no low at all. False when the reading before is missing: what cannot be checked is taken as a fall.
     */
    val fallUnconfirmed: Boolean get() = known && delta < 0.0 && previousDelta != null && previousDelta >= 0.0


    companion object {

        /** Readings outside what the sensor reports as a number are not glucose values. */
        private const val MIN_MGDL = 40.0
        private const val MAX_MGDL = 400.0

        /** A change this large in five minutes is a sensor artefact, not a trend to act on. */
        private const val MAX_BELIEVABLE_DELTA = 40.0

        /** The reading before the newest counts as "the one before" only this close to it; the cycle is five minutes. */
        private const val MAX_PREVIOUS_MINUTES = 7.5

        fun from(readings: List<GlucoseReading>, nowEpochMs: Long): GlucoseTrend? {
            val usable = readings
                .filter { it.mgdl in MIN_MGDL..MAX_MGDL && it.atEpochMs <= nowEpochMs + 60_000L }
                .distinctBy { it.atEpochMs }
                .sortedByDescending { it.atEpochMs }
            val newest = usable.firstOrNull() ?: return null

            // Rates of change are read off the readings as the sensor gave them. The three-point mean
            // (GlucoseSmoothing) that mirrored the phone's AvgSmoothing is out of the decisions since
            // 11.11.2026: the owner wants to watch the raw behaviour first; smoothing is for the screen only.
            val deltas = DeltaCalculator(QuietLogger).calculateDeltas(
                usable.mapTo(mutableListOf()) { InMemoryGlucoseValue(timestamp = it.atEpochMs, value = it.mgdl) }
            )
            fun minutesBefore(reading: GlucoseReading) = (newest.atEpochMs - reading.atEpochMs) / 60_000.0
            val hasNeighbour = usable.drop(1).any { minutesBefore(it) in 2.5..17.5 }
            val believable = abs(deltas.delta) <= MAX_BELIEVABLE_DELTA

            val halfHourAgo = usable.drop(1)
                .filter { minutesBefore(it) in 20.0..40.0 }
                .minByOrNull { abs(minutesBefore(it) - 30.0) }

            // Which way glucose was going at the reading before this one.
            val earlier = usable.drop(1)
            val previousDelta = earlier.firstOrNull()?.takeIf { minutesBefore(it) <= MAX_PREVIOUS_MINUTES }?.let { previous ->
                val then = DeltaCalculator(QuietLogger).calculateDeltas(
                    earlier.mapTo(mutableListOf()) { InMemoryGlucoseValue(timestamp = it.atEpochMs, value = it.mgdl) }
                )
                val hadNeighbour = earlier.drop(1).any { (previous.atEpochMs - it.atEpochMs) / 60_000.0 in 2.5..17.5 }
                then.delta.takeIf { hadNeighbour && abs(it) <= MAX_BELIEVABLE_DELTA }
            }

            return GlucoseTrend(
                mgdl = newest.mgdl,
                atEpochMs = newest.atEpochMs,
                delta = if (hasNeighbour && believable) deltas.delta else 0.0,
                shortAvgDelta = if (hasNeighbour && believable) deltas.shortAvgDelta else 0.0,
                longAvgDelta = if (believable) deltas.longAvgDelta else 0.0,
                known = hasNeighbour && believable,
                fallPerHour = halfHourAgo?.let { (it.mgdl - newest.mgdl) * 60.0 / minutesBefore(it) },
                previousDelta = previousDelta
            )
        }
    }
}
