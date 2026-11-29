package app.aaps.pump.combowatch.protocol

import org.json.JSONObject
import java.util.TimeZone

/**
 * What the pump says about itself that the owner has to act on, in his words.
 *
 * 26-28.11.2026: the pump's battery read "low" in every reading of it from 26.11 19:26. On the phone that was
 * "25 %" on the pump's tab and nothing else; the watch said nothing at all. On 28.11 at 23:41 the pump stopped
 * with E2 - battery empty. That reached the phone as "pump not reached: AlertScreenException: RT alert screen
 * appeared with content: Error(code=2, state=ERROR_TEXT)", twice, with half an hour of no insulin around it.
 *
 * Two kinds of things are told here, and they are told differently:
 *  - a supply running down - the battery low, the cartridge low. Nothing has stopped yet. Said once when it is
 *    first seen and then not more often than every [SUPPLY_REPEAT_MS], and not at night.
 *  - the pump stopped, or about to stop: an error screen, a battery that reads empty. Said at once, at any hour.
 *
 * Phone and watch both read their words from here, so the two never say different things about one pump.
 * Nothing in this file decides anything about insulin.
 */
object PumpAlerts {

    /**
     * An alert screen the driver met and could not put away: an error, with which the pump has stopped
     * delivering, or a warning it does not know how to answer. (The warnings it does know - W1 cartridge low,
     * W2 battery low, W3, W6, W7, W8 - it confirms itself and they never get here.)
     */
    data class Screen(val error: Boolean, val code: Int) {

        /** As the pump shows it: E2, W4. */
        val label: String get() = (if (error) "E" else "W") + code
    }

    /** What to tell the owner: [title] to show large, [text] with what to do. [urgent] is for a pump that has stopped or is about to. */
    class Notice(val title: String, val text: String, val urgent: Boolean) {

        /** Both in one line, where there is one line. */
        val full: String get() = "$title. $text"
    }

    /**
     * The screen named in a command's failure, as the driver words it:
     * "... AlertScreenException: RT alert screen appeared with content: Error(code=2, state=ERROR_TEXT)".
     */
    fun screenIn(reason: String?): Screen? {
        val found = SCREEN.find(reason ?: return null) ?: return null
        val code = found.groupValues[2].toIntOrNull() ?: return null
        return Screen(error = found.groupValues[1] == "Error", code = code)
    }

    private val SCREEN = Regex("""\b(Error|Warning)\(code=(\d+)""")

    /**
     * The owner's words for a screen. Only the errors whose meaning the pump's own driver names are named
     * here; any other is shown by its code, with a look at the pump asked for - a guessed meaning would be worse
     * than none.
     */
    fun notice(screen: Screen): Notice {
        if (!screen.error) return Notice(
            "Помпа показывает предупреждение ${screen.label}",
            "Подтвердите его на помпе: пока оно на экране, часы не могут ей управлять.",
            urgent = false
        )
        val restart = "Инсулин не подаётся, пока помпу не запустить заново."
        val (what, todo) = when (screen.code) {
            1    -> "картридж пуст" to "Замените картридж."
            2    -> "батарейка пуста" to "Замените батарейку."
            4    -> "закупорка" to "Замените инфузионный набор."
            5    -> "срок работы помпы истёк" to "Посмотрите на экран помпы."
            6    -> "механическая ошибка" to "Посмотрите на экран помпы."
            7    -> "электронная ошибка" to "Посмотрите на экран помпы."
            8    -> "сбой питания" to "Проверьте батарейку, время и дату на помпе."
            9    -> "срок подменной помпы истёк" to "Посмотрите на экран помпы."
            10   -> "ошибка картриджа" to "Переустановите картридж."
            11   -> "набор не заполнен" to "Заполните инфузионный набор."
            else -> null to "Посмотрите на экран помпы."
        }
        return Notice(
            if (what != null) "Помпа остановилась: $what (${screen.label})" else "Помпа остановилась: ошибка ${screen.label}",
            "$todo $restart",
            urgent = true
        )
    }

    /**
     * How long the same screen is not announced again while commands keep failing on it. A stopped pump: a
     * quarter of an hour - time to change a battery without the alarm starting over, and no longer. A warning
     * the driver cannot put away stops nothing but the loop's commands: once an hour.
     */
    fun repeatAfterMs(screen: Screen): Long = if (screen.error) SCREEN_REPEAT_MS else WARNING_REPEAT_MS

    // ---- supplies: the battery and the cartridge ----------------------------------------------------------------

    enum class Supply { BATTERY, RESERVOIR }

