package app.aaps.pump.combowatch.regulation

import app.aaps.plugins.aps.openAPSAIMI.pkpd.CarbAbsorptionModel
import app.aaps.pump.combowatch.protocol.RegulationSnapshot
import kotlin.math.min

/** A temporary basal as the watch's own driver recorded it on the pump. */
data class TbrSegment(
    val startEpochMs: Long,
    val percent: Int,
    val durationMinutes: Int,
    /** When it was cut short - replaced or cancelled; null if it ran, or is running, to its end. */
    val endedEpochMs: Long? = null,
    /** True when the watch chose it by itself, false when the phone asked for it. */
    val byWatch: Boolean = false
) {

    val scheduledEndEpochMs: Long get() = startEpochMs + durationMinutes * 60_000L
    val endEpochMs: Long get() = min(endedEpochMs ?: scheduledEndEpochMs, scheduledEndEpochMs)
    fun runsAt(epochMs: Long): Boolean = epochMs >= startEpochMs && epochMs < endEpochMs
}

/**
 * A bolus the pump delivered, as its own history recorded it.
 *
 * [learnedAtEpochMs] is when the watch read it from the pump, by the watch's clock: the earliest the
 * phone can have heard of it. A dose given by hand on the pump is minutes old by then, and a dose the
 * phone asked for is half a minute old; a figure of the phone's made in between does not hold it yet.
 */
data class BolusRecord(
    val atEpochMs: Long, val units: Double, val learnedAtEpochMs: Long = atEpochMs,
    /**
     * True for a micro-dose the loop gave - the phone's or the watch's own. False for a dose the owner gave himself,
     * on the watch, the phone or the pump's buttons; a record from before this was kept reads as that too.
     */
    val smb: Boolean = false
)

/** Carbohydrates the owner entered on the watch. */
data class CarbsRecord(
    val atEpochMs: Long,
    val grams: Int,
    /** fast, balanced or slow, as the owner chose; null for a record from before this was kept, absorbed as balanced. */
    val foodType: String? = null
)

/**
 * What is left, at a moment, of the carbohydrates the phone had on board when it sent its snapshot.
 *
 * The phone's figure is its bookkeeping of what glucose has shown of the food so far; its own loop takes for
 * still at work no more of it than the ages of the entries allow - each absorbed on the curve of its kind from
 * the minute it was eaten (the phone's DeclaredCarbForecast: the lesser of the two). The watch did otherwise: it
 * took the whole figure for a meal eaten at the moment of the snapshot and absorbed it from there. 12.12.2026,
 * 13:00, the phone out of touch: 22 g on its books at 12:19 - what glucose, falling through a walk, had not yet
 * shown of 30 g eaten at 09:54, of 8 g at 10:16 and of 19 g of glucose against a low at 10:59 - were 15 g for
 * the watch forty minutes later, and 2.1 U of a dose for 6 g. The phone's loop had 7 g at work at 12:19 and 1 g
 * by 12:56.
 *
 * So, as the phone does it: the figure carried on, and never more than what the entries' ages leave. From a
 * phone that names its entries ([RegulationSnapshot.carbsEaten]), by each entry; from one that names only when
 * carbohydrates were last entered, as if the whole figure had been eaten then - later than any of it was. From
 * one that names neither, the figure carried on, as before.
 */
object CarbsAtWork {

    fun ofThePhone(snapshot: RegulationSnapshot, nowEpochMs: Long, delta: Double): Double {
        val onBoard = snapshot.cobG.coerceAtLeast(0.0)
        if (onBoard <= 0.0) return 0.0
        fun left(sinceEpochMs: Long, atEpochMs: Long, foodType: String?) =
            CarbAbsorptionModel.remainingFraction((atEpochMs - sinceEpochMs) / 60_000.0, foodType, delta)
        val carriedOn = onBoard * left(snapshot.madeAtEpochMs, nowEpochMs, null)
        val eaten = snapshot.carbsEaten
        val lastAt = snapshot.lastCarbsAtEpochMs
        val byAge = when {
            eaten != null  -> {
                // With no entry on file the phone's loop keeps its figure, too.
                val entries = eaten.filter { it.atEpochMs <= nowEpochMs && it.grams > 0.0 }.ifEmpty { return carriedOn }
                entries.sumOf { it.grams * left(it.atEpochMs, nowEpochMs, it.foodType) }
            }
            lastAt != null -> {
                val then = left(lastAt, snapshot.madeAtEpochMs, null)
                if (then <= 1e-6) 0.0 else onBoard * left(lastAt, nowEpochMs, null) / then
            }
            else           -> return carriedOn
        }
        return min(carriedOn, byAge).coerceAtLeast(0.0)
    }

