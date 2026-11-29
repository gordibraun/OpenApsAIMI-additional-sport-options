package app.aaps.pump.combowatch

import app.aaps.core.data.model.GV
import app.aaps.core.data.model.SourceSensor
import app.aaps.core.data.model.TrendArrow
import app.aaps.core.data.ue.Sources
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.pump.combowatch.protocol.GlucoseFill
import com.google.common.truth.Truth.assertThat
import io.reactivex.rxjava3.core.Single
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * 29.11.2026, around noon: the phone out of the watch's reach from 12:01 to 14:10, the watch reading the sensor
 * throughout. The phone's record: the reading of 11:59, then the one of 14:09 - and now what the watch has for
 * the two hours between.
 */
class GlucoseFillKeeperTest {

    private val minute = 60_000L
    private val noon = 1_800_000_000_000L
    private fun at(minutes: Int, seconds: Int = 0) = noon + minutes * minute + seconds * 1000L
    private fun everyFive(fromMinute: Int, toMinute: Int) = (fromMinute..toMinute step 5).map { at(it, 52) }

    /** The phone's own readings, as the relay filed them: half a day up to 11:59, then again from 14:09. */
    private val records = (everyFive(-741, -1) + everyFive(129, 204)).map { reading(it, 120.0, TrendArrow.FLAT) }.toMutableList()

    private fun reading(timestamp: Long, value: Double, arrow: TrendArrow) =
        GV(timestamp = timestamp, value = value, raw = value, noise = null, trendArrow = arrow, sourceSensor = SourceSensor.DEXCOM_G7_NATIVE_XDRIP)

    /** What the watch has: everything; glucose tells the reading. */
    private val watch = everyFive(-181, 204).map { GlucoseFill.Reading(it, 100 + ((it - noon) / minute).toInt() / 5) }

    private val notes = ArrayList<String>()
    private var on = true

    /** A persistence layer that answers from [records] and adds to them what is inserted, the way the real one does. */
    private val persistenceLayer: PersistenceLayer = mock<PersistenceLayer>().also { layer ->
        whenever(layer.getBgReadingsDataFromTimeToTime(any(), any(), eq(true))).doAnswer { call ->
            val from = call.getArgument<Long>(0); val to = call.getArgument<Long>(1)
            records.filter { it.timestamp in from..to }.sortedBy { it.timestamp }
        }
        whenever(layer.insertCgmSourceData(any(), any(), any(), anyOrNull())).doAnswer { call ->
            val values = call.getArgument<List<GV>>(1)
            records += values
            Single.just(PersistenceLayer.TransactionResult<GV>().apply { inserted.addAll(values) })
        }
    }

    private val keeper = GlucoseFillKeeper(persistenceLayer, mock<AAPSLogger>(), { notes += it }) { on }

    /** A minute and a half after the reading of 15:24: the loop has run for it. */
    private val now = at(204, 52) + 90_000L

    private fun written(): List<GV> = argumentCaptor<List<GV>>().also { verify(persistenceLayer).insertCgmSourceData(eq(Sources.Combo), it.capture(), eq(emptyList()), isNull()) }.firstValue

    @Test fun `the phone asks about the two hours it has nothing for`() {
        val holes = keeper.holes(now, watchAnswers = true, waiting = null)
        assertThat(holes).containsExactly(GlucoseFill.Span(at(-1, 52) + 150_000L, at(129, 52) - 150_000L))
    }

    @Test fun `the watch's answer is written down in one piece, as the readings beside it are`() {
        val answer = GlucoseFill.answer(keeper.holes(now, true, null), watch)
        assertThat(keeper.writeDown(answer, now)).isTrue()

        val values = written()
        assertThat(values.map { it.timestamp }).isEqualTo(everyFive(4, 124))
        assertThat(values.first().value).isEqualTo(100.0)
        assertThat(values.last().value).isEqualTo(124.0)
        values.forEach {
            assertThat(it.raw).isEqualTo(it.value)
            assertThat(it.noise).isNull()
            assertThat(it.trendArrow).isEqualTo(TrendArrow.NONE)
            assertThat(it.sourceSensor).isEqualTo(SourceSensor.DEXCOM_G7_NATIVE_XDRIP)
            assertThat(it.isValid).isTrue()
        }
        assertThat(notes.single()).startsWith("с часов дослано показаний сенсора: 25 за ")
    }

    @Test fun `once written down the hole is gone and nothing more is asked`() {
        val answer = GlucoseFill.answer(keeper.holes(now, true, null), watch)
        keeper.writeDown(answer, now)
        assertThat(keeper.holes(now + 2 * minute, true, null)).isEmpty()
    }

    @Test fun `nothing written down is newer than the phone's newest reading`() {
        // A watch that answers with more than it was asked for.
        val greedy = GlucoseFill.Answer(listOf(GlucoseFill.Span(at(0), at(400))), at(-181), watch + GlucoseFill.Reading(at(209, 52), 200))
        keeper.writeDown(greedy, now)
        val newest = at(204, 52)
        assertThat(written().all { it.timestamp < newest - GlucoseFill.NEAR_MS }).isTrue()
        assertThat(written().map { it.timestamp }).isEqualTo(everyFive(4, 124))
    }

    @Test fun `a hole the watch has nothing for is asked about once`() {
        val holes = keeper.holes(now, true, null)
        assertThat(keeper.writeDown(GlucoseFill.answer(holes, emptyList()), now)).isTrue()
        verify(persistenceLayer, never()).insertCgmSourceData(any(), any(), any(), anyOrNull())
        assertThat(notes).isEmpty()
        assertThat(keeper.holes(now + 2 * minute, true, null)).isEmpty()
        assertThat(keeper.answered).isEqualTo(1)
    }

    @Test fun `a reading that has just come is left to the loop first - the answer waits for the next look`() {
        val answer = GlucoseFill.answer(keeper.holes(now, true, null), watch)
        val justAfterReading = at(204, 52) + 20_000L
        assertThat(keeper.writeDown(answer, justAfterReading)).isFalse()
        verify(persistenceLayer, never()).insertCgmSourceData(any(), any(), any(), anyOrNull())
        // Two minutes on it goes in.
        assertThat(keeper.writeDown(answer, justAfterReading + 2 * minute)).isTrue()
        verify(persistenceLayer, times(1)).insertCgmSourceData(any(), any(), any(), anyOrNull())
    }

    @Test fun `while an answer waits, nothing is asked`() {
        val answer = GlucoseFill.answer(keeper.holes(now, true, null), watch)
        assertThat(keeper.holes(now, true, waiting = answer)).isEmpty()
    }

    @Test fun `a watch that does not know the question is not asked`() {
        assertThat(keeper.holes(now, watchAnswers = false, waiting = null)).isEmpty()
    }

    @Test fun `switched off, nothing is asked and an answer already here is dropped unwritten`() {
        val answer = GlucoseFill.answer(keeper.holes(now, true, null), watch)
        on = false
        assertThat(keeper.holes(now, true, null)).isEmpty()
        assertThat(keeper.writeDown(answer, now)).isTrue()
        verify(persistenceLayer, never()).insertCgmSourceData(any(), any(), any(), anyOrNull())
    }

    @Test fun `with the sensor silent for hours the past is still filled`() {
        // Four hours after the newest reading: a sensor being changed.
        val later = now + 240 * minute
        val answer = GlucoseFill.answer(keeper.holes(later, true, null), watch)
        assertThat(keeper.writeDown(answer, later)).isTrue()
        assertThat(written().map { it.timestamp }).isEqualTo(everyFive(4, 124))
    }
}
