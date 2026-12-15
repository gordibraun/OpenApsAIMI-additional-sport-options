package app.aaps.pump.combowatch.protocol

import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone

/**
 * The watch has switched its programs off at night, and the phone by the bed is the only one left to say so.
 *
 * 13.12.2026 22:18: the watch came down to 10 per cent and its own power saving stopped everything that runs on
 * it - the sensor's readings, the control of the pump, the low-glucose alarm. For seven and a half hours the pump
 * ran on its profile with nobody looking; the same happened twice more the next day (14:16, 20:37), each time
 * after a last report of 11 per cent. The phone did sound its "missed readings" alarm that night, from 22:46 until
 * the morning - through the media volume, which stood at zero.
 *
 * What the phone knows of the watch is the charge it last reported and when it last said anything. A watch that
 * falls silent with little charge left, and was not charging, has switched off. One that falls silent with plenty
 * has walked out of reach and minds the pump alone, which is no reason to wake anybody.
 *
 * By the owner's word of 15.12.2026: an alarm on the phone, at night only, and one that wakes him. By day he sees
 * it himself.
 */
object WatchOffAtNight {

    /** The watch stops at about 10 per cent; its last report was 11 each of the three times. */
    const val LOW_PERCENT = 15

    /**
     * Nothing heard from the watch for this long. In touch, the watch answers each lease, every two minutes; a link
     * that is half-open leaves gaps of five to seven until the guard restarts Bluetooth.
     */
    const val SILENT_MS = 10 * 60_000L

    const val NIGHT_FROM_HOUR = 22
    const val NIGHT_UNTIL_HOUR = 8

    /** While the watch stays off the alarm is given again this far apart, and no more than [MAX_ALARMS] times. */
    const val REPEAT_MS = 30 * 60_000L
    const val MAX_ALARMS = 3

    /**
     * What the watch last said of itself.
     *
     * @param charging the charge was going up when it last changed - the watch was on its charger
     */
    class Seen(val heardAtEpochMs: Long, val percent: Int?, val charging: Boolean) {

        fun toJson(): JSONObject = JSONObject().put("heardAt", heardAtEpochMs).put("charging", charging).also { json -> percent?.let { json.put("percent", it) } }

        override fun equals(other: Any?) = other is Seen && other.heardAtEpochMs == heardAtEpochMs && other.percent == percent && other.charging == charging
        override fun hashCode() = heardAtEpochMs.hashCode() * 31 + (percent ?: -1)
        override fun toString() = "Seen(heardAt=$heardAtEpochMs, percent=$percent, charging=$charging)"

        companion object {

            fun fromJson(json: JSONObject): Seen? =
                if (!json.has("heardAt")) null
                else Seen(json.getLong("heardAt"), if (json.has("percent")) json.getInt("percent") else null, json.optBoolean("charging", false))
        }
    }

    /** The alarms given for the silence that began at [silentSinceEpochMs]. */
    class Told(val silentSinceEpochMs: Long = 0L, val alarms: Int = 0, val lastAtEpochMs: Long = 0L) {

        fun toJson(): JSONObject = JSONObject().put("silentSince", silentSinceEpochMs).put("alarms", alarms).put("lastAt", lastAtEpochMs)

        override fun equals(other: Any?) = other is Told && other.silentSinceEpochMs == silentSinceEpochMs && other.alarms == alarms && other.lastAtEpochMs == lastAtEpochMs
        override fun hashCode() = silentSinceEpochMs.hashCode() * 31 + alarms
        override fun toString() = "Told(silentSince=$silentSinceEpochMs, alarms=$alarms, lastAt=$lastAtEpochMs)"

        companion object {

            fun fromJson(json: JSONObject) = Told(json.optLong("silentSince", 0L), json.optInt("alarms", 0), json.optLong("lastAt", 0L))
        }
    }

    /**
     * @param alarm to be sounded now
     * @param back the watch is heard again after an alarm: the alarm is taken away
     */
    class Step(val alarm: PumpAlerts.Notice?, val told: Told, val back: Boolean)

    /** [before] brought up to date with a word from the watch at [heardAtEpochMs] reporting [percent]. */
    fun seen(before: Seen?, heardAtEpochMs: Long, percent: Int?): Seen {
        val valid = percent?.takeIf { it in 0..100 }
        if (before == null) return Seen(heardAtEpochMs, valid, charging = false)
        if (heardAtEpochMs <= before.heardAtEpochMs) return before
        val known = before.percent
        val charging = when {
            valid == null || known == null -> before.charging
            valid > known                  -> true
            valid < known                  -> false
            else                           -> before.charging
        }
        return Seen(heardAtEpochMs, valid ?: known, charging)
    }

    fun isNight(nowEpochMs: Long, zone: TimeZone): Boolean {
        val hour = Calendar.getInstance(zone).apply { timeInMillis = nowEpochMs }.get(Calendar.HOUR_OF_DAY)
        return hour >= NIGHT_FROM_HOUR || hour < NIGHT_UNTIL_HOUR
    }

    /** Silent, and with so little charge when last heard that it has switched off rather than walked away. */
    fun switchedOff(nowEpochMs: Long, seen: Seen?): Boolean {
        val percent = seen?.percent ?: return false
        return percent <= LOW_PERCENT && !seen.charging && nowEpochMs - seen.heardAtEpochMs >= SILENT_MS
    }

    fun step(nowEpochMs: Long, zone: TimeZone, seen: Seen?, told: Told): Step {
        if (seen == null) return Step(null, told, back = false)
        val silentMs = nowEpochMs - seen.heardAtEpochMs
        if (silentMs < SILENT_MS) return Step(null, Told(), back = told.alarms > 0)
        if (!switchedOff(nowEpochMs, seen)) return Step(null, told, back = false)
        // A word from the watch in between makes this a new silence, counted anew.
        val mine = if (told.silentSinceEpochMs == seen.heardAtEpochMs) told else Told(seen.heardAtEpochMs)
        if (!isNight(nowEpochMs, zone)) return Step(null, mine, back = false)
        if (mine.alarms >= MAX_ALARMS) return Step(null, mine, back = false)
        if (mine.alarms > 0 && nowEpochMs - mine.lastAtEpochMs < REPEAT_MS) return Step(null, mine, back = false)
        return Step(notice(seen.percent!!, silentMs / 60_000L), Told(seen.heardAtEpochMs, mine.alarms + 1, nowEpochMs), back = false)
    }

    fun notice(percent: Int, silentMinutes: Long) = PumpAlerts.Notice(
        "Часы выключились",
        "Молчат ${span(silentMinutes)}, последний заряд $percent %. Сахар не читается и помпой никто не управляет: она идёт по базалу профиля. " +
            "Поставьте часы на зарядку — через несколько минут они заработают снова.",
        urgent = true
    )

    private fun span(minutes: Long) = if (minutes < 90) "$minutes мин" else "${minutes / 60} ч ${minutes % 60} мин"
}
