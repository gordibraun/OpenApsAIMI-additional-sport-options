package app.aaps.combobench.controller

import app.aaps.combobench.JsonFiles
import app.aaps.pump.combowatch.executor.AutonomyPolicy
import app.aaps.pump.combowatch.protocol.PumpEvent
import app.aaps.pump.combowatch.protocol.RegulationSnapshot
import app.aaps.pump.combowatch.regulation.ActivityRecord
import app.aaps.pump.combowatch.regulation.BolusRecord
import app.aaps.pump.combowatch.regulation.CarbsRecord
import app.aaps.pump.combowatch.regulation.DeliveryLog
import app.aaps.pump.combowatch.regulation.GlucoseReading
import app.aaps.pump.combowatch.regulation.InsulinEffectiveness
import app.aaps.pump.combowatch.regulation.WatchRegulator
import app.aaps.pump.combowatch.regulation.TbrSegment
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * What the watch keeps for the time it may be alone: the owner's choice of mode, the phone's
 * last snapshot, its own sensor readings, what the pump delivered, and a journal of what it
 * decided. All of it on disk, so that a restart of the app in the middle of the night changes
 * nothing.
 */
internal class AutonomyStore(private val files: JsonFiles, private val nowEpochMs: () -> Long = System::currentTimeMillis) {

    // ---- mode ------------------------------------------------------------------------------------

    /** Observing until the owner says otherwise: computing and writing down, never touching the pump. */
    @Synchronized fun mode(): AutonomyPolicy.Mode = runCatching {
        if (files.exists(MODE_FILE)) AutonomyPolicy.Mode.valueOf(files.read(MODE_FILE).getString("mode")) else DEFAULT_MODE
    }.getOrDefault(DEFAULT_MODE)

    @Synchronized fun setMode(mode: AutonomyPolicy.Mode) =
        files.write(MODE_FILE, JSONObject().put("mode", mode.name).put("setAt", nowEpochMs()))

    // ---- the phone's snapshot ----------------------------------------------------------------------

    @Synchronized fun snapshot(): RegulationSnapshot? = runCatching {
        if (files.exists(SNAPSHOT_FILE)) RegulationSnapshot.fromJson(files.read(SNAPSHOT_FILE)) else null
    }.getOrNull()

    @Synchronized fun saveSnapshot(snapshot: RegulationSnapshot) = files.write(SNAPSHOT_FILE, snapshot.toJson())

    // ---- what the face draws -----------------------------------------------------------------------

    /** The watch's latest forecast series and insulin on board, written at each decision; see [AutonomyRunner]. */
    @Synchronized fun faceForecast(): JSONObject? = runCatching { if (files.exists(FORECAST_FILE)) files.read(FORECAST_FILE) else null }.getOrNull()

    @Synchronized fun saveFaceForecast(value: JSONObject) = files.write(FORECAST_FILE, value)

    // ---- sensor readings ---------------------------------------------------------------------------

    @Synchronized fun readings(): List<GlucoseReading> = runCatching {
        if (!files.exists(GLUCOSE_FILE)) emptyList()
        else files.read(GLUCOSE_FILE).getJSONArray("readings").let { array ->
            List(array.length()) { array.getJSONObject(it).let { item -> GlucoseReading(item.getLong("at"), item.getDouble("mgdl")) } }
        }
    }.getOrDefault(emptyList())

    /** Keep a reading. Returns false if it was already there. */
    @Synchronized fun addReading(reading: GlucoseReading): Boolean {
        val known = readings()
        // The same sample can arrive twice with its age counted a second apart.
        if (known.any { kotlin.math.abs(it.atEpochMs - reading.atEpochMs) < SAME_SAMPLE_MS }) return false
        val kept = (known + reading).filter { it.atEpochMs >= nowEpochMs() - KEEP_READINGS_MS }.sortedBy { it.atEpochMs }
        files.write(
            GLUCOSE_FILE,
            JSONObject().put("readings", JSONArray().apply { kept.forEach { put(JSONObject().put("at", it.atEpochMs).put("mgdl", it.mgdl)) } })
        )
        return true
    }

