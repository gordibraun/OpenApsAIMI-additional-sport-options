package app.aaps.pump.combowatch.protocol

import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * 26-28.11.2026: the pump's battery read "low" from 26.11 19:26 and the pump stopped with E2 on 28.11 at 23:41.
 * Neither the phone nor the watch said a word in between, and the stop itself arrived as a driver's exception.
 */
class PumpAlertsTest {

    private val zone = TimeZone.getTimeZone("GMT+3")

    /** A day of November 2026 and a time of day, in [zone]. */
    private fun at(day: Int, hour: Int, minute: Int = 0): Long =
        GregorianCalendar(zone).apply { clear(); set(2026, Calendar.NOVEMBER, day, hour, minute) }.timeInMillis

    private fun clock(epochMs: Long): String =
        GregorianCalendar(zone).apply { timeInMillis = epochMs }.let { "%02d.11 %02d:%02d".format(Locale.US, it.get(Calendar.DAY_OF_MONTH), it.get(Calendar.HOUR_OF_DAY), it.get(Calendar.MINUTE)) }

    // ---- screens ------------------------------------------------------------------------------------------------

    @Test fun `the stop of 28 November is read out of the failure as the driver words it`() {
        val screen = PumpAlerts.screenIn("pump not reached: AlertScreenException: RT alert screen appeared with content: Error(code=2, state=ERROR_TEXT)")!!
        assertThat(screen).isEqualTo(PumpAlerts.Screen(error = true, code = 2))
        assertThat(screen.label).isEqualTo("E2")
        val notice = PumpAlerts.notice(screen)
        assertThat(notice.urgent).isTrue()
        assertThat(notice.title).isEqualTo("Помпа остановилась: батарейка пуста (E2)")
        assertThat(notice.text).isEqualTo("Замените батарейку. Инсулин не подаётся, пока помпу не запустить заново.")
        assertThat(notice.full).isEqualTo("Помпа остановилась: батарейка пуста (E2). Замените батарейку. Инсулин не подаётся, пока помпу не запустить заново.")
    }

    @Test fun `a failure that names no screen is no alert`() {
        assertThat(PumpAlerts.screenIn("pump not reached: BluetoothException: Could not establish an RFCOMM client connection to device with address 00:00:00:00:00:00")).isNull()
        assertThat(PumpAlerts.screenIn("no answer from the watch")).isNull()
        assertThat(PumpAlerts.screenIn("")).isNull()
        assertThat(PumpAlerts.screenIn(null)).isNull()
    }

    @Test fun `every error the driver names has the owner's word for it and says that the pump has stopped`() {
        val named = mapOf(
            1 to "картридж пуст", 2 to "батарейка пуста", 4 to "закупорка", 5 to "срок работы помпы истёк", 6 to "механическая ошибка",
            7 to "электронная ошибка", 8 to "сбой питания", 9 to "срок подменной помпы истёк", 10 to "ошибка картриджа", 11 to "набор не заполнен"
        )
        named.forEach { (code, word) ->
            val notice = PumpAlerts.notice(PumpAlerts.Screen(error = true, code = code))
            assertThat(notice.title).isEqualTo("Помпа остановилась: $word (E$code)")
            assertThat(notice.text).endsWith("Инсулин не подаётся, пока помпу не запустить заново.")
            assertThat(notice.urgent).isTrue()
        }
    }

    @Test fun `an error the driver has no name for is shown by its code, without a guess`() {
        val notice = PumpAlerts.notice(PumpAlerts.Screen(error = true, code = 12))
        assertThat(notice.title).isEqualTo("Помпа остановилась: ошибка E12")
        assertThat(notice.text).isEqualTo("Посмотрите на экран помпы. Инсулин не подаётся, пока помпу не запустить заново.")
        assertThat(notice.urgent).isTrue()
    }

    @Test fun `a warning the driver cannot put away asks for a press on the pump and is no alarm`() {
        val screen = PumpAlerts.screenIn("AlertScreenException: RT alert screen appeared with content: Warning(code=4, state=TO_SNOOZE)")!!
        assertThat(screen).isEqualTo(PumpAlerts.Screen(error = false, code = 4))
        val notice = PumpAlerts.notice(screen)
        assertThat(notice.title).isEqualTo("Помпа показывает предупреждение W4")
        assertThat(notice.text).isEqualTo("Подтвердите его на помпе: пока оно на экране, часы не могут ей управлять.")
        assertThat(notice.urgent).isFalse()
    }

