package app.aaps.pump.combowatch.protocol

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Sensor readings the phone never got, asked back from the watch.
 *
 * The watch reads the sensor, and the sensor app's relay hands the phone each reading as it comes - the newest
 * one, when the two are in touch. What was read while they were apart never reached the phone at all. In ten
 * days of November 2026 that was 31 hours in 59 stretches - the phone left out of Bluetooth's reach - and a
 * seventh of the phone's record was holes: in its graph, in what its learners saw, and in the rates of change
 * its first decisions after every return were made from.
 *
 * The watch's pump controller keeps its own twelve hours of readings, for the time it regulates alone. So the
 * phone asks it: with a lease it names the stretches it has nothing for, and the watch answers with its next
 * heartbeat. The sensor app is not involved and nothing about reading the sensor changes.
 *
 * What can be asked for and written down is narrow on purpose:
 *  - only a hole - a stretch between two readings the phone already has (or before its oldest one). So a
 *    reading written down from here is always older than the phone's newest: it can complete the past, never
 *    stand as the glucose of now;
 *  - only where the phone has no reading of its own within [NEAR_MS]: nothing is replaced, nothing doubled.
 */
object GlucoseFill {

    /** A stretch of time, both ends included. */
    data class Span(val fromEpochMs: Long, val toEpochMs: Long) {

        operator fun contains(epochMs: Long) = epochMs in fromEpochMs..toEpochMs
    }

    data class Reading(val atEpochMs: Long, val mgdl: Int)

    /**
     * The watch's answer: the [spans] it was asked about, how far back its own record goes, and the readings it
     * has inside those spans, oldest first.
     */
    data class Answer(val spans: List<Span>, val logFromEpochMs: Long, val readings: List<Reading>) {

        fun toJson(): JSONObject = JSONObject()
            .put("spans", spansToJson(spans))
            .put("logFrom", logFromEpochMs)
            .put("readings", JSONArray().apply { readings.forEach { put(JSONArray().put(it.atEpochMs).put(it.mgdl)) } })

        companion object {

            fun fromJson(o: JSONObject): Answer {
                val readings = o.optJSONArray("readings") ?: JSONArray()
                return Answer(
                    spansFromJson(o.optJSONArray("spans") ?: JSONArray()),
                    o.optLong("logFrom"),
                    List(readings.length()) { readings.getJSONArray(it) }.map { Reading(it.getLong(0), it.getInt(1)) }
                )
            }
        }
    }

    fun spansToJson(spans: List<Span>): JSONArray = JSONArray().apply { spans.forEach { put(JSONArray().put(it.fromEpochMs).put(it.toEpochMs)) } }

    fun spansFromJson(array: JSONArray): List<Span> =
        List(array.length()) { array.getJSONArray(it) }.map { Span(it.getLong(0), it.getLong(1)) }.filter { it.toEpochMs >= it.fromEpochMs }

    /**
     * Phone: the holes in what it has since [sinceEpochMs], newest first, at most [max].
     *
     * A hole is where two readings in a row are more than [HOLE_MS] apart - the sensor speaks every five
     * minutes - and it is asked for with [NEAR_MS] left on either side, so that the readings that bound it are
     * not asked for again. The time since the newest reading is never a hole: that one comes by the usual way.
     *
     * @param times the timestamps of the phone's readings, in any order. They should reach back a little before
     *   [sinceEpochMs] ([HOLE_MS] is enough), or the start of the window is itself taken for the start of a hole
     * @param answeredEnds the ends of holes the watch has already answered for: it has nothing more there
     */
    fun holes(times: List<Long>, sinceEpochMs: Long, answeredEnds: Set<Long> = emptySet(), max: Int = MAX_SPANS): List<Span> {
        val holes = ArrayList<Span>()
        var previous: Long? = null
        for (time in times.sorted()) {
            // Before the oldest reading: as if one stood just before the start of the window.
            val after = previous ?: (sinceEpochMs - NEAR_MS)
            val from = (after + NEAR_MS).coerceAtLeast(sinceEpochMs)
            val to = time - NEAR_MS
            if (time - after > HOLE_MS && to >= from) holes += Span(from, to)
            previous = time
        }
        return holes.asReversed().filter { it.toEpochMs !in answeredEnds }.take(max)
    }

    /**
     * Watch: what its own record has inside the asked [spans], oldest first. When there is more than [max], the
     * newest are sent: the phone then finds a smaller hole and asks again.
     */
    fun answer(spans: List<Span>, log: List<Reading>, max: Int = MAX_READINGS): Answer {
        val asked = spans.take(MAX_SPANS)
        val inside = log.filter { reading -> asked.any { reading.atEpochMs in it } }.sortedBy { it.atEpochMs }
        return Answer(asked, log.minOfOrNull { it.atEpochMs } ?: Long.MAX_VALUE, inside.takeLast(max))
    }

    /**
     * Phone: which readings of an [answer] to write down, oldest first. Each must lie inside a span the answer is
     * for, be a glucose a sensor can report, be older than the phone's newest reading by more than [NEAR_MS] and
     * have no reading of the phone's within [NEAR_MS] of it. With no reading of its own to stand before, the
     * phone writes nothing down.
     */
    fun toWriteDown(answer: Answer, existingTimes: List<Long>, sinceEpochMs: Long): List<Reading> {
        val newest = existingTimes.maxOrNull() ?: return emptyList()
        val kept = ArrayList<Reading>()
        answer.readings.sortedBy { it.atEpochMs }.forEach { reading ->
            val at = reading.atEpochMs
            if (reading.mgdl !in MIN_MGDL..MAX_MGDL) return@forEach
            if (at < sinceEpochMs || at >= newest - NEAR_MS) return@forEach
            if (answer.spans.none { at in it }) return@forEach
            if (existingTimes.any { abs(it - at) < NEAR_MS }) return@forEach
            // The same sample twice in one answer is one reading.
            if (kept.any { abs(it.atEpochMs - at) < NEAR_MS }) return@forEach
            kept += reading
        }
        return kept
    }

    /** In a lease: the spans the phone asks about, as [[from, to], ...]. */
    const val KEY_IN_LEASE = "glucoseWanted"

    /** In [WatchHeartbeat.capabilities]: this watch answers [KEY_IN_LEASE]. */
    const val CAPABILITY = "glucose-fill"

    /** Readings come five minutes apart; a quarter of an hour without one would be two missed, seven and a half minutes is one. */
    const val HOLE_MS = 7 * 60_000L + 30_000L

    /** Half of the sensor's five minutes: nearer than this, two readings are the same one. */
    const val NEAR_MS = 2 * 60_000L + 30_000L

    /** As far back as the watch keeps its readings. */
    const val LOOK_BACK_MS = 12 * 60 * 60_000L

    const val MAX_SPANS = 8

    /** Twelve hours of readings and a few to spare: one answer can fill everything the watch has. */
    const val MAX_READINGS = 150

    /** What a sensor reports: 40 to 400, with a little either side for the marks of "below" and "above". */
    const val MIN_MGDL = 30
    const val MAX_MGDL = 500
}
