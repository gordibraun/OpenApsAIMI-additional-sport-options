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
 * Only ever takes insulin away, and only the loop's own: a dose the owner asked for himself is his to give.
 * Whoever worked the microbolus out - the phone, or the watch on its own - hears of the bolus in the same answer
 * and counts it the next time.
 */
object UncountedBolus {

    /**
     * @param historyAtConnect the boluses the pump's history showed when this command's connection was made:
     *   by the driver's own bookkeeping, boluses nobody had been told of until now
     * @return why this bolus is not given, for the answer to the command; null when nothing stands in its way
     */
    fun withhold(kind: BolusKind?, historyAtConnect: List<BolusReceipt>): String? {
        if (kind != BolusKind.SMB || historyAtConnect.isEmpty()) return null
        val found = historyAtConnect.sortedBy { it.timestampEpochMs }
        val clock = SimpleDateFormat("HH:mm", Locale.US)
        fun units(tenthsIU: Int) = String.format(Locale.US, "%.1f", tenthsIU / 10.0).replace('.', ',')
        return if (found.size == 1)
            "$PREFIX: на помпе в ${clock.format(Date(found[0].timestampEpochMs))} введён болюс ${units(found[0].tenthsIU)} ЕД, которого не было в расчёте"
        else
            "$PREFIX: на помпе введены болюсы, которых не было в расчёте — " +
                found.joinToString(", ") { "${units(it.tenthsIU)} ЕД в ${clock.format(Date(it.timestampEpochMs))}" }
    }

    /** How the reason begins; what reads the answer can tell this refusal from a pump that failed. */
    const val PREFIX = "микродоза не подана"
}