    // ---- what the pump delivered -------------------------------------------------------------------

    @Synchronized fun delivery(): DeliveryLog = runCatching {
        if (!files.exists(DELIVERY_FILE)) DeliveryLog(carbs = carbs(), activities = activities())
        else files.read(DELIVERY_FILE).let { saved ->
            val tbrs = saved.getJSONArray("tbrs").let { array ->
                List(array.length()) {
                    array.getJSONObject(it).let { item ->
                        TbrSegment(
                            startEpochMs = item.getLong("start"), percent = item.getInt("percent"), durationMinutes = item.getInt("minutes"),
                            endedEpochMs = if (item.isNull("ended")) null else item.getLong("ended"), byWatch = item.optBoolean("byWatch")
                        )
                    }
                }
            }
            val boluses = saved.getJSONArray("boluses").let { array ->
                List(array.length()) { array.getJSONObject(it).let { item -> BolusRecord(item.getLong("at"), item.getDouble("units"), item.optLong("learned", item.getLong("at")), smb = item.optBoolean("smb")) } }
            }
            DeliveryLog(tbrs, boluses, carbs(), activities())
        }
    }.getOrDefault(DeliveryLog(carbs = carbs(), activities = activities()))

    // ---- walks and sport sessions entered on the watch -------------------------------------------------

    @Synchronized fun activities(): List<ActivityRecord> = runCatching {
        if (!files.exists(ACTIVITY_FILE)) emptyList()
        else files.read(ACTIVITY_FILE).getJSONArray("activities").let { array ->
            List(array.length()) {
                array.getJSONObject(it).let { item -> ActivityRecord(item.getLong("start"), item.getInt("minutes"), item.getString("mode"), item.getInt("tail")) }
            }
        }
    }.getOrDefault(emptyList())

    /** Keep an activity; one entered again for the same start replaces the earlier entry. Kept half a day past its tail. */
    @Synchronized fun addActivity(activity: ActivityRecord) {
        val kept = (activities().filter { kotlin.math.abs(it.startEpochMs - activity.startEpochMs) >= 60_000L } + activity)
            .filter { it.tailEndEpochMs >= nowEpochMs() - KEEP_ACTIVITIES_MS }
            .sortedBy { it.startEpochMs }
        files.write(
            ACTIVITY_FILE,
            JSONObject().put("activities", JSONArray().apply {
                kept.forEach { put(JSONObject().put("start", it.startEpochMs).put("minutes", it.durationMinutes).put("mode", it.mode).put("tail", it.tailMinutes)) }
            })
        )
    }

    /** Take an activity out, by its start; nothing happens when there is none. */
    @Synchronized fun removeActivity(startEpochMs: Long) {
        val kept = activities().filter { kotlin.math.abs(it.startEpochMs - startEpochMs) >= 60_000L }
        files.write(
            ACTIVITY_FILE,
            JSONObject().put("activities", JSONArray().apply {
                kept.forEach { put(JSONObject().put("start", it.startEpochMs).put("minutes", it.durationMinutes).put("mode", it.mode).put("tail", it.tailMinutes)) }
            })
        )
    }

    // ---- carbohydrates entered on the watch ---------------------------------------------------------

    @Synchronized fun carbs(): List<CarbsRecord> = runCatching {
        if (!files.exists(CARBS_FILE)) emptyList()
        else files.read(CARBS_FILE).getJSONArray("carbs").let { array ->
            List(array.length()) {
                array.getJSONObject(it).let { item ->
                    CarbsRecord(
                        item.getLong("at"), item.getInt("grams"),
                        foodType = item.optString("type").takeIf { type -> type.isNotEmpty() }, counted = item.optBoolean("counted")
                    )
                }
            }
        }
    }.getOrDefault(emptyList())

