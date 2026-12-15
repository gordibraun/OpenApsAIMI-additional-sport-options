package app.aaps.pump.combowatch.protocol

import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * 13.12.2026 22:18 the watch reached 10 per cent and stopped its programs; the phone lay next to it and nobody was
 * woken for seven and a half hours. The times and charges below are the ones the phone recorded on 13-14.12.
 */
class WatchOffAtNightTest {

    private val zone = TimeZone.getTimeZone("GMT+3")
    private val minute = 60_000L

    private fun at(day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(zone).apply { clear(); set(2026, Calendar.DECEMBER, day, hour, minute) }.timeInMillis

    /** The watch's reports one after another, as the phone's loop reads them. */
    private fun reports(vararg report: Pair<Long, Int?>): WatchOffAtNight.Seen? {
        var seen: WatchOffAtNight.Seen? = null
        for ((heardAt, percent) in report) seen = WatchOffAtNight.seen(seen, heardAt, percent)
        return seen
    }

    /** The evening of 13.12: 14 per cent at 21:46, 11 at 22:17, the last word at 22:18. */
    private val eveningOf13 = reports(at(13, 21, 46) to 14, at(13, 22, 17) to 11, at(13, 22, 18) to 11)

    @Test fun `the night of 13 December - the alarm comes ten minutes after the watch fell silent at 11 per cent`() {
        var told = WatchOffAtNight.Told()
        val alarms = mutableListOf<Long>()
        var now = at(13, 22, 18)
        while (now <= at(14, 5, 46)) {
            val step = WatchOffAtNight.step(now, zone, eveningOf13, told)
            step.alarm?.let { alarms += now }
            assertThat(step.back).isFalse()
            told = step.told
            now += 2 * minute
        }
        // Three times, half an hour apart, and then no more: the owner has been told.
        assertThat(alarms).containsExactly(at(13, 22, 28), at(13, 22, 58), at(13, 23, 28)).inOrder()
    }

    @Test fun `the alarm says what happened and what to do`() {
        val step = WatchOffAtNight.step(at(13, 22, 30), zone, eveningOf13, WatchOffAtNight.Told())
        val alarm = step.alarm!!
        assertThat(alarm.urgent).isTrue()
        assertThat(alarm.title).isEqualTo("Часы выключились")
        assertThat(alarm.text).contains("Молчат 12 мин, последний заряд 11 %")
        assertThat(alarm.text).contains("помпой никто не управляет")
        assertThat(alarm.text).contains("Поставьте часы на зарядку")
        assertThat(step.told).isEqualTo(WatchOffAtNight.Told(at(13, 22, 18), 1, at(13, 22, 30)))
    }

    @Test fun `by day nothing is sounded - 14 December 14-16 and 20-37 passed without an alarm`() {
        val afternoon = reports(at(14, 13, 51) to 14, at(14, 14, 13) to 11, at(14, 14, 16) to 11)
        var told = WatchOffAtNight.Told()
        var now = at(14, 14, 16)
        while (now < at(14, 15, 1)) {
            val step = WatchOffAtNight.step(now, zone, afternoon, told)
            assertThat(step.alarm).isNull()
            told = step.told
            now += 2 * minute
        }
        val evening = reports(at(14, 20, 1) to 16, at(14, 20, 31) to 11, at(14, 20, 37) to 11)
        now = at(14, 20, 37)
        while (now < at(14, 21, 25)) {
            assertThat(WatchOffAtNight.step(now, zone, evening, WatchOffAtNight.Told()).alarm).isNull()
            now += 2 * minute
        }
    }

    @Test fun `a watch that went off by day and is still off when the night begins is told of at ten`() {
        val evening = reports(at(14, 20, 31) to 11, at(14, 20, 37) to 11)
        var told = WatchOffAtNight.Told()
        var first: Long? = null
        var now = at(14, 20, 37)
        while (now <= at(14, 22, 10) && first == null) {
            val step = WatchOffAtNight.step(now, zone, evening, told)
            if (step.alarm != null) {
                first = now
                assertThat(step.alarm!!.text).contains("Молчат 83 мин")
            }
            told = step.told
            now += minute
        }
        assertThat(first).isEqualTo(at(14, 22, 0))
    }

    @Test fun `a long silence is said in hours`() {
        val seen = reports(at(14, 18, 0) to 12)
        assertThat(WatchOffAtNight.step(at(14, 22, 5), zone, seen, WatchOffAtNight.Told()).alarm!!.text).contains("Молчат 4 ч 5 мин")
    }

    @Test fun `a watch that falls silent with plenty of charge has walked away - no alarm`() {
        val seen = reports(at(13, 22, 0) to 62, at(13, 22, 18) to 60)
        var now = at(13, 22, 18)
        while (now < at(14, 6, 0)) {
            assertThat(WatchOffAtNight.step(now, zone, seen, WatchOffAtNight.Told()).alarm).isNull()
            now += 10 * minute
        }
        assertThat(WatchOffAtNight.switchedOff(at(14, 3, 0), seen)).isFalse()
    }

    @Test fun `a watch on its charger is not taken for one that switched off`() {
        // 14.12 21:49: back on the charger at 11 per cent and rising.
        val charging = reports(at(14, 21, 27) to 6, at(14, 21, 49) to 11, at(14, 21, 51) to 13)
        assertThat(charging!!.charging).isTrue()
        assertThat(WatchOffAtNight.step(at(14, 22, 30), zone, charging, WatchOffAtNight.Told()).alarm).isNull()
        // Taken off the charger, the charge goes down again and the rule is back.
        val wornAgain = WatchOffAtNight.seen(charging, at(14, 22, 40), 12)
        assertThat(wornAgain.charging).isFalse()
        assertThat(WatchOffAtNight.step(at(14, 22, 51), zone, wornAgain, WatchOffAtNight.Told()).alarm).isNotNull()
    }

    @Test fun `a short drop of the link is no alarm even at 11 per cent`() {
        val told = WatchOffAtNight.Told()
        assertThat(WatchOffAtNight.step(at(13, 22, 18) + 9 * minute, zone, eveningOf13, told).alarm).isNull()
        assertThat(WatchOffAtNight.step(at(13, 22, 18) + 10 * minute, zone, eveningOf13, told).alarm).isNotNull()
    }

    @Test fun `when the watch is heard again the alarm is taken away, and a later silence is counted anew`() {
        val first = WatchOffAtNight.step(at(13, 22, 28), zone, eveningOf13, WatchOffAtNight.Told())
        assertThat(first.alarm).isNotNull()
        // 22:40: on the charger, the watch speaks again.
        val backOn = WatchOffAtNight.seen(eveningOf13, at(13, 22, 40), 12)
        val heard = WatchOffAtNight.step(at(13, 22, 41), zone, backOn, first.told)
        assertThat(heard.back).isTrue()
        assertThat(heard.alarm).isNull()
        assertThat(heard.told).isEqualTo(WatchOffAtNight.Told())
        // Heard with nothing said before: nothing to take away.
        assertThat(WatchOffAtNight.step(at(13, 22, 43), zone, backOn, heard.told).back).isFalse()
        // Taken off the charger too early, it goes off again at 02:00: told of as a new silence.
        val offAgain = WatchOffAtNight.seen(WatchOffAtNight.seen(backOn, at(14, 1, 30), 13), at(14, 2, 0), 11)
        val again = WatchOffAtNight.step(at(14, 2, 10), zone, offAgain, heard.told)
        assertThat(again.alarm).isNotNull()
        assertThat(again.told.alarms).isEqualTo(1)
    }

    @Test fun `the night is from ten in the evening to eight in the morning`() {
        assertThat(WatchOffAtNight.isNight(at(13, 21, 59), zone)).isFalse()
        assertThat(WatchOffAtNight.isNight(at(13, 22, 0), zone)).isTrue()
        assertThat(WatchOffAtNight.isNight(at(14, 3, 0), zone)).isTrue()
        assertThat(WatchOffAtNight.isNight(at(14, 7, 59), zone)).isTrue()
        assertThat(WatchOffAtNight.isNight(at(14, 8, 0), zone)).isFalse()
    }

    @Test fun `nothing is known of a watch that never spoke or never said its charge`() {
        assertThat(WatchOffAtNight.step(at(13, 23, 0), zone, null, WatchOffAtNight.Told()).alarm).isNull()
        val noCharge = reports(at(13, 22, 18) to null)
        assertThat(WatchOffAtNight.step(at(13, 23, 0), zone, noCharge, WatchOffAtNight.Told()).alarm).isNull()
        // A report without the charge keeps the one known before.
        val kept = WatchOffAtNight.seen(reports(at(13, 22, 17) to 11), at(13, 22, 18), null)
        assertThat(kept.percent).isEqualTo(11)
        assertThat(WatchOffAtNight.seen(kept, at(13, 22, 18), 50)).isEqualTo(kept)
    }

    @Test fun `what is kept between runs of the app survives being written down`() {
        val seen = eveningOf13!!
        assertThat(WatchOffAtNight.Seen.fromJson(JSONObject(seen.toJson().toString()))).isEqualTo(seen)
        assertThat(WatchOffAtNight.Seen.fromJson(JSONObject("{}"))).isNull()
        val noCharge = WatchOffAtNight.Seen(5L, null, charging = false)
        assertThat(WatchOffAtNight.Seen.fromJson(JSONObject(noCharge.toJson().toString()))).isEqualTo(noCharge)
        val told = WatchOffAtNight.Told(at(13, 22, 18), 2, at(13, 22, 58))
        assertThat(WatchOffAtNight.Told.fromJson(JSONObject(told.toJson().toString()))).isEqualTo(told)
        assertThat(WatchOffAtNight.Told.fromJson(JSONObject("{}"))).isEqualTo(WatchOffAtNight.Told())
    }
}
