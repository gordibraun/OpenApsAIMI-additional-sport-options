package app.aaps.combobench.controller

import app.aaps.combobench.JsonFiles
import app.aaps.pump.combowatch.executor.AutonomyPolicy
import app.aaps.pump.combowatch.executor.ComboExecutor
import app.aaps.pump.combowatch.executor.CommandGate
import app.aaps.pump.combowatch.executor.PumpSession
import app.aaps.pump.combowatch.executor.SimpleCommandJournal
import app.aaps.pump.combowatch.executor.UncountedBolus
import app.aaps.pump.combowatch.protocol.BolusKind
import app.aaps.pump.combowatch.protocol.BolusReceipt
import app.aaps.pump.combowatch.protocol.ComboCommand
import app.aaps.pump.combowatch.protocol.CommandKind
import app.aaps.pump.combowatch.protocol.ControlLease
import app.aaps.pump.combowatch.protocol.Outcome
import app.aaps.pump.combowatch.protocol.PumpEvent
import app.aaps.pump.combowatch.protocol.RegulationSnapshot
import app.aaps.pump.combowatch.regulation.GlucoseReading
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The whole of the watch's own path, from a sensor reading to the pump, with the real executor,
 * gate and journal and a pump that only records what it is told.
 */
class AutonomyRunnerTest {

    private class MemoryFiles : JsonFiles {
        val content = HashMap<String, String>()
        override fun exists(name: String) = content.containsKey(name)
        override fun read(name: String) = JSONObject(content.getValue(name))
        override fun write(name: String, value: JSONObject) { content[name] = value.toString() }
    }

    private var now = 1_800_000_000_000L
    private val pump = "PUMP_41056642"
    private val store = AutonomyStore(MemoryFiles()) { now }
    private val sent = mutableListOf<ComboCommand>()
    private val notes = mutableListOf<String>()
    private val carbs = mutableListOf<Int>()
    private val carbsWhy = mutableListOf<String>()
    private var phoneLease: ControlLease? = null
    private var phoneHeard = 0L
    private var held: String? = pump
    private var pumpAnswers: (ComboCommand) -> PumpSession.SessionResult = { PumpSession.SessionResult.Done(null) }
    private var benchUsesThePump = false

    private lateinit var runner: AutonomyRunner

    /** A pump that does what it is told and reports it the way the driver does. */
    private val session = object : PumpSession {
        override fun run(command: ComboCommand): PumpSession.SessionResult {
            sent += command
            val answer = pumpAnswers(command)
            if (answer is PumpSession.SessionResult.Done && command.kind == CommandKind.SET_TBR) {
                store.onPumpEvent(PumpEvent(0, PumpEvent.Type.TBR_ENDED, now), runner.ownCommandInFlight)
                store.onPumpEvent(
                    PumpEvent(0, PumpEvent.Type.TBR_STARTED, now, tbrPercentage = command.percentage, tbrDurationMinutes = command.durationMinutes),
                    runner.ownCommandInFlight
                )
            }
            return answer
        }
    }
    private val executor = ComboExecutor(CommandGate({ now }, heldPump = { held }), SimpleCommandJournal(), session) { now }

    init {
        runner = AutonomyRunner(
            store = store, executor = executor,
            phoneLease = { phoneLease }, phoneLastHeardEpochMs = { phoneHeard }, heldPump = { held },
            pumpBasalUph = { List(24) { 1.2 } },
            note = { text, _ -> notes += text }, askForCarbs = { grams, why -> carbs += grams; carbsWhy += why },
            pumpInOtherUse = { benchUsesThePump },
            hourOfDay = { 12 }, nowEpochMs = { now }
        )
    }

    private fun minutes(n: Int) = n * 60_000L

    /** The phone was in charge and has been silent for [silentMinutes]. */
    private fun phoneLeft(silentMinutes: Int = 12) {
        phoneHeard = now - minutes(silentMinutes)
        phoneLease = ControlLease(5L, phoneHeard, phoneHeard + minutes(10), pump, true)
        store.saveSnapshot(
            RegulationSnapshot(
                madeAtEpochMs = phoneHeard, pumpSerial = pump, validUntilEpochMs = phoneHeard + minutes(24 * 60),
                targetMgdl = 117.0, hypoThresholdMgdl = 70.0, sensitivityMgdlPerU = 50.0, carbRatioGPerU = 10.0,
                cobG = 0.0, iobU = 0.0, insulinActivity = List(48) { 0.0 },
                insulinRemaining = List(193) { (1.0 - it * 2.5 / 300.0).coerceIn(0.0, 1.0) }
            )
        )
    }