    @Synchronized fun addCarbs(record: CarbsRecord) {
        val kept = (carbs() + record).filter { it.atEpochMs >= nowEpochMs() - KEEP_DELIVERY_MS }.sortedBy { it.atEpochMs }
        files.write(CARBS_FILE, JSONObject().put("carbs", JSONArray().apply {
            kept.forEach { carbs ->
                put(JSONObject().put("at", carbs.atEpochMs).put("grams", carbs.grams).apply {
                    carbs.foodType?.let { put("type", it) }
                    if (carbs.counted) put("counted", true)
                })
            }
        }))
    }

    /** Microboluses the watch gave itself, for its hourly cap; the pump's own receipt of each is in [delivery]. */
    @Synchronized fun smbs(): List<BolusRecord> = runCatching {
        if (!files.exists(SMB_FILE)) emptyList()
        else files.read(SMB_FILE).getJSONArray("smbs").let { array ->
            List(array.length()) { index -> array.getJSONObject(index).let { BolusRecord(it.getLong("at"), it.getDouble("units")) } }
        }
    }.getOrDefault(emptyList())

    @Synchronized fun addSmb(record: BolusRecord) {
        val kept = (smbs() + record).filter { it.atEpochMs >= nowEpochMs() - KEEP_DELIVERY_MS }.sortedBy { it.atEpochMs }
        files.write(SMB_FILE, JSONObject().put("smbs", JSONArray().apply { kept.forEach { put(JSONObject().put("at", it.atEpochMs).put("units", it.units)) } }))
    }

    // ---- forecasts made, kept to check later whether insulin did what they said ----------------------

    /** Forecasts of the last hours: the phone's from each lease, the watch's own from each decision; see [InsulinEffectiveness]. */
    @Synchronized fun forecastsMade(): List<InsulinEffectiveness.ForecastMade> = runCatching {
        if (!files.exists(FORECAST_HISTORY_FILE)) emptyList()
        else files.read(FORECAST_HISTORY_FILE).getJSONArray("forecasts").let { array ->
            List(array.length()) { index ->
                array.getJSONObject(index).let { item ->
                    val series = item.getJSONArray("series")
                    InsulinEffectiveness.ForecastMade(item.getLong("at"), List(series.length()) { series.getInt(it) })
                }
            }
        }
    }.getOrDefault(emptyList())

    /** Keep a forecast made at [atEpochMs]; one already kept for that moment from the same source is not kept twice (false then). */
    @Synchronized fun addForecastMade(atEpochMs: Long, seriesMgdl: List<Int>, byWatch: Boolean): Boolean {
        if (seriesMgdl.isEmpty()) return false
        val saved = runCatching { if (files.exists(FORECAST_HISTORY_FILE)) files.read(FORECAST_HISTORY_FILE).getJSONArray("forecasts") else null }.getOrNull() ?: JSONArray()
        val kept = JSONArray()
        val since = nowEpochMs() - KEEP_FORECASTS_MS
        for (index in 0 until saved.length()) {
            val item = saved.getJSONObject(index)
            if (item.getLong("at") == atEpochMs && item.optBoolean("byWatch") == byWatch) return false
            if (item.getLong("at") >= since) kept.put(item)
        }
        kept.put(JSONObject().put("at", atEpochMs).put("byWatch", byWatch).put("series", JSONArray(seriesMgdl)))
        files.write(FORECAST_HISTORY_FILE, JSONObject().put("forecasts", kept))
        return true
    }

    // ---- the owner's word that insulin works worse today ------------------------------------------------

    /** Illness, a day spent sitting: more insulin per gram and per mg/dL by [factor], until [untilEpochMs]. */
    class Resistance(val factor: Double, val untilEpochMs: Long, val setAtEpochMs: Long, val reason: String) {
        val extraPercent: Int get() = ((factor - 1.0) * 100).roundToInt()
    }

    /** The resistance mode in force now, or null when none is or it has run out. */
    @Synchronized fun resistance(): Resistance? = runCatching {
        if (!files.exists(RESISTANCE_FILE)) null
        else files.read(RESISTANCE_FILE).let { saved ->
            if (!saved.has("factor")) null
            else Resistance(saved.getDouble("factor"), saved.getLong("until"), saved.optLong("setAt"), saved.optString("reason"))
                .takeIf { it.untilEpochMs > nowEpochMs() && it.factor > 1.0 }
        }
    }.getOrNull()

