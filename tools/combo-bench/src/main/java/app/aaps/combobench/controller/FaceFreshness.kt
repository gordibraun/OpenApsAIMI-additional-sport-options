package app.aaps.combobench.controller

/**
 * How old a forecast or an insulin figure may be and still stand on the face. 31.10.2026 10:18: the
 * phone had just gone quiet for a reinstall, the watch counted as alone, and the face took the
 * watch's last own forecast - from the evening before - showing «мин 98» at glucose 79 and
 * IOB 5.7 U (that forecast's 0.6 U plus every bolus since). Age limits keep that from happening.
 */
object FaceFreshness {

    /** The watch decides every reading or tick (five minutes); an own forecast older than this is from before the phone went quiet. */
    const val OWN_FORECAST_MS = 15 * 60_000L

    /** The phone's snapshot comes with every loop run; older than this, its forecast and carbs ask are history. */
    const val PHONE_FORECAST_MS = 30 * 60_000L

    /** Insulin on board decays slowly: the phone's figure plus the boluses since stays a fair base for hours. */
    const val PHONE_IOB_MS = 4 * 60 * 60_000L

    /** The two clocks may differ by a little; a figure stamped slightly in the future is still fresh. */
    const val CLOCK_TOLERANCE_MS = 3 * 60_000L

    /**
     * The phone files a bolus when the watch's report of it arrives. When the watch does not know when that was (its own
     * restart since), a loop run this soon after it learned of the bolus is taken to have missed it.
     */
    const val PHONE_BOOKS_MS = 3_000L

    /**
     * Whether a bolus is missing from an insulin figure made at [figureAtEpochMs] and so has to be added
     * to it on the face. The pump's time of the bolus does not tell: a dose is in the pump's history from
     * its first drop, half a minute before the phone hears of it, and a dose given by hand on the pump is
     * minutes old when the watch first reads it. What tells is when the watch learned of it - the earliest
     * the phone, or the watch's own forecast, can have counted it - and, for the phone, whether the report
     * has got through at all ([reportPending]). 12.11.2026: the face dropped a fresh bolus from IOB
     * whenever the phone's loop ran while it was still being delivered, and showed it again minutes later.
     *
     * Through is not yet filed: the phone files a reported bolus and only then says it has the report, so a figure is
     * known to count the bolus once it was made after that word came ([phoneFiledAtEpochMs]). Until 11.12.2026 a figure
     * three seconds younger than the watch's learning of the bolus was taken to count it; loop runs ten seconds after
     * still had not, and the face's insulin dropped by the dose for a couple of minutes - 13:18 that day 3.1 to 2.7 U
     * after a micro-dose of 0.4, 10.12 at 00:16 1.9 to 0.5 U after 1.4.
     */
    fun bolusMissingFromFigure(
        learnedAtEpochMs: Long, figureAtEpochMs: Long, byPhone: Boolean, reportPending: Boolean, phoneFiledAtEpochMs: Long? = null
    ): Boolean =
        if (byPhone) reportPending || figureAtEpochMs < (phoneFiledAtEpochMs ?: (learnedAtEpochMs + PHONE_BOOKS_MS))
        else figureAtEpochMs < learnedAtEpochMs

    /**
     * Whether the watch's own fresh figures stand on the face rather than the phone's: always while the watch stands in
     * for the phone, and otherwise as long as the phone has not made newer ones. When the phone comes back, its first
     * snapshots are those of its last run before it went - hours old, insulin and all. 11.12.2026 13:16 the face read
     * 7.7 U for a quarter of a minute with 2.6 U on board, 07.12 at 19:13 the same 7.7 U for three minutes with 5.6 on
     * board, and no carbohydrates at all, until the phone's first run.
     */
    fun ownStands(alone: Boolean, ownAtEpochMs: Long, phoneMadeAtEpochMs: Long?): Boolean =
        alone || phoneMadeAtEpochMs == null || ownAtEpochMs > phoneMadeAtEpochMs