    private fun glucose(last: Double, per5: Double) {
        for (step in 8 downTo 0) store.addReading(GlucoseReading(now - minutes(step * 5), last - per5 * step))
    }

    // ---- what the face draws while the watch is alone -------------------------------------------------------------

    @Test fun carbohydratesEnteredOnTheWatchAreInWhatTheFaceDrawsWhileItIsAlone() {
        // 06.12.2026 14:56-17:13: six meals entered on the watch with the phone away, and no carbohydrates on the face.
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        store.addCarbs(app.aaps.pump.combowatch.regulation.CarbsRecord(now - minutes(2), 12))
        glucose(125.0, 0.0)
        assertNotNull(runner.onReading())
        val face = store.faceForecast()!!
        assertEquals(now, face.getLong("at"))
        assertTrue("carbs on board ${face.optDouble("cobG")}", face.getDouble("cobG") > 10.0 && face.getDouble("cobG") <= 12.0)
        assertTrue(face.getDouble("iobU").isFinite())
    }

    // ---- the watch's own micro-dose and a bolus on the pump it had not counted (29.11.2026) ----------------------

    @Test fun aMicroDoseOfTheWatchsOwnIsRecordedAsTheLoopsAndNotAsTheOwners() {
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(170.0, 6.0)
        pumpAnswers = { command ->
            if (command.kind == CommandKind.DELIVER_BOLUS) {
                val tenths = command.bolusTenthsIU!!
                // The driver tells of the bolus as it reads the pump's record of it.
                store.onPumpEvent(PumpEvent(0, PumpEvent.Type.BOLUS_INFUSED, now, bolusId = 7, bolusTenthsIU = tenths, bolusKind = command.bolusKind), runner.ownCommandInFlight)
                PumpSession.SessionResult.Done(null, bolus = BolusReceipt(7, now, tenths))
            } else PumpSession.SessionResult.Done(null)
        }

        val entry = runner.onReading()!!
        assertEquals("CORRECTION", entry.getString("rule"))
        assertTrue(entry.getBoolean("smbDone"))
        val bolus = sent.single { it.kind == CommandKind.DELIVER_BOLUS }
        assertEquals(BolusKind.SMB, bolus.bolusKind)
        assertTrue(store.delivery().boluses.single().smb)
        assertNull(store.delivery().ownersLastBolusAt(now))
        assertEquals(1, store.smbs().size)
    }

    @Test fun aMicroDoseHeldBackForABolusOnThePumpIsSaidAndTheReadingIsLookedAtAgainWithThatBolusCounted() {
        // 21.11.2026 15:48: the watch's 0.3 U went in two and a half minutes after the owner's 2.0 U on the pump's buttons,
        // and half a minute later the watch, by then knowing of the 2.0 U, stopped basal on a forecast of 45.
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(170.0, 6.0)
        val onThePump = BolusReceipt(972700, now - 150_000L, 20)
        pumpAnswers = { command ->
            if (command.kind == CommandKind.DELIVER_BOLUS) {
                // The connection's reading of the pump's history shows the owner's bolus: the driver tells of it, and the
                // micro-dose is not given.
                store.onPumpEvent(
                    PumpEvent(0, PumpEvent.Type.BOLUS_INFUSED, onThePump.timestampEpochMs, bolusId = onThePump.bolusId, bolusTenthsIU = onThePump.tenthsIU, bolusKind = BolusKind.NORMAL),
                    runner.ownCommandInFlight
                )
                PumpSession.SessionResult.Failed(UncountedBolus.withhold(command.bolusKind, listOf(onThePump))!!)
            } else PumpSession.SessionResult.Done(null)
        }

        val entry = runner.onReading()!!

        // Asked for once and not given; nothing is added afterwards either.
        assertEquals(1, sent.count { it.kind == CommandKind.DELIVER_BOLUS })
        assertTrue(sent.none { it.kind == CommandKind.SET_TBR && (it.percentage ?: 100) > 100 })
        assertTrue(store.smbs().isEmpty())
        assertTrue(notes.toString(), notes.any { it.startsWith("Часы без телефона: микродоза не подана: на помпе в ") && it.contains("2,0 ЕД") })
        // The first decision is written down as it was, marked; the second one is made with the 2.0 U on board.
        val journal = store.journal()
        assertEquals(2, journal.size)
        assertEquals("CORRECTION", journal[0].getString("rule"))
        assertEquals("WITHHELD", journal[0].getString("action"))
        assertFalse(journal[0].getBoolean("smbDone"))
        assertTrue(entry.getString("rule") != "CORRECTION")
        assertEquals(0.0, entry.getDouble("smb"), 0.0)
        assertFalse(store.delivery().boluses.single().smb)
    }

