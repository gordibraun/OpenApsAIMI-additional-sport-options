package app.aaps.pump.combowatch.protocol

import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.jupiter.api.Test

/**
 * 29.11.2026, around noon: the phone was out of the watch's reach from 12:01 to 14:10. The watch read the sensor
 * every five minutes throughout and regulated alone; the phone got the reading of 11:59, then the one of 14:09,
 * and nothing of the twenty-five in between - a hole that stayed in its record for good.
 */
class GlucoseFillTest {

    private val minute = 60_000L
    private val noon = 1_800_000_000_000L

    /** Minutes and seconds after noon. */
    private fun at(minutes: Int, seconds: Int = 0) = noon + minutes * minute + seconds * 1000L

    /** A reading every five minutes from [fromMinute] to [toMinute], at 52 seconds past, the way the sensor's come. */
    private fun everyFive(fromMinute: Int, toMinute: Int) = (fromMinute..toMinute step 5).map { at(it, 52) }

    /** What the phone has: the morning up to 11:59, then again from 14:09. */
    private val phone = everyFive(-181, -1) + everyFive(129, 204)

    /** What the watch has: everything. Glucose is its minute past noon, so that a reading can be told by its value. */
    private val watch = everyFive(-181, 204).map { GlucoseFill.Reading(it, 100 + ((it - noon) / minute).toInt() / 5) }

    /** The window starts a little after the oldest reading either side has. */
    private val since = at(-180)

    // ---- the phone finds its holes ------------------------------------------------------------------------------

    @Test fun `the two hours out of reach are one hole, short of the readings on either side of it`() {
        val holes = GlucoseFill.holes(phone, since)
        assertThat(holes).containsExactly(GlucoseFill.Span(at(-1, 52) + 150_000L, at(129, 52) - 150_000L))
    }

    @Test fun `readings five minutes apart have no holes, and the time since the newest one is not a hole`() {
        // However long ago the newest reading was: what comes after it is the sensor's or the relay's business.
        assertThat(GlucoseFill.holes(everyFive(-181, 204), since)).isEmpty()
        assertThat(GlucoseFill.holes(everyFive(-181, -1), since)).isEmpty()
    }

    @Test fun `one missed reading is a hole just wide enough for it`() {
        val times = everyFive(0, 30).filter { it != at(15, 52) }
        val hole = GlucoseFill.holes(times, at(0)).single()
        assertThat(at(15, 52) in hole).isTrue()
        assertThat(at(10, 52) in hole).isFalse()
        assertThat(at(20, 52) in hole).isFalse()
    }

    @Test fun `a reading that comes a little late opens no hole`() {
        // 7 minutes after the one before: late, but nothing was missed.
        assertThat(GlucoseFill.holes(listOf(at(0), at(5), at(12), at(17)), at(0))).isEmpty()
    }

    @Test fun `the start of the window is not taken for a hole when the readings reach back before it`() {
        // The window starts between two ordinary readings.
        val start = at(-100)
        assertThat(GlucoseFill.holes(everyFive(-181, 204), start)).isEmpty()
        // Even the one just before the window is enough.
        assertThat(GlucoseFill.holes(everyFive(-101, 204), start)).isEmpty()
    }

    @Test fun `a window that starts inside a hole asks from its start`() {
        val start = at(60)
        val holes = GlucoseFill.holes(phone, start)
        assertThat(holes).containsExactly(GlucoseFill.Span(start, at(129, 52) - 150_000L))
    }

    @Test fun `a window that starts before the oldest reading asks about the time before it`() {
        // Nothing for the first hour of the window: the watch may have it.
        val start = at(-240)
        val holes = GlucoseFill.holes(phone, start)
        assertThat(holes).hasSize(2)
        assertThat(holes.last()).isEqualTo(GlucoseFill.Span(start, at(-181, 52) - 150_000L))
    }

    @Test fun `a hole wholly before the window is not asked about`() {
        assertThat(GlucoseFill.holes(phone, at(140))).isEmpty()
    }

    @Test fun `no readings at all - nothing to ask about`() {
        assertThat(GlucoseFill.holes(emptyList(), since)).isEmpty()
    }