    /**
     * What has been said so far, and since when each supply has been low. Plain data, kept between runs: a
     * reminder is counted from the last one, also across a restart of the app.
     */
    data class Told(
        val batteryLowSinceEpochMs: Long = 0L,
        val batteryToldAtEpochMs: Long = 0L,
        val batteryEmptyToldAtEpochMs: Long = 0L,
        val reservoirLowSinceEpochMs: Long = 0L,
        /** The amount at which the cartridge was first seen low, or at which the pump itself warned; a refill is told from it. */
        val reservoirLowAtUnits: Int = 0,
        val reservoirToldAtEpochMs: Long = 0L
    ) {

        fun toJson(): JSONObject = JSONObject()
            .put("batteryLowSince", batteryLowSinceEpochMs).put("batteryToldAt", batteryToldAtEpochMs).put("batteryEmptyToldAt", batteryEmptyToldAtEpochMs)
            .put("reservoirLowSince", reservoirLowSinceEpochMs).put("reservoirLowAtUnits", reservoirLowAtUnits).put("reservoirToldAt", reservoirToldAtEpochMs)

        companion object {

            fun fromJson(o: JSONObject) = Told(
                o.optLong("batteryLowSince"), o.optLong("batteryToldAt"), o.optLong("batteryEmptyToldAt"),
                o.optLong("reservoirLowSince"), o.optInt("reservoirLowAtUnits"), o.optLong("reservoirToldAt")
            )
        }
    }

    /** What one look at the pump's supplies leads to: what to say now, what is no longer true, and what to remember. */
    class Step(val notices: List<Pair<Supply, Notice>>, val cleared: Set<Supply>, val told: Told)

    /**
     * One look at the supplies, as the last reading of the pump has them.
     *
     * @param batteryState the driver's name for the battery symbol: FULL_BATTERY, LOW_BATTERY, NO_BATTERY; null when not known
     * @param reservoirUnits whole units left in the cartridge; null when not known
     * @param pumpWarned what the pump itself has just warned of (its W1 or W2, which the driver confirms for the
     *   owner): that opens the matter even where the reading does not show it yet - the pump's own threshold for
     *   the cartridge may be higher than [RESERVOIR_LOW_U]
     */
    fun supplies(
        nowEpochMs: Long, zone: TimeZone, batteryState: String?, reservoirUnits: Int?, told: Told, pumpWarned: Set<Supply> = emptySet()
    ): Step {
        val hour = Math.floorMod(nowEpochMs + zone.getOffset(nowEpochMs), DAY_MS) / HOUR_MS
        val notices = ArrayList<Pair<Supply, Notice>>()
        val cleared = HashSet<Supply>()
        var next = told

        /** The first word about something is held back only in the dead of night; a reminder keeps to the day. */
        fun due(sinceEpochMs: Long, toldAtEpochMs: Long): Boolean =
            if (toldAtEpochMs < sinceEpochMs || toldAtEpochMs <= 0L) hour in FIRST_FROM_HOUR until FIRST_UNTIL_HOUR
            else nowEpochMs - toldAtEpochMs >= SUPPLY_REPEAT_MS && hour in REPEAT_FROM_HOUR until REPEAT_UNTIL_HOUR

        // ---- battery
        val batteryLow = batteryState == LOW_BATTERY || batteryState == NO_BATTERY || Supply.BATTERY in pumpWarned
        when {
            batteryLow                    -> {
                val since = next.batteryLowSinceEpochMs.takeIf { it > 0L } ?: nowEpochMs
                next = next.copy(batteryLowSinceEpochMs = since)
                if (batteryState == NO_BATTERY) {
                    if (next.batteryEmptyToldAtEpochMs < since || nowEpochMs - next.batteryEmptyToldAtEpochMs >= EMPTY_REPEAT_MS) {
                        notices += Supply.BATTERY to batteryEmpty()
                        next = next.copy(batteryEmptyToldAtEpochMs = nowEpochMs, batteryToldAtEpochMs = nowEpochMs)
                    }
                } else if (due(since, next.batteryToldAtEpochMs)) {
                    notices += Supply.BATTERY to batteryLow((nowEpochMs - since) / HOUR_MS)
                    next = next.copy(batteryToldAtEpochMs = nowEpochMs)
                }
            }

            batteryState == FULL_BATTERY  -> if (next.batteryLowSinceEpochMs > 0L) {
                cleared += Supply.BATTERY
                next = next.copy(batteryLowSinceEpochMs = 0L, batteryToldAtEpochMs = 0L, batteryEmptyToldAtEpochMs = 0L)
            }
            // Not known: what was known before stands.
        }

        // ---- cartridge
        val open = next.reservoirLowSinceEpochMs > 0L
        when {
            // More than it held when it ran low: a new cartridge.
            open && reservoirUnits != null && next.reservoirLowAtUnits != UNITS_NOT_KNOWN && reservoirUnits > next.reservoirLowAtUnits + REFILL_MARGIN_U -> {
                cleared += Supply.RESERVOIR
                next = next.copy(reservoirLowSinceEpochMs = 0L, reservoirLowAtUnits = 0, reservoirToldAtEpochMs = 0L)
            }

            open || (reservoirUnits != null && reservoirUnits <= RESERVOIR_LOW_U) || Supply.RESERVOIR in pumpWarned                                      -> {
                if (!open) next = next.copy(reservoirLowSinceEpochMs = nowEpochMs, reservoirLowAtUnits = reservoirUnits ?: UNITS_NOT_KNOWN)
                // The pump warned before the amount was read: the first reading after it is the amount it warned at.
                else if (next.reservoirLowAtUnits == UNITS_NOT_KNOWN && reservoirUnits != null) next = next.copy(reservoirLowAtUnits = reservoirUnits)
                if (due(next.reservoirLowSinceEpochMs, next.reservoirToldAtEpochMs)) {
                    notices += Supply.RESERVOIR to reservoirLow(reservoirUnits)
                    next = next.copy(reservoirToldAtEpochMs = nowEpochMs)
                }
            }
        }
        return Step(notices, cleared, next)
    }