    @Test fun aMealDoseHeldBackForABolusOnThePumpIsWorkedOutAgainWithThatBolusOnBoard() {
        // 12.12.2026 13:00: 3.3 U for 6 g worked out on the watch went in on top of 1.8 U from the pump's buttons at
        // 12:40, which the watch had not read: it had not been in touch with the pump since 12:33.
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(169.0, 0.0)
        val first = runner.adviseBolus(6, 70)
        assertTrue(first.tenthsIU > 10)
        // Given before the phone's last figure was made; the watch learns of it only at the connection for the dose.
        val onThePump = BolusReceipt(973001, now - minutes(20), 18)
        pumpAnswers = { command ->
            if (command.kind == CommandKind.DELIVER_BOLUS) {
                store.onPumpEvent(
                    PumpEvent(0, PumpEvent.Type.BOLUS_INFUSED, onThePump.timestampEpochMs, bolusId = onThePump.bolusId, bolusTenthsIU = onThePump.tenthsIU, bolusKind = BolusKind.NORMAL),
                    runner.ownCommandInFlight
                )
                PumpSession.SessionResult.Failed(UncountedBolus.withhold(command.bolusKind, listOf(onThePump), calculated = command.calculated == true)!!)
            } else PumpSession.SessionResult.Done(null)
        }

        val result = runner.deliverOwnerBolus(first.tenthsIU, 70, calculated = true)!!

        assertEquals(Outcome.FAILED, result.outcome)
        assertTrue(result.reason, result.reason!!.startsWith(UncountedBolus.DOSE_PREFIX))
        assertEquals(true, sent.last { it.kind == CommandKind.DELIVER_BOLUS }.calculated)
        // Worked out again, the 1.8 U is on board (as far as the watch's four hours of forecast reach): little more
        // is needed for 6 g at 169.
        val again = runner.adviseBolus(6, 70)
        assertTrue("${again.iobU} after ${first.iobU}", again.iobU > first.iobU + 1.0)
        assertTrue("${again.tenthsIU} after ${first.tenthsIU}", again.tenthsIU <= first.tenthsIU / 4)
    }

    @Test fun aDoseTheOwnerTypedInGoesWithoutTheMark() {
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        pumpAnswers = { command -> PumpSession.SessionResult.Done(null, bolus = BolusReceipt(7, now, command.bolusTenthsIU!!)) }
        assertEquals(Outcome.DONE, runner.deliverOwnerBolus(10, 70)!!.outcome)
        assertNull(sent.last { it.kind == CommandKind.DELIVER_BOLUS }.calculated)
    }

    @Test fun whileThePhoneIsInChargeNothingIsComputedAtAll() {
        phoneLeft(silentMinutes = 3)
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(150.0, -8.0)
        assertFalse(runner.wantsToRun())
        assertNull(runner.onReading())
        assertTrue(store.journal().isEmpty())
        assertTrue(sent.isEmpty())
    }