    @Test fun `a stopped pump is announced again after a quarter of an hour, a warning after an hour`() {
        assertThat(PumpAlerts.repeatAfterMs(PumpAlerts.Screen(error = true, code = 2))).isEqualTo(15 * 60_000L)
        assertThat(PumpAlerts.repeatAfterMs(PumpAlerts.Screen(error = false, code = 4))).isEqualTo(60 * 60_000L)
    }

    // ---- the battery --------------------------------------------------------------------------------------------

    /** The pump read every five minutes from [from] to [until], its battery in [state] throughout. What was said, and when. */
    private fun fiveMinuteLooks(from: Long, until: Long, state: String, start: PumpAlerts.Told = PumpAlerts.Told()): Pair<List<String>, PumpAlerts.Told> {
        var told = start
        val said = ArrayList<String>()
        var now = from
        while (now <= until) {
            val step = PumpAlerts.supplies(now, zone, state, 200, told)
            step.notices.forEach { (_, notice) -> said += "${clock(now)} ${notice.title}" + if (notice.text.contains("уже")) " |" + notice.text.substringAfter("остановится.") else "" }
            told = step.told
            now += 5 * 60_000L
        }
        return said to told
    }

    @Test fun `the battery of 26 November is told at once and then by day, six hours apart, until the pump stops`() {
        val (said, told) = fiveMinuteLooks(at(26, 19, 26), at(28, 23, 41), PumpAlerts.LOW_BATTERY)
        assertThat(said).containsExactly(
            "26.11 19:26 Батарейка помпы садится",
            "27.11 09:01 Батарейка помпы садится | Садится уже 13 ч.",
            "27.11 15:01 Батарейка помпы садится | Садится уже 19 ч.",
            "28.11 09:01 Батарейка помпы садится | Садится уже 37 ч.",
            "28.11 15:01 Батарейка помпы садится | Садится уже 43 ч."
        ).inOrder()
        assertThat(told.batteryLowSinceEpochMs).isEqualTo(at(26, 19, 26))
    }

    @Test fun `the first word about the battery says what will happen and is not an alarm`() {
        val step = PumpAlerts.supplies(at(26, 19, 26), zone, PumpAlerts.LOW_BATTERY, 200, PumpAlerts.Told())
        val (supply, notice) = step.notices.single()
        assertThat(supply).isEqualTo(PumpAlerts.Supply.BATTERY)
        assertThat(notice.text).isEqualTo("Замените её заранее: когда она сядет совсем, помпа остановится.")
        assertThat(notice.urgent).isFalse()
        assertThat(step.cleared).isEmpty()
    }

    @Test fun `a new battery ends the matter, and the next one that runs low is told anew`() {
        val (_, low) = fiveMinuteLooks(at(26, 19, 26), at(27, 10, 0), PumpAlerts.LOW_BATTERY)
        val changed = PumpAlerts.supplies(at(27, 10, 5), zone, PumpAlerts.FULL_BATTERY, 200, low)
        assertThat(changed.notices).isEmpty()
        assertThat(changed.cleared).containsExactly(PumpAlerts.Supply.BATTERY)
        assertThat(changed.told).isEqualTo(PumpAlerts.Told())
        // A full battery that stays full: nothing to clear a second time.
        assertThat(PumpAlerts.supplies(at(27, 10, 10), zone, PumpAlerts.FULL_BATTERY, 200, changed.told).cleared).isEmpty()
        // Low again an hour later (a tired battery put in): said at once, the six hours are counted from this one.
        val again = PumpAlerts.supplies(at(27, 11, 10), zone, PumpAlerts.LOW_BATTERY, 200, changed.told)
        assertThat(again.notices.single().second.title).isEqualTo("Батарейка помпы садится")
    }

    @Test fun `a battery first seen low in the dead of night waits for the morning`() {
        val (said, _) = fiveMinuteLooks(at(26, 23, 30), at(27, 8, 30), PumpAlerts.LOW_BATTERY)
        assertThat(said).containsExactly("27.11 08:00 Батарейка помпы садится").inOrder()
    }

    @Test fun `late in the evening the first word is still said, so that it can be changed before sleep`() {
        val (said, _) = fiveMinuteLooks(at(26, 22, 40), at(27, 8, 30), PumpAlerts.LOW_BATTERY)
        assertThat(said).containsExactly("26.11 22:40 Батарейка помпы садится").inOrder()
    }