    /** The phone's run gives its insulin activity every five minutes (RegulationSnapshot.insulinActivity). */
    const val ACTIVITY_STEP_MS = 5 * 60_000L

    /**
     * The phone's insulin figure carried on to [nowEpochMs] by the run's own activity curve ([activity], units per minute,
     * a value every [ACTIVITY_STEP_MS] from the run): less what has acted since - or more, where a stop of basal had
     * left it below nothing. The figure used to stand whole however old it was: 09.12.2026 at 16:27 a run of 25 minutes
     * before stood at 7.2 U, and the watch, taking over, showed 6.1 by the same insulin. Without a usable curve the
     * figure stands as it is.
     */
    fun phoneIobNow(iobU: Double, madeAtEpochMs: Long, nowEpochMs: Long, activity: List<Double>): Double {
        if (activity.isEmpty() || nowEpochMs <= madeAtEpochMs || activity.any { !it.isFinite() }) return iobU
        var acted = 0.0
        var at = madeAtEpochMs
        var index = 0
        while (at < nowEpochMs && index < activity.size) {
            val minutes = minOf(ACTIVITY_STEP_MS, nowEpochMs - at) / 60_000.0
            acted += activity[index] * minutes
            at += ACTIVITY_STEP_MS
            index++
        }
        return iobU - acted
    }

    /** The phone samples its insulin curve every two and a half minutes (RegulationSnapshot.insulinRemaining). */
    const val CURVE_SAMPLE_MS = 150_000L

    /**
     * Carbohydrates on board for the face, grams; null when nobody's count can stand there.
     *
     * With the phone leading: its own count, plus what was entered on this watch after that count was made - the
     * phone hears of those with the next lease. With the watch standing in for it ([ownFigure]): the watch's own
     * count from its last forecast - what the phone's last run had, absorbed on, and everything entered on the
     * watch since - plus what was entered after that forecast. Until 07.12.2026 the watch on its own showed none
     * at all: 06.12, 14:56-17:13, five meals entered on the watch with the phone away left no trace on the screen,
     * and a sixth showed for the minute its dose took.
     */
    fun carbsOnBoardG(ownFigure: Boolean, ownCobG: Double?, enteredSinceOwnG: Int, phoneCobG: Double?, enteredSincePhoneG: Int): Double? =
        if (ownFigure) ownCobG?.takeIf { it.isFinite() }?.let { it.coerceAtLeast(0.0) + enteredSinceOwnG }
        else phoneCobG?.takeIf { it.isFinite() }?.let { it + enteredSincePhoneG }

    /**
     * The share of a bolus that still belongs in insulin on board [ageMs] after it was given, by the phone's own
     * insulin curve ([remaining], a sample every [CURVE_SAMPLE_MS] from the moment of the dose). A bolus missing
     * from a figure is added to the face with this share, not whole: 06.12.2026 19:02, the phone back after four
     * hours, the face read 13.4 U - every bolus of those hours in full on top of the phone's figure - with 3.4 U
     * on board. Without a curve the whole bolus stands, as it did.
     */
    fun leftOfBolus(ageMs: Long, remaining: List<Double>): Double {
        if (remaining.isEmpty() || ageMs <= 0L) return 1.0
        val position = ageMs.toDouble() / CURVE_SAMPLE_MS
        if (position >= remaining.lastIndex) return 0.0
        val lower = position.toInt()
        val value = remaining[lower] + (remaining[lower + 1] - remaining[lower]) * (position - lower)
        return if (value.isFinite()) value.coerceIn(0.0, 1.0) else 1.0
    }

    fun ownUsable(now: Long, at: Long): Boolean = at > 0L && now - at in -CLOCK_TOLERANCE_MS..OWN_FORECAST_MS
    fun phoneForecastUsable(now: Long, madeAt: Long): Boolean = madeAt > 0L && now - madeAt in -CLOCK_TOLERANCE_MS..PHONE_FORECAST_MS
    fun phoneIobUsable(now: Long, madeAt: Long): Boolean = madeAt > 0L && now - madeAt in -CLOCK_TOLERANCE_MS..PHONE_IOB_MS
}
