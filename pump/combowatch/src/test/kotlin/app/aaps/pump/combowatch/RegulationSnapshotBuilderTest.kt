package app.aaps.pump.combowatch

import app.aaps.core.data.iob.CobInfo
import app.aaps.core.data.iob.Iob
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.aps.APSResult
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.aps.MealData
import app.aaps.core.interfaces.aps.Predictions
import app.aaps.core.interfaces.aps.RT
import app.aaps.core.interfaces.insulin.Insulin
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.shared.tests.TestBaseWithProfile
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import app.aaps.pump.combowatch.protocol.RegulationSnapshot
import org.mockito.Mock
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** The snapshot is the loop run's own numbers, taken once per run and never recomputed. */
class RegulationSnapshotBuilderTest : TestBaseWithProfile() {

    @Mock lateinit var loop: Loop
    @Mock lateinit var pumpSync: PumpSync
    @Mock lateinit var insulin: Insulin
    @Mock lateinit var request: APSResult
    @Mock lateinit var pumpProfile: Profile
    @Mock lateinit var persistence: app.aaps.core.interfaces.db.PersistenceLayer

    private lateinit var builder: RegulationSnapshotBuilder
    private val runAt = 1_800_000_000_000L
    private val pump = "PUMP_41056642"

    @BeforeEach
    fun prepare() {
        whenever(activePlugin.activeInsulin).thenReturn(insulin)
        // An insulin that is gone, linearly, after five hours.
        doAnswer { invocation ->
            val minutes = invocation.getArgument<Long>(1) / 60_000.0
            Iob(iobContrib = (1.0 - minutes / 300.0).coerceIn(0.0, 1.0))
        }.whenever(insulin).iobCalcForTreatment(any(), any(), any())

        whenever(pumpProfile.dia).thenReturn(5.0)
        whenever(pumpProfile.getBasal(any())).thenReturn(1.2)
        noTemporaryBasal()

        val lastRun = Loop.LastRun().also { it.request = request }
        whenever(loop.lastRun).thenReturn(lastRun)
        whenever(request.oapsProfileAimi).thenReturn(null)
        whenever(request.oapsProfileAutoIsf).thenReturn(null)
        loopRan(runAt)
        whenever(request.targetBG).thenReturn(117.0)
        whenever(request.mealData).thenReturn(MealData().also { it.mealCOB = 12.0 })

        whenever(persistence.getTherapyEventDataFromTime(any(), any(), any())).thenReturn(emptyList())
        // The trial rules live in preferences; a context without any gives a snapshot without them, as an older phone would.
        builder = RegulationSnapshotBuilder({ loop }, { activePlugin }, { iobCobCalculator }, { persistence }, pumpSync, aapsLogger, org.mockito.kotlin.mock())
    }

    private fun exercise(start: Long, note: String, valid: Boolean = true) =
        app.aaps.core.data.model.TE(timestamp = start, type = app.aaps.core.data.model.TE.Type.EXERCISE, duration = 50 * 60_000L, note = note, isValid = valid,
                                    glucoseUnit = app.aaps.core.data.model.GlucoseUnit.MGDL)

    @Test
    fun `the walks and sport sessions on record ride in the snapshot, over and invalid ones do not`() {
        val now = runAt + 10 * 60_000L
        whenever(persistence.getTherapyEventDataFromTime(any(), any(), any())).thenReturn(
            listOf(
                exercise(now - 30 * 60_000L, "AIMI_ACTIVITY_V2 mode=SPORT effect=30 startOffset=0 duration=50 tail=120 requiredCarbs=0 carbType=fast"),
                exercise(now - 10 * 60 * 60_000L, "AIMI_ACTIVITY_V2 mode=WALK effect=20 startOffset=0 duration=30 tail=0 requiredCarbs=0 carbType=fast"),
                exercise(now + 60 * 60_000L, "AIMI_ACTIVITY_V2 mode=WALK effect=20 startOffset=60 duration=30 tail=0 requiredCarbs=0 carbType=fast", valid = false),
                exercise(now - 60 * 60_000L, "a plain exercise note without the algorithm's tokens")
            )
        )

        val snapshot = builder.current(pump, now)!!

        assertEquals(1, snapshot.activities.size)
        val sport = snapshot.activities.single()
        assertEquals("SPORT", sport.mode)
        assertEquals(50, sport.durationMinutes)
        assertEquals(120, sport.tailMinutes)
        assertEquals(now - 30 * 60_000L, sport.startEpochMs)
        // And it survives the trip through the lease message.
        assertEquals(snapshot.activities, RegulationSnapshot.fromJson(snapshot.toJson()).activities)
    }

