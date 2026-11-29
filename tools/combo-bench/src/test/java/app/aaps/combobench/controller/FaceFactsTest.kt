package app.aaps.combobench.controller

import app.aaps.pump.combowatch.executor.AutonomyPolicy
import app.aaps.pump.combowatch.protocol.PumpAlerts
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The pump's word on the watch face. From 26.11.2026 19:26 to 28.11 23:41 the pump's battery read "low" and the
 * face said «помпа ✓» throughout; when the pump stopped with E2 the face showed a cross, the same as for a pump
 * left in another room.
 */
class FaceFactsTest {

    private fun facts(
        heldPump: String? = "PUMP_TEST", reachable: Boolean = true, screen: PumpAlerts.Screen? = null, battery: String? = PumpAlerts.FULL_BATTERY, units: Int? = 200
    ) = FaceFacts(
        heldPump = heldPump, phoneHeardEpochMs = 0L, leaseLive = false, pumpReachable = reachable, pumpReadAtEpochMs = 1L, tbr = null, reservoirUnits = units,
        mode = AutonomyPolicy.Mode.OFF, alone = false, leader = LeadershipLog.Leader.PHONE, leaderSinceEpochMs = 0L, forecast = null,
        pumpScreenWord = screen?.let { PumpAlerts.faceWord(it, null, null) }, pumpScreenWords = screen?.let { PumpAlerts.faceWords(it, null, null) },
        pumpSupplyWord = PumpAlerts.faceWord(null, battery, units), pumpSupplyWords = PumpAlerts.faceWords(null, battery, units)
    )

    @Test fun aPumpThatAnswersAndWantsNothingIsATick() {
        assertEquals("помпа ✓", facts().pumpWord())
        assertEquals("помпа отвечает", facts().pumpWords())
    }

    @Test fun aBatteryRunningDownTakesTheTicksPlace() {
        val low = facts(battery = PumpAlerts.LOW_BATTERY)
        assertEquals("бат.помпы", low.pumpWord())
        assertEquals("помпа отвечает; батарейка помпы садится", low.pumpWords())
    }

    @Test fun aCartridgeRunningOutTakesTheTicksPlace() {
        val low = facts(units = 14)
        assertEquals("картридж", low.pumpWord())
        assertEquals("помпа отвечает; в помпе мало инсулина: 14 ЕД", low.pumpWords())
    }

    @Test fun aPumpStoppedByAnErrorSaysSoAndNotJustThatItDoesNotAnswer() {
        val stopped = facts(reachable = false, screen = PumpAlerts.Screen(error = true, code = 2), battery = PumpAlerts.LOW_BATTERY)
        assertEquals("стоп E2", stopped.pumpWord())
        assertEquals("помпа остановилась: батарейка пуста (E2); батарейка помпы садится", stopped.pumpWords())
    }

    @Test fun aPumpOutOfReachIsACrossWhateverItsBatteryLastReadAndTheWordsKeepBoth() {
        val away = facts(reachable = false, battery = PumpAlerts.LOW_BATTERY)
        assertEquals("помпа ✗", away.pumpWord())
        assertEquals("помпа не отвечает; батарейка помпы садится", away.pumpWords())
    }

    @Test fun noPumpIsNoPump() {
        val none = facts(heldPump = null, reachable = false, battery = PumpAlerts.LOW_BATTERY)
        assertEquals("нет помпы", none.pumpWord())
        assertEquals("помпа к часам не привязана", none.pumpWords())
    }
}
