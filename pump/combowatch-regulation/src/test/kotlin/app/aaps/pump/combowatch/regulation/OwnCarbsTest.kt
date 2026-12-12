package app.aaps.pump.combowatch.regulation

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Carbohydrates entered on the watch are counted once: in the phone's figure when the phone has them,
 * on top of it when it does not.
 */
class OwnCarbsTest {

    private val fixture = Fixture()
    private val snapshot = fixture.snapshot(ageMinutes = 5.0)
    private val afterTheRun = CarbsRecord(fixture.minutesAgo(4.0), 8)
    private val justBeforeTheRun = CarbsRecord(fixture.minutesAgo(7.0), 12)
    private val longBeforeTheRun = CarbsRecord(fixture.minutesAgo(40.0), 20)
    private val own = listOf(longBeforeTheRun, justBeforeTheRun, afterTheRun)

    @Test fun `with a phone that names nothing the times decide, as they always did`() {
        assertThat(OwnCarbs.missingFrom(snapshot, own)).containsExactly(afterTheRun)
        // The forecast allows for the two clocks: an entry of the minutes before the run is counted rather than lost.
        assertThat(OwnCarbs.missingFrom(snapshot, own, clockToleranceMs = 3 * 60_000L)).containsExactly(justBeforeTheRun, afterTheRun)
    }

    @Test fun `an entry the phone had on file is in its figure and is not added again`() {
        // 09.12.2026: entered at 08:07:21, filed by the phone half a second later, in the figure of the snapshot
        // sent at 08:07:30 - which was still stamped with the run of 08:06:06.
        val filed = snapshot.copy(watchCarbsOnFile = listOf(afterTheRun.atEpochMs))
        assertThat(OwnCarbs.missingFrom(filed, own)).isEmpty()
        assertThat(OwnCarbs.missingFrom(filed, own, clockToleranceMs = 3 * 60_000L)).containsExactly(justBeforeTheRun)
    }

    @Test fun `an entry of the minutes before the run is not let in again once the phone names it`() {
        val filed = snapshot.copy(watchCarbsOnFile = listOf(justBeforeTheRun.atEpochMs, afterTheRun.atEpochMs))
        assertThat(OwnCarbs.missingFrom(filed, own, clockToleranceMs = 3 * 60_000L)).isEmpty()
    }

    @Test fun `what the phone does not name is still counted - it has not heard of it`() {
        // The phone has an earlier entry on file and not this one: the link went before it was sent.
        val heardOfAnother = snapshot.copy(watchCarbsOnFile = listOf(longBeforeTheRun.atEpochMs))
        assertThat(OwnCarbs.missingFrom(heardOfAnother, own)).containsExactly(afterTheRun)
        val heardOfNone = snapshot.copy(watchCarbsOnFile = emptyList())
        assertThat(OwnCarbs.missingFrom(heardOfNone, own, clockToleranceMs = 3 * 60_000L)).containsExactly(justBeforeTheRun, afterTheRun)
    }

    @Test fun `the phone's list only ever takes away - an old entry it does not name is not brought back`() {
        val heardOfNone = snapshot.copy(watchCarbsOnFile = emptyList())
        assertThat(OwnCarbs.missingFrom(heardOfNone, own)).doesNotContain(longBeforeTheRun)
        assertThat(OwnCarbs.missingFrom(heardOfNone, own, clockToleranceMs = 3 * 60_000L)).doesNotContain(longBeforeTheRun)
    }

    @Test fun `an entry of another minute with the same grams is another entry`() {
        val twin = CarbsRecord(afterTheRun.atEpochMs + 61_000L, afterTheRun.grams)
        val filed = snapshot.copy(watchCarbsOnFile = listOf(afterTheRun.atEpochMs))
        assertThat(OwnCarbs.missingFrom(filed, listOf(afterTheRun, twin))).containsExactly(twin)
    }

    @Test fun `only carbohydrates a calculation on the watch counted stay on board for the next one, each by its own food`() {
        val now = fixture.now
        val dosed = CarbsRecord(fixture.minutesAgo(30.0), 30, foodType = "balanced", counted = true)
        val forALow = CarbsRecord(fixture.minutesAgo(20.0), 19, foodType = "fast")
        val older = CarbsRecord(fixture.minutesAgo(10.0), 40)
        val onBoard = OwnCarbs.stillCounted(listOf(dosed, forALow, older), now)
        assertThat(onBoard).isWithin(1e-9).of(30 * app.aaps.plugins.aps.openAPSAIMI.pkpd.CarbAbsorptionModel.remainingFraction(30.0, "balanced", 0.0))
        assertThat(onBoard).isGreaterThan(15.0)
        assertThat(OwnCarbs.stillCounted(listOf(dosed.copy(foodType = "fast")), now)).isLessThan(onBoard)
        assertThat(OwnCarbs.stillCounted(listOf(dosed), now, leaveOutAtEpochMs = dosed.atEpochMs)).isEqualTo(0.0)
        assertThat(OwnCarbs.stillCounted(listOf(dosed.copy(atEpochMs = now + 60_000L)), now)).isEqualTo(0.0)
    }
}