    @Test fun `several holes come newest first, a few at a time, without those already answered`() {
        // Every second reading missing over an hour: six holes.
        val times = (0..60 step 10).map { at(it, 52) }
        val all = GlucoseFill.holes(times, at(0))
        assertThat(all).hasSize(6)
        assertThat(all.first().toEpochMs).isGreaterThan(all.last().toEpochMs)
        assertThat(GlucoseFill.holes(times, at(0), max = 2)).containsExactly(all[0], all[1]).inOrder()
        val answered = setOf(all[0].toEpochMs, all[1].toEpochMs)
        assertThat(GlucoseFill.holes(times, at(0), answered, max = 2)).containsExactly(all[2], all[3]).inOrder()
    }

    // ---- the watch answers --------------------------------------------------------------------------------------

    @Test fun `the watch sends exactly what lies in the hole, oldest first, and says how far back its record goes`() {
        val holes = GlucoseFill.holes(phone, since)
        val answer = GlucoseFill.answer(holes, watch)
        assertThat(answer.spans).isEqualTo(holes)
        assertThat(answer.readings.map { it.atEpochMs }).isEqualTo(everyFive(4, 124))
        assertThat(answer.readings).hasSize(25)
        assertThat(answer.logFromEpochMs).isEqualTo(at(-181, 52))
    }

    @Test fun `asked about a time it has nothing for, the watch says so with an empty answer`() {
        val span = GlucoseFill.Span(at(-600), at(-500))
        val answer = GlucoseFill.answer(listOf(span), watch)
        assertThat(answer.spans).containsExactly(span)
        assertThat(answer.readings).isEmpty()
        assertThat(GlucoseFill.answer(listOf(span), emptyList()).logFromEpochMs).isEqualTo(Long.MAX_VALUE)
    }

    @Test fun `more than fits in one answer - the newest are sent, and the rest is a smaller hole next time`() {
        val holes = GlucoseFill.holes(phone, since)
        val first = GlucoseFill.answer(holes, watch, max = 10)
        assertThat(first.readings.map { it.atEpochMs }).isEqualTo(everyFive(79, 124))
        val written = GlucoseFill.toWriteDown(first, phone, since)
        assertThat(written).hasSize(10)
        // The phone now has those ten; what is left is the older part of the hole.
        val after = phone + written.map { it.atEpochMs }
        val rest = GlucoseFill.holes(after, since).single()
        assertThat(rest.toEpochMs).isEqualTo(at(79, 52) - 150_000L)
        val second = GlucoseFill.answer(listOf(rest), watch, max = 20)
        assertThat(second.readings.map { it.atEpochMs }).isEqualTo(everyFive(4, 74))
    }

    // ---- the phone writes down ----------------------------------------------------------------------------------

    @Test fun `the hole is filled with the watch's readings and is a hole no more`() {
        val answer = GlucoseFill.answer(GlucoseFill.holes(phone, since), watch)
        val written = GlucoseFill.toWriteDown(answer, phone, since)
        assertThat(written).isEqualTo(answer.readings)
        assertThat(written.first()).isEqualTo(GlucoseFill.Reading(at(4, 52), 100))
        assertThat(written.last()).isEqualTo(GlucoseFill.Reading(at(124, 52), 124))
        assertThat(GlucoseFill.holes(phone + written.map { it.atEpochMs }, since)).isEmpty()
    }

    @Test fun `a reading the phone has, give or take the sensor's seconds, is not written a second time`() {
        val span = GlucoseFill.Span(at(0), at(200))
        // The watch counted the same sample six seconds off.
        val answer = GlucoseFill.Answer(listOf(span), at(-181), listOf(GlucoseFill.Reading(at(129, 58), 126), GlucoseFill.Reading(at(64, 52), 112)))
        assertThat(GlucoseFill.toWriteDown(answer, phone, since)).containsExactly(GlucoseFill.Reading(at(64, 52), 112))
    }

    @Test fun `nothing newer than the phone's newest reading is ever written down from an answer`() {
        val span = GlucoseFill.Span(at(0), at(400))
        val answer = GlucoseFill.Answer(listOf(span), at(-181), listOf(GlucoseFill.Reading(at(209, 52), 180), GlucoseFill.Reading(at(203, 0), 180), GlucoseFill.Reading(at(300), 180)))
        assertThat(GlucoseFill.toWriteDown(answer, phone, since)).isEmpty()
    }