    private fun loopRan(at: Long, sensitivity: Double? = 48.0, carbRatio: Double? = 9.0) {
        whenever(request.iobData).thenReturn(Array(48) { IobTotal(time = at + it * 300_000L, iob = 2.0 - it * 0.04, activity = 0.01 - it * 0.0002) })
        whenever(request.rawData()).thenReturn(
            RT(runningDynamicIsf = true, variable_sens = sensitivity, targetBG = 117.0, hypoThreshold = 72.0, predBGs = Predictions(AIMI_FINAL = listOf(120, 118, 115)))
        )
        whenever(request.variableSens).thenReturn(sensitivity)
        // Mocked before it is handed to another stubbing, which must not be interrupted by this one.
        val algorithmProfile = carbRatio?.let { ratio -> mock<app.aaps.core.interfaces.aps.OapsProfile>().also { whenever(it.carb_ratio).thenReturn(ratio) } }
        whenever(request.oapsProfile).thenReturn(algorithmProfile)
    }

    private fun noTemporaryBasal() =
        whenever(pumpSync.expectedPumpState()).thenReturn(PumpSync.PumpState(null, null, null, pumpProfile, pump))

    private fun temporaryBasal(percent: Double, startedAt: Long, minutes: Int) =
        whenever(pumpSync.expectedPumpState()).thenReturn(
            PumpSync.PumpState(
                PumpSync.PumpState.TemporaryBasal(startedAt, minutes * 60_000L, percent, false, PumpSync.TemporaryBasalType.NORMAL, 1L, startedAt, PumpType.ACCU_CHEK_COMBO, pump),
                null, null, pumpProfile, pump
            )
        )

    // ---- the coefficients for every hour of the day (01.12.2026) ------------------------------------------------------

    private fun hourOf(epochMs: Long) = java.util.Calendar.getInstance().apply { timeInMillis = epochMs }.get(java.util.Calendar.HOUR_OF_DAY)

    /** A profile as the owner's: sensitivity the same around the clock, the ratio stronger in the morning, the target lower at night. */
    private fun profileByHour(sensitivity: (Int) -> Double = { 108.0 }) {
        doAnswer { sensitivity(it.getArgument<Int>(0) / 3600) }.whenever(pumpProfile).getIsfMgdlTimeFromMidnight(any())
        doAnswer { if (it.getArgument<Int>(0) / 3600 in 6..10) 9.0 else 10.3 }.whenever(pumpProfile).getIcTimeFromMidnight(any())
        doAnswer { if (it.getArgument<Int>(0) / 3600 < 7) 108.0 else 117.0 }.whenever(pumpProfile).getTargetLowMgdlTimeFromMidnight(any())
        doAnswer { if (it.getArgument<Int>(0) / 3600 < 7) 108.0 else 117.0 }.whenever(pumpProfile).getTargetHighMgdlTimeFromMidnight(any())
    }

    private fun algorithm(averageSensitivity: Double?, teacherAt: (Int) -> Double? = { null }): app.aaps.core.interfaces.aps.APS {
        val aps = mock<app.aaps.core.interfaces.aps.APS>()
        whenever(aps.getAverageIsfMgdl(any(), any())).thenReturn(averageSensitivity)
        whenever(aps.supportsDynamicIc()).thenReturn(true)
        doAnswer { teacherAt(hourOf(it.getArgument<Long>(0))) }.whenever(aps).getIc(any<Long>(), any())
        whenever(activePlugin.activeAPS).thenReturn(aps)
        return aps
    }

