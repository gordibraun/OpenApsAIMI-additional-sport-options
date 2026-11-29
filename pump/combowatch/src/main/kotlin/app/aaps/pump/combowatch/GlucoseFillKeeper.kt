package app.aaps.pump.combowatch

import app.aaps.core.data.model.GV
import app.aaps.core.data.model.TrendArrow
import app.aaps.core.data.ue.Sources
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.pump.combowatch.protocol.GlucoseFill
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Keeps this phone's record of the sensor whole: finds the holes in it and writes down what the watch has for
 * them. The rules are in [GlucoseFill]; this is where they meet the records. Kept apart from the driver so that
 * it can be tried without a watch.
 *
 * 29.11.2026: a seventh of ten days' record was holes - the watch had read the sensor and regulated alone while
 * the phone lay out of its reach, and the sensor app's relay hands over only the newest reading once the two
 * meet again.
 *
 * What is written down is always older than the newest reading the phone has. The loop therefore does not run
 * for it - it has already run for that newest reading; what changes is what its next run sees behind it.
 *
 * @param note a line for the owner's log of the link
 * @param isOn the switch; off, nothing is asked and nothing written down
 */
class GlucoseFillKeeper(
    private val persistenceLayer: PersistenceLayer,
    private val aapsLogger: AAPSLogger,
    private val note: (String) -> Unit,
    private val isOn: () -> Boolean
) {

    /** The ends of holes the watch has answered for: it has nothing more there. For this run of the app only. */
    private val answeredEnds = HashSet<Long>()

    val answered: Int get() = synchronized(answeredEnds) { answeredEnds.size }

    /**
     * The holes of the last twelve hours to ask the watch about now.
     *
     * @param watchAnswers the watch has said it knows the question
     * @param waiting an answer that has come and is not written down yet: what it leaves open is asked about after it
     */
    fun holes(nowEpochMs: Long, watchAnswers: Boolean, waiting: GlucoseFill.Answer?): List<GlucoseFill.Span> {
        if (!isOn() || !watchAnswers || waiting != null) return emptyList()
        val since = nowEpochMs - GlucoseFill.LOOK_BACK_MS
        val times = persistenceLayer.getBgReadingsDataFromTimeToTime(since - GlucoseFill.HOLE_MS, nowEpochMs, true).map { it.timestamp }
        val holes = synchronized(answeredEnds) {
            // What has moved out of the window cannot be asked about any more.
            answeredEnds.removeAll { it < since }
            GlucoseFill.holes(times, since, answeredEnds)
        }
        if (holes.isNotEmpty())
            aapsLogger.debug(LTag.PUMP, "combowatch: glucose fill: asking the watch about ${holes.size} hole(s), the newest ${clock(holes.first().fromEpochMs)}-${clock(holes.first().toEpochMs)}")
        return holes
    }

    /**
     * Write an answer of the watch into the records: in one piece, under the sensor name of the readings beside
     * them, and only where this phone has nothing of its own.
     *
     * @return true when [answer] has been dealt with - written down, or found to hold nothing to write; false
     *   when it has to wait for the next look: a reading has just come and the loop is at work on it
     */
    fun writeDown(answer: GlucoseFill.Answer, nowEpochMs: Long): Boolean {
        if (!isOn()) return true
        val since = nowEpochMs - GlucoseFill.LOOK_BACK_MS
        val existing = persistenceLayer.getBgReadingsDataFromTimeToTime(since - GlucoseFill.HOLE_MS, nowEpochMs, true)
        if (existing.maxOfOrNull { it.timestamp }?.let { nowEpochMs - it < AFTER_READING_MS } == true) return false
        // Asked and answered: whatever is not written down now, the watch has nothing more for these holes.
        synchronized(answeredEnds) { answer.spans.forEach { answeredEnds += it.toEpochMs } }
        val readings = GlucoseFill.toWriteDown(answer, existing.map { it.timestamp }, since)
        if (readings.isEmpty()) return true
        val values = readings.map { reading ->
            // Filed as the readings beside it are: the same sensor, by the same way of counting. (Not empty: a
            // reading is only written down when the phone has a newer one of its own.)
            val beside = existing.minBy { abs(it.timestamp - reading.atEpochMs) }
            GV(
                timestamp = reading.atEpochMs, value = reading.mgdl.toDouble(), raw = reading.mgdl.toDouble(), noise = null,
                trendArrow = TrendArrow.NONE, sourceSensor = beside.sourceSensor
            )
        }
        val written = persistenceLayer.insertCgmSourceData(Sources.Combo, values, emptyList(), null).blockingGet().inserted.size
        val span = "${clock(readings.first().atEpochMs)}–${clock(readings.last().atEpochMs)}"
        note("с часов дослано показаний сенсора: $written за $span")
        aapsLogger.info(LTag.PUMP, "combowatch: glucose fill: $written of ${answer.readings.size} reading(s) from the watch written down for $span")
        return true
    }

    private fun clock(epochMs: Long): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))

    companion object {

        /** The loop's run on a new reading is over well within this. */
        const val AFTER_READING_MS = 45_000L
    }
}