    /** Switch the mode on with [resistance], or off with null. The factor is held to the regulator's ceiling here as well. */
    @Synchronized fun setResistance(resistance: Resistance?) {
        if (resistance == null) files.write(RESISTANCE_FILE, JSONObject().put("endedAt", nowEpochMs()))
        else files.write(
            RESISTANCE_FILE,
            JSONObject().put("factor", resistance.factor.coerceIn(1.0, WatchRegulator.MAX_RESISTANCE_FACTOR)).put("until", resistance.untilEpochMs)
                .put("setAt", resistance.setAtEpochMs).put("reason", resistance.reason)
        )
    }

    // ---- what the watch said about insulin not acting, and what the owner answered ---------------------

    /** State of the insulin notice and the owner's answers; the rules are in [InsulinAlertPolicy]. */
    @Synchronized fun triage(): JSONObject = runCatching { if (files.exists(TRIAGE_FILE)) files.read(TRIAGE_FILE) else JSONObject() }.getOrDefault(JSONObject())

    @Synchronized fun saveTriage(state: JSONObject) = files.write(TRIAGE_FILE, state)

    private fun saveDelivery(tbrs: List<TbrSegment>, boluses: List<BolusRecord>) {
        val since = nowEpochMs() - KEEP_DELIVERY_MS
        files.write(
            DELIVERY_FILE,
            JSONObject()
                .put("tbrs", JSONArray().apply {
                    tbrs.filter { it.scheduledEndEpochMs >= since }.forEach {
                        put(
                            JSONObject().put("start", it.startEpochMs).put("percent", it.percent).put("minutes", it.durationMinutes)
                                .put("ended", it.endedEpochMs ?: JSONObject.NULL).put("byWatch", it.byWatch)
                        )
                    }
                })
                .put("boluses", JSONArray().apply {
                    boluses.filter { it.atEpochMs >= since }.forEach { put(JSONObject().put("at", it.atEpochMs).put("units", it.units).put("learned", it.learnedAtEpochMs).put("smb", it.smb)) }
                })
        )
    }

    /**
     * Follow what the driver saw on the pump. [byWatch] says whether the command under way is one
     * the watch gave itself; a temporary basal started under it is the watch's own.
     */
    @Synchronized fun onPumpEvent(event: PumpEvent, byWatch: Boolean) {
        val log = delivery()
        when (event.type) {
            PumpEvent.Type.TBR_STARTED   -> {
                val percent = event.tbrPercentage ?: return
                val minutes = event.tbrDurationMinutes ?: return
                // The same start reported twice changes nothing.
                if (log.tbrs.any { it.startEpochMs == event.timestampEpochMs && it.percent == percent }) return
                saveDelivery(log.tbrs + TbrSegment(event.timestampEpochMs, percent, minutes, byWatch = byWatch), log.boluses)
            }

            // The driver reports the end of whatever it had recorded as running. That is the
            // latest temporary basal not yet closed; a later report of the same end finds none.
            PumpEvent.Type.TBR_ENDED     -> {
                val open = log.tbrs.lastOrNull { it.endedEpochMs == null && it.startEpochMs < event.timestampEpochMs } ?: return
                saveDelivery(log.tbrs.map { if (it === open) it.copy(endedEpochMs = event.timestampEpochMs) else it }, log.boluses)
            }

            PumpEvent.Type.BOLUS_INFUSED -> {
                val units = (event.bolusTenthsIU ?: return) / 10.0
                if (log.boluses.any { it.atEpochMs == event.timestampEpochMs && it.units == units }) return
                saveDelivery(
                    log.tbrs,
                    log.boluses + BolusRecord(
                        event.timestampEpochMs, units, learnedAtEpochMs = nowEpochMs(),
                        smb = event.bolusKind == app.aaps.pump.combowatch.protocol.BolusKind.SMB
                    )
                )
            }

            else                         -> Unit
        }
    }