    @Test
    fun `the snapshot carries the coefficients for every hour of the day`() {
        // 30.11.2026: fourteen hours without the phone, and from the fifth the watch had only the evening run's numbers.
        profileByHour()
        algorithm(averageSensitivity = 52.0, teacherAt = { hour -> if (hour in 6..10) 6.3 else null })

        val snapshot = builder.current(pump, nowEpochMs = runAt + 5_000)!!
        val day = snapshot.schedule!!

        assertThat(day.isWellFormed).isTrue()
        // The sensitivity is what the phone's wizard corrects by; the profile's is the same in every hour, so it is too.
        assertThat(day.sensitivityMgdlPerU.toSet()).containsExactly(52.0)
        assertThat(snapshot.foodSensitivityMgdlPerU).isEqualTo(52.0)
        // The ratio is the meal teacher's where it has a lesson and the profile's where it has none.
        assertThat(day.carbRatioGPerU[8]).isEqualTo(6.3)
        assertThat(day.carbRatioGPerU[3]).isEqualTo(10.3)
        assertThat(day.carbRatioGPerU[20]).isEqualTo(10.3)
        // The target is the profile's.
        assertThat(day.targetMgdl[3]).isEqualTo(108.0)
        assertThat(day.targetMgdl[12]).isEqualTo(117.0)
        // The run's own numbers are untouched beside it.
        assertThat(snapshot.sensitivityMgdlPerU).isEqualTo(48.0)
        assertThat(snapshot.carbRatioGPerU).isEqualTo(9.0)
        // And it survives the trip through the lease message.
        assertThat(RegulationSnapshot.fromJson(snapshot.toJson()).schedule).isEqualTo(day)
    }

    @Test
    fun `the sensitivity keeps the wizard's level and follows the profile's hours in proportion`() {
        // A profile twice as sensitive in the small hours.
        profileByHour(sensitivity = { hour -> if (hour < 6) 216.0 else 108.0 })
        algorithm(averageSensitivity = 52.0)

        val day = builder.current(pump, nowEpochMs = runAt + 5_000)!!.schedule!!

        assertThat(day.sensitivityMgdlPerU[hourOf(runAt)]).isWithin(1e-9).of(52.0)
        assertThat(day.sensitivityMgdlPerU[2] / day.sensitivityMgdlPerU[12]).isWithin(1e-9).of(2.0)
    }

    @Test
    fun `without an average the run's own sensitivity is the level, and without a teacher the profile's ratio stands`() {
        profileByHour()
        algorithm(averageSensitivity = null)

        val day = builder.current(pump, nowEpochMs = runAt + 5_000)!!.schedule!!

        assertThat(day.sensitivityMgdlPerU.toSet()).containsExactly(48.0)
        assertThat(day.carbRatioGPerU[8]).isEqualTo(9.0)
        assertThat(day.carbRatioGPerU[14]).isEqualTo(10.3)
    }

    @Test
    fun `a profile that gives no numbers gives no schedule, and the snapshot goes without one`() {
        // The profile of this test answers nothing: the watch then forecasts for four hours, as before.
        val bare = builder.current(pump, nowEpochMs = runAt + 5_000)!!
        assertThat(bare.schedule).isNull()
        assertThat(bare.sensitivityMgdlPerU).isEqualTo(48.0)
    }

    @Test
    fun `a ratio that is no ratio in one hour leaves the watch without a schedule rather than with half of one`() {
        profileByHour()
        doAnswer { if (it.getArgument<Int>(0) / 3600 == 15) 0.0 else 10.3 }.whenever(pumpProfile).getIcTimeFromMidnight(any())
        algorithm(averageSensitivity = 52.0)
        val snapshot = builder.current(pump, nowEpochMs = runAt + 5_000)!!
        assertThat(snapshot.schedule).isNull()
        assertThat(snapshot.isWellFormed).isTrue()
    }

    @Test
    fun `the snapshot carries the loop run's own numbers`() {
        val snapshot = builder.current(pump, nowEpochMs = runAt + 5_000)!!
        assertThat(snapshot.madeAtEpochMs).isEqualTo(runAt)
        assertThat(snapshot.pumpSerial).isEqualTo(pump)
        assertThat(snapshot.sensitivityMgdlPerU).isEqualTo(48.0)
        assertThat(snapshot.carbRatioGPerU).isEqualTo(9.0)
        assertThat(snapshot.targetMgdl).isEqualTo(117.0)
        assertThat(snapshot.hypoThresholdMgdl).isEqualTo(72.0)
        assertThat(snapshot.cobG).isEqualTo(12.0)
        assertThat(snapshot.iobU).isEqualTo(2.0)
        assertThat(snapshot.insulinActivity).hasSize(48)
        assertThat(snapshot.insulinActivity.first()).isEqualTo(0.01)
        assertThat(snapshot.phoneForecast).containsExactly(120, 118, 115).inOrder()
        assertThat(snapshot.assumedTbr).isNull()
    }

