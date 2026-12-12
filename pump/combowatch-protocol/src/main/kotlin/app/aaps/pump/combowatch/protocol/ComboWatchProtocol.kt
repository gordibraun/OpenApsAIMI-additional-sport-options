package app.aaps.pump.combowatch.protocol

import org.json.JSONArray
import org.json.JSONObject

/**
 * The wire format between the phone (which decides) and the watch (which holds the pump
 * pairing and executes). Both sides depend on this file and on nothing else of each other.
 *
 * Two rules shape everything here:
 *
 * 1. The pump accepts one remote terminal. Two controllers that both believe they own the
 *    pump is the worst failure this design can have, so ownership is a *lease* the phone
 *    grants and the watch lets expire. A watch with no live lease refuses every therapy
 *    command. Silence therefore disables the watch instead of enabling it.
 *
 * 2. A command whose outcome is unclear must never be retried blindly. [Outcome.UNKNOWN]
 *    is a first-class answer, and the only way out of it is reading the pump back.
 */
object ComboWatchProtocol {

    /** Data layer paths. Phone and watch must agree on these exactly. */
    const val PATH_LEASE = "/combowatch/lease"
    const val PATH_COMMAND = "/combowatch/command"
    const val PATH_RESULT = "/combowatch/result"
    const val PATH_HEARTBEAT = "/combowatch/heartbeat"
    const val PATH_EVENTS = "/combowatch/events"
    const val PATH_EVENTS_ACK = "/combowatch/events-ack"

    /** Capability the watch advertises once its executor is installed and paired to a pump. */
    const val CAPABILITY_EXECUTOR = "combowatch_executor"

    const val PROTOCOL_VERSION = 1

    /**
     * What a watch says it can do beyond the first set of commands, in [WatchHeartbeat.capabilities]. A command
     * of a newer kind is sent only to a watch that names it: an older build does not know the kind at all.
     */
    const val CAN_SET_BASAL_PROFILE = "set-basal-profile"
}

/**
 * What the phone is allowed to ask for. Deliberately not the whole [app.aaps.core.interfaces.pump.Pump]
 * surface: anything absent here cannot be expressed on the wire at all.
 */
enum class CommandKind {
    /** Read pump state. Never changes delivery, so it is the one command a locked watch may still run. */
    STATUS,

    /** Set a temporary basal rate, [ComboCommand.percentage] % for [ComboCommand.durationMinutes]. */
    SET_TBR,

    /**
     * End the running temporary basal the way AAPS does it. With [ComboCommand.force100Percent]
     * the TBR is really cancelled (the pump raises its W6 warning); without it the driver sets a
     * 15-minute 90 % / 110 % TBR instead, which is what AAPS normally asks for.
     */
    CANCEL_TBR,

    /** Deliver a standard bolus of [ComboCommand.bolusTenthsIU] tenths of a unit. */
    DELIVER_BOLUS,

    /**
     * Program the pump's basal profile: [ComboCommand.basalProfileFactors], 24 hourly rates in 0.001 U/h.
     *
     * The pump keeps the new profile only at the confirming press that ends the walk through its 24 screens, so a
     * walk that breaks off leaves the old profile in place. Whatever the walk reported, the watch then reads all
     * 24 hours back from the pump on a connection of its own, and the answer is what that reading shows.
     */
    SET_BASAL_PROFILE
}

/** Why a temporary basal is being set, so the watch's driver records the same type the phone would. */
enum class TbrKind { NORMAL, SUPERBOLUS, EMULATED_STOP }

/** What a bolus is for. SMB is the loop's own microbolus. */
enum class BolusKind { NORMAL, SMB, PRIMING }

/**
 * A lease naming the watch as the pump's controller.
 *
 * The phone renews it while its active pump plugin is the watch-backed one. When the user
 * switches back to driving the pump directly, the phone stops renewing and the lease lapses
 * on its own — no message needs to arrive for the watch to stand down, which is what makes
 * the switch safe even if the two devices are out of contact at that moment.
 */
data class ControlLease(
    val generation: Long,
    val issuedAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val pumpSerial: String,
    /** False revokes immediately rather than waiting for [expiresAtEpochMs]. */
    val controllerIsWatch: Boolean,
    /**
     * The largest single bolus the phone may ask for under this lease, in tenths of a unit: the
     * owner's own "max bolus" from the phone's safety settings, which every bolus is held to
     * before it is asked for. The watch lets nothing larger through whatever a message says; a
     * lease without it leaves the watch's own, smaller limit in force.
     */
    val maxBolusTenthsIU: Int? = null
) {
    fun liveAt(nowEpochMs: Long): Boolean = controllerIsWatch && nowEpochMs < expiresAtEpochMs

    fun toJson(): JSONObject = JSONObject()
        .put("version", ComboWatchProtocol.PROTOCOL_VERSION)
        .put("generation", generation)
        .put("issuedAt", issuedAtEpochMs)
        .put("expiresAt", expiresAtEpochMs)
        .put("pumpSerial", pumpSerial)
        .put("controllerIsWatch", controllerIsWatch)
        .apply { maxBolusTenthsIU?.let { put("maxBolusTenthsIU", it) } }

    companion object {

        fun fromJson(json: JSONObject) = ControlLease(
            generation = json.getLong("generation"),
            issuedAtEpochMs = json.getLong("issuedAt"),
            expiresAtEpochMs = json.getLong("expiresAt"),
            pumpSerial = json.getString("pumpSerial"),
            controllerIsWatch = json.getBoolean("controllerIsWatch"),
            maxBolusTenthsIU = json.optIntOrNull("maxBolusTenthsIU")
        )
    }
}