    @Test fun switchedOffTheWatchDoesNothingEvenAlone() {
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.OFF)
        glucose(150.0, -8.0)
        assertFalse(runner.wantsToRun())
        assertNull(runner.onReading())
        assertTrue(sent.isEmpty())
    }

    @Test fun observingItWritesDownWhatItWouldDoAndLeavesThePumpAlone() {
        phoneLeft()
        glucose(150.0, -8.0)
        assertEquals(AutonomyPolicy.Mode.OBSERVE, store.mode())
        assertTrue(runner.wantsToRun())

        val entry = runner.onReading()!!
        assertEquals("FAST_FALL", entry.getString("rule"))
        assertEquals("TBR 0 % 30 min", entry.getString("action"))
        assertFalse(entry.getBoolean("done"))
        assertTrue(sent.isEmpty())
        assertEquals(1, store.journal().size)
        assertEquals(1, notes.size)
        assertTrue(notes.single().contains("наблюдение"))

        // Five minutes later the same finding is journalled again but not sent to the phone again.
        now += minutes(5)
        store.addReading(GlucoseReading(now, 142.0))
        runner.onReading()
        assertEquals(2, store.journal().size)
        assertEquals(1, notes.size)
    }

    @Test fun workingItStopsBasalThroughTheSameExecutorAsAPhoneCommand() {
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(150.0, -8.0)

        val entry = runner.onReading()!!
        assertTrue(entry.getBoolean("done"))
        val command = sent.single()
        assertEquals(CommandKind.SET_TBR, command.kind)
        assertEquals(0, command.percentage)
        assertEquals(30, command.durationMinutes)
        assertNull(command.bolusTenthsIU)
        // The pump's record now shows the stop as the watch's own.
        assertEquals(0, store.delivery().percentAt(now + 1_000))
        assertTrue(store.delivery().tbrAt(now + 1_000)!!.byWatch)
        assertTrue(notes.single().startsWith("Часы без телефона: "))
        assertFalse(notes.single().contains("наблюдение"))

        // Next reading, still falling: the stop runs, nothing more is sent.
        now += minutes(5)
        store.addReading(GlucoseReading(now, 142.0))
        assertEquals("LEAVE", runner.onReading()!!.getString("action"))
        assertEquals(1, sent.size)
    }

    @Test fun aCommandThePumpDidNotTakeIsSaidSo() {
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(150.0, -8.0)
        pumpAnswers = { PumpSession.SessionResult.Failed("pump not reached: out of range") }

        val entry = runner.onReading()!!
        assertFalse(entry.getBoolean("done"))
        assertEquals("FAILED", entry.getString("outcome"))
        assertTrue(notes.single().contains("не выполнено"))
        assertEquals(100, store.delivery().percentAt(now + 1_000))
    }

    @Test fun anUnclearEndingStopsTheWatchUntilThePumpHasBeenReadBack() {
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(150.0, -8.0)
        pumpAnswers = { PumpSession.SessionResult.Unknown("link lost") }
        runner.onReading()
        assertEquals(1, sent.size)

        // The same executor rule that binds the phone binds the watch: nothing on top of an unknown.
        now += minutes(5)
        store.addReading(GlucoseReading(now, 142.0))
        assertFalse(runner.wantsToRun())
        assertNull(runner.onReading())
        assertEquals(1, sent.size)
    }

    @Test fun aloneWithAnUnclearEndingTheWatchAsksForThePumpToBeReadBack() {
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(150.0, -8.0)
        assertFalse(runner.needsSettling())
        pumpAnswers = { PumpSession.SessionResult.Unknown("link lost") }
        runner.onReading()

        // Not free to decide, but the one thing that would free it is the watch's to do.
        assertFalse(runner.wantsToRun())
        assertTrue(runner.needsSettling())

        // With the phone back it is the phone's business again.
        phoneHeard = now
        assertFalse(runner.needsSettling())
    }

    @Test fun whileTheBenchScreensUseThePumpTheWatchKeepsOut() {
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(150.0, -8.0)
        benchUsesThePump = true
        assertFalse(runner.wantsToRun())
        assertNull(runner.onReading())
        assertTrue(sent.isEmpty())

        benchUsesThePump = false
        assertTrue(runner.onReading()!!.getBoolean("done"))
    }

    @Test fun aPumpOutOfReachIsReportedOnceNotAtEveryReading() {
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(150.0, -8.0)
        pumpAnswers = { PumpSession.SessionResult.Failed("pump not reached: out of range") }
        runner.onReading()
        for (step in 1..3) {
            now += minutes(5)
            store.addReading(GlucoseReading(now, 150.0 - 8.0 * step))
            runner.onReading()
        }
        // Tried at every reading, said once.
        assertEquals(4, sent.size)
        assertEquals(1, notes.size)

        // Back in reach: done, and said.
        pumpAnswers = { PumpSession.SessionResult.Done(null) }
        now += minutes(5)
        store.addReading(GlucoseReading(now, 118.0))
        assertTrue(runner.onReading()!!.getBoolean("done"))
        assertEquals(2, notes.size)
        assertFalse(notes.last().contains("не выполнено"))
    }

    @Test fun theOwnerCanHaveThePumpReadWhileThePhoneIsInCharge() {
        // «Обновить с помпы» on the watch: a reading and nothing else, whoever leads.
        phoneHeard = now
        phoneLease = ControlLease(6L, now, now + minutes(10), pump, true)
        val result = runner.readPumpForOwner()
        assertEquals(Outcome.DONE, result?.outcome)
        assertEquals(listOf(CommandKind.STATUS), sent.map { it.kind })
        // Not the watch's own doing: what the driver reports during it is the pump's history.
        assertFalse(runner.ownCommandInFlight)
    }

    @Test fun theOwnersReadingOutlastsTheWaitForTheSensor() {
        // The pump is held back for the sensor's window for up to two minutes; the reading must not expire meanwhile.
        val patient = AutonomyRunner(
            store = store, executor = executor,
            phoneLease = { phoneLease }, phoneLastHeardEpochMs = { phoneHeard }, heldPump = { held },
            pumpBasalUph = { List(24) { 1.2 } },
            note = { text, _ -> notes += text }, askForCarbs = { grams, why -> carbs += grams; carbsWhy += why },
            beforePumpSession = { now += minutes(3) },
            hourOfDay = { 12 }, nowEpochMs = { now }
        )
        assertEquals(Outcome.DONE, patient.readPumpForOwner()?.outcome)
        assertEquals(1, sent.size)
    }

    @Test fun withNoPumpPairedThereIsNothingToRead() {
        held = null
        assertNull(runner.readPumpForOwner())
        assertTrue(sent.isEmpty())
    }

    @Test fun asSoonAsThePhoneSpeaksAgainTheWatchStepsBack() {
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(150.0, -8.0)
        assertTrue(runner.wantsToRun())

        phoneHeard = now
        phoneLease = ControlLease(6L, now, now + minutes(10), pump, true)
        assertFalse(runner.wantsToRun())
        assertNull(runner.onReading())
        assertTrue(sent.isEmpty())
    }

    @Test fun aPhoneThatTookControlBackIsNotAPhoneThatIsAway() {
        phoneLeft()
        phoneLease = phoneLease!!.copy(controllerIsWatch = false)
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(150.0, -8.0)
        assertFalse(runner.wantsToRun())
    }

    @Test fun steadyGlucoseIsJournalledAndNothingIsSent() {
        phoneLeft()
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(130.0, 0.0)
        val entry = runner.onReading()!!
        assertEquals("ALL_CLEAR", entry.getString("rule"))
        assertEquals("LEAVE", entry.getString("action"))
        assertTrue(sent.isEmpty())
        assertTrue(notes.isEmpty())
    }

    @Test fun aRehearsalShowsTheDecisionAndTouchesNothingEvenWithThePhoneInCharge() {
        phoneLeft(silentMinutes = 1)
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(150.0, -8.0)
        val entry = runner.onReading(rehearsal = true)
        assertNotNull(entry)
        assertEquals("REHEARSAL", entry!!.getString("mode"))
        assertEquals("the phone is in charge", entry.getString("standing"))
        assertEquals("TBR 0 % 30 min", entry.getString("action"))
        // The watch's forecast is there to be compared with the phone's.
        assertEquals(49, entry.getJSONArray("watchForecast").length())
        assertEquals(150, entry.getJSONArray("watchForecast").getInt(0))
        assertEquals(50.0, entry.getJSONObject("snapshot").getDouble("sensitivity"), 0.0)
        assertTrue(entry.getBoolean("basalProfileKnown"))
        assertTrue(sent.isEmpty())
        assertTrue(notes.isEmpty())
        assertTrue(store.journal().isEmpty())
    }

    @Test fun theWearerIsAskedToEatOnceNotEveryFiveMinutes() {
        phoneLeft()
        // A lot of insulin about to act: no stop of basal can hold the forecast up.
        store.saveSnapshot(store.snapshot()!!.copy(insulinActivity = List(48) { 0.02 }, iobU = 3.0))
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(95.0, 0.0)
        runner.onReading()
        now += minutes(5)
        store.addReading(GlucoseReading(now, 94.0))
        runner.onReading()
        assertEquals(1, carbs.size)
        assertTrue(carbs.single() in 5..40)
        assertFalse(carbsWhy.single().contains("наблюдения"))
    }

    @Test fun whileOnlyObservingTheWearerIsStillAskedToEatAndToldThatBasalWasNotStopped() {
        phoneLeft()
        store.saveSnapshot(store.snapshot()!!.copy(insulinActivity = List(48) { 0.02 }, iobU = 3.0))
        glucose(95.0, 0.0)
        assertEquals(AutonomyPolicy.Mode.OBSERVE, store.mode())
        runner.onReading()
        assertTrue(sent.isEmpty())
        assertEquals(1, carbs.size)
        assertTrue(carbsWhy.single().contains("режиме наблюдения"))
    }

    @Test fun aloneEachDecisionLeavesItsForecastBehindForTheInsulinCheck() {
        phoneLeft()
        glucose(150.0, 0.0)
        assertTrue(store.forecastsMade().isEmpty())
        runner.onReading()
        val made = store.forecastsMade()
        assertEquals(1, made.size)
        assertEquals(now, made[0].atEpochMs)
        assertTrue(made[0].seriesMgdl.size >= 24)
        // A rehearsal is a look, not a decision: nothing is kept of it.
        now += minutes(5)
        runner.onReading(rehearsal = true)
        assertEquals(1, store.forecastsMade().size)
    }

    @Test fun theOwnersResistanceModeAsksMoreInsulinForTheSameMeal() {
        phoneLeft()
        glucose(117.0, 0.0)
        val plain = runner.adviseBolus(50, 200)
        store.setResistance(AutonomyStore.Resistance(1.2, now + 6 * 60 * 60_000L, now, "ill"))
        val resistant = runner.adviseBolus(50, 200)
        // 50 g at 10 g/U is 5.0 U; at 10/1.2 g/U it is 6.0 U, and the screen says why.
        assertEquals(50, plain.tenthsIU)
        assertEquals(60, resistant.tenthsIU)
        assertTrue(resistant.lines.any { it.contains("+20 %") })
        // The decision journal says the mode was on.
        glucose(150.0, 0.0)
        assertEquals(20, runner.onReading()!!.getInt("resistancePercent"))
    }

    // ---- the low-glucose hold: the one thing done with the phone in charge ---------------------------

    /** The phone is in charge - heard a minute ago, its lease live - and had stopped basal [setMinutesAgo] minutes ago for half an hour. */
    private fun phoneInChargeWithAStop(setMinutesAgo: Int, percent: Int = 0) {
        phoneLeft(silentMinutes = 1)
        store.onPumpEvent(PumpEvent(0, PumpEvent.Type.TBR_STARTED, now - minutes(setMinutesAgo), tbrPercentage = percent, tbrDurationMinutes = 30), byWatch = false)
    }

    @Test fun aStopRunningOutWithGlucoseLowIsRenewedThoughThePhoneIsInCharge() {
        phoneInChargeWithAStop(setMinutesAgo = 25)
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(59.0, -3.0)
        // The regulator itself stays out of it: the phone is in charge.
        assertFalse(runner.wantsToRun())
        assertTrue(runner.wantsLowHold())

        val entry = runner.holdOnLow()!!

        assertEquals("LOW_HOLD", entry.getString("action"))
        assertTrue(entry.getBoolean("done"))
        val command = sent.single()
        assertEquals(CommandKind.SET_TBR, command.kind)
        assertEquals(0, command.percentage)
        assertEquals(30, command.durationMinutes)
        assertEquals(AutonomyPolicy.OWN_GENERATION, command.leaseGeneration)
        assertTrue(notes.single().startsWith("Часы: сахар 59, остановка базала на помпе истекает"))
        assertEquals(1, store.journal().size)
        // The new stop is the watch's own, and with it in place there is nothing more to do.
        assertTrue(store.delivery().tbrs.last().byWatch)
        assertFalse(runner.wantsLowHold())
        assertNull(runner.holdOnLow())
        assertEquals(1, sent.size)
    }

    @Test fun whenThePhonesOwnCommandCameInBetweenTheWatchDoesNothing() {
        phoneInChargeWithAStop(setMinutesAgo = 25)
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(59.0, -3.0)
        assertTrue(runner.wantsLowHold())
        // The phone's next stop arrives and is carried out before the watch looks.
        store.onPumpEvent(PumpEvent(0, PumpEvent.Type.TBR_ENDED, now), byWatch = false)
        store.onPumpEvent(PumpEvent(0, PumpEvent.Type.TBR_STARTED, now, tbrPercentage = 0, tbrDurationMinutes = 30), byWatch = false)

        assertNull(runner.holdOnLow())
        assertTrue(sent.isEmpty())
        assertTrue(notes.isEmpty())
    }

    @Test fun theHoldLeavesThePumpAloneWhileItIsInUseOrACommandIsUnsettled() {
        phoneInChargeWithAStop(setMinutesAgo = 25)
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(59.0, -3.0)
        benchUsesThePump = true
        assertNull(runner.holdOnLow())
        assertTrue(sent.isEmpty())
        benchUsesThePump = false
        assertNotNull(runner.holdOnLow())
    }

    @Test fun observingTheHoldIsWrittenDownAndThePumpNotTouched() {
        phoneInChargeWithAStop(setMinutesAgo = 25)
        glucose(59.0, -3.0)
        assertEquals(AutonomyPolicy.Mode.OBSERVE, store.mode())

        val entry = runner.holdOnLow()!!

        assertFalse(entry.getBoolean("done"))
        assertTrue(entry.getString("text").startsWith("Наблюдение, помпа не тронута"))
        assertTrue(sent.isEmpty())
        assertTrue(notes.isEmpty())
    }

    @Test fun switchedOffOrWithGlucoseNotLowThereIsNoHold() {
        phoneInChargeWithAStop(setMinutesAgo = 25)
        store.setMode(AutonomyPolicy.Mode.OFF)
        glucose(59.0, -3.0)
        assertFalse(runner.wantsLowHold())
        assertNull(runner.holdOnLow())
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        now += minutes(1)
        glucose(84.0, 4.0)
        assertFalse(runner.wantsLowHold())
        assertNull(runner.holdOnLow())
        assertTrue(sent.isEmpty())
    }

    @Test fun aloneTheRegulatorKeepsTheBasalAndTheHoldStaysOutOfIt() {
        phoneLeft()
        store.onPumpEvent(PumpEvent(0, PumpEvent.Type.TBR_STARTED, now - minutes(25), tbrPercentage = 0, tbrDurationMinutes = 30), byWatch = false)
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(59.0, -3.0)
        assertTrue(runner.wantsToRun())
        assertFalse(runner.wantsLowHold())
        assertNull(runner.holdOnLow())
    }

    @Test fun aHoldThePumpDidNotTakeIsToldOnceAndTriedAgainAtTheNextReading() {
        phoneInChargeWithAStop(setMinutesAgo = 25)
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(59.0, -3.0)
        pumpAnswers = { PumpSession.SessionResult.Failed("pump not reached") }

        val first = runner.holdOnLow()!!
        assertFalse(first.getBoolean("done"))
        assertTrue(notes.single().contains("не выполнено (pump not reached)"))

        now += minutes(5)
        phoneHeard = now - minutes(1)
        glucose(55.0, -3.0)
        assertTrue(runner.wantsLowHold())
        pumpAnswers = { PumpSession.SessionResult.Done(null) }
        val second = runner.holdOnLow()!!
        assertTrue(second.getBoolean("done"))
        assertEquals(2, sent.size)
        assertEquals(2, notes.size)
    }

    @Test fun theRehearsalOfTheHoldSaysWhatItSeesAndDoesNothing() {
        phoneInChargeWithAStop(setMinutesAgo = 25)
        store.setMode(AutonomyPolicy.Mode.ACTIVE)
        glucose(59.0, -3.0)
        val entry = runner.holdOnLow(rehearsal = true)!!
        assertTrue(entry.getBoolean("hold"))
        assertTrue(entry.getString("text").contains("остановка базала на помпе истекает"))
        assertTrue(sent.isEmpty())
        assertTrue(store.journal().isEmpty())
        // And with nothing to do it says so.
        now += minutes(1)
        glucose(110.0, 1.0)
        assertFalse(runner.holdOnLow(rehearsal = true)!!.getBoolean("hold"))
    }

    @Test fun `a tick finds nothing to look at while the newest reading is fresh`() {
        // 11.12.2026: the tick fired a minute after each reading that brought a micro-dose and decided on that
        // reading again, with the dose counted, taking back the raise of basal that had come with it.
        assertFalse(runner.readingCameWithin(5 * 60_000L))
        store.addReading(GlucoseReading(now - 60_000L, 144.0))
        assertTrue(runner.readingCameWithin(5 * 60_000L))
        now += 5 * 60_000L
        assertFalse(runner.readingCameWithin(5 * 60_000L))
    }
}
