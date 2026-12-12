package app.aaps.pump.combowatch.executor

import app.aaps.pump.combowatch.protocol.RegulationSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class RegulationSnapshotJsonTest {

    private fun snapshot(carbs: Int? = null, within: Int? = null) = RegulationSnapshot(
        madeAtEpochMs = 1_000L, pumpSerial = "10392647", validUntilEpochMs = 2_000L,
        targetMgdl = 117.0, hypoThresholdMgdl = 78.5, sensitivityMgdlPerU = 49.0, carbRatioGPerU = 6.1,
        cobG = 4.7, iobU = 2.75, insulinActivity = listOf(0.02, 0.01), insulinRemaining = listOf(1.0, 0.5),
        carbsRequiredG = carbs, carbsRequiredWithinMin = within,
    )

    @Test fun `the phone's carbs ask survives the trip to the watch`() {
        val back = RegulationSnapshot.fromJson(snapshot(carbs = 5, within = 120).toJson())
        assertEquals(5, back.carbsRequiredG)
        assertEquals(120, back.carbsRequiredWithinMin)
    }

    @Test fun `when carbohydrates were last entered on the phone survives the trip, and an older phone says nothing`() {
        val back = RegulationSnapshot.fromJson(snapshot().copy(lastCarbsAtEpochMs = 1_794_677_258_000L).toJson())
        assertEquals(1_794_677_258_000L, back.lastCarbsAtEpochMs)
        assertNull(RegulationSnapshot.fromJson(snapshot().toJson()).lastCarbsAtEpochMs)
    }

    @Test fun `what was eaten survives the trip with its kind, none is a statement, and an older phone says nothing`() {
        val eaten = listOf(
            RegulationSnapshot.CarbsEaten(1_797_058_560_000L, 27.0, "balanced"),
            RegulationSnapshot.CarbsEaten(1_797_062_347_000L, 19.0, "fast"),
            RegulationSnapshot.CarbsEaten(1_797_069_610_000L, 6.5, null)
        )
        assertEquals(eaten, RegulationSnapshot.fromJson(org.json.JSONObject(snapshot().copy(carbsEaten = eaten).toJson().toString())).carbsEaten)
        assertEquals(emptyList<RegulationSnapshot.CarbsEaten>(), RegulationSnapshot.fromJson(org.json.JSONObject(snapshot().copy(carbsEaten = emptyList()).toJson().toString())).carbsEaten)
        assertNull(RegulationSnapshot.fromJson(snapshot().toJson()).carbsEaten)
        // A list that cannot be read is no list, and the snapshot itself is still read.
        val garbled = snapshot().toJson().put("carbsEaten", org.json.JSONArray().put("нет"))
        assertNull(RegulationSnapshot.fromJson(garbled).carbsEaten)
        assertEquals(4.7, RegulationSnapshot.fromJson(garbled).cobG)
    }

    @Test fun `the kind of an entry is read from its note the way the wizard and the watch write it`() {
        fun kind(note: String?) = RegulationSnapshot.CarbsEaten.typeFromNote(note)
        assertEquals("fast", kind("С часов AIMI_CARB_TYPE type=fast AIMI_COB_HANDLED grams=2"))
        assertEquals("balanced", kind("С часов: balanced AIMI_CARB_TYPE type=balanced AIMI_COB_HANDLED grams=8"))
        assertEquals("slow", kind("AIMI_CARB_TYPE type=slow"))
        assertEquals("balanced", kind("foodType=normal"))
        // Entered on the watch without a dose: the bare word after «С часов».
        assertEquals("fast", kind("С часов: fast"))
        assertEquals("slow", kind("С часов: slow"))
        assertEquals("balanced", kind("С часов: balanced"))
        assertNull(kind("С часов"))
        // Anybody else's note is not searched for bare words.
        assertNull(kind("fast food"))
        assertNull(kind("обед"))
        assertNull(kind("type=странный"))
        assertNull(kind(null))
    }

    @Test fun `the watch's carbohydrates the phone has on file survive the trip, none is a statement, and an older phone says nothing`() {
        val onFile = listOf(1_796_792_841_512L, 1_796_794_733_004L)
        assertEquals(onFile, RegulationSnapshot.fromJson(org.json.JSONObject(snapshot().copy(watchCarbsOnFile = onFile).toJson().toString())).watchCarbsOnFile)
        // "None of yours on file" lets the watch count its own; it is not the silence of a phone that does not say.
        assertEquals(emptyList<Long>(), RegulationSnapshot.fromJson(org.json.JSONObject(snapshot().copy(watchCarbsOnFile = emptyList()).toJson().toString())).watchCarbsOnFile)
        assertNull(RegulationSnapshot.fromJson(snapshot().toJson()).watchCarbsOnFile)
        // A list that cannot be read is no list, and the snapshot itself is still read.
        val garbled = snapshot().toJson().put("watchCarbs", org.json.JSONArray().put("нет"))
        assertNull(RegulationSnapshot.fromJson(garbled).watchCarbsOnFile)
        assertEquals(4.7, RegulationSnapshot.fromJson(garbled).cobG)
    }

    @Test fun `the rules on trial and what they did reach the watch as the phone said them`() {
        val trials = RegulationSnapshot.Trials(
            capOn = true, warnMode = RegulationSnapshot.Trials.WARN_RECORD,
            notes = listOf(RegulationSnapshot.Trials.Note(RegulationSnapshot.Trials.KEY_CAP, 1_794_691_430_000L, "Проба: микродоза 2,4 → 0,5 ЕД"))
        )
        val back = RegulationSnapshot.fromJson(snapshot().copy(trials = trials).toJson())
        assertEquals(trials, back.trials)
        assertNull(RegulationSnapshot.fromJson(snapshot().toJson()).trials)
    }

    @Test fun `zero grams is a statement, a missing field is not`() {
        val saysNothingNeeded = RegulationSnapshot.fromJson(snapshot(carbs = 0, within = null).toJson())
        assertEquals(0, saysNothingNeeded.carbsRequiredG)
        assertNull(saysNothingNeeded.carbsRequiredWithinMin)
        val olderPhone = RegulationSnapshot.fromJson(snapshot().toJson())
        assertNull(olderPhone.carbsRequiredG)
        assertNull(olderPhone.carbsRequiredWithinMin)
    }

    @Test fun `a basal profile command survives the trip to the watch, and older commands carry none`() {
        val profile = List(24) { 900 + it * 10 }
        val sent = app.aaps.pump.combowatch.protocol.ComboCommand(
            "p1", 7L, app.aaps.pump.combowatch.protocol.CommandKind.SET_BASAL_PROFILE, 1_000L, 2_000L, basalProfileFactors = profile
        )
        val back = app.aaps.pump.combowatch.protocol.ComboCommand.fromJson(org.json.JSONObject(sent.toJson().toString()))
        assertEquals(app.aaps.pump.combowatch.protocol.CommandKind.SET_BASAL_PROFILE, back.kind)
        assertEquals(profile, back.basalProfileFactors)
        val tbr = app.aaps.pump.combowatch.protocol.ComboCommand("t1", 7L, app.aaps.pump.combowatch.protocol.CommandKind.SET_TBR, 1_000L, 2_000L, percentage = 0, durationMinutes = 30)
        assertEquals(null, app.aaps.pump.combowatch.protocol.ComboCommand.fromJson(org.json.JSONObject(tbr.toJson().toString())).basalProfileFactors)
    }

    @Test fun `a dose worked out for a meal says so on its way to the pump, and a command without the mark reads as typed in`() {
        val meal = app.aaps.pump.combowatch.protocol.ComboCommand(
            "m1", 7L, app.aaps.pump.combowatch.protocol.CommandKind.DELIVER_BOLUS, 1_000L, 2_000L,
            bolusTenthsIU = 33, bolusKind = app.aaps.pump.combowatch.protocol.BolusKind.NORMAL, calculated = true
        )
        assertEquals(true, app.aaps.pump.combowatch.protocol.ComboCommand.fromJson(org.json.JSONObject(meal.toJson().toString())).calculated)
        val typed = meal.copy(id = "m2", calculated = null)
        assertEquals(false, typed.toJson().has("calculated"))
        assertEquals(null, app.aaps.pump.combowatch.protocol.ComboCommand.fromJson(org.json.JSONObject(typed.toJson().toString())).calculated)
    }

    @Test fun `a watch says what it can do in its heartbeat, and an older one says nothing`() {
        fun beat(capabilities: List<String>?) = app.aaps.pump.combowatch.protocol.WatchHeartbeat(
            atEpochMs = 1L, leaseGeneration = 7L, leaseLive = true, executorBusy = false, awaitingReconciliation = false,
            pumpReachable = true, watchBatteryPercent = 80, capabilities = capabilities
        )
        val can = app.aaps.pump.combowatch.protocol.ComboWatchProtocol.CAN_SET_BASAL_PROFILE
        assertEquals(listOf(can), app.aaps.pump.combowatch.protocol.WatchHeartbeat.fromJson(org.json.JSONObject(beat(listOf(can)).toJson().toString())).capabilities)
        assertEquals(null, app.aaps.pump.combowatch.protocol.WatchHeartbeat.fromJson(org.json.JSONObject(beat(null).toJson().toString())).capabilities)
    }
}