/**
 * One request. [id] is the idempotency key: the watch records it before touching the pump and
 * never executes the same id twice, however many times the phone resends it.
 *
 * [expiresAtEpochMs] exists because the watch's alarms were measured arriving 7 to 224 s late.
 * A stop that lands minutes after it was decided is a dosing error, not a slow success, so the
 * watch drops an expired command and says so rather than running it.
 */
data class ComboCommand(
    val id: String,
    val leaseGeneration: Long,
    val kind: CommandKind,
    val issuedAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val percentage: Int? = null,
    val durationMinutes: Int? = null,
    val tbrKind: TbrKind? = null,
    val force100Percent: Boolean? = null,
    /** Bolus amount in tenths of a unit, the Combo's own resolution: 3 means 0.3 U. */
    val bolusTenthsIU: Int? = null,
    val bolusKind: BolusKind? = null,
    /** For [CommandKind.SET_BASAL_PROFILE]: the 24 hourly rates from midnight, in 0.001 U/h. */
    val basalProfileFactors: List<Int>? = null,
    /**
     * For a [BolusKind.NORMAL] bolus: the amount came out of a calculation that took the insulin on board as it
     * knew it, so a bolus the pump's history shows that the calculation did not hold stops it (see the
     * executor's UncountedBolus). A dose the owner typed in himself goes without it. Absent means no.
     */
    val calculated: Boolean? = null
) {

    fun toJson(): JSONObject = JSONObject()
        .put("version", ComboWatchProtocol.PROTOCOL_VERSION)
        .put("id", id)
        .put("leaseGeneration", leaseGeneration)
        .put("kind", kind.name)
        .put("issuedAt", issuedAtEpochMs)
        .put("expiresAt", expiresAtEpochMs)
        .apply {
            percentage?.let { put("percentage", it) }
            durationMinutes?.let { put("durationMinutes", it) }
            tbrKind?.let { put("tbrKind", it.name) }
            force100Percent?.let { put("force100Percent", it) }
            bolusTenthsIU?.let { put("bolusTenthsIU", it) }
            bolusKind?.let { put("bolusKind", it.name) }
            basalProfileFactors?.let { factors -> put("basalProfileFactors", JSONArray().apply { factors.forEach { put(it) } }) }
            calculated?.let { put("calculated", it) }
        }

    companion object {

        fun fromJson(json: JSONObject) = ComboCommand(
            id = json.getString("id"),
            leaseGeneration = json.getLong("leaseGeneration"),
            kind = CommandKind.valueOf(json.getString("kind")),
            issuedAtEpochMs = json.getLong("issuedAt"),
            expiresAtEpochMs = json.getLong("expiresAt"),
            percentage = json.optIntOrNull("percentage"),
            durationMinutes = json.optIntOrNull("durationMinutes"),
            tbrKind = if (json.has("tbrKind")) TbrKind.valueOf(json.getString("tbrKind")) else null,
            force100Percent = if (json.has("force100Percent")) json.getBoolean("force100Percent") else null,
            bolusTenthsIU = json.optIntOrNull("bolusTenthsIU"),
            bolusKind = if (json.has("bolusKind")) BolusKind.valueOf(json.getString("bolusKind")) else null,
            basalProfileFactors = json.optJSONArray("basalProfileFactors")?.let { array -> List(array.length()) { array.getInt(it) } },
            calculated = if (json.has("calculated")) json.getBoolean("calculated") else null
        )
    }
}

/**
 * How a command ended.
 *
 * [UNKNOWN] is the important one and is not a synonym for failure: the link died at a moment
 * when the pump may or may not have applied the change. The phone must not resend, and must
 * not assume either outcome; the watch clears it by reading the pump back.
 */
enum class Outcome {
    /** The pump was changed, and the change was read back from the pump to confirm it. */
    DONE,

    /** Nothing was sent: no lease, command expired, executor busy, or the kind is not allowed. */
    REFUSED,

    /** Reached the pump but the command did not take effect. Delivery is unchanged. */
    FAILED,

    /** Outcome not established. Delivery may or may not have changed. */
    UNKNOWN
}

/** Everything the phone needs to keep its own records right after the watch touched the pump. */
data class PumpSnapshot(
    val readAtEpochMs: Long,
    val tbrRunning: Boolean,
    val tbrPercentage: Int?,
    val tbrRemainingMinutes: Int?,
    val reservoirUnits: Int?,
    val batteryState: String?,
    val pumpSerial: String?,
    /**
     * The 24 hourly basal factors programmed on the pump, in 0.001 U/h, when the watch has read
     * them. The phone compares them with its own profile, since every TBR percentage is relative
     * to what the pump actually delivers as 100 %.
     */
    val basalProfileFactors: List<Int>? = null
) {

    fun toJson(): JSONObject = JSONObject()
        .put("readAt", readAtEpochMs)
        .put("tbrRunning", tbrRunning)
        .apply {
            tbrPercentage?.let { put("tbrPercentage", it) }
            tbrRemainingMinutes?.let { put("tbrRemainingMinutes", it) }
            reservoirUnits?.let { put("reservoirUnits", it) }
            batteryState?.let { put("batteryState", it) }
            pumpSerial?.let { put("pumpSerial", it) }
            basalProfileFactors?.let { factors -> put("basalProfileFactors", JSONArray().apply { factors.forEach { put(it) } }) }
        }

    companion object {

        fun fromJson(json: JSONObject) = PumpSnapshot(
            readAtEpochMs = json.getLong("readAt"),
            tbrRunning = json.getBoolean("tbrRunning"),
            tbrPercentage = json.optIntOrNull("tbrPercentage"),
            tbrRemainingMinutes = json.optIntOrNull("tbrRemainingMinutes"),
            reservoirUnits = json.optIntOrNull("reservoirUnits"),
            batteryState = if (json.has("batteryState")) json.getString("batteryState") else null,
            pumpSerial = if (json.has("pumpSerial")) json.getString("pumpSerial") else null,
            basalProfileFactors = json.optJSONArray("basalProfileFactors")?.let { array -> List(array.length()) { array.getInt(it) } }
        )
    }
}

