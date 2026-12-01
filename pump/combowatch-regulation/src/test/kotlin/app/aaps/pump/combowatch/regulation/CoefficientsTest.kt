package app.aaps.pump.combowatch.regulation

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Which sensitivity, carbohydrate ratio and target the watch works with, by how long the phone has been away. */
class CoefficientsTest {

    private val fixture = Fixture()
    private val day = fixture.day(sensitivity = { 52.0 }, carbRatio = { if (it in 6..10) 6.3 else 8.8 }, target = { if (it < 7) 108.0 else 117.0 })

    @Test fun `for four hours after the phone's last run its own numbers stand, schedule or not`() {
        for (age in listOf(2.0, 120.0, 240.0)) {
            val k = Coefficients.at(fixture.snapshot(ageMinutes = age, sensitivity = 50.8, carbRatio = 7.2, target = 117.0, schedule = day), fixture.now) { 3 }
            assertThat(k.fromSchedule).isFalse()
            assertThat(k.sensitivityMgdlPerU).isEqualTo(50.8)
            assertThat(k.carbRatioGPerU).isEqualTo(7.2)
            assertThat(k.targetMgdl).isEqualTo(117.0)
        }
    }

    @Test fun `after that they are the schedule's for the hour it now is`() {
        // 30.11.2026: the last run was at 20:35, with the evening's target of 117; at three in the morning the profile's is 108.
        val snapshot = fixture.snapshot(ageMinutes = 6.5 * 60, sensitivity = 50.8, carbRatio = 7.2, target = 117.0, schedule = day)
        val night = Coefficients.at(snapshot, fixture.now) { 3 }
        assertThat(night.fromSchedule).isTrue()
        assertThat(night.sensitivityMgdlPerU).isEqualTo(52.0)
        assertThat(night.carbRatioGPerU).isEqualTo(8.8)
        assertThat(night.targetMgdl).isEqualTo(108.0)

        val breakfast = Coefficients.at(snapshot, fixture.now) { 8 }
        assertThat(breakfast.carbRatioGPerU).isEqualTo(6.3)
        assertThat(breakfast.targetMgdl).isEqualTo(117.0)
    }

    @Test fun `without a schedule, or with one that is not sane, the last run's numbers are all there is`() {
        val none = Coefficients.at(fixture.snapshot(ageMinutes = 600.0, sensitivity = 50.8), fixture.now) { 3 }
        assertThat(none.fromSchedule).isFalse()
        assertThat(none.sensitivityMgdlPerU).isEqualTo(50.8)

        val broken = fixture.day(target = { if (it == 3) 0.0 else 117.0 })
        val k = Coefficients.at(fixture.snapshot(ageMinutes = 600.0, target = 117.0, schedule = broken), fixture.now) { 3 }
        assertThat(k.fromSchedule).isFalse()
        assertThat(k.targetMgdl).isEqualTo(117.0)
    }

    @Test fun `an hour the clock cannot give is not read past the end of the day`() {
        val snapshot = fixture.snapshot(ageMinutes = 600.0, schedule = day)
        assertThat(Coefficients.at(snapshot, fixture.now) { 24 }.targetMgdl).isEqualTo(117.0)
        assertThat(Coefficients.at(snapshot, fixture.now) { -1 }.targetMgdl).isEqualTo(108.0)
    }
}