    @Test
    fun `carbohydrates entered after the run are in the snapshot that precedes their bolus`() {
        // The run saw 12 g. Fifty more were entered a minute ago; the overview's figure has them.
        whenever(iobCobCalculator.getCobInfo(any())).thenReturn(CobInfo(runAt, 61.0, 0.0))
        assertThat(builder.current(pump, nowEpochMs = runAt + 120_000)!!.cobG).isEqualTo(61.0)

        // It only ever adds to what the run saw: absorption since the run is the watch's to work out.
        whenever(iobCobCalculator.getCobInfo(any())).thenReturn(CobInfo(runAt, 9.0, 0.0))
        assertThat(builder.current(pump, nowEpochMs = runAt + 180_000)!!.cobG).isEqualTo(12.0)
    }

    private fun carbs(at: Long, grams: Double, fromWatch: Boolean = true, valid: Boolean = true) = app.aaps.core.data.model.CA(
        timestamp = at, duration = 0, amount = grams, isValid = valid,
        ids = if (fromWatch) app.aaps.core.data.model.IDs(pumpType = PumpType.ACCU_CHEK_COMBO, pumpSerial = pump) else app.aaps.core.data.model.IDs()
    )

    private fun carbsOnFile(vararg records: app.aaps.core.data.model.CA) =
        whenever(persistence.getCarbsFromTimeIncludingInvalid(any(), any())).thenReturn(io.reactivex.rxjava3.core.Single.just(records.toList()))

    @Test
    fun `the watch's carbohydrates on file are named beside the figure that counts them`() {
        // 09.12.2026: 8 g entered on the watch at 08:07:21 were in the figure sent at 08:07:30, under the stamp of
        // the run of 08:06:06 - and the watch, going by the times, counted them again.
        val now = runAt + 84_000L
        val fromWatch = runAt + 75_000L
        carbsOnFile(
            carbs(runAt - 3 * 60 * 60_000L, 20.0),                       // from the watch, hours ago
            carbs(runAt - 30 * 60_000L, 30.0, fromWatch = false),         // entered in the phone's wizard: not the watch's
            carbs(runAt + 20_000L, 5.0, valid = false),                   // from the watch, deleted here since
            carbs(fromWatch, 8.0),
            carbs(now + 30_000L, 6.0)                                     // stamped ahead of this phone's clock: not counted yet
        )
        whenever(iobCobCalculator.getCobInfo(any())).thenReturn(CobInfo(runAt, 20.0, 0.0))

        val snapshot = builder.current(pump, nowEpochMs = now)!!

        assertThat(snapshot.cobG).isEqualTo(20.0)
        assertThat(snapshot.madeAtEpochMs).isEqualTo(runAt)
        assertThat(snapshot.watchCarbsOnFile).containsExactly(runAt - 3 * 60 * 60_000L, runAt + 20_000L, fromWatch).inOrder()
        // And it survives the trip through the lease message.
        assertThat(RegulationSnapshot.fromJson(snapshot.toJson()).watchCarbsOnFile).isEqualTo(snapshot.watchCarbsOnFile)
    }

