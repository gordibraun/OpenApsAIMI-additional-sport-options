package app.aaps.pump.combowatch.protocol

/**
 * The watch's own battery while the phone is away.
 *
 * Every command to the pump goes through the watch, and with the phone away the watch is also the only one
 * deciding them. When it switches off, the pump runs on at its profile basal with nobody watching: 13.11.2026
 * the watch went down twice from an empty battery, once at 02:27 for four hours. The watch's own system says
 * "battery low" like any watch; this says what it means here and what to do, twice in a discharge - at
 * [LOW_PERCENT] and at [VERY_LOW_PERCENT] - and only while the phone has been silent for [PHONE_AWAY_MS].
 * On its charger, by the bed or the desk, the watch goes on reading the sensor and minding the pump.
 */
object WatchBattery {

    const val LOW_PERCENT = 25
    const val VERY_LOW_PERCENT = 15

    /** On the charger, or back at this much, the discharge is over: the next one is told of anew. */
    const val FORGET_FROM_PERCENT = 35

    /** The phone counts as away once nothing has been heard from it for this long. */
    const val PHONE_AWAY_MS = 20 * 60_000L

    /** Nothing said yet in this discharge, the first notice given, the second given. */
    const val TOLD_NOTHING = 0
    const val TOLD_LOW = 1
    const val TOLD_VERY_LOW = 2

    class Step(val notice: PumpAlerts.Notice?, val told: Int)

    /**
     * @param percent the battery now; null when the system does not say
     * @param phoneSilentMs how long ago the phone was last heard; null when it never was
     * @param told what this discharge has been told of already, one of the TOLD_ constants
     */
    fun step(percent: Int?, charging: Boolean, phoneSilentMs: Long?, told: Int): Step {
        if (percent == null || percent !in 0..100) return Step(null, told)
        if (charging || percent >= FORGET_FROM_PERCENT) return Step(null, TOLD_NOTHING)
        val phoneAway = phoneSilentMs == null || phoneSilentMs >= PHONE_AWAY_MS
        if (!phoneAway) return Step(null, told)
        return when {
            percent <= VERY_LOW_PERCENT && told < TOLD_VERY_LOW -> Step(veryLow(percent), TOLD_VERY_LOW)
            percent <= LOW_PERCENT && told < TOLD_LOW           -> Step(low(percent), TOLD_LOW)
            else                                                -> Step(null, told)
        }
    }

    fun low(percent: Int) = PumpAlerts.Notice(
        "Заряд часов $percent %",
        "Телефона рядом нет: помпой управляют только часы. Поставьте их на зарядку рядом с собой — на зарядке они продолжают работать.",
        urgent = false
    )

    fun veryLow(percent: Int) = PumpAlerts.Notice(
        "Заряд часов $percent %: скоро выключатся",
        "Телефона рядом нет. Когда часы выключатся, помпа останется на базале по профилю, без управления и без тревог. Поставьте часы на зарядку рядом с собой.",
        urgent = true
    )
}