    /** The battery symbol on the pump shows "low". [lowForHours] is said once it is long enough to matter. */
    fun batteryLow(lowForHours: Long = 0L) = Notice(
        "Батарейка помпы садится",
        "Замените её заранее: когда она сядет совсем, помпа остановится." + if (lowForHours >= LONG_LOW_HOURS) " Садится уже $lowForHours ч." else "",
        urgent = false
    )

    /** The battery symbol on the pump shows "empty": the stop with E2 is next. */
    fun batteryEmpty() = Notice("Батарейка помпы почти пуста", "Замените её сейчас: помпа вот-вот остановится.", urgent = true)

    fun reservoirLow(units: Int?) = Notice(if (units != null) "В помпе мало инсулина: $units ЕД" else "В помпе мало инсулина", "Замените картридж заранее.", urgent = false)

    /**
     * A word for the watch face in place of «помпа ✓» while something about the pump wants the owner, or null
     * when nothing does. A stopped pump first, then the battery, then the cartridge.
     */
    fun faceWord(screen: Screen?, batteryState: String?, reservoirUnits: Int?, told: Told = Told()): String? = when {
        screen?.error == true                                                                  -> "стоп ${screen.label}"
        screen != null                                                                         -> "помпа ${screen.label}"
        batteryState == NO_BATTERY || batteryState == LOW_BATTERY                              -> "бат.помпы"
        reservoirUnits != null && (reservoirUnits <= RESERVOIR_LOW_U || told.reservoirLowSinceEpochMs > 0L) -> "картридж"
        else                                                                                   -> null
    }

    /** The same, in words, for the face's long text. */
    fun faceWords(screen: Screen?, batteryState: String?, reservoirUnits: Int?, told: Told = Told()): String? = when {
        screen != null                                            -> notice(screen).title.replaceFirstChar { it.lowercase() }
        batteryState == NO_BATTERY                                -> "батарейка помпы почти пуста"
        batteryState == LOW_BATTERY                               -> "батарейка помпы садится"
        faceWord(null, null, reservoirUnits, told) != null        -> "в помпе мало инсулина: $reservoirUnits ЕД"
        else                                                      -> null
    }

    const val FULL_BATTERY = "FULL_BATTERY"
    const val LOW_BATTERY = "LOW_BATTERY"
    const val NO_BATTERY = "NO_BATTERY"

    /** About ten hours of this pump's use: time enough to change the cartridge when it suits. */
    const val RESERVOIR_LOW_U = 20

    /** A cartridge that holds this much more than when it ran low has been changed. */
    const val REFILL_MARGIN_U = 10

    /** In [Told.reservoirLowAtUnits]: the pump warned of its cartridge before the amount in it was read. */
    const val UNITS_NOT_KNOWN = -1

    /** The owner's bound for anything that speaks to him of its own accord (16.11.2026): not more often than once in six hours. */
    const val SUPPLY_REPEAT_MS = 6 * 3_600_000L

    /** A battery that reads empty is minutes or hours from stopping the pump: said again until it is changed. */
    const val EMPTY_REPEAT_MS = 30 * 60_000L

    const val SCREEN_REPEAT_MS = 15 * 60_000L
    const val WARNING_REPEAT_MS = 60 * 60_000L

    /** From this many hours on, the reminder says how long the battery has been low. */
    const val LONG_LOW_HOURS = 12L

    /** The first word about a supply: any time but the dead of night. Then he can still change it before sleep. */
    const val FIRST_FROM_HOUR = 8L
    const val FIRST_UNTIL_HOUR = 23L

    /** Reminders: by day only, as for everything that reminds. */
    const val REPEAT_FROM_HOUR = 9L
    const val REPEAT_UNTIL_HOUR = 21L

    private const val HOUR_MS = 3_600_000L
    private const val DAY_MS = 86_400_000L
}
