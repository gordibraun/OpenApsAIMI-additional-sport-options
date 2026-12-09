package app.aaps.combobench

/**
 * The owner's "yes" to a dose on the watch: three quick taps on the button, each within [GAP_MS] of the
 * one before. A pause starts the count again, so the answer is always the same three presses.
 *
 * Until 09.12.2026 it was a press and then another, no sooner than a second and a half and no later than
 * twenty seconds after the first: a quick second press was dropped without a word, a slow one asked the
 * question again, and how many presses a dose took depended on their rhythm. That morning a meal dose
 * was never given - the screen stood at its question, and the owner dosed from the pump.
 */
internal class DoseTaps(private val gapMs: Long = GAP_MS) {

    private var counted = 0
    private var lastAtMs = 0L

    /** Taps of the series still open at [nowElapsedMs]: none once the last of them is older than the gap. */
    fun open(nowElapsedMs: Long): Int = if (counted > 0 && nowElapsedMs - lastAtMs <= gapMs) counted else 0

    /** A tap at [nowElapsedMs]. True when it is the third of a quick series: the confirmation, and the count is empty again. */
    fun tap(nowElapsedMs: Long): Boolean {
        counted = open(nowElapsedMs) + 1
        lastAtMs = nowElapsedMs
        if (counted < TAPS) return false
        counted = 0
        return true
    }

    fun clear() { counted = 0 }

    companion object {

        const val TAPS = 3
        const val GAP_MS = 1_000L
    }
}

/**
 * A dose worked out on the watch is a question about this minute. It stands for [VALID_MS]; after that
 * the screen closes it and offers to work it out again, so that a screen left open - under another one,
 * or behind the watch face - cannot give an old dose into a changed situation.
 */
internal object DoseQuestion {

    const val VALID_MS = 3 * 60_000L

    fun stale(askedAtElapsedMs: Long, nowElapsedMs: Long): Boolean = nowElapsedMs - askedAtElapsedMs >= VALID_MS

    /** What the button says: the dose, or how many of the three taps are still to come. */
    fun buttonText(units: String, carbsG: Int, manual: Boolean, noInsulin: Boolean, counted: Int): String = when {
        noInsulin    -> "Записать $carbsG г без инсулина"
        counted >= 2 -> "Ещё одно нажатие: $units ЕД"
        counted == 1 -> "Ещё два нажатия: $units ЕД"
        manual       -> "Подать $units ЕД"
        else         -> "Подать $units ЕД и записать $carbsG г"
    }

    /** The line over the button, which the finger does not cover. One line whatever it says: the button must not move under the taps. */
    fun hint(noInsulin: Boolean, counted: Int): String = when {
        noInsulin    -> ""
        counted >= 2 -> "Ещё одно…"
        counted == 1 -> "Ещё два…"
        else         -> "Три быстрых нажатия"
    }
}