/** The answer to exactly one [ComboCommand], identified by the same [id]. */
data class ComboResult(
    val id: String,
    val outcome: Outcome,
    val completedAtEpochMs: Long,
    val snapshot: PumpSnapshot? = null,
    val reason: String? = null,
    /**
     * What the driver actually did for a TBR command, in its own words (SET_NORMAL_TBR,
     * SET_EMULATED_100_TBR, LETTING_EMULATED_100_TBR_FINISH, IGNORED_REDUNDANT_100_TBR). The phone
     * needs it because "done" covers both a TBR that was set and one that was deliberately left.
     */
    val tbrOutcome: String? = null,
    /** The TBR now active on the pump after a TBR command, as the driver set it. */
    val tbrPercentage: Int? = null,
    val tbrDurationMinutes: Int? = null,
    /**
     * The bolus the pump's own history recorded for a DELIVER_BOLUS, in tenths of a unit. This is
     * the amount that counts: it can be less than what was asked for if delivery was cut short.
     */
    val bolus: BolusReceipt? = null
) {

    fun toJson(): JSONObject = JSONObject()
        .put("version", ComboWatchProtocol.PROTOCOL_VERSION)
        .put("id", id)
        .put("outcome", outcome.name)
        .put("completedAt", completedAtEpochMs)
        .apply {
            snapshot?.let { put("snapshot", it.toJson()) }
            reason?.let { put("reason", it) }
            tbrOutcome?.let { put("tbrOutcome", it) }
            tbrPercentage?.let { put("tbrPercentage", it) }
            tbrDurationMinutes?.let { put("tbrDurationMinutes", it) }
            bolus?.let { put("bolus", it.toJson()) }
        }

    companion object {

        fun fromJson(json: JSONObject) = ComboResult(
            id = json.getString("id"),
            outcome = Outcome.valueOf(json.getString("outcome")),
            completedAtEpochMs = json.getLong("completedAt"),
            snapshot = if (json.has("snapshot")) PumpSnapshot.fromJson(json.getJSONObject("snapshot")) else null,
            reason = if (json.has("reason")) json.getString("reason") else null,
            tbrOutcome = if (json.has("tbrOutcome")) json.getString("tbrOutcome") else null,
            tbrPercentage = json.optIntOrNull("tbrPercentage"),
            tbrDurationMinutes = json.optIntOrNull("tbrDurationMinutes"),
            bolus = if (json.has("bolus")) BolusReceipt.fromJson(json.getJSONObject("bolus")) else null
        )
    }
}

/**
 * A bolus as the pump's history recorded it. [bolusId] is the pump's own id and makes it unique.
 * [quick] marks a quick bolus, given with the pump's own buttons: the remote never produces one, so
 * it can never be the answer to a command.
 */
data class BolusReceipt(
    val bolusId: Long,
    val timestampEpochMs: Long,
    val tenthsIU: Int,
    val quick: Boolean = false
) {

    fun toJson(): JSONObject = JSONObject()
        .put("bolusId", bolusId)
        .put("timestamp", timestampEpochMs)
        .put("tenthsIU", tenthsIU)
        .put("quick", quick)

    companion object {

        fun fromJson(json: JSONObject) = BolusReceipt(
            bolusId = json.getLong("bolusId"),
            timestampEpochMs = json.getLong("timestamp"),
            tenthsIU = json.getInt("tenthsIU"),
            quick = json.optBoolean("quick", false)
        )
    }
}

/**
 * Something the watch's driver observed on the pump, forwarded so the phone can keep its
 * treatment records right.
 *
 * These are the driver's own events, not interpretations: the phone applies the same mapping to
 * them that its direct driver applies, and that mapping is keyed on the pump's ids, so receiving
 * one twice changes nothing. That is what lets delivery be at-least-once - the watch keeps an
 * event until the phone acknowledges its [seq].
 */
