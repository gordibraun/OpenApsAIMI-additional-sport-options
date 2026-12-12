package app.aaps.pump.combowatch.executor

import app.aaps.pump.combowatch.protocol.BolusKind
import app.aaps.pump.combowatch.protocol.BolusReceipt
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A microbolus is not given on top of a bolus its calculation did not count.
 *
 * 27.11.2026, 18:45: the phone's loop worked out a microbolus of 0.3 U at 18:45:27 and sent it to the watch. At
 * 18:45:41 the owner gave 2.5 U with the pump's own buttons. The watch connected, the driver read the pump's
 * history as it does at every connection, found the 2.5 U - and the microbolus went in on top of it at 18:46:19,
 * because nothing looked at what the history had just shown. Ten times in November; the largest were 1.4 U
 * forty-three seconds after his 1.5 U (12.11, glucose 213, down to 71 later) and 1.3 U after 2.0 U (17.11).
 *
 * The phone holds microboluses back after a manual bolus, but it cannot hold back for one it has not heard of:
 * a bolus given on the pump is learned only when the watch next connects - which is the connection that
 * delivers the microbolus. So the check stands here, between the connection's reading of the history and the
 * delivery.
 *
 * Nor a dose the watch worked out for a meal ([calculated]). 12.12.2026, 13:00, the phone away: 6 g entered on
 * the watch, and the watch's calculation took off the insulin on board as it knew it - 0.6 U. The owner had given
 * 1.8 U with the pump's buttons at 12:40, and the watch had not been in touch with the pump since 12:33; the
 * history showed the 1.8 U at the connection that then gave 3.3 U on top of it. Glucose fell from 174 to 80 by
 * 14:40, with basal stopped for two hours and 11 g eaten on the way. Such a dose is stopped like the microbolus,
 * and the watch works it out again with the bolus counted.
 *
 * Only ever takes insulin away. A dose the owner typed in himself is his to give, whatever the history shows.
 * Whoever worked the amount out - the phone, or the watch on its own - hears of the bolus in the same answer and
 * counts it the next time.
 */
object UncountedBolus {

    /**
     * @param historyAtConnect the boluses the pump's history showed when this command's connection was made:
     *   by the driver's own bookkeeping, boluses nobody had been told of until now
     * @param calculated the amount of a [BolusKind.NORMAL] bolus came out of a calculation (see ComboCommand.calculated)
     * @return why this bolus is not given, for the answer to the command; null when nothing stands in its way
     */
    fun withhold(kind: BolusKind?, historyAtConnect: List<BolusReceipt>, calculated: Boolean = false): String? {
        if (historyAtConnect.isEmpty()) return null
        val prefix = when {
            kind == BolusKind.SMB                   -> PREFIX
            kind == BolusKind.NORMAL && calculated -> DOSE_PREFIX
            else                                    -> return null
        }
        val found = historyAtConnect.sortedBy { it.timestampEpochMs }
        val clock = SimpleDateFormat("HH:mm", Locale.US)
        fun units(tenthsIU: Int) = String.format(Locale.US, "%.1f", tenthsIU / 10.0).replace('.', ',')
        return if (found.size == 1)
            "$prefix: на помпе в ${clock.format(Date(found[0].timestampEpochMs))} введён болюс ${units(found[0].tenthsIU)} ЕД, которого не было в расчёте"
        else
            "$prefix: на помпе введены болюсы, которых не было в расчёте — " +
                found.joinToString(", ") { "${units(it.tenthsIU)} ЕД в ${clock.format(Date(it.timestampEpochMs))}" }
    }

    /** How the reason begins for a microbolus; what reads the answer can tell this refusal from a pump that failed. */
    const val PREFIX = "микродоза не подана"

    /** How the reason begins for a dose worked out for a meal; see [withhold]. */
    const val DOSE_PREFIX = "доза не подана"
}
