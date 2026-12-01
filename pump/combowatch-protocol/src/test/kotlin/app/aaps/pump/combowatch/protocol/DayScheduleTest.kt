package app.aaps.pump.combowatch.protocol

import com.google.common.truth.Truth.assertThat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Test

/**
 * The coefficients for every hour of the day that the phone leaves with the watch. 30.11.2026 the phone was away
 * for fourteen hours and the watch, with only one evening run's numbers, had no forecast from the fifth hour on.
 */
class DayScheduleTest {

    private fun day(
        sensitivity: List<Double> = List(24) { 52.0 },
        carbRatio: List<Double> = List(24) { if (it in 6..10) 6.3 else 8.8 },
        target: List<Double> = List(24) { if (it < 7) 108.0 else 117.0 }
    ) = RegulationSnapshot.DaySchedule(sensitivity, carbRatio, target)

    private fun snapshot(schedule: RegulationSnapshot.DaySchedule?) = RegulationSnapshot(
        madeAtEpochMs = 1_800_000_000_000L, pumpSerial = "PUMP_TEST", validUntilEpochMs = 1_800_086_400_000L,
        targetMgdl = 117.0, hypoThresholdMgdl = 70.0, sensitivityMgdlPerU = 50.8, carbRatioGPerU = 8.8, cobG = 30.5, iobU = 3.9,
        insulinActivity = List(48) { 0.01 }, insulinRemaining = List(193) { 1.0 - it / 192.0 }, schedule = schedule
    )

    @Test fun `the schedule rides in the snapshot and comes back as it went`() {
        val sent = snapshot(day())
        assertThat(sent.isWellFormed).isTrue()
        val back = RegulationSnapshot.fromJson(JSONObject(sent.toJson().toString()))
        assertThat(back.schedule).isEqualTo(sent.schedule)
        assertThat(back.schedule!!.carbRatioGPerU[8]).isEqualTo(6.3)
        assertThat(back.schedule!!.targetMgdl[3]).isEqualTo(108.0)
    }

    @Test fun `a snapshot from a phone that sends no schedule has none`() {
        val json = snapshot(null).toJson()
        assertThat(json.has("schedule")).isFalse()
        assertThat(RegulationSnapshot.fromJson(json).schedule).isNull()
    }

    @Test fun `twenty-four sane values of each, or it is no schedule`() {
        assertThat(day().isWellFormed).isTrue()
        assertThat(day(sensitivity = List(23) { 52.0 }).isWellFormed).isFalse()
        assertThat(day(carbRatio = List(24) { if (it == 5) 0.0 else 8.8 }).isWellFormed).isFalse()
        assertThat(day(sensitivity = List(24) { if (it == 0) Double.NaN else 52.0 }).isWellFormed).isFalse()
        assertThat(day(target = List(24) { if (it == 12) 6.5 else 117.0 }).isWellFormed).isFalse()
        assertThat(day(sensitivity = List(24) { 5.0 }).isWellFormed).isFalse()
    }

    @Test fun `a broken schedule in the message is dropped and the snapshot itself is still read`() {
        // The snapshot is the standing permission; one bad array must not cost the watch that.
        val json = snapshot(day()).toJson()
        json.getJSONObject("schedule").put("carbRatio", JSONArray(List(24) { if (it == 7) -1.0 else 8.8 }))
        val back = RegulationSnapshot.fromJson(json)
        assertThat(back.schedule).isNull()
        assertThat(back.sensitivityMgdlPerU).isEqualTo(50.8)

        json.put("schedule", JSONObject().put("sensitivity", JSONArray(listOf(52.0))))
        assertThat(RegulationSnapshot.fromJson(json).schedule).isNull()
    }

    @Test fun `a snapshot with a schedule that is not sane is not well formed and is not sent`() {
        assertThat(snapshot(day(target = List(24) { 0.0 })).isWellFormed).isFalse()
    }
}