    /** What is left of an entry made on the watch, on the curve of its kind. */
    fun of(record: CarbsRecord, nowEpochMs: Long, delta: Double): Double =
        if (record.atEpochMs > nowEpochMs) 0.0
        else record.grams * CarbAbsorptionModel.remainingFraction((nowEpochMs - record.atEpochMs) / 60_000.0, record.foodType, delta)
}

/**
 * Which of the carbohydrates entered on this watch are to be counted on top of the phone's figure in a snapshot,
 * because that figure does not hold them.
 *
 * The figure is stamped with the phone's loop run, but the phone refreshes it every time it sends the snapshot,
 * and it counts an entry from the moment it files it. So an entry made on the watch after the run is in the
 * figure as soon as the phone has it - half a second later when the two are in touch - while by its time it
 * still reads as newer than the snapshot. Going by the times alone, the watch counted such an entry a second
 * time until the next run's snapshot came, and for as long as the phone stayed away if it left before that
 * (09.12.2026: 8 g entered at 08:07 stood as 16 g for the half hour that followed). The same happened to an
 * entry made in the minutes just before a run, which the allowance for the two clocks let in again.
 *
 * A phone that says which of the watch's entries it had on file settles it: those are never added. What it does
 * not name is counted by its time, as before - and so is everything, with a phone that names nothing.
 */
object OwnCarbs {

    /**
     * The entries of [own] that [snapshot]'s carbohydrates do not hold: made after the run it is stamped with,
     * or up to [clockToleranceMs] before it, and not among those the phone had on file when it sent it.
     */
    fun missingFrom(snapshot: RegulationSnapshot, own: List<CarbsRecord>, clockToleranceMs: Long = 0L): List<CarbsRecord> {
        val onFile = snapshot.watchCarbsOnFile?.toHashSet()
        return own.filter { it.atEpochMs > snapshot.madeAtEpochMs - clockToleranceMs && (onFile == null || it.atEpochMs !in onFile) }
    }
}

/**
 * What the pump actually delivered lately, kept by the watch from its own driver's events.
 * It is the one thing about insulin the watch knows better than the phone's last snapshot.
 */
class DeliveryLog(
    tbrs: List<TbrSegment> = emptyList(),
    val boluses: List<BolusRecord> = emptyList(),
    val carbs: List<CarbsRecord> = emptyList(),
    /** Walks and sport sessions the owner entered on the watch; see [ActivityEffect]. */
    val activities: List<ActivityRecord> = emptyList()
) {

    val tbrs: List<TbrSegment> = tbrs.sortedBy { it.startEpochMs }

    /** The same record with one walk or sport session left out of it; see WalkWhenHigh. */
    fun without(activity: ActivityRecord): DeliveryLog = DeliveryLog(tbrs, boluses, carbs, activities.filter { it != activity })

    /** When the owner last gave a dose himself, up to a moment; null when the record holds none. */
    fun ownersLastBolusAt(epochMs: Long): Long? = boluses.filter { !it.smb && it.atEpochMs <= epochMs }.maxOfOrNull { it.atEpochMs }

    /** The temporary basal in force at a moment; of two that overlap in the records, the later one. */
    fun tbrAt(epochMs: Long): TbrSegment? = tbrs.lastOrNull { it.runsAt(epochMs) }

    /** The percentage of profile basal the pump was, or is, delivering at a moment. */
    fun percentAt(epochMs: Long): Int = tbrAt(epochMs)?.percent ?: 100

    /** For how many minutes up to a moment the pump has delivered no basal without a break. */
    fun zeroMinutesUpTo(epochMs: Long): Int = minutesAt(0, epochMs)

    /**
     * For how many minutes up to a moment the pump has run at the percentage it runs at then.
     * Renewing a temporary basal at the same percentage does not start the count again.
     * Zero when no temporary basal runs.
     */
    fun heldMinutesUpTo(epochMs: Long): Int = tbrAt(epochMs)?.let { minutesAt(it.percent, epochMs) } ?: 0

    private fun minutesAt(percent: Int, epochMs: Long): Int {
        var cursor = epochMs
        while (true) {
            val segment = tbrs.lastOrNull { it.percent == percent && it.startEpochMs < cursor && it.endEpochMs >= cursor - CONTIGUOUS_GAP_MS } ?: break
            cursor = segment.startEpochMs
        }
        return ((epochMs - cursor) / 60_000L).toInt()
    }

    private companion object {

        /** Two temporary basals with less than this between them count as one stretch: replacing one takes a moment. */
        const val CONTIGUOUS_GAP_MS = 2 * 60_000L
    }
}