    @Test fun `a battery that reads empty is told at any hour, as an alarm, and again every half hour`() {
        val (said, told) = fiveMinuteLooks(at(27, 3, 10), at(27, 4, 15), PumpAlerts.NO_BATTERY)
        assertThat(said).containsExactly(
            "27.11 03:10 Батарейка помпы почти пуста", "27.11 03:40 Батарейка помпы почти пуста", "27.11 04:10 Батарейка помпы почти пуста"
        ).inOrder()
        val first = PumpAlerts.supplies(at(27, 3, 10), zone, PumpAlerts.NO_BATTERY, 200, PumpAlerts.Told()).notices.single().second
        assertThat(first.urgent).isTrue()
        assertThat(first.text).isEqualTo("Замените её сейчас: помпа вот-вот остановится.")
        assertThat(told.batteryLowSinceEpochMs).isEqualTo(at(27, 3, 10))
    }

    @Test fun `a battery that goes from low to empty raises the alarm although the low one was told a minute ago`() {
        val low = PumpAlerts.supplies(at(27, 14, 0), zone, PumpAlerts.LOW_BATTERY, 200, PumpAlerts.Told())
        assertThat(low.notices).hasSize(1)
        val empty = PumpAlerts.supplies(at(27, 14, 5), zone, PumpAlerts.NO_BATTERY, 200, low.told)
        assertThat(empty.notices.single().second.urgent).isTrue()
    }

    @Test fun `a battery state that was not read changes nothing`() {
        val low = PumpAlerts.supplies(at(27, 14, 0), zone, PumpAlerts.LOW_BATTERY, 200, PumpAlerts.Told())
        val unknown = PumpAlerts.supplies(at(27, 14, 5), zone, null, null, low.told)
        assertThat(unknown.notices).isEmpty()
        assertThat(unknown.cleared).isEmpty()
        assertThat(unknown.told).isEqualTo(low.told)
    }

    @Test fun `the pump's own battery warning opens the matter even before the symbol shows it`() {
        val warned = PumpAlerts.supplies(at(27, 14, 0), zone, null, 200, PumpAlerts.Told(), pumpWarned = setOf(PumpAlerts.Supply.BATTERY))
        assertThat(warned.notices.single().second.title).isEqualTo("Батарейка помпы садится")
        assertThat(warned.told.batteryLowSinceEpochMs).isEqualTo(at(27, 14, 0))
    }

    // ---- the cartridge ------------------------------------------------------------------------------------------

    @Test fun `the cartridge is told at twenty units, reminded of by day, and forgotten with a new one`() {
        var told = PumpAlerts.Told()
        fun look(day: Int, hour: Int, minute: Int, units: Int): PumpAlerts.Step = PumpAlerts.supplies(at(day, hour, minute), zone, PumpAlerts.FULL_BATTERY, units, told).also { told = it.told }

        assertThat(look(27, 13, 55, 21).notices).isEmpty()
        val first = look(27, 14, 0, 20).notices.single()
        assertThat(first.first).isEqualTo(PumpAlerts.Supply.RESERVOIR)
        assertThat(first.second.title).isEqualTo("В помпе мало инсулина: 20 ЕД")
        assertThat(first.second.text).isEqualTo("Замените картридж заранее.")
        assertThat(first.second.urgent).isFalse()
        assertThat(look(27, 14, 5, 19).notices).isEmpty()
        assertThat(look(27, 19, 55, 14).notices).isEmpty()
        assertThat(look(27, 20, 0, 14).notices.single().second.title).isEqualTo("В помпе мало инсулина: 14 ЕД")
        // The night: no reminder, however little is left - the pump's own stop (E1) is the alarm for that.
        assertThat(look(28, 3, 0, 5).notices).isEmpty()
        assertThat(look(28, 9, 0, 1).notices.single().second.title).isEqualTo("В помпе мало инсулина: 1 ЕД")
        // A new cartridge.
        val changed = look(28, 9, 30, 300)
        assertThat(changed.notices).isEmpty()
        assertThat(changed.cleared).containsExactly(PumpAlerts.Supply.RESERVOIR)
        assertThat(told).isEqualTo(PumpAlerts.Told())
    }

    @Test fun `the pump's own cartridge warning opens the matter above twenty units and a refill still ends it`() {
        var told = PumpAlerts.Told()
        fun look(hour: Int, minute: Int, units: Int?, warned: Boolean = false): PumpAlerts.Step =
            PumpAlerts.supplies(at(27, hour, minute), zone, PumpAlerts.FULL_BATTERY, units, told, if (warned) setOf(PumpAlerts.Supply.RESERVOIR) else emptySet()).also { told = it.told }

        assertThat(look(10, 0, 45, warned = true).notices.single().second.title).isEqualTo("В помпе мало инсулина: 45 ЕД")
        assertThat(look(10, 5, 44).notices).isEmpty()
        assertThat(look(16, 0, 38).notices.single().second.title).isEqualTo("В помпе мало инсулина: 38 ЕД")
        // Fifty is not a refill of a cartridge that warned at forty-five; three hundred is.
        assertThat(look(16, 5, 50).cleared).isEmpty()
        assertThat(look(16, 10, 300).cleared).containsExactly(PumpAlerts.Supply.RESERVOIR)
    }