data class PumpEvent(
    val seq: Long,
    val type: Type,
    val timestampEpochMs: Long,
    val bolusId: Long? = null,
    val bolusTenthsIU: Int? = null,
    val bolusKind: BolusKind? = null,
    val tbrPercentage: Int? = null,
    val tbrDurationMinutes: Int? = null,
    val tbrType: String? = null,
    /**
     * The pump this was observed on, exactly as the driver names it ("PUMP_" plus the serial).
     * The phone files its treatment records under this, and AAPS discards a record whose serial
     * is not the one it has registered - silently, as far as insulin on board is concerned. So
     * the serial travels with the event instead of being guessed by the receiver.
     */
    val pumpSerial: String? = null,
    /** The text of a [Type.WATCH_NOTE]; for [Type.CARBS], what kind of food; for [Type.ACTIVITY], the carbohydrates wanted if any (fast/balanced). */
    val note: String? = null,
    /** Grams of a [Type.CARBS] entry. */
    val carbsGrams: Int? = null,
    /** [Type.ACTIVITY]: WALK or SPORT, how long, and how many minutes after the entry it starts; the event's timestamp is the start. */
    val activityMode: String? = null,
    val activityDurationMinutes: Int? = null,
    val activityStartOffsetMinutes: Int? = null
) {

    enum class Type {
        /** A bolus the pump finished delivering. [bolusKind] is null for one given on the pump itself. */
        BOLUS_INFUSED,
        TBR_STARTED,
        TBR_ENDED,

        /** The driver found a TBR it did not set and cancelled it. */
        UNKNOWN_TBR_DETECTED,
        BATTERY_LOW,
        RESERVOIR_LOW,

        /**
         * Not something the pump did: a line the watch wrote about a decision it took (or, while
         * only observing, would have taken) by itself with the phone away. It travels with the
         * pump events so that it reaches the phone in order with them and is never lost; the
         * text is in [note].
         */
        WATCH_NOTE,

        /**
         * Not something the pump did either: carbohydrates the owner entered on the watch, kept
         * by the watch for its own forecast and handed to the phone's records whenever it is in
         * touch. Grams in [carbsGrams], the kind of food in [note].
         */
        CARBS,

        /**
         * A walk or a sport session the owner entered on the watch - the phone's "Activity v2".
         * The watch counts it in its own forecast and basal at once; the phone records it the
         * same way it records one entered through it, as soon as it is in touch.
         */
        ACTIVITY,

        /**
         * The owner answered «не нагрузка» to a session the watch had sensed and recorded: the
         * phone drops its record of the same start. [timestampEpochMs] is that start.
         */
        ACTIVITY_CANCELLED,

        /**
         * The heart rate the watch saw during a session, once it is over: [note] carries
         * `hr_avg= hr_max= hr_effort= hr_hard= hr_rest=`, [timestampEpochMs] is the session's start.
         */
        ACTIVITY_PROFILE,
        /**
         * Minute-by-minute heart rate and steps the watch collected, for the record and for the
         * study of how long exercise keeps working (02.11.2026); never a dosing input by itself.
         * [note] is [ActivitySamples.encode]'s text, [timestampEpochMs] the first minute in it.
         */
        ACTIVITY_SAMPLES,
        /** The owner pressed «Сообщить Claude» on the watch; [PumpEvent.note] is the watch's diagnostic pack (JSON). */
        SOS,

        /** A type a newer watch sends and this build does not know. Passed over, never an error. */
        UNKNOWN
    }

    fun toJson(): JSONObject = JSONObject()
        .put("seq", seq)
        .put("type", type.name)
        .put("timestamp", timestampEpochMs)
        .apply {
            bolusId?.let { put("bolusId", it) }
            bolusTenthsIU?.let { put("bolusTenthsIU", it) }
            bolusKind?.let { put("bolusKind", it.name) }
            tbrPercentage?.let { put("tbrPercentage", it) }
            tbrDurationMinutes?.let { put("tbrDurationMinutes", it) }
            tbrType?.let { put("tbrType", it) }
            pumpSerial?.let { put("pumpSerial", it) }
            note?.let { put("note", it) }
            carbsGrams?.let { put("carbsGrams", it) }
            activityMode?.let { put("activityMode", it) }
            activityDurationMinutes?.let { put("activityDurationMinutes", it) }
            activityStartOffsetMinutes?.let { put("activityStartOffsetMinutes", it) }
        }

    companion object {

        fun fromJson(json: JSONObject) = PumpEvent(
            seq = json.getLong("seq"),
            type = runCatching { Type.valueOf(json.getString("type")) }.getOrDefault(Type.UNKNOWN),
            timestampEpochMs = json.getLong("timestamp"),
            bolusId = if (json.has("bolusId")) json.getLong("bolusId") else null,
            bolusTenthsIU = json.optIntOrNull("bolusTenthsIU"),
            bolusKind = if (json.has("bolusKind")) BolusKind.valueOf(json.getString("bolusKind")) else null,
            tbrPercentage = json.optIntOrNull("tbrPercentage"),
            tbrDurationMinutes = json.optIntOrNull("tbrDurationMinutes"),
            tbrType = if (json.has("tbrType")) json.getString("tbrType") else null,
            pumpSerial = if (json.has("pumpSerial")) json.getString("pumpSerial") else null,
            note = if (json.has("note")) json.getString("note") else null,
            carbsGrams = json.optIntOrNull("carbsGrams"),
            activityMode = if (json.has("activityMode")) json.getString("activityMode") else null,
            activityDurationMinutes = json.optIntOrNull("activityDurationMinutes"),
            activityStartOffsetMinutes = json.optIntOrNull("activityStartOffsetMinutes")
        )

        fun listToJson(events: List<PumpEvent>): JSONObject =
            JSONObject().put("events", JSONArray().apply { events.forEach { put(it.toJson()) } })

        fun listFromJson(json: JSONObject): List<PumpEvent> =
            json.getJSONArray("events").let { array -> List(array.length()) { fromJson(array.getJSONObject(it)) } }
    }
}

/**
 * Sent by the watch on its own schedule. The phone treats a stale heartbeat as "pump
 * unreachable": both the watch being away and the watch failing to reach the pump show up
 * here, and [pumpReachable] is what tells those two apart.
 */