    @Test
    fun `what was eaten in the last hours is named, each entry with its kind`() {
        // 12.12.2026: the watch, alone, carried the phone's 22 g on as a meal just eaten; the entries were hours old.
        val now = runAt + 60_000L
        fun eaten(at: Long, grams: Double, note: String?, valid: Boolean = true) =
            app.aaps.core.data.model.CA(timestamp = at, duration = 0, amount = grams, isValid = valid, notes = note)
        whenever(persistence.getCarbsFromTimeToTimeExpanded(any(), any(), any())).thenReturn(
            listOf(
                eaten(now - 121 * 60_000L, 19.0, "С часов: fast"),
                eaten(now - 185 * 60_000L, 30.0, "С часов AIMI_CARB_TYPE type=balanced AIMI_COB_HANDLED grams=30"),
                eaten(now - 164 * 60_000L, 8.0, null),
                eaten(now - 30 * 60_000L, 10.0, "удалено", valid = false),
                eaten(now - 20 * 60_000L, 0.0, null)
            )
        )
        whenever(iobCobCalculator.getCobInfo(any())).thenReturn(CobInfo(runAt, 22.0, 0.0))

        val snapshot = builder.current(pump, nowEpochMs = now)!!

        assertThat(snapshot.carbsEaten).containsExactly(
            RegulationSnapshot.CarbsEaten(now - 185 * 60_000L, 30.0, "balanced"),
            RegulationSnapshot.CarbsEaten(now - 164 * 60_000L, 8.0, null),
            RegulationSnapshot.CarbsEaten(now - 121 * 60_000L, 19.0, "fast")
        ).inOrder()
        assertThat(snapshot.lastCarbsAtEpochMs).isEqualTo(now - 121 * 60_000L)
        assertThat(RegulationSnapshot.fromJson(snapshot.toJson()).carbsEaten).isEqualTo(snapshot.carbsEaten)
    }

    @Test
    fun `entries that cannot be read are not named, and the snapshot still goes out`() {
        whenever(persistence.getCarbsFromTimeToTimeExpanded(any(), any(), any())).thenThrow(IllegalStateException("database busy"))
        whenever(iobCobCalculator.getCobInfo(any())).thenReturn(CobInfo(runAt, 8.0, 0.0))
        val snapshot = builder.current(pump, nowEpochMs = runAt + 84_000L)!!
        assertThat(snapshot.carbsEaten).isNull()
        assertThat(snapshot.lastCarbsAtEpochMs).isNull()
    }

    @Test
    fun `with none of the watch's carbohydrates on file the snapshot says so`() {
        carbsOnFile(carbs(runAt - 30 * 60_000L, 30.0, fromWatch = false))
        whenever(iobCobCalculator.getCobInfo(any())).thenReturn(CobInfo(runAt, 0.0, 0.0))
        assertThat(builder.current(pump, nowEpochMs = runAt + 60_000L)!!.watchCarbsOnFile).isEmpty()
    }

    @Test
    fun `without a figure for now nothing is named - the run's own figure does not hold an entry made since`() {
        carbsOnFile(carbs(runAt + 75_000L, 8.0))
        whenever(iobCobCalculator.getCobInfo(any())).thenReturn(CobInfo(runAt, null, 0.0))
        assertThat(builder.current(pump, nowEpochMs = runAt + 84_000L)!!.watchCarbsOnFile).isNull()
        whenever(iobCobCalculator.getCobInfo(any())).thenThrow(IllegalStateException("not calculated yet"))
        assertThat(builder.current(pump, nowEpochMs = runAt + 84_000L)!!.watchCarbsOnFile).isNull()
    }

    @Test
    fun `records that cannot be read name nothing, and the snapshot still goes out`() {
        whenever(persistence.getCarbsFromTimeIncludingInvalid(any(), any())).thenThrow(IllegalStateException("database busy"))
        whenever(iobCobCalculator.getCobInfo(any())).thenReturn(CobInfo(runAt, 8.0, 0.0))
        val snapshot = builder.current(pump, nowEpochMs = runAt + 84_000L)!!
        assertThat(snapshot.watchCarbsOnFile).isNull()
        assertThat(snapshot.cobG).isEqualTo(12.0)
    }

    @Test
    fun `without a figure for carbohydrates now the run's own stands`() {
        whenever(iobCobCalculator.getCobInfo(any())).thenReturn(CobInfo(runAt, null, 0.0))
        assertThat(builder.current(pump)!!.cobG).isEqualTo(12.0)
        whenever(iobCobCalculator.getCobInfo(any())).thenThrow(IllegalStateException("not calculated yet"))
        assertThat(builder.current(pump)!!.cobG).isEqualTo(12.0)
    }