    @Test fun `a cartridge warning that comes before the amount is read is told without a number and takes the next reading as its mark`() {
        val warned = PumpAlerts.supplies(at(27, 10, 0), zone, null, null, PumpAlerts.Told(), setOf(PumpAlerts.Supply.RESERVOIR))
        assertThat(warned.notices.single().second.title).isEqualTo("В помпе мало инсулина")
        assertThat(warned.told.reservoirLowAtUnits).isEqualTo(PumpAlerts.UNITS_NOT_KNOWN)
        val read = PumpAlerts.supplies(at(27, 10, 5), zone, PumpAlerts.FULL_BATTERY, 40, warned.told)
        assertThat(read.cleared).isEmpty()
        assertThat(read.told.reservoirLowAtUnits).isEqualTo(40)
        assertThat(PumpAlerts.supplies(at(27, 10, 10), zone, PumpAlerts.FULL_BATTERY, 300, read.told).cleared).containsExactly(PumpAlerts.Supply.RESERVOIR)
    }

    @Test fun `battery and cartridge low together are two notices`() {
        val step = PumpAlerts.supplies(at(27, 14, 0), zone, PumpAlerts.LOW_BATTERY, 12, PumpAlerts.Told())
        assertThat(step.notices.map { it.first }).containsExactly(PumpAlerts.Supply.BATTERY, PumpAlerts.Supply.RESERVOIR).inOrder()
    }

    @Test fun `what has been told survives being written down, and an older file reads as nothing told`() {
        val told = PumpAlerts.Told(at(26, 19, 26), at(27, 9, 1), at(27, 9, 30), at(27, 14, 0), 20, at(27, 20, 0))
        assertThat(PumpAlerts.Told.fromJson(JSONObject(told.toJson().toString()))).isEqualTo(told)
        assertThat(PumpAlerts.Told.fromJson(JSONObject())).isEqualTo(PumpAlerts.Told())
    }

    // ---- the watch face -----------------------------------------------------------------------------------------

    @Test fun `the face names the worst thing first and nothing when all is well`() {
        val e2 = PumpAlerts.Screen(error = true, code = 2)
        assertThat(PumpAlerts.faceWord(e2, PumpAlerts.LOW_BATTERY, 5)).isEqualTo("стоп E2")
        assertThat(PumpAlerts.faceWord(PumpAlerts.Screen(error = false, code = 4), PumpAlerts.FULL_BATTERY, 200)).isEqualTo("помпа W4")
        assertThat(PumpAlerts.faceWord(null, PumpAlerts.LOW_BATTERY, 5)).isEqualTo("бат.помпы")
        assertThat(PumpAlerts.faceWord(null, PumpAlerts.NO_BATTERY, 200)).isEqualTo("бат.помпы")
        assertThat(PumpAlerts.faceWord(null, PumpAlerts.FULL_BATTERY, 20)).isEqualTo("картридж")
        assertThat(PumpAlerts.faceWord(null, PumpAlerts.FULL_BATTERY, 21)).isNull()
        assertThat(PumpAlerts.faceWord(null, null, null)).isNull()
        // The pump warned at forty-five: the face keeps saying so until the cartridge is changed.
        assertThat(PumpAlerts.faceWord(null, PumpAlerts.FULL_BATTERY, 40, PumpAlerts.Told(reservoirLowSinceEpochMs = at(27, 10, 0), reservoirLowAtUnits = 45))).isEqualTo("картридж")
    }

    @Test fun `the face's long text says the same in words`() {
        assertThat(PumpAlerts.faceWords(PumpAlerts.Screen(error = true, code = 2), PumpAlerts.LOW_BATTERY, 5)).isEqualTo("помпа остановилась: батарейка пуста (E2)")
        assertThat(PumpAlerts.faceWords(null, PumpAlerts.LOW_BATTERY, 200)).isEqualTo("батарейка помпы садится")
        assertThat(PumpAlerts.faceWords(null, PumpAlerts.NO_BATTERY, 200)).isEqualTo("батарейка помпы почти пуста")
        assertThat(PumpAlerts.faceWords(null, PumpAlerts.FULL_BATTERY, 12)).isEqualTo("в помпе мало инсулина: 12 ЕД")
        assertThat(PumpAlerts.faceWords(null, PumpAlerts.FULL_BATTERY, 200)).isNull()
    }
}