data class WatchHeartbeat(
    val atEpochMs: Long,
    val leaseGeneration: Long,
    val leaseLive: Boolean,
    val executorBusy: Boolean,
    /** Set when a previous command ended [Outcome.UNKNOWN] and the pump has not been read back yet. */
    val awaitingReconciliation: Boolean,
    val pumpReachable: Boolean,
    val watchBatteryPercent: Int?,
    val snapshot: PumpSnapshot? = null,
    /**
     * The pump the watch is paired with right now, as the driver names it, or null when it holds
     * none. Known without a pump session, so the phone learns of an unpairing or of a different
     * pump at once and stops trusting a [snapshot] it was given for the previous one.
     */
    val heldPump: String? = null,
    /**
     * When the watch last got anything from the phone (a lease, a command, an ack). The phone
     * compares it with its own sends: a watch that keeps talking but has not heard the phone
     * for a while sits behind a half-open Bluetooth link (03.11.2026), which only a Bluetooth
     * restart on the phone clears. Null from builds before this field.
     */
    val phoneHeardAtEpochMs: Long? = null,
    /** What this build can do beyond the first commands, see [ComboWatchProtocol.CAN_SET_BASAL_PROFILE]; null from builds before this field. */
    val capabilities: List<String>? = null,
    /** Sensor readings the phone asked for with its last lease, see [GlucoseFill]; null when it asked for none. */
    val glucoseFill: GlucoseFill.Answer? = null
) {

    fun toJson(): JSONObject = JSONObject()
        .put("version", ComboWatchProtocol.PROTOCOL_VERSION)
        .put("at", atEpochMs)
        .put("leaseGeneration", leaseGeneration)
        .put("leaseLive", leaseLive)
        .put("executorBusy", executorBusy)
        .put("awaitingReconciliation", awaitingReconciliation)
        .put("pumpReachable", pumpReachable)
        .apply {
            watchBatteryPercent?.let { put("watchBattery", it) }
            snapshot?.let { put("snapshot", it.toJson()) }
            heldPump?.let { put("heldPump", it) }
            phoneHeardAtEpochMs?.let { put("phoneHeardAt", it) }
            capabilities?.let { list -> put("capabilities", JSONArray().apply { list.forEach { put(it) } }) }
            glucoseFill?.let { put(KEY_GLUCOSE_FILL, it.toJson()) }
        }

    companion object {

        fun fromJson(json: JSONObject) = WatchHeartbeat(
            atEpochMs = json.getLong("at"),
            leaseGeneration = json.getLong("leaseGeneration"),
            leaseLive = json.getBoolean("leaseLive"),
            executorBusy = json.getBoolean("executorBusy"),
            awaitingReconciliation = json.getBoolean("awaitingReconciliation"),
            pumpReachable = json.getBoolean("pumpReachable"),
            watchBatteryPercent = json.optIntOrNull("watchBattery"),
            snapshot = if (json.has("snapshot")) PumpSnapshot.fromJson(json.getJSONObject("snapshot")) else null,
            heldPump = if (json.has("heldPump")) json.getString("heldPump") else null,
            phoneHeardAtEpochMs = if (json.has("phoneHeardAt")) json.getLong("phoneHeardAt") else null,
            capabilities = json.optJSONArray("capabilities")?.let { array -> List(array.length()) { array.getString(it) } },
            // Whatever is wrong with this part, the heartbeat itself must still be read: it is what says the pump answers.
            glucoseFill = json.optJSONObject(KEY_GLUCOSE_FILL)?.let { runCatching { GlucoseFill.Answer.fromJson(it) }.getOrNull() }
        )

        private const val KEY_GLUCOSE_FILL = "glucoseFill"
    }
}

/**
 * What the phone leaves with the watch at every lease renewal, so that the watch can keep basal
 * safe by itself once the phone has gone silent.
 *
 * Nothing in it is computed for the watch specially: it is what the phone's own loop run already
 * worked out - how the insulin already given will act, what is left of the carbohydrates, the
 * sensitivity and the thresholds the algorithm used. The watch adds only what it measures itself
 * (glucose) and what it did itself (pump commands), and never keeps a model of its own: when the
 * phone returns, a new snapshot replaces this one.
 *
 * It is also the standing permission. Without a snapshot naming the pump the watch holds, and
 * past [validUntilEpochMs], the watch does nothing on its own.
 */
