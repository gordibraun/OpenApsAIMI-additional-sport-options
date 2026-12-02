package app.aaps.pump.combowatch

/**
 * Which temporary basal an "ended" event of the pump may end.
 *
 * When the driver replaces one temporary basal by another it reports two events, in this order: the old one
 * ended, the new one started. Their times are the other way round: the start carries the moment before the
 * pump was programmed, the end the moment after - some twenty seconds later on the watch. AAPS files an end by
 * its time alone ("whatever runs at that moment ends there"), which is right the first time, while the old
 * basal is still the one on record. But events reach the phone at least once, not exactly once: the pair comes
 * in the command's answer and again in the watch's own event message whenever the acknowledgement has not got
 * back yet. The second time the end's moment lies inside the NEW basal, and AAPS cut that one short - to the
 * twenty seconds. The pump went on running it; the phone's records, and with them insulin on board and what
 * the loop believes is running, did not.
 *
 * Found on 16.11.2026: a 340 % basal ran on the pump for 15 minutes (07:24-07:39) and stood in the records as
 * 26 seconds, 0.7 U the loop did not count while glucose went from 111 to 47; at 07:33 the loop wanted the
 * profile's rate, believed nothing was running and sent nothing. Over six weeks about a third of all temporary
 * basals had been filed this way.
 *
 * So the order the pump reported things in is remembered: an end that comes before a start already filed, in
 * that order, and whose moment lies at or after that start, has nothing left to end - what it was about ended
 * where the start replaced it.
 *
 * Until 02.12.2026 only the newest start was remembered, which is enough while the phone is in touch: a copy
 * follows its original within a few events. After the watch has worked alone it is not. Everything it did comes
 * in one message, and that message comes twice when the first acknowledgement is late - 02.12.2026 at 19:00:46
 * and again at 19:01:23. By the second time the newest start on record was the 150 % of 18:56, and the copy of
 * "the stop of 18:15 ended at 18:35:37" - whose moment lies in the 50 % that began at 18:35:23 - was not held
 * against it: its moment is before 18:56. AAPS filed it, and the 50 % stood in the records as 14 seconds of
 * its 15 minutes. Only a basal that ran to its own end is open to this: one that was replaced carries the mark
 * of what replaced it, and AAPS leaves it alone. 30.11-02.12.2026: nine such records, 0.9 U of basal the phone
 * counted as given that was not. So every start of the last hours is remembered, and an end is held against
 * the one it would cut.
 *
 * @param load the starts filed so far, each as (its number in the watch's order, when it started), oldest first
 * @param save keeps them across restarts of the app: a copy of an end can arrive after one
 */
internal class TbrEventOrder(private val load: () -> List<Pair<Long, Long>>, private val save: (List<Pair<Long, Long>>) -> Unit) {

    private var starts: List<Pair<Long, Long>> = emptyList()
    private var loaded = false

    private fun known(): List<Pair<Long, Long>> {
        if (!loaded) {
            starts = runCatching(load).getOrDefault(emptyList()).sortedBy { it.first }.takeLast(KEEP)
            loaded = true
        }
        return starts
    }

    /** A start has been filed: [seq] is its number in the watch's order of events. */
    @Synchronized
    fun started(seq: Long, startedAtEpochMs: Long) {
        val known = known()
        // A copy of a start already on the list changes nothing.
        if (known.any { it.first == seq }) return
        val newest = known.lastOrNull()
        starts = when {
            // Numbers far below the known ones are not old copies: the watch began counting anew (its data was
            // cleared), and its order is the new one. What was remembered belongs to the old count.
            newest != null && newest.first - seq > SEQ_WINDOW -> listOf(seq to startedAtEpochMs)
            else                                              -> (known + (seq to startedAtEpochMs)).sortedBy { it.first }.takeLast(KEEP)
        }
        runCatching { save(starts) }
    }

    /**
     * True when the end numbered [seq] is of a basal that a start already filed has replaced, so that filing it
     * now would cut a basal that began after the one it was about: there is a start on record that the watch
     * reported after this end and whose moment is at or before the end's.
     */
    @Synchronized
    fun endIsOfAReplacedBasal(seq: Long, endedAtEpochMs: Long): Boolean =
        known().any { (startSeq, startedAt) -> seq < startSeq && startSeq - seq <= SEQ_WINDOW && startedAt <= endedAtEpochMs }

    companion object {

        /** Copies come within a few events of the original; a gap beyond this is the watch counting anew. */
        const val SEQ_WINDOW = 500L

        /** A day of the watch working alone is a hundred or two temporary basals; this many starts are kept. */
        const val KEEP = 300

        /** The list as one line of text, for the preferences: "number:time,number:time". */
        fun toText(starts: List<Pair<Long, Long>>): String = starts.joinToString(",") { "${it.first}:${it.second}" }

        fun fromText(text: String?): List<Pair<Long, Long>> = text.orEmpty().split(',').mapNotNull { item ->
            val at = item.indexOf(':')
            if (at <= 0) null else {
                val seq = item.substring(0, at).toLongOrNull()
                val time = item.substring(at + 1).toLongOrNull()
                if (seq == null || time == null) null else seq to time
            }
        }
    }
}