    @Test
    fun `a run with a number that is not a number gives no snapshot`() {
        whenever(request.iobData).thenReturn(Array(48) { IobTotal(time = runAt + it * 300_000L, iob = 2.0, activity = if (it == 7) Double.NaN else 0.01) })
        assertThat(builder.current(pump)).isNull()
    }

    @Test
    fun `the insulin's curve is read off the phone's insulin for eight hours`() {
        val curve = builder.current(pump)!!.insulinRemaining
        assertThat(curve).hasSize(193)
        assertThat(curve.first()).isEqualTo(1.0)
        // 150 minutes into a five-hour straight line.
        assertThat(curve[60]).isWithin(1e-9).of(0.5)
        assertThat(curve.last()).isEqualTo(0.0)
        assertThat(curve.zipWithNext().all { (earlier, later) -> later <= earlier }).isTrue()
    }

    @Test
    fun `the permission runs a day from the last renewal, not from the loop run`() {
        val first = builder.current(pump, nowEpochMs = runAt + 5_000)!!
        val later = builder.current(pump, nowEpochMs = runAt + 200_000)!!
        assertThat(first.validUntilEpochMs).isEqualTo(runAt + 5_000 + RegulationSnapshotBuilder.VALID_FOR_MS)
        assertThat(later.validUntilEpochMs).isEqualTo(runAt + 200_000 + RegulationSnapshotBuilder.VALID_FOR_MS)
        assertThat(later.madeAtEpochMs).isEqualTo(first.madeAtEpochMs)
    }

    @Test
    fun `the temporary basal the run saw is kept, even after the run's own command has replaced it`() {
        // 0 % was running when the loop ran, with twenty minutes left.
        temporaryBasal(percent = 0.0, startedAt = runAt - 600_000, minutes = 30)
        val atDispatch = builder.current(pump, nowEpochMs = runAt + 2_000)!!
        assertThat(atDispatch.assumedTbr!!.rateUph).isEqualTo(0.0)
        assertThat(atDispatch.assumedTbr!!.endsAtEpochMs).isEqualTo(runAt + 1_200_000)

        // The command went through; the records now show the new one. The insulin curve of this
        // run was still computed with the old one, and the snapshot goes on saying so.
        temporaryBasal(percent = 150.0, startedAt = runAt + 40_000, minutes = 30)
        val atRenewal = builder.current(pump, nowEpochMs = runAt + 180_000)!!
        assertThat(atRenewal.assumedTbr!!.rateUph).isEqualTo(0.0)
        assertThat(atRenewal.assumedTbr!!.endsAtEpochMs).isEqualTo(runAt + 1_200_000)
    }

    @Test
    fun `a percentage is turned into the rate it meant at the time of the run`() {
        temporaryBasal(percent = 150.0, startedAt = runAt - 60_000, minutes = 30)
        assertThat(builder.current(pump)!!.assumedTbr!!.rateUph).isWithin(1e-9).of(1.8)
    }

    @Test
    fun `a temporary basal that had already ended by the run is not carried`() {
        temporaryBasal(percent = 0.0, startedAt = runAt - 3_600_000, minutes = 30)
        assertThat(builder.current(pump)!!.assumedTbr).isNull()
    }

    @Test
    fun `a new loop run makes a new snapshot`() {
        builder.current(pump)
        loopRan(runAt + 300_000, sensitivity = 60.0)
        val next = builder.current(pump)!!
        assertThat(next.madeAtEpochMs).isEqualTo(runAt + 300_000)
        assertThat(next.sensitivityMgdlPerU).isEqualTo(60.0)
    }

    @Test
    fun `before the loop has run there is nothing to send`() {
        whenever(loop.lastRun).thenReturn(null)
        assertThat(builder.current(pump)).isNull()
    }

    @Test
    fun `a run without a usable sensitivity or carbohydrate ratio is not sent as if it had one`() {
        loopRan(runAt, sensitivity = null)
        assertThat(builder.current(pump)).isNull()
        loopRan(runAt, carbRatio = null)
        assertThat(builder.current(pump)).isNull()
    }

    @Test
    fun `a snapshot made for one pump is not handed out for another`() {
        builder.current(pump)
        whenever(loop.lastRun).thenReturn(null)
        assertThat(builder.current(pump)).isNotNull()
        assertThat(builder.current("PUMP_10392647")).isNull()
    }
}