data class RegulationSnapshot(
    /** When the loop run this is taken from was made. The insulin curve below starts here. */
    val madeAtEpochMs: Long,
    /** The pump these numbers belong to, as in the lease. */
    val pumpSerial: String,
    /** The watch may act on this snapshot until then, and not a minute longer. */
    val validUntilEpochMs: Long,
    /** The glucose target of the loop run, mg/dL. */
    val targetMgdl: Double,
    /** The algorithm's own low-glucose threshold, mg/dL. */
    val hypoThresholdMgdl: Double,
    /** The sensitivity the algorithm forecast with, mg/dL per unit. */
    val sensitivityMgdlPerU: Double,
    /** Grams of carbohydrate per unit, from the profile. */
    val carbRatioGPerU: Double,
    /** Carbohydrates not yet absorbed at [madeAtEpochMs], grams. */
    val cobG: Double,
    /** Insulin on board at [madeAtEpochMs], units; for the journal and the simple safeguards. */
    val iobU: Double,
    /**
     * How the insulin given up to [madeAtEpochMs] will act: one point every five minutes from
     * [madeAtEpochMs], activity in units per minute, net of scheduled basal. It already includes
     * the rest of the temporary basal described by [assumedTbr], and nothing decided after it.
     */
    val insulinActivity: List<Double>,
    /**
     * The insulin's action curve: the fraction of a unit dose still to act, sampled every two and
     * a half minutes from the moment of the dose. With it the watch works out the effect of what
     * the pump delivered after the snapshot was made, by the same curve the phone uses.
     */
    val insulinRemaining: List<Double>,
    /** The temporary basal the phone's records showed running at [madeAtEpochMs], if any. */
    val assumedTbr: AssumedTbr? = null,
    /** The phone's own forecast from this run, mg/dL every five minutes; kept for comparison. */
    val phoneForecast: List<Int>? = null,
    /**
     * The sensitivity the phone's bolus wizard corrects by (its average decision ISF, "Е"), when the
     * phone has one: the watch's meal calculation uses it for the correction towards the target, so
     * that a meal entered on the watch gets the dose the phone's wizard would give. The forecast
     * keeps [sensitivityMgdlPerU], the run's own.
     */
    val foodSensitivityMgdlPerU: Double? = null,
    /**
     * What the phone's algorithm asks the owner to eat, in grams (0 = nothing), and within how many
     * minutes - the figure of the phone's own «Предложены углеводы» notice, so that the watch face
     * shows the same number. Null when the phone's build does not say; the watch then falls back
     * to its own arithmetic on the phone's forecast.
     */
    val carbsRequiredG: Int? = null,
    val carbsRequiredWithinMin: Int? = null,
    /**
     * Walks and sport sessions the phone has on record - its Activity v2 entries, however they were
     * entered - so that the watch on its own treats them as the phone would: no correction of the
     * rise during a session, and the tail after it. 29.10.2026 the watch alone gave three micro-doses
     * into a session the phone had been told of.
     */
    val activities: List<ActivityWindow> = emptyList(),
    /**
     * Start times of walks and sport sessions the phone has taken back in the last day - the
     * owner's «не нагрузка» on the phone, or a record found false. The watch drops its own copy
     * (which it may have sensed itself and still be counting a tail for) and stops asking.
     */
    val cancelledActivityStarts: List<Long> = emptyList(),
    /**
     * When carbohydrates were last entered on the phone, by whatever screen, whether or not it still
     * counts any of them as on board; null when none were in the last hours or the phone's build does
     * not say. For the watch's «инсулин действует хуже» check: a meal the phone has dosed shows as no
     * carbohydrates on board ([cobG] 0) while it is still being absorbed (14.11.2026 21:42).
     */
    val lastCarbsAtEpochMs: Long? = null,
    /**
     * The rules on trial on the phone - which are on, and what they did lately - so that the watch shows the
     * same and, for the early warning, buzzes when the owner has asked for that. Null from a phone that has none.
     */
    val trials: Trials? = null,
    /**
     * The coefficients for every hour of the day, for when the phone has been away for hours and the numbers
     * of its last run above no longer describe the hour; see [DaySchedule]. Null from a phone that sends none -
     * the watch's forecast then ends four hours after [madeAtEpochMs], as it did before 01.12.2026.
     */
    val schedule: DaySchedule? = null,
    /**
     * The carbohydrate entries relayed from this watch that the phone had on file when the snapshot was sent:
     * their times exactly as the watch stamped them, for the last half day, those the owner has since deleted
     * included. Whatever of them is still on board is within [cobG] already - the phone counts an entry from
     * the moment it files it, not from its next loop run - so on top of [cobG] the watch adds only those of its
     * own entries that are not in this list. Null from a phone that does not say; the watch then goes by the
     * entries' times against [madeAtEpochMs], as before.
     *
     * 09.12.2026: 8 g entered on the watch at 08:07, filed by the phone at once, were in the [cobG] of a
     * snapshot still stamped with the loop run of 08:06 - and the watch, taking them for newer than the
     * snapshot, counted them again for the half hour the phone was then away: 0.9 U too much in the meal dose
     * it worked out, and a forecast high enough for it to want another 1.5 U by itself.
     */
    val watchCarbsOnFile: List<Long>? = null,
    /**
     * What was eaten in the last hours, as the phone has it on file, whatever screen it was entered on: when, how
     * much, and of what kind. The phone's own loop takes for still at work no more of [cobG] than the ages of
     * these entries allow (its DeclaredCarbForecast); with the list the watch, on its own, goes on doing the same
     * instead of taking [cobG] for a meal eaten at the moment of the snapshot. Null from a phone that does not say.
     *
     * 12.12.2026, 13:00, the phone out of touch: the watch carried the phone's 22 g of 12:19 on as 15 g - on paper
     * the remains of 30 g eaten at 09:54, of 8 g at 10:16 and of 19 g of glucose against a low at 10:59 - and put
     * 2.1 U for them into a dose for 6 g. The phone's loop had 7 g at work at 12:19 and 1 g by 12:56.
     */
    val carbsEaten: List<CarbsEaten>? = null
) {

    /** One entry of carbohydrates; [foodType] is "fast", "balanced" or "slow", null when the entry does not say. */
    data class CarbsEaten(val atEpochMs: Long, val grams: Double, val foodType: String? = null) {

        fun toJson(): JSONObject = JSONObject().put("at", atEpochMs).put("g", grams).also { json -> foodType?.let { json.put("type", it) } }

        companion object {

            fun fromJson(json: JSONObject) = CarbsEaten(
                json.getLong("at"), json.getDouble("g"), if (json.has("type")) json.optString("type").takeIf { it.isNotBlank() } else null
            )

            /**
             * The kind an entry's note names; null when it names none. The phone's wizard and a dose worked out
             * on the watch write `type=fast`; carbohydrates entered on the watch without a dose are filed with
             * the bare word («С часов: fast») - glucose against a low is entered so, and it is gone in three
             * quarters of an hour, not in three hours.
             */
            fun typeFromNote(note: String?): String? {
                if (note.isNullOrBlank()) return null
                val words = note.split(' ', ':', ',', ';').filter { it.isNotBlank() }
                words.firstNotNullOfOrNull { word -> KEYS.firstOrNull { word.startsWith(it) }?.let { kind(word.substringAfter('=')) } }?.let { return it }
                return if (note.trimStart().startsWith(FROM_THE_WATCH)) words.firstNotNullOfOrNull { kind(it) } else null
            }

            private val KEYS = listOf("type=", "carbType=", "foodType=")
            private const val FROM_THE_WATCH = "С часов"

            private fun kind(word: String): String? = when (word.lowercase()) {
                "fast"                            -> "fast"
                "slow"                            -> "slow"
                "balanced", "normal", "ordinary" -> "balanced"
                else                              -> null
            }
        }
    }

    /**
     * What the phone would work with at each hour of the day: 24 values each, the hour of the pump's day as the
     * index. The sensitivity is the phone's average decision sensitivity (what its wizard corrects by), shaped by
     * the profile's hours; the carbohydrate ratio is the one the phone would dose by at that hour, the meal
     * teacher's lessons included; the target is the profile's.
     *
     * The numbers of one loop run serve the hours right after it. 30.11.2026 the phone was away for fourteen
     * hours: after four of them the watch had no forecast left, added no insulin, showed no insulin on board,
     * and in the morning glucose went from 141 to 254 with the watch able only to stop basal.
     */
    data class DaySchedule(val sensitivityMgdlPerU: List<Double>, val carbRatioGPerU: List<Double>, val targetMgdl: List<Double>) {

        /** Every hour has its three numbers, and each is one a dose can be worked out from. */
        val isWellFormed: Boolean
            get() = sensitivityMgdlPerU.size == HOURS && carbRatioGPerU.size == HOURS && targetMgdl.size == HOURS &&
                sensitivityMgdlPerU.all { it.isFinite() && it in SENSITIVITY_RANGE } &&
                carbRatioGPerU.all { it.isFinite() && it in CARB_RATIO_RANGE } &&
                targetMgdl.all { it.isFinite() && it in TARGET_RANGE }

        fun toJson(): JSONObject = JSONObject()
            .put("sensitivity", JSONArray().apply { sensitivityMgdlPerU.forEach { put(it) } })
            .put("carbRatio", JSONArray().apply { carbRatioGPerU.forEach { put(it) } })
            .put("target", JSONArray().apply { targetMgdl.forEach { put(it) } })

        companion object {

            const val HOURS = 24

            /** Outside these a number is a mistake somewhere, not a coefficient: mg/dL per unit, grams per unit, mg/dL. */
            val SENSITIVITY_RANGE = 10.0..500.0
            val CARB_RATIO_RANGE = 2.0..60.0
            val TARGET_RANGE = 70.0..200.0

            /** Null for anything that is not a whole, sane schedule: half of one is not used. */
            fun fromJson(json: JSONObject): DaySchedule? = runCatching {
                fun doubles(name: String) = json.getJSONArray(name).let { array -> List(array.length()) { array.getDouble(it) } }
                DaySchedule(doubles("sensitivity"), doubles("carbRatio"), doubles("target"))
            }.getOrNull()?.takeIf { it.isWellFormed }
        }
    }

    /**
     * Rules on trial (15.11.2026): the cap on the first microbolus of an unconfirmed rise, and the early warning
     * of a forecast low with its mode (OFF, RECORD, BUZZ). [notes] are the last things they did, oldest first.
     */
    data class Trials(val capOn: Boolean, val warnMode: String, val notes: List<Note> = emptyList()) {

        data class Note(val key: String, val atEpochMs: Long, val text: String)

        fun toJson(): JSONObject = JSONObject().put("cap", capOn).put("warn", warnMode)
            .put("notes", JSONArray().apply { notes.forEach { put(JSONObject().put("key", it.key).put("at", it.atEpochMs).put("text", it.text)) } })

        companion object {

            const val KEY_CAP = "unconfirmed-rise-cap"
            const val KEY_WARN = "low-forecast-warning"
            const val WARN_OFF = "OFF"
            const val WARN_RECORD = "RECORD"
            const val WARN_BUZZ = "BUZZ"

            fun fromJson(json: JSONObject) = Trials(
                capOn = json.optBoolean("cap", false),
                warnMode = json.optString("warn", WARN_OFF),
                notes = json.optJSONArray("notes")?.let { array ->
                    List(array.length()) { array.getJSONObject(it) }.map { Note(it.getString("key"), it.getLong("at"), it.getString("text")) }
                } ?: emptyList()
            )
        }
    }

    /** A temporary basal as an absolute rate, and when it was due to end. */
    data class AssumedTbr(val rateUph: Double, val endsAtEpochMs: Long)

    /** A walk or a sport session: when it starts, how long it is, and the tail after it in which its effect fades. */
    data class ActivityWindow(val startEpochMs: Long, val durationMinutes: Int, val mode: String, val tailMinutes: Int) {

        fun toJson(): JSONObject = JSONObject().put("start", startEpochMs).put("minutes", durationMinutes).put("mode", mode).put("tail", tailMinutes)

        companion object {

            fun fromJson(json: JSONObject) = ActivityWindow(json.getLong("start"), json.getInt("minutes"), json.getString("mode"), json.optInt("tail", 0))
        }
    }

    /**
     * Whether every number in it is a number. One that is not cannot be written to a message, and
     * nothing should be decided from it either.
     */
    val isWellFormed: Boolean
        get() = listOf(targetMgdl, hypoThresholdMgdl, sensitivityMgdlPerU, carbRatioGPerU, cobG, iobU).all { it.isFinite() } &&
            insulinActivity.all { it.isFinite() } && insulinRemaining.all { it.isFinite() } &&
            (assumedTbr?.rateUph?.isFinite() ?: true) && (schedule?.isWellFormed ?: true)

    fun toJson(): JSONObject = JSONObject()
        .put("madeAt", madeAtEpochMs)
        .put("pumpSerial", pumpSerial)
        .put("validUntil", validUntilEpochMs)
        .put("target", targetMgdl)
        .put("hypoThreshold", hypoThresholdMgdl)
        .put("sensitivity", sensitivityMgdlPerU)
        .put("carbRatio", carbRatioGPerU)
        .put("cob", cobG)
        .put("iob", iobU)
        .put("insulinActivity", JSONArray().apply { insulinActivity.forEach { put(it) } })
        .put("insulinRemaining", JSONArray().apply { insulinRemaining.forEach { put(it) } })
        .apply {
            assumedTbr?.let { put("assumedTbr", JSONObject().put("rate", it.rateUph).put("endsAt", it.endsAtEpochMs)) }
            phoneForecast?.let { forecast -> put("phoneForecast", JSONArray().apply { forecast.forEach { put(it) } }) }
            foodSensitivityMgdlPerU?.let { put("foodSensitivity", it) }
            carbsRequiredG?.let { put("carbsRequired", it) }
            carbsRequiredWithinMin?.let { put("carbsRequiredWithin", it) }
            if (activities.isNotEmpty()) put("activities", JSONArray().apply { activities.forEach { put(it.toJson()) } })
            if (cancelledActivityStarts.isNotEmpty()) put("cancelledActivities", JSONArray().apply { cancelledActivityStarts.forEach { put(it) } })
            lastCarbsAtEpochMs?.let { put("lastCarbsAt", it) }
            trials?.let { put("trials", it.toJson()) }
            schedule?.let { put("schedule", it.toJson()) }
            // Written even when empty: "none on file" is an answer, and not the same as a phone that does not say.
            watchCarbsOnFile?.let { stamps -> put("watchCarbs", JSONArray().apply { stamps.forEach { put(it) } }) }
            // Written even when empty, for the same reason.
            carbsEaten?.let { eaten -> put("carbsEaten", JSONArray().apply { eaten.forEach { put(it.toJson()) } }) }
        }

    companion object {

        /** The key under which a snapshot rides inside the lease message. */
        const val KEY_IN_LEASE = "regulation"

        fun fromJson(json: JSONObject) = RegulationSnapshot(
            madeAtEpochMs = json.getLong("madeAt"),
            pumpSerial = json.getString("pumpSerial"),
            validUntilEpochMs = json.getLong("validUntil"),
            targetMgdl = json.getDouble("target"),
            hypoThresholdMgdl = json.getDouble("hypoThreshold"),
            sensitivityMgdlPerU = json.getDouble("sensitivity"),
            carbRatioGPerU = json.getDouble("carbRatio"),
            cobG = json.getDouble("cob"),
            iobU = json.getDouble("iob"),
            insulinActivity = json.getJSONArray("insulinActivity").let { array -> List(array.length()) { array.getDouble(it) } },
            insulinRemaining = json.getJSONArray("insulinRemaining").let { array -> List(array.length()) { array.getDouble(it) } },
            assumedTbr = json.optJSONObject("assumedTbr")?.let { AssumedTbr(it.getDouble("rate"), it.getLong("endsAt")) },
            foodSensitivityMgdlPerU = json.optDouble("foodSensitivity").takeIf { it.isFinite() && it > 0.0 },
            carbsRequiredG = if (json.has("carbsRequired")) json.optInt("carbsRequired").coerceAtLeast(0) else null,
            carbsRequiredWithinMin = if (json.has("carbsRequiredWithin")) json.optInt("carbsRequiredWithin").takeIf { it > 0 } else null,
            phoneForecast = json.optJSONArray("phoneForecast")?.let { array -> List(array.length()) { array.getInt(it) } },
            activities = json.optJSONArray("activities")?.let { array -> List(array.length()) { ActivityWindow.fromJson(array.getJSONObject(it)) } } ?: emptyList(),
            cancelledActivityStarts = json.optJSONArray("cancelledActivities")?.let { array -> List(array.length()) { array.getLong(it) } } ?: emptyList(),
            lastCarbsAtEpochMs = if (json.has("lastCarbsAt")) json.optLong("lastCarbsAt").takeIf { it > 0L } else null,
            trials = json.optJSONObject("trials")?.let { runCatching { Trials.fromJson(it) }.getOrNull() },
            // Whatever is wrong with this part, the snapshot itself must still be read: it is the standing permission.
            schedule = json.optJSONObject("schedule")?.let { DaySchedule.fromJson(it) },
            watchCarbsOnFile = json.optJSONArray("watchCarbs")?.let { array -> runCatching { List(array.length()) { array.getLong(it) } }.getOrNull() },
            carbsEaten = json.optJSONArray("carbsEaten")?.let { array -> runCatching { List(array.length()) { CarbsEaten.fromJson(array.getJSONObject(it)) } }.getOrNull() }
        )
    }
}

private fun JSONObject.optIntOrNull(name: String): Int? = if (has(name)) getInt(name) else null