    /**
     * Make the record agree with what the pump itself shows, each time the pump is read.
     *
     * The driver's events cover what this watch was there to see. A temporary basal that was
     * already running when this record began, or one that ended on the pump for a reason no event
     * told of, is put right here from the pump's own screen.
     */
    @Synchronized fun syncWithPump(readAtEpochMs: Long, tbrRunning: Boolean, tbrPercentage: Int?, tbrRemainingMinutes: Int?) {
        val log = delivery()
        val recorded = log.tbrAt(readAtEpochMs)
        if (tbrRunning && tbrPercentage != null && tbrRemainingMinutes != null) {
            if (recorded?.percent == tbrPercentage) return
            val closed = log.tbrs.map { if (it.runsAt(readAtEpochMs)) it.copy(endedEpochMs = readAtEpochMs) else it }
            saveDelivery(closed + TbrSegment(readAtEpochMs, tbrPercentage, tbrRemainingMinutes.coerceAtLeast(1)), log.boluses)
        } else if (recorded != null) {
            saveDelivery(log.tbrs.map { if (it.runsAt(readAtEpochMs)) it.copy(endedEpochMs = readAtEpochMs) else it }, log.boluses)
        }
    }

    /** The pump was unpaired: its delivery, and the snapshot made for it, say nothing about the next one. */
    @Synchronized fun forgetPump() {
        files.write(DELIVERY_FILE, JSONObject().put("tbrs", JSONArray()).put("boluses", JSONArray()))
        files.write(SNAPSHOT_FILE, JSONObject())
    }

    // ---- journal -----------------------------------------------------------------------------------

    @Synchronized fun journal(): List<JSONObject> = runCatching {
        if (!files.exists(JOURNAL_FILE)) emptyList()
        else files.read(JOURNAL_FILE).getJSONArray("entries").let { array -> List(array.length()) { array.getJSONObject(it) } }
    }.getOrDefault(emptyList())

    @Synchronized fun addToJournal(entry: JSONObject) {
        val kept = (journal() + entry.put("at", entry.optLong("at", nowEpochMs()))).takeLast(MAX_JOURNAL_ENTRIES)
        files.write(JOURNAL_FILE, JSONObject().put("entries", JSONArray().apply { kept.forEach { put(it) } }))
    }

    companion object {

        val DEFAULT_MODE = AutonomyPolicy.Mode.OBSERVE

        const val MODE_FILE = "autonomy-mode.json"
        const val SNAPSHOT_FILE = "autonomy-snapshot.json"
        const val GLUCOSE_FILE = "autonomy-glucose.json"
        const val DELIVERY_FILE = "autonomy-delivery.json"
        const val CARBS_FILE = "autonomy-carbs.json"
        const val SMB_FILE = "autonomy-smb.json"
        const val ACTIVITY_FILE = "autonomy-activity.json"
        const val KEEP_ACTIVITIES_MS = 12 * 60 * 60_000L
        const val JOURNAL_FILE = "autonomy-journal.json"
        const val FORECAST_FILE = "autonomy-forecast.json"

        const val FORECAST_HISTORY_FILE = "autonomy-forecast-history.json"
        const val RESISTANCE_FILE = "autonomy-resistance.json"
        const val TRIAGE_FILE = "autonomy-triage.json"

        /** Forecasts are compared with glucose up to two hours on; three hours keeps them with room to spare. */
        const val KEEP_FORECASTS_MS = 3 * 60 * 60_000L

        const val SAME_SAMPLE_MS = 60_000L

        /** Trends need forty minutes; the rest is kept for looking back. */
        const val KEEP_READINGS_MS = 12 * 60 * 60_000L

        /** A forecast looks back as far as its snapshot, at most four hours; an hour of zero is counted over more. */
        const val KEEP_DELIVERY_MS = 12 * 60 * 60_000L
        const val MAX_JOURNAL_ENTRIES = 300
    }
}
