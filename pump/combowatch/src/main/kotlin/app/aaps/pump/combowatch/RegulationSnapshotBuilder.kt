package app.aaps.pump.combowatch

import app.aaps.core.data.model.BS
import app.aaps.core.data.model.TE
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.aps.RT
import app.aaps.core.interfaces.iob.IobCobCalculator
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.objects.activity.ActivityPlanCalculator
import app.aaps.core.objects.trials.TrialRules
import app.aaps.pump.combowatch.protocol.RegulationSnapshot
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Takes from the loop's latest run what the watch needs to keep basal safe while the phone is
 * away, and nothing else.
 *
 * Nothing is computed here for the watch's sake. The insulin activity ahead, the carbohydrates
 * left, the sensitivity and the thresholds are the ones the algorithm itself just worked with;
 * the insulin's action curve is read off the insulin the phone is set up with. The algorithm is
 * not touched and does not know this exists.
 */
@Singleton
class RegulationSnapshotBuilder @Inject constructor(
    private val loop: dagger.Lazy<Loop>,
    private val activePlugin: dagger.Lazy<ActivePlugin>,
    private val iobCobCalculator: dagger.Lazy<IobCobCalculator>,
    private val persistenceLayer: dagger.Lazy<PersistenceLayer>,
    private val pumpSync: PumpSync,
    private val aapsLogger: AAPSLogger,
    private val context: android.content.Context
) {

    @Volatile private var built: RegulationSnapshot? = null

    /**
     * Activities this phone has put into snapshots, start → end of their effect window, and the
     * starts it has taken back. The records themselves vanish from the valid rows once cancelled,
     * so what was sent and is now gone is what the watch must drop; see [cancelledActivities].
     */
    private val sentActivityWindows = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val cancelledActivityStarts = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /** The phone took an activity back (the watch's «не нагрузка» relayed, or adb): the next snapshots say so. */
    fun noteCancelled(startEpochMs: Long, nowEpochMs: Long = System.currentTimeMillis()) {
        cancelledActivityStarts[startEpochMs] = nowEpochMs
    }

    /**
     * The snapshot of the latest loop run, or null while the loop has not produced one that can
     * be used. Built once per run, the first time it is asked for - which is before the command
     * that run led to is sent, while the records still show the temporary basal the run saw.
     */
    fun current(pumpSerial: String, nowEpochMs: Long = System.currentTimeMillis()): RegulationSnapshot? {
        val fresh = runCatching { build(pumpSerial) }
            .onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: no snapshot of the loop run: ${it.message}") }
            .getOrNull()
        if (fresh != null) built = fresh
        val snapshot = built?.takeIf { it.pumpSerial == pumpSerial } ?: return null
        val activities = activitiesOnRecord(nowEpochMs)
        // Read before the figure for now is taken, so that whatever is named here is counted in it.
        val watchCarbs = watchCarbsOnFile(nowEpochMs)
        val cobNow = carbohydratesOnBoardNow()
        return snapshot.copy(
            // The permission to act on it runs from the last time the phone was in touch.
            validUntilEpochMs = nowEpochMs + VALID_FOR_MS,
            cobG = maxOf(snapshot.cobG, cobNow ?: 0.0),
            activities = activities,
            cancelledActivityStarts = cancelledActivities(activities, nowEpochMs),
            lastCarbsAtEpochMs = lastCarbsEntered(nowEpochMs),
            carbsEaten = carbsEaten(nowEpochMs),
            trials = trialsNow(nowEpochMs),
            // Said only beside a figure for now: the run's own knows nothing of an entry filed since, and the
            // watch must then go on counting such an entry itself.
            watchCarbsOnFile = watchCarbs?.takeIf { cobNow != null }
        )
    }

    /**
     * The carbohydrate entries relayed from the watch that are on file here, by the times the watch gave them -
     * the newest of the last half day, which is as long as the watch keeps its own. The figure for now counts
     * each of them from the moment it was filed, so the watch must not add them to it a second time; see
     * [RegulationSnapshot.watchCarbsOnFile]. An entry the owner has deleted here is named too: it is not in the
     * figure, and the watch is not to put it back. One stamped ahead of this phone's clock is not named yet -
     * the figure leaves it out until its time has come. Null when the records cannot be read.
     */
    private fun watchCarbsOnFile(nowEpochMs: Long): List<Long>? = runCatching {
        persistenceLayer.get().getCarbsFromTimeIncludingInvalid(nowEpochMs - WATCH_CARBS_LOOKBACK_MS, true).blockingGet()
            .filter { it.ids.pumpSerial != null && it.timestamp <= nowEpochMs }
            .map { it.timestamp }.distinct().sorted().takeLast(WATCH_CARBS_MAX)
    }.onFailure { aapsLogger.debug(LTag.PUMP, "combowatch: the watch's carbohydrates on file not read for the snapshot: ${it.message}") }
        .getOrNull()

    /**
     * The rules on trial as they stand on this phone, with what they did in the last day: the watch shows the
     * same list and buzzes for the early warning when the owner has switched that on. See [TrialRules].
     */
    private fun trialsNow(nowEpochMs: Long): RegulationSnapshot.Trials? = runCatching {
        val rules = TrialRules.get(context)
        RegulationSnapshot.Trials(
            capOn = rules.capEnabled,
            warnMode = rules.warnMode.name,
            notes = rules.events(nowEpochMs - TRIAL_NOTES_KEPT_MS).takeLast(TRIAL_NOTES_MAX).map { RegulationSnapshot.Trials.Note(it.key, it.atEpochMs, it.text) }
        )
    }.onFailure { aapsLogger.debug(LTag.PUMP, "combowatch: trial rules not read for the snapshot: ${it.message}") }.getOrNull()

    /**
     * When carbohydrates were last entered on this phone - by the wizard, the photo tab, the watch's
     * entry relayed here - within the hours a meal takes. Read anew for every snapshot, like the
     * activities: the watch's check of whether insulin is working must know that a meal is under way
     * even when the phone, having dosed it, counts nothing on board.
     */
    private fun lastCarbsEntered(nowEpochMs: Long): Long? = runCatching {
        persistenceLayer.get().getCarbsFromTimeToTimeExpanded(nowEpochMs - LAST_CARBS_LOOKBACK_MS, nowEpochMs + 60_000L, true)
            .filter { it.isValid && it.amount > 0.0 }
            .maxOfOrNull { it.timestamp }
    }.onFailure { aapsLogger.debug(LTag.PUMP, "combowatch: last carbohydrates not read for the snapshot: ${it.message}") }
        .getOrNull()

    /**
     * What was eaten in the hours a meal takes, as it is on file here: the entries this phone's loop weighs its
     * carbohydrates on board against (its DeclaredCarbForecast takes the lesser of the two), each with the kind
     * its note names. Read anew for every snapshot. Null when the records could not be read - the watch then
     * goes by [lastCarbsEntered] alone.
     */
    private fun carbsEaten(nowEpochMs: Long): List<RegulationSnapshot.CarbsEaten>? = runCatching {
        persistenceLayer.get().getCarbsFromTimeToTimeExpanded(nowEpochMs - LAST_CARBS_LOOKBACK_MS, nowEpochMs + 60_000L, true)
            .filter { it.isValid && it.amount > 0.0 }
            .sortedBy { it.timestamp }
            .takeLast(CARBS_EATEN_MAX)
            .map { RegulationSnapshot.CarbsEaten(it.timestamp, it.amount, RegulationSnapshot.CarbsEaten.typeFromNote(it.notes)) }
    }.onFailure { aapsLogger.debug(LTag.PUMP, "combowatch: carbohydrates eaten not read for the snapshot: ${it.message}") }
        .getOrNull()

    /**
     * Starts the watch should drop: sent in an earlier snapshot while their window still runs but
     * no longer among the valid records (deleted on the phone), and those cancelled explicitly -
     * for the last day, so that a watch that was away still hears of it.
     */
    private fun cancelledActivities(valid: List<RegulationSnapshot.ActivityWindow>, nowEpochMs: Long): List<Long> {
        val dayAgo = nowEpochMs - 24 * 60 * 60_000L
        valid.forEach { sentActivityWindows[it.startEpochMs] = it.startEpochMs + (it.durationMinutes + it.tailMinutes) * 60_000L }
        sentActivityWindows.entries.removeIf { it.value < dayAgo }
        cancelledActivityStarts.entries.removeIf { it.value < dayAgo }
        val validStarts = valid.map { it.startEpochMs }
        sentActivityWindows.forEach { (start, windowEnd) ->
            val stillListed = validStarts.any { kotlin.math.abs(it - start) < 60_000L }
            if (!stillListed && windowEnd >= nowEpochMs - 5 * 60_000L) cancelledActivityStarts.putIfAbsent(start, nowEpochMs)
        }
        return cancelledActivityStarts.keys.sorted()
    }

    /**
     * The walks and sport sessions the phone has on record that still matter: started within the last
     * half day or due within six hours, with their tails. Read anew for every snapshot, because one
     * entered after the loop run must reach the watch before the phone goes away.
     */
    private fun activitiesOnRecord(nowEpochMs: Long): List<RegulationSnapshot.ActivityWindow> = runCatching {
        persistenceLayer.get().getTherapyEventDataFromTime(nowEpochMs - 12 * 60 * 60_000L, TE.Type.EXERCISE, true)
            .filter { it.isValid && it.note?.contains(ACTIVITY_NOTE_PREFIX) == true }
            .mapNotNull { event ->
                val tokens = event.note.orEmpty().split(' ').mapNotNull { part ->
                    val at = part.indexOf('=')
                    if (at <= 0 || at >= part.lastIndex) null else part.substring(0, at) to part.substring(at + 1)
                }.toMap()
                val mode = tokens["mode"]?.takeIf { it == "WALK" || it == "SPORT" } ?: return@mapNotNull null
                val duration = (tokens["duration"]?.toIntOrNull() ?: (event.duration / 60_000L).toInt()).coerceAtLeast(5)
                val tail = (tokens["tail"]?.toIntOrNull() ?: ActivityPlanCalculator.tailMinutes(mode, duration)).coerceIn(0, 360)
                RegulationSnapshot.ActivityWindow(event.timestamp, duration, mode, tail)
            }
            .filter { it.startEpochMs <= nowEpochMs + 6 * 60 * 60_000L && it.startEpochMs + (it.durationMinutes + it.tailMinutes) * 60_000L >= nowEpochMs - 5 * 60_000L }
            .sortedBy { it.startEpochMs }
    }.onFailure { aapsLogger.debug(LTag.PUMP, "combowatch: activities not read for the snapshot: ${it.message}") }
        .getOrDefault(emptyList())

    /**
     * Carbohydrates entered since the run are not in it. The meal bolus that follows them will be
     * in the watch's own record of the pump, and without the carbohydrates beside it that bolus
     * would look to the watch like insulin with nothing to meet it. This is the figure the
     * overview shows, which counts an entry from the moment it is made. Null when the phone has
     * no such figure right now.
     */
    private fun carbohydratesOnBoardNow(): Double? =
        runCatching { iobCobCalculator.get().getCobInfo("combowatch").displayCob }.getOrNull()?.takeIf { it.isFinite() }?.coerceAtLeast(0.0)

    private fun build(pumpSerial: String): RegulationSnapshot? {
        val request = loop.get().lastRun?.request ?: return null
        val iob = request.iobData?.takeIf { it.isNotEmpty() } ?: return null
        val madeAt = iob[0].time
        built?.let { if (it.madeAtEpochMs == madeAt && it.pumpSerial == pumpSerial) return it }

        val result = request.rawData() as? RT
        val algorithmProfile = request.oapsProfileAimi
        val sensitivity = (result?.variable_sens ?: request.variableSens ?: algorithmProfile?.sens)
            ?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val carbRatio = (algorithmProfile?.carb_ratio ?: request.oapsProfile?.carb_ratio ?: request.oapsProfileAutoIsf?.carb_ratio)
            ?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val state = pumpSync.expectedPumpState()
        val dia = (algorithmProfile?.dia?.takeIf { it > 0.0 } ?: state.profile?.dia)?.takeIf { it.isFinite() && it > 0.0 } ?: return null

        val insulin = activePlugin.get().activeInsulin
        val unitDose = BS(timestamp = 0L, amount = 1.0, type = BS.Type.NORMAL)
        val remaining = List(INSULIN_SAMPLES) { index ->
            insulin.iobCalcForTreatment(unitDose, index * INSULIN_SAMPLE_MS, dia).iobContrib.coerceIn(0.0, 1.0)
        }

        // What the records show running as this run's insulin curve was computed. Asked for now,
        // before the run's own command changes it.
        val assumed = state.temporaryBasal?.takeIf { it.end > madeAt }?.let { tbr ->
            state.profile?.let { profile -> RegulationSnapshot.AssumedTbr(tbr.convertedToAbsolute(madeAt, profile), tbr.end) }
        }

        // What the phone's wizard corrects by: the watch's meal calculation uses it, and the schedule below takes it as its level.
        val averageSensitivity = runCatching { activePlugin.get().activeAPS.getAverageIsfMgdl(madeAt, "combowatch") }.getOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        val schedule = scheduleForTheDay(state.profile, averageSensitivity ?: sensitivity, madeAt)

        return RegulationSnapshot(
            madeAtEpochMs = madeAt,
            pumpSerial = pumpSerial,
            validUntilEpochMs = 0L,
            targetMgdl = result?.targetBG ?: request.targetBG,
            hypoThresholdMgdl = result?.hypoThreshold ?: 0.0,
            sensitivityMgdlPerU = sensitivity,
            carbRatioGPerU = carbRatio,
            cobG = request.mealData?.mealCOB ?: 0.0,
            iobU = iob[0].iob,
            insulinActivity = iob.map { it.activity },
            insulinRemaining = remaining,
            assumedTbr = assumed,
            phoneForecast = result?.predBGs?.AIMI_FINAL,
            // The phone's own «eat N g within M min», so that the watch face shows the same figure (31.10.2026:
            // the phone asked for 5 g while the watch, by its own floor-80 arithmetic, showed nothing).
            carbsRequiredG = request.carbsReq.coerceAtLeast(0),
            carbsRequiredWithinMin = request.carbsReqWithin.takeIf { request.carbsReq > 0 && it > 0 },
            // What the phone's wizard corrects by, so that the watch's meal calculation matches it.
            foodSensitivityMgdlPerU = averageSensitivity,
            schedule = schedule
        ).takeIf { it.isWellFormed }
            ?.also {
                aapsLogger.debug(
                    LTag.PUMP,
                    "combowatch: snapshot of the loop run at $madeAt: IOB ${it.iobU}, COB ${it.cobG}, ISF ${it.sensitivityMgdlPerU}; " +
                        (it.schedule?.let { day -> "schedule for the day: " + describe(day) } ?: "no schedule for the day (profile not read)")
                )
            }
    }

    /**
     * The coefficients for each hour of the day, for a watch left alone for longer than this run's own numbers
     * describe (see [RegulationSnapshot.DaySchedule]). The sensitivity keeps the level the phone's wizard
     * corrects by and follows the profile's hours in proportion; the carbohydrate ratio is the one the phone
     * itself would dose by at that hour - the meal teacher's where it has a lesson, the profile's otherwise;
     * the target is the profile's. Null when the profile cannot be read or a number comes out that is none:
     * the watch then forecasts for four hours, as before.
     */
    private fun scheduleForTheDay(profile: Profile?, sensitivityLevelMgdlPerU: Double, madeAt: Long): RegulationSnapshot.DaySchedule? = runCatching {
        profile ?: return null
        val calendar = java.util.Calendar.getInstance().apply { timeInMillis = madeAt }
        val secondsNow = calendar.get(java.util.Calendar.HOUR_OF_DAY) * 3600 + calendar.get(java.util.Calendar.MINUTE) * 60
        val profileSensitivityNow = profile.getIsfMgdlTimeFromMidnight(secondsNow).takeIf { it.isFinite() && it > 0.0 } ?: return null
        val aps = runCatching { activePlugin.get().activeAPS }.getOrNull()
        val sensitivities = ArrayList<Double>(24)
        val carbRatios = ArrayList<Double>(24)
        val targets = ArrayList<Double>(24)
        for (hour in 0 until RegulationSnapshot.DaySchedule.HOURS) {
            // The middle of the hour, on the day of the run: the profile and the teacher both go by the time of day.
            val seconds = hour * 3600 + 1800
            val at = (calendar.clone() as java.util.Calendar).apply {
                set(java.util.Calendar.HOUR_OF_DAY, hour); set(java.util.Calendar.MINUTE, 30); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis
            sensitivities += sensitivityLevelMgdlPerU * profile.getIsfMgdlTimeFromMidnight(seconds) / profileSensitivityNow
            carbRatios += runCatching { aps?.takeIf { it.supportsDynamicIc() }?.getIc(at, profile) }.getOrNull()?.takeIf { it.isFinite() && it > 0.0 }
                ?: profile.getIcTimeFromMidnight(seconds)
            targets += (profile.getTargetLowMgdlTimeFromMidnight(seconds) + profile.getTargetHighMgdlTimeFromMidnight(seconds)) / 2.0
        }
        RegulationSnapshot.DaySchedule(sensitivities, carbRatios, targets).takeIf { it.isWellFormed }
    }.onFailure { aapsLogger.debug(LTag.PUMP, "combowatch: no schedule for the day in the snapshot: ${it.message}") }.getOrNull()

    private fun describe(day: RegulationSnapshot.DaySchedule): String {
        fun range(values: List<Double>) = String.format(java.util.Locale.US, "%.1f-%.1f", values.min(), values.max())
        return "ISF ${range(day.sensitivityMgdlPerU)}, CR ${range(day.carbRatioGPerU)}, target ${range(day.targetMgdl)}"
    }

    companion object {

        /** Without the phone for longer than this the watch stops acting on what the phone last knew. */
        const val VALID_FOR_MS = 24 * 60 * 60_000L

        /** What the trial rules did in the last day goes to the watch, the newest few. */
        private const val TRIAL_NOTES_KEPT_MS = 24 * 60 * 60_000L
        private const val TRIAL_NOTES_MAX = 8

        /** How far back the last entry of carbohydrates is looked for. */
        private const val LAST_CARBS_LOOKBACK_MS = 6 * 60 * 60_000L

        /** Entries named to the watch at most; extended carbohydrates come as one entry per piece. */
        private const val CARBS_EATEN_MAX = 60

        /** The watch keeps its own entries of carbohydrates for half a day; those on file here are named for as long. */
        private const val WATCH_CARBS_LOOKBACK_MS = 12 * 60 * 60_000L
        private const val WATCH_CARBS_MAX = 48

        /** The note the phone's Activity v2 puts on an exercise record. */
        const val ACTIVITY_NOTE_PREFIX = "AIMI_ACTIVITY_V2 "

        /** The curve is read every two and a half minutes for eight hours, as the watch expects it. */
        private const val INSULIN_SAMPLES = 193
        private const val INSULIN_SAMPLE_MS = 150_000L
    }
}
