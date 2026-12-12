package app.aaps.pump.combowatch.regulation

import app.aaps.plugins.aps.openAPSAIMI.pkpd.CarbAbsorptionModel
import app.aaps.pump.combowatch.protocol.RegulationSnapshot.CarbsEaten
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * What is left of the phone's carbohydrates on board once it is out of touch: its figure carried on, and never more
 * than the ages of what was eaten leave - as the phone's own loop takes it.
 */
internal class CarbsAtWorkTest {

    private val f = Fixture()

    /** 12.12.2026, 13:00: the phone's 22 g of 12:19, forty minutes on. */
    private fun booksOf1219() = f.snapshot(ageMinutes = 40.0, cob = 22.0)

    private val eatenThatMorning = listOf(
        CarbsEaten(f.minutesAgo(185.0), 30.0, "balanced"),   // the meal of 09:54
        CarbsEaten(f.minutesAgo(164.0), 8.0, "balanced"),    // 10:16
        CarbsEaten(f.minutesAgo(121.0), 19.0, "fast")        // glucose against a low, 10:59
    )

    @Test fun `the figure of a phone that names nothing is carried on as a meal eaten at the snapshot`() {
        val carried = CarbsAtWork.ofThePhone(booksOf1219(), f.now, delta = 1.0)
        assertThat(carried).isWithin(1e-9).of(22.0 * CarbAbsorptionModel.remainingFraction(40.0, null, 1.0))
        assertThat(carried).isWithin(1.5).of(15.0)
    }

    @Test fun `no more is at work than the ages of what was eaten leave`() {
        val left = CarbsAtWork.ofThePhone(booksOf1219().copy(carbsEaten = eatenThatMorning, lastCarbsAtEpochMs = f.minutesAgo(121.0)), f.now, delta = 1.0)
        assertThat(left).isLessThan(1.0)
    }

    @Test fun `a meal just eaten is carried on as before`() {
        val snapshot = f.snapshot(ageMinutes = 10.0, cob = 30.0)
        val named = snapshot.copy(carbsEaten = listOf(CarbsEaten(f.minutesAgo(12.0), 30.0, "balanced")))
        assertThat(CarbsAtWork.ofThePhone(named, f.now, delta = 0.0)).isWithin(1.0).of(CarbsAtWork.ofThePhone(snapshot, f.now, delta = 0.0))
        assertThat(CarbsAtWork.ofThePhone(named, f.now, delta = 0.0)).isGreaterThan(27.0)
    }

    @Test fun `never more than the phone's own figure carried on, whatever was eaten`() {
        // The phone's books have 6 g left of a meal of 60 g half an hour old: glucose has shown the rest already.
        val snapshot = f.snapshot(ageMinutes = 5.0, cob = 6.0)
        val named = snapshot.copy(carbsEaten = listOf(CarbsEaten(f.minutesAgo(30.0), 60.0, "balanced")))
        assertThat(CarbsAtWork.ofThePhone(named, f.now, delta = 0.0)).isAtMost(6.0)
    }

    @Test fun `fast carbohydrates are gone in three quarters of an hour, slow ones last`() {
        val snapshot = f.snapshot(ageMinutes = 5.0, cob = 20.0)
        fun left(type: String) = CarbsAtWork.ofThePhone(snapshot.copy(carbsEaten = listOf(CarbsEaten(f.minutesAgo(50.0), 20.0, type))), f.now, delta = 0.0)
        assertThat(left("fast")).isEqualTo(0.0)
        assertThat(left("balanced")).isGreaterThan(8.0)
        assertThat(left("slow")).isGreaterThan(left("balanced"))
    }

    @Test fun `with nothing eaten on file the phone's figure stands, as in its own loop`() {
        val snapshot = booksOf1219().copy(carbsEaten = emptyList())
        assertThat(CarbsAtWork.ofThePhone(snapshot, f.now, delta = 1.0)).isWithin(1e-9).of(CarbsAtWork.ofThePhone(booksOf1219(), f.now, delta = 1.0))
    }

    @Test fun `what is stamped ahead of now is not eaten yet`() {
        val snapshot = f.snapshot(ageMinutes = 5.0, cob = 10.0)
        val ahead = snapshot.copy(carbsEaten = listOf(CarbsEaten(f.now + 10 * 60_000L, 30.0, "balanced")))
        assertThat(CarbsAtWork.ofThePhone(ahead, f.now, delta = 0.0)).isWithin(1e-9).of(CarbsAtWork.ofThePhone(snapshot, f.now, delta = 0.0))
    }

    @Test fun `a phone that names only when carbohydrates were last entered - the figure is aged from then`() {
        // An older build of the phone: the whole figure as if eaten at the last entry, later than any of it was.
        val left = CarbsAtWork.ofThePhone(booksOf1219().copy(lastCarbsAtEpochMs = f.minutesAgo(121.0)), f.now, delta = 1.0)
        assertThat(left).isIn(com.google.common.collect.Range.closed(5.0, 9.5))
        // Entered after the phone's run and before it sent the figure: nothing of it was absorbed at the snapshot.
        val fresh = CarbsAtWork.ofThePhone(f.snapshot(ageMinutes = 10.0, cob = 30.0).copy(lastCarbsAtEpochMs = f.minutesAgo(8.0)), f.now, delta = 0.0)
        assertThat(fresh).isGreaterThan(27.0)
        // Past the whole curve at the snapshot already: nothing is left to carry.
        assertThat(CarbsAtWork.ofThePhone(booksOf1219().copy(lastCarbsAtEpochMs = f.minutesAgo(200.0)), f.now, delta = 0.0)).isEqualTo(0.0)
    }

    @Test fun `an entry made on the watch is absorbed on the curve of its kind`() {
        assertThat(CarbsAtWork.of(CarbsRecord(f.minutesAgo(60.0), 19, "fast"), f.now, delta = 0.0)).isEqualTo(0.0)
        assertThat(CarbsAtWork.of(CarbsRecord(f.minutesAgo(60.0), 19, "balanced"), f.now, delta = 0.0)).isGreaterThan(8.0)
        // A record from before the kind was kept is absorbed as balanced, as it always was.
        assertThat(CarbsAtWork.of(CarbsRecord(f.minutesAgo(60.0), 19), f.now, delta = 0.0))
            .isEqualTo(CarbsAtWork.of(CarbsRecord(f.minutesAgo(60.0), 19, "balanced"), f.now, delta = 0.0))
        assertThat(CarbsAtWork.of(CarbsRecord(f.now + 60_000L, 19, "fast"), f.now, delta = 0.0)).isEqualTo(0.0)
    }
}