    @Test fun `a reading outside the spans the answer is for is not written down`() {
        val span = GlucoseFill.Span(at(10), at(20))
        val answer = GlucoseFill.Answer(listOf(span), at(-181), listOf(GlucoseFill.Reading(at(14, 52), 102), GlucoseFill.Reading(at(64, 52), 112)))
        assertThat(GlucoseFill.toWriteDown(answer, phone, since)).containsExactly(GlucoseFill.Reading(at(14, 52), 102))
    }

    @Test fun `a value no sensor reports is not written down`() {
        val span = GlucoseFill.Span(at(0), at(125))
        val answer = GlucoseFill.Answer(
            listOf(span), at(-181),
            listOf(GlucoseFill.Reading(at(14, 52), 0), GlucoseFill.Reading(at(19, 52), 29), GlucoseFill.Reading(at(24, 52), 30), GlucoseFill.Reading(at(29, 52), 500), GlucoseFill.Reading(at(34, 52), 501))
        )
        assertThat(GlucoseFill.toWriteDown(answer, phone, since).map { it.mgdl }).containsExactly(30, 500).inOrder()
    }

    @Test fun `the same sample twice in one answer is written once, and what is older than the window not at all`() {
        val span = GlucoseFill.Span(at(-400), at(125))
        val answer = GlucoseFill.Answer(
            listOf(span), at(-400),
            listOf(GlucoseFill.Reading(at(14, 52), 102), GlucoseFill.Reading(at(14, 53), 102), GlucoseFill.Reading(at(-300), 90))
        )
        assertThat(GlucoseFill.toWriteDown(answer, phone, since)).containsExactly(GlucoseFill.Reading(at(14, 52), 102))
    }

    @Test fun `a phone with no reading of its own writes nothing down`() {
        val answer = GlucoseFill.answer(listOf(GlucoseFill.Span(at(0), at(125))), watch)
        assertThat(answer.readings).isNotEmpty()
        assertThat(GlucoseFill.toWriteDown(answer, emptyList(), since)).isEmpty()
    }

    // ---- on the wire --------------------------------------------------------------------------------------------

    @Test fun `spans and answers survive the trip`() {
        val holes = GlucoseFill.holes(phone, since)
        assertThat(GlucoseFill.spansFromJson(org.json.JSONArray(GlucoseFill.spansToJson(holes).toString()))).isEqualTo(holes)
        val answer = GlucoseFill.answer(holes, watch)
        assertThat(GlucoseFill.Answer.fromJson(JSONObject(answer.toJson().toString()))).isEqualTo(answer)
    }

    @Test fun `a span the wrong way round is dropped on arrival`() {
        val array = org.json.JSONArray("[[100,50],[50,100]]")
        assertThat(GlucoseFill.spansFromJson(array)).containsExactly(GlucoseFill.Span(50, 100))
    }

    private fun heartbeat(fill: GlucoseFill.Answer?) = WatchHeartbeat(
        atEpochMs = at(205), leaseGeneration = 1L, leaseLive = true, executorBusy = false, awaitingReconciliation = false, pumpReachable = true,
        watchBatteryPercent = 80, capabilities = listOf(ComboWatchProtocol.CAN_SET_BASAL_PROFILE, GlucoseFill.CAPABILITY), glucoseFill = fill
    )

    @Test fun `a heartbeat carries the answer, and one without it reads as before`() {
        val answer = GlucoseFill.answer(GlucoseFill.holes(phone, since), watch)
        val with = WatchHeartbeat.fromJson(JSONObject(heartbeat(answer).toJson().toString()))
        assertThat(with.glucoseFill).isEqualTo(answer)
        assertThat(with.capabilities).contains(GlucoseFill.CAPABILITY)
        val without = WatchHeartbeat.fromJson(JSONObject(heartbeat(null).toJson().toString()))
        assertThat(without.glucoseFill).isNull()
        assertThat(heartbeat(null).toJson().has("glucoseFill")).isFalse()
    }

    @Test fun `a heartbeat whose answer cannot be read is still a heartbeat`() {
        val json = heartbeat(null).toJson().put("glucoseFill", JSONObject().put("readings", "nonsense").put("spans", 7))
        val read = WatchHeartbeat.fromJson(JSONObject(json.toString()))
        assertThat(read.pumpReachable).isTrue()
        assertThat(read.glucoseFill?.readings.orEmpty()).isEmpty()
    }
}
