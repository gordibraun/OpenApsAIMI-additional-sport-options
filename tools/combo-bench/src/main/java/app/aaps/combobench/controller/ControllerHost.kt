package app.aaps.combobench.controller

import android.content.ComponentName
import android.content.Context
import android.util.Log
import android.content.Intent
import android.app.PendingIntent
import android.os.BatteryManager
import app.aaps.combobench.BenchFiles
import app.aaps.combobench.BuildConfig
import app.aaps.combobench.ManualPumpRuntime
import app.aaps.combobench.ManualPumpTarget
import app.aaps.combobench.TriageActivity
import app.aaps.pump.combowatch.executor.ComboExecutor
import app.aaps.pump.combowatch.executor.AutonomyPolicy
import app.aaps.pump.combowatch.executor.CommandGate
import app.aaps.pump.combowatch.executor.CommandJournal
import app.aaps.pump.combowatch.executor.EventOutbox
import app.aaps.pump.combowatch.executor.SimpleCommandJournal
import app.aaps.pump.combowatch.protocol.ActivitySample
import app.aaps.pump.combowatch.protocol.ActivitySamples
import app.aaps.pump.combowatch.protocol.ComboCommand
import app.aaps.pump.combowatch.protocol.ComboResult
import app.aaps.pump.combowatch.protocol.ComboWatchProtocol
import app.aaps.pump.combowatch.protocol.CommandKind
import app.aaps.pump.combowatch.protocol.ControlLease
import app.aaps.pump.combowatch.protocol.GlucoseFill
import app.aaps.pump.combowatch.protocol.Outcome
import app.aaps.pump.combowatch.protocol.PumpAlerts
import app.aaps.pump.combowatch.protocol.PumpEvent
import app.aaps.pump.combowatch.protocol.PumpSnapshot
import app.aaps.pump.combowatch.protocol.RegulationSnapshot
import app.aaps.pump.combowatch.protocol.WatchHeartbeat
import app.aaps.pump.combowatch.executor.UncountedBolus
import app.aaps.pump.combowatch.regulation.ActivityEffect
import app.aaps.pump.combowatch.regulation.ActivityRecord
import app.aaps.pump.combowatch.regulation.CarbsNeeded
import app.aaps.pump.combowatch.regulation.CarbsRecord
import app.aaps.pump.combowatch.regulation.WatchRegulator
import app.aaps.pump.combowatch.regulation.GlucoseReading
import app.aaps.pump.combowatch.regulation.GlucoseTrend
import app.aaps.pump.combowatch.regulation.InsulinEffectiveness
import app.aaps.pump.combowatch.regulation.OwnCarbs
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * The watch-side controller: holds the lease, the journal and the event outbox, and runs commands
 * from the phone against the pump one at a time.
 *
 * It talks to the phone only through the relay in the AAPS watch app, because the Wear data layer
 * connects apps of the same package and the phone's counterpart is AAPS. Everything that matters
 * for safety - who may control the pump, what already ran, what the pump did - lives here, next to
 * the pump pairing, and survives restarts on disk.
 */
internal class ControllerHost private constructor(context: Context) {

    private val context = context.applicationContext
    private val files = BenchFiles(context)

    private val journal: CommandJournal = SimpleCommandJournal(initial = loadJournal(), persist = ::saveJournal)
    private val outbox = loadOutbox()

    /**
     * When the phone said it had each reported bolus, by the bolus's time, for the face (FaceFreshness.bolusMissingFromFigure).
     * Kept in memory only: after a restart of this process the older rule stands for the boluses filed before it.
     */
    private val bolusFiledAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    @Volatile private var lease: ControlLease? = loadLease()

    /** When the phone last said anything, by this watch's clock; survives a restart of the app. */
    @Volatile private var phoneLastHeardEpochMs: Long = runCatching {
        if (files.exists(PHONE_HEARD_FILE)) files.read(PHONE_HEARD_FILE).getLong("at") else 0L
    }.getOrDefault(0L)

    private fun phoneHeard() {
        val now = System.currentTimeMillis()
        // Written at most once a minute: it only has to be right to within the minutes that matter.
        if (now - phoneLastHeardEpochMs >= 60_000L) runCatching { files.write(PHONE_HEARD_FILE, JSONObject().put("at", now)) }
        phoneLastHeardEpochMs = now
    }
    @Volatile private var lastSnapshot: PumpSnapshot? = null
    @Volatile private var pumpReachable = false
    /** When a command last failed to reach the pump; zero when none did since the last read. */
    @Volatile private var pumpNotReachedAtEpochMs = 0L

    /** The alert screen the last command failed on - an error that stopped the pump, as a rule - until the pump is read again. See [PumpAlerts]. */
    @Volatile private var pumpScreen: PumpAlerts.Screen? = null
    @Volatile private var pumpScreenToldAtEpochMs = 0L

    /** What the pump itself has warned of (its W1, W2) since it was last read; the driver confirms those screens for the owner. */
    private val pumpWarned: MutableSet<PumpAlerts.Supply> = java.util.Collections.synchronizedSet(HashSet())
    @Volatile private var pumpToldCache: PumpAlerts.Told? = null
    private val pumpAlertLock = Any()

    /** Sensor readings the phone asked for with its last lease; they go with the next heartbeat. See [GlucoseFill]. */
    @Volatile private var glucoseFillDue: GlucoseFill.Answer? = null
    @Volatile private var glucoseFillNoted: String? = null

    /** What the watch keeps for the time it may be on its own. */
    val autonomy = AutonomyStore(files)

    /** Sensing a walk or a sport session from heart rate and the fitness app's workouts; see [ActivityDetector]. */
    private val detector: ActivityDetector = runCatching {
        if (files.exists(SENSING_FILE)) ActivityDetector.fromJson(files.read(SENSING_FILE)) else ActivityDetector()
    }.getOrDefault(ActivityDetector())
    private val sensingLock = Any()

    /** Signs of having gone deaf to the phone; see [DeafnessWatchdog]. */
    private val watchdog = DeafnessWatchdog()
    private val startedEpochMs = System.currentTimeMillis()
    @Volatile private var sendsSinceAck = 0
    @Volatile private var lastSendEpochMs = 0L
    @Volatile private var watchdogBusy = false

    /** Minute-by-minute pulse and steps for the record; see [ActivitySampleLog]. */
    private val sampleLog: ActivitySampleLog = runCatching {
        if (files.exists(SAMPLES_FILE)) ActivitySampleLog.fromJson(files.read(SAMPLES_FILE)) else ActivitySampleLog()
    }.getOrDefault(ActivitySampleLog())
    private var samplesSavedAtEpochMs = 0L

    /**
     * Declared above `init` on purpose: init starts the sensing thread at once, and a property
     * declared below it does not exist yet when that thread runs - 0.62/0.63 threw
     * NullPointerException there (a `by lazy` delegate too), and no pulse, steps or workouts
     * reached the watch from 04.11.2026 17:16 until 05.11 14:35.
     */
    private val stepCounter = StepCounter(context) { start, end, count -> onSteps(start, end, count, daily = false) }

    init {
        // Health Services keeps delivering to the service across restarts once registered; asking again is harmless.
        Thread {
            runCatching { startSensing() }.onFailure {
                Log.e(ActivitySensing.TAG, "sensing not started: ${it.javaClass.simpleName}: ${it.message}", it)
                noteSensingFailure(it)
            }
        }.start()
        pruneSessionRecords()
    }

    @Volatile private var sessionRecordsPrunedAtEpochMs = 0L

    /**
     * Session records pile up - 9 632 files, 180 MB on 03.11.2026 - and every listing of the
     * directory then takes seconds (the SOS pack froze the journal screen twice). Two weeks of
     * them are enough for diagnostics; the rest go, in the background, once a day.
     */
    private fun pruneSessionRecords() {
        val now = System.currentTimeMillis()
        if (now - sessionRecordsPrunedAtEpochMs < 24 * 60 * 60_000L) return
        sessionRecordsPrunedAtEpochMs = now
        Thread {
            runCatching {
                val keepFrom = now - SESSION_RECORDS_KEEP_MS
                var deleted = 0
                context.filesDir.listFiles { f -> f.name.startsWith("controller-session-") && f.name.endsWith(".json") }
                    ?.filter { it.lastModified() < keepFrom }?.forEach { if (it.delete()) deleted++ }
                if (deleted > 0) Log.i("ComboController", "pruned $deleted session records older than two weeks")
            }.onFailure { Log.w("ComboController", "session records not pruned: ${it.javaClass.simpleName}") }
        }.start()
    }

    private val session = DriverPumpSession(
        context, files,
        onEvent = { event ->
            // Stamped here, where the pump is known for certain, rather than left for the phone to infer.
            outbox.append(event.copy(pumpSerial = heldPump()))
            // The watch's own record of what the pump delivered, whoever asked for it.
            runCatching { autonomy.onPumpEvent(event, byWatch = runner.ownCommandInFlight) }
            // A reading the owner asked for shows what it found; see [readPumpForOwner].
            if (event.type == PumpEvent.Type.BOLUS_INFUSED) ownerReadFinds?.let { finds -> synchronized(finds) { finds.add(event) } }
            // A bolus or a basal change shows on the face at once, not at its next scheduled redraw.
            if (event.type == PumpEvent.Type.BOLUS_INFUSED || event.type == PumpEvent.Type.TBR_STARTED || event.type == PumpEvent.Type.TBR_ENDED) refreshFace()
            // The pump's own warning of its battery or cartridge: told to the owner with the reading that ends this session.
            if (event.type == PumpEvent.Type.BATTERY_LOW) pumpWarned += PumpAlerts.Supply.BATTERY
            if (event.type == PumpEvent.Type.RESERVOIR_LOW) pumpWarned += PumpAlerts.Supply.RESERVOIR
        },
        onPumpRead = { snapshot, boluses ->
            lastSnapshot = snapshot
            pumpReachable = true
            pumpNotReachedAtEpochMs = 0L
            runCatching { pumpScreenGone() }
            runCatching { lookAtPumpSupplies(snapshot) }
            runCatching { autonomy.syncWithPump(snapshot.readAtEpochMs, snapshot.tbrRunning, snapshot.tbrPercentage, snapshot.tbrRemainingMinutes) }
            executor.reconcile(snapshot, boluses)
        }
    )

    private val executor: ComboExecutor = ComboExecutor(
        CommandGate({ System.currentTimeMillis() }, { maxBolusTenthsIU() }, { heldPump() }),
        journal, session
    ) { System.currentTimeMillis() }

    /** Who leads the basal and when that changed; see [LeadershipLog]. */
    private val leadership = LeadershipLog(
        load = {
            if (!files.exists(LEADERSHIP_FILE)) emptyList()
            else files.read(LEADERSHIP_FILE).getJSONArray("entries").let { array -> List(array.length()) { array.getJSONObject(it) } }
        },
        save = { entries -> files.write(LEADERSHIP_FILE, JSONObject().put("entries", JSONArray(entries))) }
    )

    private val runner: AutonomyRunner = AutonomyRunner(
        store = autonomy,
        executor = executor,
        phoneLease = { lease },
        phoneLastHeardEpochMs = { phoneLastHeardEpochMs },
        heldPump = { heldPump() },
        pumpBasalUph = { pumpBasalUph() },
        note = { text, at -> outbox.append(PumpEvent(0, PumpEvent.Type.WATCH_NOTE, at, pumpSerial = heldPump(), note = text)) },
        askForCarbs = ::notifyCarbs,
        // The bench's own manual sessions use the same pump and pairing; never overlap with them.
        pumpInOtherUse = { ManualPumpRuntime.get(this.context).usingBluetoothNow() },
        beforePumpSession = ::leaveTheSensorItsWindow,
        lastPumpReadEpochMs = { savedSnapshot()?.readAtEpochMs },
        onOwnResult = ::notePumpAnswer,
        ownerBolusLimitTenths = { ownerBolusLimitTenths() }
    )

    /** What a command's answer says about the pump being within reach; the face shows it. */
    private fun notePumpAnswer(result: ComboResult) {
        if (result.outcome == Outcome.FAILED && result.reason?.startsWith("pump not reached") == true) {
            pumpReachable = false
            pumpNotReachedAtEpochMs = System.currentTimeMillis()
        }
        result.snapshot?.let { lastSnapshot = it }
        runCatching { lookAtPumpScreen(result) }
        refreshFace()
    }

    // ---- what the pump says about itself: battery, cartridge, error screens; see [PumpAlerts] -----------------

    private fun pumpTold(): PumpAlerts.Told = pumpToldCache ?: runCatching {
        if (files.exists(PUMP_ALERTS_FILE)) PumpAlerts.Told.fromJson(files.read(PUMP_ALERTS_FILE)) else PumpAlerts.Told()
    }.getOrDefault(PumpAlerts.Told()).also { pumpToldCache = it }

    /**
     * The pump's battery and cartridge, as last read. The watch is the one that is always with the pump - of the
     * two days the battery ran down in November 2026 the phone was out of reach for hours - so it says this
     * itself, on the wrist: once when first seen, then by day, six hours apart. Looked at with every reading of
     * the pump and, for the reminders, whenever the phone or the sensor gives the watch a reason to be awake.
     */
    private fun lookAtPumpSupplies(snapshot: PumpSnapshot? = savedSnapshot()) = synchronized(pumpAlertLock) {
        val warned = synchronized(pumpWarned) { pumpWarned.toSet().also { pumpWarned.clear() } }
        if (snapshot == null && warned.isEmpty()) return@synchronized
        val now = System.currentTimeMillis()
        val told = pumpTold()
        val step = PumpAlerts.supplies(now, java.util.TimeZone.getDefault(), snapshot?.batteryState, snapshot?.reservoirUnits, told, warned)
        step.cleared.forEach {
            cancelPumpNotice(supplyNotificationId(it))
            journalLine(now, "PUMP_ALERT", if (it == PumpAlerts.Supply.BATTERY) "Батарейка помпы заменена" else "Картридж помпы заменён")
        }
        step.notices.forEach { (supply, notice) ->
            journalLine(now, "PUMP_ALERT", notice.full)
            notifyPump(supplyNotificationId(supply), notice)
        }
        if (step.told != told) {
            pumpToldCache = step.told
            files.write(PUMP_ALERTS_FILE, step.told.toJson())
        }
    }

    private fun supplyNotificationId(supply: PumpAlerts.Supply) =
        if (supply == PumpAlerts.Supply.BATTERY) PUMP_BATTERY_NOTIFICATION_ID else PUMP_RESERVOIR_NOTIFICATION_ID

    /**
     * The watch's own battery while the phone is away: said on the wrist at 25 and at 15 per cent, with what it
     * means for the pump; see [app.aaps.pump.combowatch.protocol.WatchBattery]. Looked at wherever the pump's
     * own battery is.
     */
    private fun lookAtWatchBattery() = synchronized(pumpAlertLock) {
        val battery = context.getSystemService(BatteryManager::class.java)
        val now = System.currentTimeMillis()
        val told = runCatching { if (files.exists(WATCH_BATTERY_FILE)) files.read(WATCH_BATTERY_FILE).optInt("told", 0) else 0 }.getOrDefault(0)
        val step = app.aaps.pump.combowatch.protocol.WatchBattery.step(
            percent = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
            charging = battery?.isCharging == true,
            phoneSilentMs = phoneLastHeardEpochMs.takeIf { it > 0L }?.let { now - it },
            told = told
        )
        step.notice?.let { notice ->
            journalLine(now, "WATCH_BATTERY", notice.full)
            notifyPump(WATCH_BATTERY_NOTIFICATION_ID, notice)
        }
        if (step.told != told) {
            if (step.told == app.aaps.pump.combowatch.protocol.WatchBattery.TOLD_NOTHING) cancelPumpNotice(WATCH_BATTERY_NOTIFICATION_ID)
            files.write(WATCH_BATTERY_FILE, JSONObject().put("told", step.told).put("at", now))
        }
    }

    /**
     * A command failed on a screen of the pump: an error, with which the pump has stopped delivering (E2 on
     * 28.11.2026 was a line in a log and a cross on the face), or a warning the driver cannot put away. Said at
     * once, at any hour, and again for as long as commands keep failing on it: see [PumpAlerts.repeatAfterMs].
     */
    private fun lookAtPumpScreen(result: ComboResult) {
        if (result.outcome == Outcome.DONE) { pumpScreenGone(); return }
        val screen = PumpAlerts.screenIn(result.reason) ?: return
        val now = System.currentTimeMillis()
        val again = screen == pumpScreen
        pumpScreen = screen
        if (again && now - pumpScreenToldAtEpochMs < PumpAlerts.repeatAfterMs(screen)) return
        pumpScreenToldAtEpochMs = now
        val notice = PumpAlerts.notice(screen)
        journalLine(now, "PUMP_ALERT", notice.full)
        notifyPump(PUMP_SCREEN_NOTIFICATION_ID, notice)
    }

    /** The pump carried out a command or was read: whatever screen it showed has been dealt with. */
    private fun pumpScreenGone() {
        if (pumpScreen == null) return
        pumpScreen = null
        pumpScreenToldAtEpochMs = 0L
        cancelPumpNotice(PUMP_SCREEN_NOTIFICATION_ID)
        journalLine(System.currentTimeMillis(), "PUMP_ALERT", "Помпа снова отвечает")
    }

    /**
     * On the wrist: a short double buzz for a supply running low; a long insistent one for a pump that has
     * stopped, or a battery about to stop it.
     */
    private fun notifyPump(id: Int, notice: PumpAlerts.Notice, rehearsal: Boolean = false) {
        runCatching {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            val channel = if (notice.urgent) PUMP_STOPPED_CHANNEL else PUMP_SUPPLY_CHANNEL
            val pattern = if (notice.urgent) longArrayOf(0, 800, 300, 800, 300, 800, 300, 800) else longArrayOf(0, 300, 150, 300)
            manager.createNotificationChannel(
                android.app.NotificationChannel(channel, if (notice.urgent) "Помпа остановилась" else "Помпа: батарейка и инсулин", android.app.NotificationManager.IMPORTANCE_HIGH).apply {
                    enableVibration(true)
                    vibrationPattern = pattern
                }
            )
            val open = PendingIntent.getActivity(
                context, 10, Intent(context, app.aaps.combobench.ControlLogActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            // Taken down first, so that a reminder of what is still on the list buzzes again.
            manager.cancel(id)
            manager.notify(
                id,
                android.app.Notification.Builder(context, channel)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle(if (rehearsal) "ПРОВЕРКА. ${notice.title}" else notice.title)
                    .setContentText(notice.text)
                    .setStyle(android.app.Notification.BigTextStyle().bigText(notice.text))
                    .setCategory(android.app.Notification.CATEGORY_ALARM)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
            )
            if (notice.urgent) buzzAsAlarm(pattern)
        }.onFailure { Log.w("ComboController", "pump notice not shown: ${it.javaClass.simpleName}: ${it.message}") }
        refreshFace()
    }

    /**
     * The watch's own vibration as an alarm, besides the one its notification makes: for a pump that has stopped.
     * On the owner's watch this adds nothing as things stand - 29.11.2026: the system's «vibrate» switch is off
     * there and any vibration an app asks for itself comes back "ignored for settings", whatever it is asked as;
     * what is felt on the wrist is the notification's own. Kept for a watch on which that switch is on.
     */
    private fun buzzAsAlarm(pattern: LongArray) = runCatching {
        @Suppress("DEPRECATION")
        context.getSystemService(android.os.Vibrator::class.java)?.vibrate(
            android.os.VibrationEffect.createWaveform(pattern, -1),
            android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM).build()
        )
    }

    private fun cancelPumpNotice(id: Int) = runCatching { context.getSystemService(android.app.NotificationManager::class.java).cancel(id) }

    /**
     * From adb: a notice about the pump shown the way the real one is, marked «ПРОВЕРКА». Nothing is remembered,
     * nothing is written to the journal and the pump is not touched.
     */
    fun rehearsePumpAlert(what: String): String {
        if (what == "CLEAR") {
            listOf(PUMP_SCREEN_NOTIFICATION_ID, PUMP_BATTERY_NOTIFICATION_ID, PUMP_RESERVOIR_NOTIFICATION_ID, WATCH_BATTERY_NOTIFICATION_ID).forEach { cancelPumpNotice(it) }
            return "cleared"
        }
        val (id, notice) = when (what) {
            "WATCH_25"      -> WATCH_BATTERY_NOTIFICATION_ID to app.aaps.pump.combowatch.protocol.WatchBattery.low(25)
            "WATCH_15"      -> WATCH_BATTERY_NOTIFICATION_ID to app.aaps.pump.combowatch.protocol.WatchBattery.veryLow(15)
            "BATTERY_LOW"   -> PUMP_BATTERY_NOTIFICATION_ID to PumpAlerts.batteryLow()
            "BATTERY_EMPTY" -> PUMP_BATTERY_NOTIFICATION_ID to PumpAlerts.batteryEmpty()
            "RESERVOIR"     -> PUMP_RESERVOIR_NOTIFICATION_ID to PumpAlerts.reservoirLow(18)
            else            -> PUMP_SCREEN_NOTIFICATION_ID to PumpAlerts.notice(
                Regex("^([EW])(\\d+)$").find(what)?.let { PumpAlerts.Screen(it.groupValues[1] == "E", it.groupValues[2].toInt()) } ?: return "unknown: $what"
            )
        }
        notifyPump(id, notice, rehearsal = true)
        return notice.full
    }

    /**
     * Hold the pump back while the glucose sensor is due to speak; see [SensorWindows]. Called
     * with the pump turn held, so nothing else reaches the pump meanwhile. A reading arriving
     * during the wait means the window is over, and the wait ends with it.
     */
    private fun leaveTheSensorItsWindow() {
        val started = System.currentTimeMillis()
        var announced = false
        while (true) {
            val now = System.currentTimeMillis()
            val until = SensorWindows.waitUntil(now, autonomy.readings()) ?: return
            if (now - started >= MAX_SENSOR_WAIT_MS) return
            if (!announced) {
                announced = true
                android.util.Log.i("ComboController", "pump waits ${(until - now) / 1000}s: the sensor's window comes first")
            }
            android.os.SystemClock.sleep(minOf(until - now, SENSOR_WAIT_SLICE_MS).coerceAtLeast(250L))
        }
    }

    @Volatile private var lastFaceCarbsLogged: Int? = -1
    private var lastPhoneCarbsAsk: Pair<Int, Long>? = null

    /**
     * The phone's own «eat N g» reaches the wrist as a notice too, but only when it is worth a
     * buzz (at least [FaceGraph.MIN_CARBS_SHOWN_G] g, wanted within an hour) and once per figure;
     * a few grams over two hours stay a line on the face.
     */
    private fun maybeAskCarbsFromPhone(snapshot: RegulationSnapshot) {
        val grams = snapshot.carbsRequiredG?.takeIf { it >= FaceGraph.MIN_CARBS_SHOWN_G } ?: return
        val within = snapshot.carbsRequiredWithinMin ?: return
        if (within > PHONE_CARBS_ASK_URGENT_MIN) return
        val now = System.currentTimeMillis()
        lastPhoneCarbsAsk?.let { (lastGrams, at) -> if (lastGrams == grams && now - at < PHONE_CARBS_ASK_REPEAT_MS) return }
        lastPhoneCarbsAsk = grams to now
        notifyCarbs(grams, "Телефон просит $grams г углеводов в течение $within мин; на циферблате то же число.", subtitle = "Так же говорит телефон")
    }

    /** A notification that vibrates: the one thing the watch asks of its wearer by itself. */
    private fun notifyCarbs(grams: Int, why: String, subtitle: String = "Одной остановки базала не хватит") {
        runCatching {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            manager.createNotificationChannel(
                android.app.NotificationChannel(CARBS_CHANNEL, "Низкий прогноз", android.app.NotificationManager.IMPORTANCE_HIGH).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 400, 200, 400, 200, 400)
                }
            )
            manager.notify(
                CARBS_NOTIFICATION_ID,
                android.app.Notification.Builder(context, CARBS_CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle("Съешьте около $grams г углеводов")
                    .setContentText(subtitle)
                    .setStyle(android.app.Notification.BigTextStyle().bigText("$subtitle. $why"))
                    .setCategory(android.app.Notification.CATEGORY_ALARM)
                    .setAutoCancel(true)
                    .build()
            )
        }
    }

    val isBusy: Boolean get() = executor.isBusy

    /** Held by whatever is using the pump or changing which pump is held; one at a time. */
    private val pumpTurn = Any()

    /** Run [block] while no command is using the pump, and keep commands out until it returns. */
    fun <T> whilePumpIdle(block: () -> T): T = synchronized(pumpTurn) { block() }

    /** The pump this watch is fully paired with, as the driver names it. */
    private fun heldPump(): String? = ManualPumpRuntime.get(context).pairedPump()?.pump

    /**
     * What the owner should know before the pump is unpaired, in the words shown on the watch.
     * None of it prevents the unpairing: a pump that is broken or gone has to be replaceable.
     */
    fun unpairWarnings(testPump: Boolean): List<String> {
        val warnings = mutableListOf<String>()
        val now = System.currentTimeMillis()
        journal.unresolved()?.let { entry ->
            val what = when (entry.kind) {
                CommandKind.DELIVER_BOLUS -> "болюс ${(entry.bolusTenthsIU ?: 0) / 10.0} ЕД"
                CommandKind.SET_TBR       -> "TBR ${entry.tbrPercentage ?: "?"} %"
                CommandKind.CANCEL_TBR    -> "отмена TBR"
                CommandKind.SET_BASAL_PROFILE -> "запись базального профиля"
                else                      -> "команда"
            }
            warnings += "Исход последней команды ($what) не выяснен. После отвязки узнать его можно будет только по самой помпе"
        }
        val pending = outbox.pending()
        if (pending.isNotEmpty() && testPump)
            warnings += "Записи тестовой помпы (${pending.size}) телефону не передаются и будут удалены"
        else if (pending.isNotEmpty()) {
            val boluses = pending.count { it.type == PumpEvent.Type.BOLUS_INFUSED }
            warnings += "Телефон ещё не получил записей с этой помпы: ${pending.size}" +
                (if (boluses > 0) ", из них болюсов: $boluses" else "") + ". Они будут переданы, когда телефон окажется на связи"
        }
        if (lease?.liveAt(now) == true) warnings += "Телефон сейчас управляет помпой через часы; после отвязки его команды выполняться не будут"
        savedSnapshot()?.let { snapshot ->
            val remaining = (snapshot.tbrRemainingMinutes ?: 0) - ((now - snapshot.readAtEpochMs) / 60_000L).toInt()
            if (snapshot.tbrRunning && remaining > 0)
                warnings += "На помпе, по последним данным, идёт TBR ${snapshot.tbrPercentage} % ещё около $remaining мин; он продолжится"
        }
        return warnings
    }

    /** The last reading of the held pump, from memory or, after a restart, from the last heartbeat. */
    private fun savedSnapshot(): PumpSnapshot? = lastSnapshot ?: runCatching {
        if (!files.exists(HEARTBEAT_FILE)) null
        else WatchHeartbeat.fromJson(files.read(HEARTBEAT_FILE)).snapshot?.takeIf { it.pumpSerial == heldPump() }
    }.getOrNull()

    /**
     * Called when the pump is unpaired, after the pairing itself is gone.
     *
     * What is known about that pump is dropped, and commands whose outcome was never established
     * are given up: the next pump's screen and history are no evidence about them, so they must
     * not be settled from it. Everything else is kept on purpose. The journal still answers a
     * late copy of an old command instead of running it; the lease is the phone's statement and
     * names the pump it was granted for, so it authorises nothing on another pump; and the
     * events not yet acknowledged still go to the phone, each naming the pump it was seen on -
     * they are how the phone accounts for insulin that pump delivered.
     *
     * @return the commands whose outcome was given up, for telling the owner.
     */
    fun forgetPump(wasTestPump: Boolean): List<CommandJournal.Entry> {
        val givenUp = journal.abandonUnresolved("pump unpaired before the outcome was established")
        // The bench's test pump is not connected to anybody, so what it "delivered" must never be
        // counted as insulin. Its events are the only ones ever dropped unsent - along with those
        // from before events named their pump, when the test pump was the only pump there was.
        if (wasTestPump) outbox.discard { it.pumpSerial == null || it.pumpSerial == "PUMP_${ManualPumpTarget.TEST_SERIAL}" }
        autonomy.forgetPump()
        lastSnapshot = null
        pumpReachable = false
        for (name in listOf(HEARTBEAT_FILE, RESULT_FILE)) {
            java.io.File(context.filesDir, name).delete()
            java.io.File(context.filesDir, "$name.bak").delete()
        }
        // Tells the phone at once that this watch holds no pump any more.
        sendEvents()
        sendHeartbeat()
        return givenUp
    }

    // ---- inbound, called on the controller's worker thread ---------------------------------------

    fun onLease(payload: String) {
        phoneHeard()
        val incoming = ControlLease.fromJson(JSONObject(payload))
        val current = lease
        // An older generation must not replace a newer one: a renewal that was delayed on the way
        // would otherwise hand control back to a phone session that has since been replaced.
        if ((current != null) && (incoming.generation < current.generation)) return
        lease = incoming
        files.write(LEASE_FILE, incoming.toJson())
        // What the phone leaves for the case that this was its last word for a while.
        JSONObject(payload).optJSONObject(RegulationSnapshot.KEY_IN_LEASE)?.let { saved ->
            runCatching {
                val snapshot = RegulationSnapshot.fromJson(saved)
                autonomy.saveSnapshot(snapshot)
                maybeAskCarbsFromPhone(snapshot)
                // The phone's forecast is what the system expected: kept to check insulin's effect against later.
                snapshot.phoneForecast?.let { autonomy.addForecastMade(snapshot.madeAtEpochMs, it, byWatch = false) }
                keepPhoneActivities(snapshot)
                keepTrials(snapshot)
            }
        }
        // The stretches of time the phone has no sensor readings for; the heartbeat below takes the answer along.
        JSONObject(payload).optJSONArray(GlucoseFill.KEY_IN_LEASE)?.let { asked -> runCatching { answerGlucoseFill(GlucoseFill.spansFromJson(asked)) } }
        observeLeadership()
        // The phone is here: whatever the watch noted and did meanwhile goes to it now.
        sendEvents()
        sendHeartbeat()
    }

    /**
     * What this watch's own record of the sensor has inside the stretches the phone asks about - readings taken
     * while the phone was out of reach, which the sensor app's relay never sends a second time. See [GlucoseFill].
     * The record is the one the watch regulates from when alone; it is only read here.
     */
    private fun answerGlucoseFill(spans: List<GlucoseFill.Span>) {
        if (spans.isEmpty()) return
        val answer = GlucoseFill.answer(spans, autonomy.readings().map { GlucoseFill.Reading(it.atEpochMs, it.mgdl.roundToInt()) })
        glucoseFillDue = answer
        if (answer.readings.isEmpty()) return
        // The phone asks again until it has written them down; one line in the journal for one hole.
        val note = "Телефону досланы показания сенсора, которых у него не было: ${answer.readings.size} за ${clock(answer.readings.first().atEpochMs)}–${clock(answer.readings.last().atEpochMs)}"
        if (note != glucoseFillNoted) {
            glucoseFillNoted = note
            journalLine(System.currentTimeMillis(), "GLUCOSE_FILL", note)
        }
    }

    /** Note who leads now; a line is written to the log when that changed since the last look. */
    private fun observeLeadership(): LeadershipLog.Entry? {
        val current = lease
        return runCatching {
            leadership.observe(
                standing = runner.standing(), mode = autonomy.mode(), nowEpochMs = System.currentTimeMillis(),
                phoneHeardEpochMs = phoneLastHeardEpochMs, leaseExpiresEpochMs = current?.expiresAtEpochMs,
                leaseRevoked = current?.controllerIsWatch == false
            )
        }.getOrNull()?.also { entry ->
            // The watch has just found itself in charge: from here on it ticks by itself.
            if (entry.leader == LeadershipLog.Leader.WATCH || entry.leader == LeadershipLog.Leader.WATCH_OBSERVING) scheduleTickIfAlone()
        }
    }

    /** The lines of the leadership log, oldest first; for the owner's screen. */
    fun leadershipEntries(): List<LeadershipLog.Entry> = leadership.entries()

    // ---- the watch on its own ----------------------------------------------------------------------

    /**
     * Keep a sensor reading, and say whether it should wake the regulator. Light enough to be
     * called for every reading from a broadcast receiver: with the phone in charge it writes one
     * small file and computes nothing.
     */
    fun keepReading(mgdl: Int, sampledAtEpochMs: Long): Boolean {
        if (!autonomy.addReading(GlucoseReading(sampledAtEpochMs, mgdl.toDouble()))) return false
        // A reading is also when the phone's silence is found to have grown long enough.
        if (observeLeadership() != null) refreshFace()
        // Whoever leads: is insulin doing what the forecasts said? The owner is told when it is not.
        runCatching { checkInsulinEffect(System.currentTimeMillis()) }
            .onFailure { android.util.Log.e("ComboController", "insulin check failed: ${it.javaClass.simpleName}") }
        runCatching { onSensingTick(System.currentTimeMillis()) }
        runCatching { checkDeafness(System.currentTimeMillis()) }
        runCatching { pruneSessionRecords() }
        // A stop of basal running out with glucose low: the phone has its turn with this reading first, then the watch looks.
        runCatching { if (runner.wantsLowHold()) ControllerService.schedule(context, ControllerService.PATH_LOW_HOLD, null, LOW_HOLD_AFTER_READING_MS) }
        return runner.wantsToRun() || runner.needsSettling()
    }

    /**
     * The low-glucose hold: see [AutonomyRunner.holdOnLow]. Under the pump's lock, so that a command of the
     * phone's that is being carried out is finished - and seen - before the watch decides anything.
     */
    fun holdOnLow(rehearsal: Boolean = false): JSONObject? = synchronized(pumpTurn) {
        val entry = runner.holdOnLow(rehearsal)
        if (rehearsal && entry != null) files.write(LOW_HOLD_REHEARSAL_FILE, entry)
        if (!rehearsal && entry != null) {
            sendEvents()
            refreshFace()
        }
        entry
    }

    // ---- sensing a walk or a sport session ------------------------------------------------------

    /** Register with Health Services, or tell the owner once a day that the sensors are not allowed yet. */
    fun startSensing() {
        if (!ActivitySensing.granted(context)) {
            val askedAt = runCatching { files.read(SENSING_FILE).optLong("permissionAskedAt") }.getOrDefault(0L)
            if (System.currentTimeMillis() - askedAt > 24 * 60 * 60_000L) {
                saveSensing { put("permissionAskedAt", System.currentTimeMillis()) }
                notifySensingPermission()
            }
            return
        }
        // Steps from the watch's own sensor; Health Services' step intervals only when there is none (03.11.2026).
        val stepsFromSensor = runCatching { stepCounter.start() }
            .onFailure { Log.w(ActivitySensing.TAG, "step counter not started: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrDefault(false)
        val what = ActivitySensing.register(context, withSteps = !stepsFromSensor) + (if (stepsFromSensor) ", шаги с датчика" else "")
        lastSensingStartEpochMs = System.currentTimeMillis()
        autonomy.addToJournal(JSONObject().put("at", System.currentTimeMillis()).put("action", "SENSING").put("text", "Распознавание нагрузки включено: $what").put("mode", autonomy.mode().name))
    }

    fun onHeartRate(atEpochMs: Long, bpm: Int) = onHeartRates(listOf(atEpochMs to bpm))

    /**
     * The pulse as Health Services hands it over: a batch every minute or two, a sample a second in it.
     * The detector's state is written once for the batch. Written after every sample, as 0.64-0.69 did,
     * it meant a file of thirteen kilobytes read, parsed, built anew and written a hundred times a
     * batch: twelve seconds of a core every two minutes around the clock, most of what this app took
     * from the watch's battery (14.11.2026: eight of its thirteen minutes of processor in 77 minutes).
     */
    fun onHeartRates(samples: List<Pair<Long, Int>>) = synchronized(sensingLock) {
        if (samples.isEmpty()) return@synchronized
        samples.forEach { (atEpochMs, bpm) ->
            sampleLog.heartRate(atEpochMs, bpm)
            // A session that starts, grows or ends is acted on at its own sample, in the order it happened.
            val signals = detector.onHeartRate(atEpochMs, bpm)
            if (signals.isNotEmpty()) applySensing(signals)
        }
        saveSensing()
        keepSamples(System.currentTimeMillis())
    }

    /** Steps from Health Services: a count over an interval, or the day's running total ([daily]). Recorded, and an interval also tells the detector a walk from effort without steps. */
    fun onSteps(startEpochMs: Long, endEpochMs: Long, count: Long, daily: Boolean) = synchronized(sensingLock) {
        if (daily) sampleLog.stepsDaily(endEpochMs, count) else {
            sampleLog.steps(startEpochMs, endEpochMs, count)
            detector.onSteps(startEpochMs, endEpochMs, count.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
        }
        keepSamples(System.currentTimeMillis())
    }

    /**
     * An activity taken back - by the phone (its snapshot lists what it cancelled), or from adb:
     * off the watch's list, the detector quieted if it is the session it is still watching, the
     * phone told unless it was the phone's word. True when there was something to take back.
     */
    fun cancelActivity(startEpochMs: Long, why: String, tellPhone: Boolean): Boolean = synchronized(sensingLock) {
        val known = autonomy.activities().firstOrNull { kotlin.math.abs(it.startEpochMs - startEpochMs) < 60_000L }
        val current = detector.session?.takeIf { kotlin.math.abs(it.startEpochMs - startEpochMs) < 60_000L }
        if (known == null && current == null) return@synchronized false
        val start = known?.startEpochMs ?: checkNotNull(current).startEpochMs
        known?.let { autonomy.removeActivity(it.startEpochMs) }
        if (current != null) detector.decline(System.currentTimeMillis())
        if (tellPhone) outbox.append(PumpEvent(0, PumpEvent.Type.ACTIVITY_CANCELLED, start, pumpSerial = heldPump(), note = why))
        autonomy.addToJournal(
            JSONObject().put("at", System.currentTimeMillis()).put("action", "SENSING")
                .put("text", "Нагрузка с ${clock(start)} снята: $why").put("mode", autonomy.mode().name)
        )
        runCatching { context.getSystemService(android.app.NotificationManager::class.java).cancel(ACTIVITY_NOTIFICATION_ID) }
        if (tellPhone) sendEvents()
        refreshFace()
        saveSensing()
        true
    }

    fun onWorkout(atEpochMs: Long, type: String?, running: Boolean) = synchronized(sensingLock) {
        // Health Services also reports plain «not exercising» states (passive, asleep); only a workout, or the end of one we follow, is worth a line.
        if (running || detector.session?.let { !it.ended && it.fromWorkout } == true) autonomy.addToJournal(
            JSONObject().put("at", atEpochMs).put("action", "WORKOUT")
                .put("text", "Приложение тренировок: ${if (running) "идёт" else "закончена"} ${type ?: "без типа"}").put("mode", autonomy.mode().name)
        )
        applySensing(detector.onWorkout(atEpochMs, type, running))
    }

    @Volatile private var lastSensingStartEpochMs = 0L

    fun onSensingTick(nowEpochMs: Long) = synchronized(sensingLock) {
        // Health Services has gone quiet on us before (04.11.2026 12:34, a bad Steps interval took the whole batch down): no pulse for an hour → ask again.
        val newest = detector.newestSampleEpochMs
        if (newest > 0L && nowEpochMs - newest > SENSING_SILENCE_MS && nowEpochMs - lastSensingStartEpochMs > SENSING_SILENCE_MS && ActivitySensing.granted(context)) {
            autonomy.addToJournal(
                JSONObject().put("at", nowEpochMs).put("action", "SENSING").put("mode", autonomy.mode().name)
                    .put("text", "Пульса нет ${(nowEpochMs - newest) / 60_000} мин: регистрация датчиков заново")
            )
            Thread { runCatching { startSensing() }.onFailure { noteSensingFailure(it) } }.start()
        }
        applySensing(detector.onTick(nowEpochMs))
        profileFinishedSessions(nowEpochMs)
        flushSamples(nowEpochMs)
    }

    // ---- the pulse and the steps, minute by minute, for the record ------------------------------

    /** Persist the buckets now and then, and ship the complete minutes when it is time. Caller holds [sensingLock]. */
    private fun keepSamples(nowEpochMs: Long) {
        if (nowEpochMs - samplesSavedAtEpochMs >= SAMPLES_SAVE_MS) saveSamples(nowEpochMs)
        flushSamples(nowEpochMs)
    }

    /**
     * Every quarter of an hour the minutes that are complete go to the phone as
     * [PumpEvent.Type.ACTIVITY_SAMPLES] events - durable in the outbox, so a day without the
     * phone loses nothing - and into this watch's own day files. Caller holds [sensingLock].
     */
    private fun flushSamples(nowEpochMs: Long) {
        if (nowEpochMs - sampleLog.lastFlushEpochMs < SAMPLES_FLUSH_MS) return
        val batch = runCatching { sampleLog.takeCompleted(nowEpochMs) }.getOrElse { emptyList() }
        sampleLog.lastFlushEpochMs = nowEpochMs
        if (batch.isNotEmpty()) {
            runCatching { appendSampleFiles(batch) }.onFailure { Log.w(ActivitySensing.TAG, "sample files not written: ${it.javaClass.simpleName}") }
            ActivitySamples.pieces(batch).forEach { piece ->
                outbox.append(PumpEvent(0, PumpEvent.Type.ACTIVITY_SAMPLES, piece.first().minuteEpochMs, pumpSerial = heldPump(), note = ActivitySamples.encode(piece)))
            }
        }
        saveSamples(nowEpochMs)
        if (batch.isNotEmpty()) runCatching { sendEvents() }
    }

    private fun saveSamples(nowEpochMs: Long) {
        runCatching { files.write(SAMPLES_FILE, sampleLog.toJson()) }
        samplesSavedAtEpochMs = nowEpochMs
    }

    /** `activity-samples/<day>.csv`: minute, local time, pulse, steps; kept for [SAMPLES_KEEP_DAYS] days. */
    private fun appendSampleFiles(batch: List<ActivitySample>) {
        val dir = java.io.File(context.filesDir, SAMPLES_DIR).also { it.mkdirs() }
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
        batch.groupBy { day.format(java.util.Date(it.minuteEpochMs)) }.forEach { (name, rows) ->
            val file = java.io.File(dir, "$name.csv")
            val fresh = !file.exists()
            file.appendText(buildString {
                if (fresh) append("minuteEpochMs,localTime,heartRateBpm,steps\n")
                rows.forEach { append(it.minuteEpochMs).append(',').append(time.format(java.util.Date(it.minuteEpochMs))).append(',').append(it.heartRateBpm ?: "").append(',').append(it.steps ?: "").append('\n') }
            })
        }
        val keepFrom = day.format(java.util.Date(System.currentTimeMillis() - SAMPLES_KEEP_DAYS * 24 * 60 * 60_000L))
        dir.listFiles()?.filter { it.name.endsWith(".csv") && it.name.removeSuffix(".csv") < keepFrom }?.forEach { it.delete() }
    }

    /** Every session that has ended - sensed or entered by hand - gets its heart-rate profile sent to the phone once. */
    private fun profileFinishedSessions(nowEpochMs: Long) {
        val profiled = runCatching { files.read(SENSING_FILE).optJSONArray("profiled") }.getOrNull()
            ?.let { array -> List(array.length()) { array.getLong(it) } }.orEmpty().toMutableList()
        var changed = false
        autonomy.activities()
            .filter { it.activeEndEpochMs <= nowEpochMs && it.activeEndEpochMs >= nowEpochMs - 6 * 60 * 60_000L && profiled.none { p -> kotlin.math.abs(p - it.startEpochMs) < 60_000L } }
            .forEach { record ->
                val profile = detector.profile(record.startEpochMs, record.activeEndEpochMs) ?: return@forEach
                outbox.append(PumpEvent(0, PumpEvent.Type.ACTIVITY_PROFILE, record.startEpochMs, pumpSerial = heldPump(), note = profile.toTokens()))
                autonomy.addToJournal(
                    JSONObject().put("at", nowEpochMs).put("action", "SENSING").put("mode", autonomy.mode().name)
                        .put("text", "Пульс за нагрузку с ${clock(record.startEpochMs)}: средний ${profile.avgBpm}, максимум ${profile.maxBpm}, " +
                            "усилие ${profile.effortMinutes} мин, тяжёлое ${profile.hardMinutes} мин (покой ${profile.restingBpm})")
                )
                profiled += record.startEpochMs
                changed = true
            }
        if (changed) {
            while (profiled.size > 20) profiled.removeAt(0)
            saveSensing { put("profiled", JSONArray(profiled)) }
            sendEvents()
        }
    }

    fun onSensingPermissionLost() {
        notifySensingPermission()
    }

    /** The owner's answer on the notice: SPORT or WALK names the session, NONE takes it back everywhere. */
    fun answerSensedActivity(answer: String, startEpochMs: Long) = synchronized(sensingLock) {
        val current = detector.session
        if (current == null || kotlin.math.abs(current.startEpochMs - startEpochMs) > 60_000L) return@synchronized
        when (answer) {
            // «Прогулка» from a notice posted before 12.12.2026 is «не нагрузка» now: a walk holds no insulin back.
            "NONE", "WALK" -> {
                detector.decline(System.currentTimeMillis())
                autonomy.removeActivity(current.startEpochMs)
                outbox.append(PumpEvent(0, PumpEvent.Type.ACTIVITY_CANCELLED, current.startEpochMs, pumpSerial = heldPump(), note = "не нагрузка"))
                autonomy.addToJournal(JSONObject().put("at", System.currentTimeMillis()).put("action", "SENSING").put("text", "Хозяин ответил: ${if (answer == "WALK") "прогулка — это не нагрузка" else "не нагрузка"}; запись с ${clock(current.startEpochMs)} снята").put("mode", autonomy.mode().name))
                runCatching { context.getSystemService(android.app.NotificationManager::class.java).cancel(ACTIVITY_NOTIFICATION_ID) }
                sendEvents()
                refreshFace()
            }
            "SPORT" -> {
                // The owner's word is what makes a sensed session count (04.11.2026: walking is part of the day, not a load).
                detector.confirm(answer)
                val record = ActivityRecord(current.startEpochMs, current.durationMinutes, current.mode)
                autonomy.addActivity(record)
                outbox.append(PumpEvent(0, PumpEvent.Type.ACTIVITY, record.startEpochMs, pumpSerial = heldPump(), activityMode = record.mode, activityDurationMinutes = record.durationMinutes, activityStartOffsetMinutes = 0))
                autonomy.addToJournal(
                    JSONObject().put("at", System.currentTimeMillis()).put("action", "SENSING").put("mode", autonomy.mode().name)
                        .put("text", "Хозяин подтвердил: ${ActivityEffect.name(record.mode)} с ${clock(record.startEpochMs)}, ${record.durationMinutes} мин" +
                            (if (current.ended) " (уже закончилась; хвост ${record.tailMinutes} мин)" else "; записана, базал не выше ${(ActivityEffect.newInsulinFactor(record, System.currentTimeMillis()) * 100).toInt()} %, микродоз нет"))
                )
                sendEvents()
                notifyActivity(record, "Нагрузка записана", "Телефон запишет её при связи.")
                refreshFace()
            }
        }
        saveSensing()
    }

    private fun applySensing(signals: List<ActivityDetector.Signal>) {
        if (signals.isEmpty()) { saveSensing(); return }
        signals.forEach { signal ->
            when (signal) {
                // What the watch senses is a proposal: nothing changes the doses until the owner answers
                // (04.11.2026, the owner: walking is part of the day, not a load; it may go into the
                // analytics, but not into the doses without my word). The session is still followed and
                // written down for the analytics; answered «спорт», it is applied with its real length. A walk is not
                // even asked about (12.12.2026, the owner: walks are not to count at all); it is only written down.
                is ActivityDetector.Signal.Started  -> {
                    if (signal.mode != "SPORT") return@forEach
                    val record = ActivityRecord(signal.startEpochMs, signal.durationMinutes, signal.mode)
                    val text = "Похоже на нагрузку: ${ActivityEffect.name(record.mode)} с ${clock(record.startEpochMs)} (${signal.why}). " +
                        "Дозы не меняются, пока хозяин не ответит на часах"
                    autonomy.addToJournal(JSONObject().put("at", System.currentTimeMillis()).put("action", "SENSING").put("text", text).put("mode", autonomy.mode().name))
                    outbox.append(PumpEvent(0, PumpEvent.Type.WATCH_NOTE, System.currentTimeMillis(), pumpSerial = heldPump(), note = "часы: $text"))
                    notifySensedActivity(record, signal.sure, signal.why)
                    sendEvents()
                }
                is ActivityDetector.Signal.Extended -> {
                    val current = detector.session ?: return@forEach
                    if (!current.confirmed) return@forEach
                    if (current.mode != "SPORT") { dropWalk(current.startEpochMs); return@forEach }
                    val record = ActivityRecord(signal.startEpochMs, signal.durationMinutes, current.mode)
                    autonomy.addActivity(record)
                    outbox.append(PumpEvent(0, PumpEvent.Type.ACTIVITY, record.startEpochMs, pumpSerial = heldPump(), activityMode = record.mode, activityDurationMinutes = record.durationMinutes, activityStartOffsetMinutes = 0))
                    sendEvents()
                }
                is ActivityDetector.Signal.Ended    -> {
                    val current = detector.session ?: return@forEach
                    val record = ActivityRecord(signal.startEpochMs, signal.durationMinutes, current.mode)
                    val profile = detector.profile(record.startEpochMs, record.activeEndEpochMs)
                    val stepsPerMin = detector.stepsPerMinute(record.startEpochMs, record.activeEndEpochMs)
                    rememberSensedSession(record, current.confirmed, profile, stepsPerMin)
                    if (current.mode != "SPORT") { dropWalk(current.startEpochMs); return@forEach }
                    if (!current.confirmed) {
                        val text = "Похожая на нагрузку активность закончилась: ${ActivityEffect.name(record.mode)} ${record.durationMinutes} мин с ${clock(record.startEpochMs)}" +
                            (profile?.let { ", пульс средний ${it.avgBpm}, максимум ${it.maxBpm}" } ?: "") + (stepsPerMin?.let { ", шагов ${it.toInt()}/мин" } ?: "") +
                            "; не применялась (ответа не было)"
                        autonomy.addToJournal(JSONObject().put("at", System.currentTimeMillis()).put("action", "SENSING").put("text", text).put("mode", autonomy.mode().name))
                        outbox.append(PumpEvent(0, PumpEvent.Type.WATCH_NOTE, System.currentTimeMillis(), pumpSerial = heldPump(), note = "часы: $text"))
                        sendEvents()
                        return@forEach
                    }
                    autonomy.addActivity(record)
                    outbox.append(PumpEvent(0, PumpEvent.Type.ACTIVITY, record.startEpochMs, pumpSerial = heldPump(), activityMode = record.mode, activityDurationMinutes = record.durationMinutes, activityStartOffsetMinutes = 0))
                    autonomy.addToJournal(JSONObject().put("at", System.currentTimeMillis()).put("action", "SENSING").put("text", "Нагрузка закончилась: ${ActivityEffect.name(record.mode)} ${record.durationMinutes} мин с ${clock(record.startEpochMs)}; хвост ${record.tailMinutes} мин").put("mode", autonomy.mode().name))
                    notifyActivity(record, "Нагрузка закончилась", "Хвост учитывается ещё ${record.tailMinutes / 60} ч.")
                    sendEvents()
                    refreshFace()
                }
            }
        }
        saveSensing()
    }

    /** One line per sensed session, applied or not, for the tail research: `files/sensed-sessions.jsonl`. */
    private fun rememberSensedSession(record: ActivityRecord, confirmed: Boolean, profile: ActivityDetector.HrProfile?, stepsPerMin: Double?) {
        runCatching {
            val line = JSONObject().put("start", record.startEpochMs).put("end", record.activeEndEpochMs).put("minutes", record.durationMinutes)
                .put("mode", record.mode).put("confirmed", confirmed)
                .put("hrAvg", profile?.avgBpm ?: JSONObject.NULL).put("hrMax", profile?.maxBpm ?: JSONObject.NULL)
                .put("hrEffortMin", profile?.effortMinutes ?: JSONObject.NULL).put("hrHardMin", profile?.hardMinutes ?: JSONObject.NULL)
                .put("hrRest", profile?.restingBpm ?: JSONObject.NULL).put("stepsPerMin", stepsPerMin?.let { Math.round(it) } ?: JSONObject.NULL)
            java.io.File(context.filesDir, SENSED_SESSIONS_FILE).appendText(line.toString() + "\n")
        }.onFailure { Log.w("ComboController", "sensed session not written: ${it.javaClass.simpleName}") }
    }

    /** Sensing that could not start is written where it will be seen; 04.11–05.11.2026 it failed silently for a day. */
    private fun noteSensingFailure(t: Throwable) {
        runCatching {
            autonomy.addToJournal(
                JSONObject().put("at", System.currentTimeMillis()).put("action", "SENSING").put("mode", autonomy.mode().name)
                    .put("text", "Распознавание нагрузки НЕ запущено: ${t.javaClass.simpleName}: ${t.message}")
            )
        }
    }

    private fun saveSensing(extra: JSONObject.() -> Unit = {}) {
        runCatching {
            val json = detector.toJson()
            val previous = runCatching { files.read(SENSING_FILE) }.getOrNull()
            previous?.optLong("permissionAskedAt")?.takeIf { it > 0L }?.let { json.put("permissionAskedAt", it) }
            previous?.optJSONArray("profiled")?.let { json.put("profiled", it) }
            json.extra()
            files.write(SENSING_FILE, json)
        }
    }

    private fun clock(epochMs: Long): String = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(epochMs))

    /**
     * A session the watch follows turned out to be a walk - the fitness app's workout said so. It holds no insulin
     * back: whatever was kept for it as sport goes, here and on the phone.
     */
    private fun dropWalk(startEpochMs: Long) {
        if (autonomy.activities().none { kotlin.math.abs(it.startEpochMs - startEpochMs) < 60_000L }) return
        autonomy.removeActivity(startEpochMs)
        outbox.append(PumpEvent(0, PumpEvent.Type.ACTIVITY_CANCELLED, startEpochMs, pumpSerial = heldPump(), note = "прогулка — не нагрузка"))
        autonomy.addToJournal(
            JSONObject().put("at", System.currentTimeMillis()).put("action", "SENSING").put("mode", autonomy.mode().name)
                .put("text", "Нагрузка с ${clock(startEpochMs)} оказалась прогулкой: запись снята, ходьба — не нагрузка")
        )
        sendEvents()
        refreshFace()
    }

    /** «Нагрузка?» with the answers as buttons; a workout the fitness app reported needs only a way to deny it. */
    private fun notifySensedActivity(record: ActivityRecord, sure: Boolean, why: String) {
        runCatching {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            manager.createNotificationChannel(
                android.app.NotificationChannel(ACTIVITY_CHANNEL, "Нагрузка записана", android.app.NotificationManager.IMPORTANCE_DEFAULT).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 250, 150, 250)
                }
            )
            fun answer(code: Int, answer: String) = android.app.PendingIntent.getBroadcast(
                context, code,
                Intent(context, ActivityAnswerReceiver::class.java).setAction(ActivityAnswerReceiver.ACTION + "." + answer)
                    .putExtra(ActivityAnswerReceiver.EXTRA_ANSWER, answer).putExtra(ActivityAnswerReceiver.EXTRA_START, record.startEpochMs),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val title = if (sure) "Нагрузка? тренировка в приложении" else "Нагрузка? ${ActivityEffect.name(record.mode)}"
            val text = "С ${clock(record.startEpochMs)}: $why. Дозы не меняются, пока вы не ответите: спорт или не нагрузка."
            val builder = android.app.Notification.Builder(context, ACTIVITY_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_directions)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(android.app.Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
            builder.addAction(android.app.Notification.Action.Builder(null, "Спорт", answer(1, "SPORT")).build())
            builder.addAction(android.app.Notification.Action.Builder(null, "Не нагрузка", answer(3, "NONE")).build())
            manager.notify(ACTIVITY_NOTIFICATION_ID, builder.build())
        }.onFailure { Log.w("ComboController", "sensed activity notice not shown: ${it.javaClass.simpleName}") }
    }

    private fun notifySensingPermission() {
        runCatching {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            manager.createNotificationChannel(android.app.NotificationChannel(ACTIVITY_CHANNEL, "Нагрузка записана", android.app.NotificationManager.IMPORTANCE_DEFAULT))
            val open = android.app.PendingIntent.getActivity(
                context, 4, Intent(context, ActivitySensingPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val text = "Чтобы часы сами замечали спорт, разрешите им пульс и распознавание активности."
            manager.notify(
                SENSING_PERMISSION_NOTIFICATION_ID,
                android.app.Notification.Builder(context, ACTIVITY_CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_menu_directions)
                    .setContentTitle("Датчики нагрузки")
                    .setContentText(text)
                    .setStyle(android.app.Notification.BigTextStyle().bigText(text))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
            )
        }
    }

    /** Why the watch is not on its own right now, or null when it is. */
    fun whyNotAlone(): String? = (runner.standing() as? AutonomyPolicy.Standing.NotAlone)?.reason

    /**
     * Carbohydrates the owner entered on the watch. Kept here for the watch's own forecast, and
     * put in the queue for the phone's records, which get them the moment the phone is in touch -
     * at once when it is, later when it is not. Nobody waits for the phone.
     */
    /**
     * @param counted entered through the watch's own dose calculation (see [CarbsRecord.counted]); false for
     *   carbohydrates written down alone
     */
    fun keepCarbs(grams: Int, atEpochMs: Long, foodType: String?, dosedHere: Boolean = false, counted: Boolean = false) {
        val type = when (foodType) { "fast" -> "fast"; "slow" -> "slow"; else -> "balanced" }
        autonomy.addCarbs(CarbsRecord(atEpochMs, grams, foodType = type, counted = counted))
        // Carbohydrates the watch gives its own bolus for carry the tokens the phone's wizard writes for a
        // meal it has covered, so that the phone does not dose them again as carbs on board nobody covered
        // (12.11.2026 17:28: 10 g dosed on the watch, then +1.4 U for the same 10 g in the phone's next calculation).
        val note = if (dosedHere) "$type AIMI_CARB_TYPE type=$type AIMI_COB_HANDLED grams=$grams" else foodType
        outbox.append(PumpEvent(0, PumpEvent.Type.CARBS, atEpochMs, pumpSerial = heldPump(), note = note, carbsGrams = grams))
        sendEvents()
        refreshFace()
    }

    /**
     * A sport session the owner entered on the watch. Kept for the watch's own forecast
     * and basal, and put in the queue for the phone, which records it as it would one entered
     * through it, as soon as it is in touch. Nobody waits for the phone.
     *
     * A walk is not kept and not sent: walking is part of the day, not a load, and it holds no insulin back on
     * the watch or on the phone (the owner, 04.11 and 12.12.2026; see ActivityEffect.current). The watch's own
     * form no longer offers it; one sent by an older form is only written down in the journal.
     *
     * @return true when the watch is on its own and should regulate now rather than at the next
     *   reading; the caller does that on a worker thread, since it may be a pump session.
     */
    fun keepActivity(mode: String, durationMinutes: Int, startOffsetMinutes: Int, carbType: String?, atEpochMs: Long): Boolean {
        if (mode != "SPORT") {
            autonomy.addToJournal(
                JSONObject().put("at", atEpochMs).put("action", "ACTIVITY").put("mode", autonomy.mode().name)
                    .put("text", "Прогулка $durationMinutes мин не записана: ходьба — не нагрузка, инсулин из-за неё не придерживается")
            )
            return false
        }
        val start = atEpochMs + startOffsetMinutes * 60_000L
        val activity = ActivityRecord(start, durationMinutes, mode)
        autonomy.addActivity(activity)
        outbox.append(
            PumpEvent(
                0, PumpEvent.Type.ACTIVITY, start, pumpSerial = heldPump(), note = carbType,
                activityMode = mode, activityDurationMinutes = durationMinutes, activityStartOffsetMinutes = startOffsetMinutes
            )
        )
        val cap = (ActivityEffect.newInsulinFactor(activity, atEpochMs) * 100).toInt()
        val text = "Нагрузка с часов: ${ActivityEffect.name(mode)} $durationMinutes мин, " +
            (if (startOffsetMinutes > 0) "начало через $startOffsetMinutes мин" else "начало сейчас") +
            ". Часы считают её в прогнозе и держат базал не выше $cap %; телефон запишет её, как только будет на связи"
        autonomy.addToJournal(JSONObject().put("at", atEpochMs).put("action", "ACTIVITY").put("text", text).put("mode", autonomy.mode().name))
        notifyActivity(activity, "Нагрузка записана", "Телефон запишет её при связи.")
        sendEvents()
        refreshFace()
        return runner.wantsToRun()
    }

    /**
     * The wearer asked (30.10.2026) to be told plainly when a session is on record: a notice that
     * vibrates once and stays in the tray, naming the window and the tail, so that a session entered
     * for the wrong time is seen at once (29.10 one was entered at 16:02 for 17:02 and ran at 21:00).
     */
    private fun notifyActivity(activity: ActivityRecord, title: String, trailer: String) {
        runCatching {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            manager.createNotificationChannel(
                android.app.NotificationChannel(ACTIVITY_CHANNEL, "Нагрузка записана", android.app.NotificationManager.IMPORTANCE_DEFAULT).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 250, 150, 250)
                }
            )
            val clock = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            val text = "${ActivityEffect.name(activity.mode).replaceFirstChar { it.uppercase() }} ${activity.durationMinutes} мин: " +
                "${clock.format(java.util.Date(activity.startEpochMs))}–${clock.format(java.util.Date(activity.activeEndEpochMs))}" +
                (if (activity.tailMinutes > 0) ", хвост до ${clock.format(java.util.Date(activity.tailEndEpochMs))}" else "") + ". $trailer"
            manager.notify(
                ACTIVITY_NOTIFICATION_ID,
                android.app.Notification.Builder(context, ACTIVITY_CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_menu_directions)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(android.app.Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .build()
            )
        }.onFailure { Log.w("ComboController", "activity notice not shown: ${it.javaClass.simpleName}") }
    }

    /**
     * Walks and sport sessions the phone has on record, however they were entered, kept here too: on
     * its own the watch then neither corrects the rise of a session nor forgets its tail. 29.10.2026
     * the phone knew of a session the watch did not, and the watch alone gave three micro-doses into it.
     */
    private fun keepPhoneActivities(snapshot: RegulationSnapshot) {
        // What the phone took back goes first: a session the watch sensed may still be on its list with a tail.
        snapshot.cancelledActivityStarts.forEach { start -> cancelActivity(start, "снята на телефоне", tellPhone = false) }
        if (snapshot.activities.isEmpty()) return
        val known = autonomy.activities()
        snapshot.activities.forEach { window ->
            val record = ActivityRecord(window.startEpochMs, window.durationMinutes, window.mode, window.tailMinutes)
            // Same start = same session, whatever the phone's copy says about mode or length: a session
            // the watch sensed grows here first and the phone's record follows, never the other way.
            val alreadyKnown = known.any { kotlin.math.abs(it.startEpochMs - record.startEpochMs) < 60_000L }
            if (alreadyKnown) return@forEach
            autonomy.addActivity(record)
            val start = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(record.startEpochMs))
            val text = "Нагрузка с телефона: ${ActivityEffect.name(record.mode)} ${record.durationMinutes} мин, начало $start, " +
                "хвост ${record.tailMinutes} мин. Часы учтут её в прогнозе и не будут корректировать подъём во время неё"
            autonomy.addToJournal(JSONObject().put("at", System.currentTimeMillis()).put("action", "ACTIVITY").put("text", text).put("mode", autonomy.mode().name))
            notifyActivity(record, "Нагрузка записана на телефоне", "Часы учтут её.")
        }
    }

    // ---- the phone's rules on trial, shown on the wrist ------------------------------------------------

    /**
     * The phone's rules on trial (15.11.2026) and what they did come with every lease, so that the owner sees
     * on the watch too that they exist and what they do. Each new thing is written into the journal and shown
     * as a notice: silent for the cap on a microbolus, which is information, and for the early warning of a
     * forecast low a buzz when the owner has switched that on, silent otherwise. Something older than
     * [TRIAL_NOTE_FRESH_MS] is written down without a notice: it is no longer news.
     */
    private fun keepTrials(snapshot: RegulationSnapshot) {
        val trials = snapshot.trials ?: return
        val seen = runCatching { if (files.exists(TRIALS_SEEN_FILE)) files.read(TRIALS_SEEN_FILE).optLong("at") else 0L }.getOrDefault(0L)
        val fresh = TrialNotes.fresh(trials, seen)
        if (fresh.isEmpty()) return
        val now = System.currentTimeMillis()
        fresh.forEach { note ->
            journalLine(note.atEpochMs, "TRIAL", "Телефон. ${note.text}")
            if (now - note.atEpochMs <= TRIAL_NOTE_FRESH_MS) notifyTrial(note, TrialNotes.buzzes(trials, note))
        }
        files.write(TRIALS_SEEN_FILE, JSONObject().put("at", fresh.last().atEpochMs))
    }

    private fun notifyTrial(note: RegulationSnapshot.Trials.Note, buzz: Boolean) {
        runCatching {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            val channel = if (buzz) TRIAL_BUZZ_CHANNEL else TRIAL_CHANNEL
            manager.createNotificationChannel(
                if (buzz) android.app.NotificationChannel(channel, "Пробы: раннее предупреждение", android.app.NotificationManager.IMPORTANCE_HIGH).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 500, 250, 500, 250, 500)
                }
                else android.app.NotificationChannel(channel, "Пробы: что сделали", android.app.NotificationManager.IMPORTANCE_LOW)
            )
            val open = PendingIntent.getActivity(
                context, 9, Intent(context, app.aaps.combobench.ControlLogActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            manager.notify(
                if (note.key == RegulationSnapshot.Trials.KEY_WARN) TRIAL_WARN_NOTIFICATION_ID else TRIAL_CAP_NOTIFICATION_ID,
                android.app.Notification.Builder(context, channel)
                    .setSmallIcon(android.R.drawable.stat_notify_more)
                    .setContentTitle(TrialNotes.title(note, buzz))
                    .setContentText(note.text)
                    .setStyle(android.app.Notification.BigTextStyle().bigText(note.text + " Выключается на телефоне: главный экран → «Пробы»."))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .apply { if (buzz) setCategory(android.app.Notification.CATEGORY_ALARM) }
                    .build()
            )
        }
    }

    /** The owner's bolus limit as the phone last said it, even under a lease that has since run out. */
    private fun ownerBolusLimitTenths(): Int = lease?.maxBolusTenthsIU ?: maxBolusTenthsIU()

    /** The dose for a meal, worked out on the watch; see [WatchRegulator.adviseBolus]. Written down either way. */
    fun bolusAdvice(carbsG: Int): WatchRegulator.BolusAdvice {
        val advice = runner.adviseBolus(carbsG, ownerBolusLimitTenths())
        val text = advice.refusal?.let { "Расчёт на часах для $carbsG г не сделан: $it" }
            ?: "Расчёт на часах: $carbsG г → ${String.format(java.util.Locale.getDefault(), "%.1f", advice.tenthsIU / 10.0)} ЕД (${advice.lines.joinToString("; ")})"
        autonomy.addToJournal(JSONObject().put("at", System.currentTimeMillis()).put("action", "BOLUS_ADVICE").put("text", text).put("mode", autonomy.mode().name))
        return advice
    }

    /** A dose typed in on the watch with the phone away; see [WatchRegulator.adviseManualBolus]. Written down either way. */
    fun manualBolusAdvice(tenthsIU: Int): WatchRegulator.BolusAdvice {
        val advice = runner.adviseManualBolus(tenthsIU, ownerBolusLimitTenths())
        fun u(tenths: Int) = String.format(java.util.Locale.getDefault(), "%.1f", tenths / 10.0)
        val text = advice.refusal?.let { "Доза с часов ${u(tenthsIU)} ЕД не принята: $it" }
            ?: "Доза с часов: ${u(advice.tenthsIU)} ЕД (${advice.lines.joinToString("; ")})"
        autonomy.addToJournal(JSONObject().put("at", System.currentTimeMillis()).put("action", "BOLUS_ADVICE").put("text", text).put("mode", autonomy.mode().name))
        return advice
    }

    /**
     * While the watch leads, a tick every five minutes keeps it going when the sensor falls
     * silent: the pump still gets read for boluses given on it, and the journal says that
     * nothing is decided without glucose. Readings reschedule it, so with the sensor present the
     * tick never fires; a phone back in charge ends the chain.
     */
    fun isLeadingAlone(): Boolean = runner.wantsToRun()

    /** See [AutonomyRunner.readingCameWithin]. */
    fun readingCameWithin(withinMs: Long): Boolean = runner.readingCameWithin(withinMs)

    fun scheduleTickIfAlone() {
        if (runner.wantsToRun()) ControllerService.schedule(context, ControllerService.PATH_TICK, null, ControllerService.TICK_MS)
    }

    /**
     * What came of a meal or a dose confirmed on the watch.
     *
     * @property result the pump's answer to the bolus last asked of it; null when no pump is paired or no insulin
     *   was asked for
     * @property askedTenths what the owner confirmed
     * @property givenTenths what was asked of the pump in the end: less than [askedTenths] when the meal was worked
     *   out again, 0 when nothing was given after all
     * @property withheld why the dose confirmed was not given as it was - a bolus on the pump that its calculation
     *   had not counted (see UncountedBolus), in words; null when nothing stood in its way
     * @property recalculated the meal worked out again with that bolus counted
     */
    class OwnerBolus(
        val result: ComboResult?, val askedTenths: Int, val givenTenths: Int,
        val withheld: String? = null, val recalculated: WatchRegulator.BolusAdvice? = null
    )

    /**
     * The meal the owner confirmed on the watch: the carbohydrates are kept first - they are eaten
     * whatever the pump does - then the bolus is given under the watch's own lease. A pump session;
     * never called on the main thread.
     *
     * The dose for a meal is the watch's calculation, and it holds only the boluses the watch knew of. When the
     * pump's history shows one more at the connection - given with the pump's buttons while the watch was not in
     * touch, as the 1.8 U at 12:40 on 12.12.2026, before 3.3 U for 6 g went in on top of it - nothing is given; the
     * meal is worked out again with that bolus counted, and the new dose, never more than the one confirmed, is
     * given at once. A dose the owner typed in himself is given as typed.
     *
     * @param calculated the dose is the watch's calculation ([bolusAdvice]), not a figure the owner typed in
     */
    fun deliverOwnerBolus(carbsG: Int, foodType: String?, tenthsIU: Int, calculated: Boolean = carbsG > 0): OwnerBolus = synchronized(pumpTurn) {
        val now = System.currentTimeMillis()
        if (carbsG > 0) keepCarbs(carbsG, now, foodType, dosedHere = tenthsIU > 0, counted = true)
        if (tenthsIU <= 0) return@synchronized OwnerBolus(null, 0, 0)
        fun units(tenths: Int) = String.format(java.util.Locale.getDefault(), "%.1f", tenths / 10.0)
        val first = runner.deliverOwnerBolus(tenthsIU, ownerBolusLimitTenths(), calculated)
        val withheld = first?.reason
            ?.takeIf { calculated && first.outcome == Outcome.FAILED && it.startsWith(UncountedBolus.DOSE_PREFIX) }
            ?.removePrefix(UncountedBolus.DOSE_PREFIX)?.removePrefix(": ")
        var result = first
        var given = tenthsIU
        var recalculated: WatchRegulator.BolusAdvice? = null
        if (withheld != null) {
            // The bolus the pump showed is in the watch's record by now: the driver told of it as it read it.
            val again = runner.adviseBolus(carbsG, ownerBolusLimitTenths(), leaveOutCarbsAtEpochMs = now)
            recalculated = again
            given = if (again.refusal == null) minOf(again.tenthsIU, tenthsIU) else 0
            val counted = again.refusal?.let { "не сделан: $it" } ?: "${units(again.tenthsIU)} ЕД (${again.lines.joinToString("; ")})"
            autonomy.addToJournal(
                JSONObject().put("at", System.currentTimeMillis()).put("action", "BOLUS_ADVICE").put("mode", autonomy.mode().name)
                    .put("text", "Расчёт на часах заново ($withheld): $carbsG г → $counted")
            )
            if (given > 0) result = runner.deliverOwnerBolus(given, ownerBolusLimitTenths(), calculated = true)
        }
        fun dose(tenths: Int) = when {
            carbsG > 0 -> "${units(tenths)} ЕД на $carbsG г"
            calculated -> "${units(tenths)} ЕД, расчёт часов"
            else       -> "${units(tenths)} ЕД, доза владельца"
        }
        val what = dose(given)
        val why = withheld?.let { " (было ${units(tenthsIU)} ЕД: $it; часы пересчитали)" } ?: ""
        val text = when {
            given == 0                         -> "Болюс с часов: ${dose(tenthsIU)} — не подан: $withheld; " +
                (recalculated?.refusal?.let { "пересчитать не вышло: $it" } ?: "с ним инсулин не нужен")
            result?.outcome == Outcome.DONE    -> "Болюс с часов: $what — подан$why"
            result?.outcome == Outcome.UNKNOWN -> "Болюс с часов: $what — исход не выяснен, часы сверяются с помпой$why"
            result == null                     -> "Болюс с часов: $what — помпа не привязана"
            else                               -> "Болюс с часов: $what — ${result.outcome}: ${result.reason}$why"
        }
        autonomy.addToJournal(JSONObject().put("at", now).put("action", "BOLUS").put("text", text).put("mode", autonomy.mode().name))
        // The phone learns of the bolus from the pump's own receipt; this line tells it why.
        outbox.append(PumpEvent(0, PumpEvent.Type.WATCH_NOTE, now, pumpSerial = heldPump(), note = text))
        result?.snapshot?.let { lastSnapshot = it }
        sendEvents()
        sendHeartbeat()
        OwnerBolus(result, tenthsIU, given, withheld, recalculated)
    }

    // ---- insulin not acting: the owner is told, and asked ------------------------------------------

    /** Glucose now against what the forecasts of an hour or two ago promised; see [InsulinEffectiveness]. */
    fun insulinVerdict(nowEpochMs: Long = System.currentTimeMillis()): InsulinEffectiveness.Verdict =
        InsulinEffectiveness.evaluate(
            nowEpochMs, autonomy.readings(), autonomy.forecastsMade(), autonomy.delivery(),
            // The phone's count of carbohydrates on board, while its snapshot is fresh enough to stand on the face.
            carbsOnBoardG = autonomy.snapshot()?.takeIf { FaceFreshness.phoneForecastUsable(nowEpochMs, it.madeAtEpochMs) }?.cobG,
            // When carbohydrates were last entered on the phone. A meal the phone has dosed counts as no
            // carbohydrates on board there, and one entered through the phone is not in the watch's own list:
            // 14.11.2026 21:42 the verdict came in the middle of a 114 g supper, and 2.5 U were added by hand.
            carbsEnteredAtEpochMs = autonomy.snapshot()?.lastCarbsAtEpochMs
        )

    private fun checkInsulinEffect(now: Long) {
        val verdict = insulinVerdict(now)
        val step = InsulinAlertPolicy.onVerdict(autonomy.triage(), verdict, now)
        autonomy.saveTriage(step.state)
        if (step.clear) cancelInsulinNotice()
        if (!step.notify) return
        notifyInsulin(
            title = if (verdict.level == InsulinEffectiveness.Level.STRONG) "Инсулин почти не действует" else "Инсулин действует слабо",
            text = verdict.text + " Нажмите, чтобы разобраться: набор, болезнь или еда."
        )
        autonomy.addToJournal(JSONObject().put("at", now).put("action", "INSULIN_CHECK").put("text", verdict.text).put("mode", autonomy.mode().name))
        outbox.append(PumpEvent(0, PumpEvent.Type.WATCH_NOTE, now, pumpSerial = heldPump(), note = "Часы: ${verdict.text}"))
        sendEvents()
    }

    /** A notification that vibrates and opens the triage screen when tapped. */
    private fun notifyInsulin(title: String, text: String) {
        runCatching {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            manager.createNotificationChannel(
                android.app.NotificationChannel(INSULIN_CHANNEL, "Инсулин не действует", android.app.NotificationManager.IMPORTANCE_HIGH).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 300, 150, 300, 150, 600)
                }
            )
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, TriageActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            manager.notify(
                INSULIN_NOTIFICATION_ID,
                android.app.Notification.Builder(context, INSULIN_CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(android.app.Notification.BigTextStyle().bigText(text))
                    .setCategory(android.app.Notification.CATEGORY_ALARM)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
            )
        }
    }

    private fun cancelInsulinNotice() = runCatching { context.getSystemService(android.app.NotificationManager::class.java).cancel(INSULIN_NOTIFICATION_ID) }

    /** What the triage screen shows the owner. */
    class TriageFacts(
        val verdict: InsulinEffectiveness.Verdict,
        val bgMgdl: Int?,
        val deltaPer5: Double?,
        val iobU: Double?,
        val bolusesLast2hU: Double,
        val resistance: AutonomyStore.Resistance?,
        val quietUntilEpochMs: Long,
        val setChangedAtEpochMs: Long,
        val alone: Boolean
    )

    fun triageFacts(): TriageFacts {
        val now = System.currentTimeMillis()
        val face = faceFacts()
        val trend = GlucoseTrend.from(autonomy.readings(), now)
        val triage = autonomy.triage()
        return TriageFacts(
            verdict = insulinVerdict(now),
            bgMgdl = trend?.takeIf { now - it.atEpochMs <= 15 * 60_000L }?.mgdl?.roundToInt(),
            deltaPer5 = trend?.takeIf { it.known }?.delta,
            iobU = face.iobU,
            bolusesLast2hU = autonomy.delivery().boluses.filter { it.atEpochMs >= now - InsulinEffectiveness.WINDOW_MS }.sumOf { it.units },
            resistance = autonomy.resistance(),
            quietUntilEpochMs = triage.optLong(InsulinAlertPolicy.KEY_QUIET_UNTIL),
            setChangedAtEpochMs = triage.optLong(InsulinAlertPolicy.KEY_SET_CHANGED_AT),
            alone = runner.standing() == AutonomyPolicy.Standing.Alone
        )
    }

    private fun journalLine(now: Long, action: String, text: String) =
        autonomy.addToJournal(JSONObject().put("at", now).put("action", action).put("text", text).put("mode", autonomy.mode().name))

    /** The owner changed the infusion set: quiet for a while, a look an hour on, and the phone's records told. */
    fun triageSetChanged() {
        val now = System.currentTimeMillis()
        val bg = GlucoseTrend.from(autonomy.readings(), now)?.mgdl?.roundToInt()
        val state = InsulinAlertPolicy.quiet(autonomy.triage(), now, QUIET_AFTER_SET_CHANGE_MIN, "set changed")
            .put(InsulinAlertPolicy.KEY_SET_CHANGED_AT, now).put(InsulinAlertPolicy.KEY_SET_CHANGED_BG, bg ?: JSONObject.NULL)
        autonomy.saveTriage(state)
        cancelInsulinNotice()
        val text = "Часы: владелец сменил набор/канюлю" + (bg?.let { " при сахаре $it" } ?: "") + "; проверка через час"
        journalLine(now, "SET_CHANGED", text)
        outbox.append(PumpEvent(0, PumpEvent.Type.WATCH_NOTE, now, pumpSerial = heldPump(), note = text))
        ControllerService.schedule(context, ControllerService.PATH_TRIAGE_CHECK, null, RECHECK_AFTER_SET_CHANGE_MS)
        sendEvents()
    }

    /** An hour after the set change: did glucose turn? Said either way, so that the owner knows where things stand. */
    fun triageCheckAfterSetChange() {
        val now = System.currentTimeMillis()
        val state = autonomy.triage()
        val changedAt = state.optLong(InsulinAlertPolicy.KEY_SET_CHANGED_AT).takeIf { it > 0L } ?: return
        val before = state.optInt(InsulinAlertPolicy.KEY_SET_CHANGED_BG, -1).takeIf { it > 0 }
        val trend = GlucoseTrend.from(autonomy.readings(), now) ?: return
        val bg = trend.mgdl.roundToInt()
        val fell = before != null && before - bg >= SET_CHANGE_FALL_MGDL
        val better = bg < InsulinAlertPolicy.CLEAR_BELOW_MGDL || fell || (trend.known && trend.delta <= -3.0)
        val minutes = ((now - changedAt) / 60_000L).toInt()
        val was = before?.let { " (был $it)" } ?: ""
        val text = if (better) "Через $minutes мин после смены набора сахар $bg$was: инсулин заработал."
        else "Через $minutes мин после смены набора сахар всё ещё $bg$was. Если доза после смены введена — возможно, болезнь или день без движения: откройте опрос."
        notifyInsulin(if (better) "После смены набора: лучше" else "После смены набора: без перемен", text)
        journalLine(now, "SET_CHANGE_CHECK", text)
    }

    /** The owner says insulin works worse today (illness, a day spent sitting): more of it, for [hours]. */
    fun triageResistance(extraPercent: Int, hours: Int, reason: String) {
        val now = System.currentTimeMillis()
        val factor = (1.0 + extraPercent / 100.0).coerceIn(1.0, WatchRegulator.MAX_RESISTANCE_FACTOR)
        autonomy.setResistance(AutonomyStore.Resistance(factor, now + hours * 60 * 60_000L, now, reason))
        autonomy.saveTriage(InsulinAlertPolicy.quiet(autonomy.triage(), now, QUIET_AFTER_RESISTANCE_MIN, "resistance mode"))
        cancelInsulinNotice()
        val caps = WatchRegulator.resistantCaps(factor)
        val text = "Часы: режим «инсулин работает хуже» +$extraPercent % на $hours ч ($reason): дозы и коррекции на часах усилены, " +
            "базал до ${caps.maxRaisePercent} %, микродозы до ${String.format(java.util.Locale.US, "%.1f", caps.maxSmbU)} ЕД. " +
            "На телефоне поставьте профиль ${100 + extraPercent} % на то же время."
        journalLine(now, "RESISTANCE_ON", text)
        outbox.append(PumpEvent(0, PumpEvent.Type.WATCH_NOTE, now, pumpSerial = heldPump(), note = text))
        sendEvents()
        refreshFace()
        // Alone, the strengthened coefficients are acted on now rather than at the next reading.
        if (runner.wantsToRun()) ControllerService.start(context, ControllerService.PATH_GLUCOSE, null)
    }

    fun triageEndResistance() {
        val now = System.currentTimeMillis()
        autonomy.setResistance(null)
        val text = "Часы: режим «инсулин работает хуже» выключен владельцем"
        journalLine(now, "RESISTANCE_OFF", text)
        outbox.append(PumpEvent(0, PumpEvent.Type.WATCH_NOTE, now, pumpSerial = heldPump(), note = text))
        sendEvents()
        refreshFace()
    }

    /** The owner wants quiet about insulin for [minutes], with [why] on record. */
    fun triageQuiet(minutes: Int, why: String) {
        val now = System.currentTimeMillis()
        autonomy.saveTriage(InsulinAlertPolicy.quiet(autonomy.triage(), now, minutes, why))
        cancelInsulinNotice()
        journalLine(now, "INSULIN_CHECK_QUIET", "Владелец: $why; часы молчат об инсулине $minutes мин")
    }

    /** Let the regulator look at the newest reading; see [AutonomyRunner.onReading]. */
    fun regulate(rehearsal: Boolean = false): JSONObject? = synchronized(pumpTurn) {
        val entry = runner.onReading(rehearsal)
        if (!rehearsal) runCatching { lookAtPumpSupplies() }
        if (!rehearsal) runCatching { lookAtWatchBattery() }
        if (rehearsal && entry != null) files.write(REHEARSAL_FILE, entry)
        if (!rehearsal && entry != null) refreshFace()
        entry
    }

    /** What the pump delivers at 100 % in each hour, from the profile the driver read off the pump the watch holds. */
    private fun pumpBasalUph(): List<Double> = runCatching {
        val saved = files.read(BASAL_PROFILE_FILE)
        if (saved.getString("pump") != heldPump()) emptyList()
        else saved.getJSONArray("factors").let { factors -> List(factors.length()) { factors.getInt(it) / 1000.0 } }
    }.getOrDefault(emptyList())

    fun onCommand(payload: String): ComboResult = synchronized(pumpTurn) {
        phoneHeard()
        observeLeadership()
        val command = ComboCommand.fromJson(JSONObject(payload))
        // The bench's own manual sessions use the same pump and pairing; never overlap with them.
        if (ManualPumpRuntime.get(context).usingBluetoothNow())
            return ComboResult(command.id, Outcome.REFUSED, System.currentTimeMillis(), reason = "the bench is using the pump")
                .also { publish(it) }

        leaveTheSensorItsWindow()
        val result = executor.execute(command, lease)
        notePumpAnswer(result)
        files.write(RESULT_FILE, result.toJson())
        publish(result)
        result
    }

    fun onEventsAck(payload: String) {
        phoneHeard()
        sendsSinceAck = 0
        val upTo = JSONObject(payload).getLong("upTo")
        // The phone files each reported bolus before it says it has the report: from now on its loop runs count them.
        val now = System.currentTimeMillis()
        outbox.pending().filter { it.type == PumpEvent.Type.BOLUS_INFUSED && it.seq <= upTo }.forEach { bolusFiledAt.putIfAbsent(it.timestampEpochMs, now) }
        bolusFiledAt.keys.removeAll { now - it > BOLUS_FILED_KEPT_MS }
        outbox.acknowledge(upTo)
    }

    // ---- deaf to the phone? -------------------------------------------------------------------------

    /**
     * Called with every reading: when the phone is nearby and nothing has come back for a long
     * while although events keep going out, the process restarts itself once (03.11.2026: ten
     * deaf hours, cured by a restart). All state lives in files; the next reading or sample starts
     * the process again.
     */
    private fun checkDeafness(nowEpochMs: Long) {
        val state = DeafnessWatchdog.State(phoneLastHeardEpochMs, startedEpochMs, sendsSinceAck, lastSendEpochMs, lastWatchdogRestartEpochMs())
        // The cheap part first; the node query only when the signs are there.
        if (watchdog.check(nowEpochMs, state, phoneNearby = true, pumpBusy = executor.isBusy) == DeafnessWatchdog.Verdict.Fine) return
        if (watchdogBusy) return
        watchdogBusy = true
        Thread {
            try {
                val nearby = runCatching {
                    com.google.android.gms.tasks.Tasks.await(com.google.android.gms.wearable.Wearable.getNodeClient(context).connectedNodes, 10, java.util.concurrent.TimeUnit.SECONDS)
                        .any { it.isNearby }
                }.getOrDefault(false)
                when (val verdict = watchdog.check(System.currentTimeMillis(), state, nearby, executor.isBusy)) {
                    is DeafnessWatchdog.Verdict.Fine        -> Unit
                    is DeafnessWatchdog.Verdict.DeafButWait -> autonomy.addToJournal(JSONObject().put("at", System.currentTimeMillis()).put("action", "WATCHDOG").put("text", "Контроллер оглох: ${verdict.why}; жду").put("mode", autonomy.mode().name))
                    is DeafnessWatchdog.Verdict.Restart     -> {
                        autonomy.addToJournal(JSONObject().put("at", System.currentTimeMillis()).put("action", "WATCHDOG").put("text", "Контроллер оглох: ${verdict.why}; перезапускаюсь").put("mode", autonomy.mode().name))
                        runCatching { files.write(WATCHDOG_FILE, JSONObject().put("lastRestartAt", System.currentTimeMillis())) }
                        runCatching { saveSensing(); saveSamples(System.currentTimeMillis()) }
                        Log.w("ComboController", "deaf to the phone: ${verdict.why}; restarting the process")
                        android.os.Process.killProcess(android.os.Process.myPid())
                    }
                }
            } finally {
                watchdogBusy = false
            }
        }.start()
    }

    private fun lastWatchdogRestartEpochMs(): Long = runCatching { if (files.exists(WATCHDOG_FILE)) files.read(WATCHDOG_FILE).optLong("lastRestartAt") else 0L }.getOrDefault(0L)

    /** Settle an unclear ending by reading the pump; see [ComboExecutor.reconcileNow]. */
    fun healIfNeeded(): Boolean = synchronized(pumpTurn) {
        if (!executor.awaitingReconciliation) return true
        leaveTheSensorItsWindow()
        val healed = executor.reconcileNow()
        sendEvents()
        sendHeartbeat()
        healed
    }

    val awaitingReconciliation: Boolean get() = executor.awaitingReconciliation

    // ---- the owner asks for the pump to be read ---------------------------------------------------

    /**
     * A reading of the pump the owner asked for with «Обновить с помпы», and what it found. The
     * screen that asked looks at it until [finishedAtEpochMs] is set.
     */
    class OwnerPumpRead(val id: String, val startedAtEpochMs: Long) {

        @Volatile var finishedAtEpochMs = 0L
        /** Null with [finishedAtEpochMs] set: no pump is paired with this watch. */
        @Volatile var outcome: Outcome? = null
        @Volatile var reason: String? = null
        /** Boluses the pump's history showed that the watch had not known of: when, and units. */
        @Volatile var boluses: List<Pair<Long, Double>> = emptyList()
        @Volatile var snapshot: PumpSnapshot? = null
        /** Insulin on board as the face shows it after the reading; null when nobody has a figure. */
        @Volatile var iobU: Double? = null
        /** True when the phone has been heard within the last few minutes: it gets the records at once. */
        @Volatile var phoneInTouch = false
        val finished: Boolean get() = finishedAtEpochMs > 0L
    }

    @Volatile var ownerPumpRead: OwnerPumpRead? = null
        private set

    /** Boluses the session reports while the owner's reading runs; null at any other time. */
    @Volatile private var ownerReadFinds: MutableList<PumpEvent>? = null

    /**
     * Start a reading of the pump for the owner, or return the one already running. Called from a
     * screen; the reading itself runs in the controller's service, one pump session at a time
     * like everything else.
     */
    fun askPumpRead(): OwnerPumpRead {
        val now = System.currentTimeMillis()
        ownerPumpRead?.takeIf { !it.finished && now - it.startedAtEpochMs < OWNER_READ_GIVE_UP_MS }?.let { return it }
        val read = OwnerPumpRead("owner-read-$now", now)
        ownerPumpRead = read
        ControllerService.start(context, ControllerService.PATH_OWNER_READ, read.id)
        return read
    }

    /**
     * The reading asked for by [askPumpRead]: one session that changes nothing on the pump. What the
     * pump's history added since anybody last looked - above all a bolus given with the pump's own
     * buttons - is recorded here at once and goes to the phone like any pump event, so that the next
     * dose, wherever it is worked out, counts it. Until 15.11.2026 there was no way to ask for this:
     * with the pump driven through the watch such a bolus was learned only with the next command.
     */
    fun readPumpForOwner(id: String) {
        val read = ownerPumpRead?.takeIf { it.id == id && !it.finished } ?: return
        val finds = mutableListOf<PumpEvent>()
        val result: Result<ComboResult?> = runCatching {
            synchronized(pumpTurn) {
                when {
                    heldPump() == null                                 -> null
                    // The bench's own manual sessions use the same pump and pairing; never overlap with them.
                    ManualPumpRuntime.get(context).usingBluetoothNow() ->
                        ComboResult(id, Outcome.REFUSED, System.currentTimeMillis(), reason = "the bench is using the pump")

                    else                                               -> {
                        ownerReadFinds = finds
                        try {
                            runner.readPumpForOwner()
                        } finally {
                            ownerReadFinds = null
                        }
                    }
                }
            }
        }
        val now = System.currentTimeMillis()
        val answer = result.getOrNull()
        val found = synchronized(finds) { finds.mapNotNull { event -> event.bolusTenthsIU?.let { event.timestampEpochMs to it / 10.0 } } }.sortedBy { it.first }
        read.outcome = if (result.isFailure) Outcome.UNKNOWN else answer?.outcome
        read.reason = result.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message ?: ""}" } ?: answer?.reason
        read.boluses = found
        read.snapshot = answer?.snapshot ?: savedSnapshot()
        read.phoneInTouch = now - phoneLastHeardEpochMs < PHONE_IN_TOUCH_MS
        val text = when {
            result.isFailure                 -> "Чтение помпы по кнопке: ошибка (${read.reason})"
            answer == null                   -> "Чтение помпы по кнопке: помпа не привязана"
            answer.outcome != Outcome.DONE   -> "Чтение помпы по кнопке: не удалось (${answer.outcome}: ${answer.reason})"
            found.isEmpty()                  -> "Чтение помпы по кнопке: новых болюсов нет"
            else                             -> "Чтение помпы по кнопке: найдено " + found.joinToString(", ") { (at, units) ->
                String.format(java.util.Locale.getDefault(), "%.1f ЕД в %s", units, clock(at))
            }
        }
        runCatching { journalLine(now, "PUMP_READ", text) }
        // The phone gets the records now, not with the next command.
        runCatching { sendEvents(); sendHeartbeat() }
        read.iobU = runCatching { faceFacts().iobU }.getOrNull()
        read.finishedAtEpochMs = System.currentTimeMillis()
    }

    // ---- outbound --------------------------------------------------------------------------------

    private fun publish(result: ComboResult) {
        // The events ride inside the answer, so the phone has recorded what the pump did before
        // the command that caused it returns - AAPS reads its own records straight afterwards.
        val pending = outbox.pending()
        val message = result.toJson()
        if (pending.isNotEmpty()) message.put("events", PumpEvent.listToJson(pending).getJSONArray("events"))
        toPhone(ComboWatchProtocol.PATH_RESULT, message)
        sendHeartbeat()
    }

    fun sendEvents() {
        val pending = outbox.pending()
        if (pending.isNotEmpty()) {
            sendsSinceAck++
            lastSendEpochMs = System.currentTimeMillis()
            toPhone(ComboWatchProtocol.PATH_EVENTS, PumpEvent.listToJson(pending))
        }
    }

    fun sendHeartbeat() {
        val now = System.currentTimeMillis()
        val current = lease
        val held = heldPump()
        val heartbeat = WatchHeartbeat(
            atEpochMs = now,
            leaseGeneration = current?.generation ?: 0L,
            leaseLive = current?.liveAt(now) == true,
            executorBusy = executor.isBusy,
            awaitingReconciliation = executor.awaitingReconciliation,
            pumpReachable = pumpReachable,
            phoneHeardAtEpochMs = phoneLastHeardEpochMs.takeIf { it > 0L },
            watchBatteryPercent = context.getSystemService(BatteryManager::class.java)
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 },
            // Only ever a reading of the pump held now, never one left over from another.
            snapshot = lastSnapshot?.takeIf { it.pumpSerial == held },
            heldPump = held,
            capabilities = listOf(ComboWatchProtocol.CAN_SET_BASAL_PROFILE, GlucoseFill.CAPABILITY),
            glucoseFill = glucoseFillDue.also { glucoseFillDue = null }
        )
        // The file is what the watch's own screens read: the readings sent along are not theirs to keep.
        files.write(HEARTBEAT_FILE, heartbeat.copy(glucoseFill = null).toJson())
        toPhone(ComboWatchProtocol.PATH_HEARTBEAT, heartbeat.toJson())
        // A reminder of a low battery or cartridge falls due between readings of the pump as well.
        runCatching { lookAtPumpSupplies() }
        runCatching { lookAtWatchBattery() }
        refreshFace()
    }

    /** Hand a message to the relay in the AAPS watch app, which owns the link to the phone. */
    private fun toPhone(path: String, payload: JSONObject) {
        runCatching {
            context.sendBroadcast(
                Intent(ACTION_TO_PHONE)
                    .setComponent(ComponentName(RELAY_PACKAGE, RELAY_RECEIVER))
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(EXTRA_PATH, path)
                    .putExtra(EXTRA_PAYLOAD, payload.toString()),
                PERMISSION_RELAY
            )
        }
    }

    // ---- debug, for exercising the controller from adb without a phone ---------------------------

    /**
     * Grant a short lease locally. Only for debuggable builds driven from adb: it stands in for
     * the phone so that the controller can be tested against the pump on its own.
     */
    fun grantDebugLease(validForMs: Long): ControlLease {
        check(BuildConfig.DEBUG) { "debug lease is only available in debug builds" }
        // Standing in for the phone is a bench technique. A pump that may be in use takes its
        // orders from the phone alone, and the phone's lease is not to be overwritten from adb.
        check(ManualPumpRuntime.get(context).pairedPump()?.isTestPump == true) { "debug lease is only for the off-body test pump" }
        val now = System.currentTimeMillis()
        val granted = ControlLease(
            generation = maxOf(lease?.generation ?: 0L, DEBUG_GENERATION),
            issuedAtEpochMs = now, expiresAtEpochMs = now + validForMs,
            pumpSerial = heldPump() ?: "none", controllerIsWatch = true
        )
        lease = granted
        files.write(LEASE_FILE, granted.toJson())
        return granted
    }

    /**
     * The owner's «Сообщить Claude» on the watch: the bench's own diagnostic pack goes to the phone
     * as an event - queued like any other when the phone is away - and the phone's «Связь» tab sends
     * it on with its own data. Nothing on the pump changes.
     */
    fun sendSos(chip: String): Boolean {
        val now = System.currentTimeMillis()
        val pack = JSONObject().put("at", now).put("chip", chip).put("bench", app.aaps.combobench.BuildConfig.VERSION_NAME)
        runCatching { if (files.exists(HEARTBEAT_FILE)) pack.put("heartbeat", files.read(HEARTBEAT_FILE)) }
        runCatching { if (files.exists(LEASE_FILE)) pack.put("lease", files.read(LEASE_FILE)) }
        pack.put("phoneHeardAt", phoneLastHeardEpochMs)
        runCatching { pack.put("face", FaceGraph.describe(faceFacts())) }
        pack.put("commands", JSONArray().also { arr ->
            recentCommands(8).forEach { e ->
                arr.put(JSONObject().put("at", e.startedAtEpochMs).put("kind", e.kind?.name).put("outcome", e.outcome?.name).put("reason", e.reason).put("tenths", e.bolusTenthsIU).put("tbr", e.tbrPercentage))
            }
        })
        pack.put("sessions", JSONArray().also { arr ->
            context.filesDir.listFiles { f -> f.name.startsWith("controller-session-") && f.name.endsWith(".json") }
                ?.sortedByDescending { it.lastModified() }?.take(2)?.forEach { f ->
                    runCatching { JSONObject(f.readText()) }.getOrNull()?.let { s -> s.remove("driverLogs"); s.remove("snapshot"); s.remove("profile"); arr.put(s) }
                }
        })
        pack.put("decisions", JSONArray(autonomy.journal().takeLast(6)))
        pack.put("readings", JSONArray().also { arr -> autonomy.readings().takeLast(6).forEach { arr.put(JSONObject().put("at", it.atEpochMs).put("mgdl", it.mgdl)) } })
        if (pack.toString().length > 60_000) pack.remove("sessions")
        outbox.append(PumpEvent(0, PumpEvent.Type.SOS, now, pumpSerial = heldPump(), note = pack.toString()))
        autonomy.addToJournal(JSONObject().put("at", now).put("action", "SOS").put("text", "Сигнал Claude с часов: $chip").put("mode", autonomy.mode().name))
        sendEvents()
        return true
    }

    /** The last commands that reached this watch and what came of them, oldest first; for the owner's journal. */
    fun recentCommands(limit: Int): List<CommandJournal.Entry> = journal.entries().takeLast(limit)

    /** The face's view of things; see [FaceFacts]. */
    fun faceFacts(): FaceFacts {
        val now = System.currentTimeMillis()
        val held = heldPump()
        val pump = savedSnapshot()
        val running = autonomy.delivery().tbrAt(now)
        val tbr = running?.let { FaceFacts.Tbr(it.percent, it.endEpochMs) }
            ?: pump?.takeIf { it.tbrRunning && it.tbrPercentage != null && it.tbrRemainingMinutes != null }
                ?.let { FaceFacts.Tbr(it.tbrPercentage!!, it.readAtEpochMs + it.tbrRemainingMinutes!! * 60_000L) }
                ?.takeIf { it.endsAtEpochMs > now }
        // Alone, or alone but for the watch's own work with the pump at this moment: the face stays on the watch's
        // figures through a pump session. 06.12.2026: at every session it fell back to the phone's hours-old ones -
        // insulin on board read 10.4 U for ten seconds with 4.3 on board, and the carbohydrates came and went.
        val alone = AutonomyPolicy.standsIn(runner.standing())
        observeLeadership()
        val led = leadership.current()
        // The phone's forecast travels with every lease; the watch's own stands only while it is alone.
        val phoneSnapshot = autonomy.snapshot()
        // The watch's own forecast serves the face only while fresh: when the phone has just gone
        // quiet, the last own forecast may be hours old (see [FaceFreshness]); the phone's snapshot
        // then stays the base, and nothing older than its limits is shown at all. With the phone back
        // it stands until the phone has made newer figures (FaceFreshness.ownStands).
        val own = autonomy.faceForecast()
            ?.takeIf { FaceFreshness.ownUsable(now, it.optLong("at", 0L)) && FaceFreshness.ownStands(alone, it.optLong("at", 0L), phoneSnapshot?.madeAtEpochMs) }
        val useOwn = own != null
        val phoneFresh = phoneSnapshot?.takeIf { FaceFreshness.phoneForecastUsable(now, it.madeAtEpochMs) }
        val forecast = if (useOwn) {
            val series = own?.optJSONArray("series")?.let { array -> List(array.length()) { array.getInt(it) } }.orEmpty()
            if (series.isNotEmpty()) FaceFacts.Forecast(series.min(), series.last(), own?.optLong("at", now) ?: now, byWatch = true, series = series)
            else autonomy.journal().lastOrNull()?.takeIf { FaceFreshness.ownUsable(now, it.optLong("at", 0L)) }?.let { entry ->
                val min = entry.optInt("forecastMin", -1); val end = entry.optInt("forecastEnd", -1)
                if (min > 0 && end > 0) FaceFacts.Forecast(min, end, entry.optLong("at", now), byWatch = true) else null
            }
        } else {
            phoneFresh?.phoneForecast?.takeIf { it.isNotEmpty() }
                ?.let { FaceFacts.Forecast(it.min(), it.last(), phoneFresh.madeAtEpochMs, byWatch = false, series = it) }
        }
        val allReadings = autonomy.readings()
        val activity = ActivityEffect.current(autonomy.activities(), now)
        // Grams that keep the forecast out of a low: the watch's own number when alone, the same
        // arithmetic on the phone's forecast and coefficients otherwise. Nothing while no low is
        // forecast, however far from the target.
        val forecastAt = if (useOwn) own?.optLong("at", 0L) ?: 0L else phoneFresh?.madeAtEpochMs ?: 0L
        // With the phone leading, its own figure comes first: the same grams its «Предложены углеводы»
        // notice shows, so that the two screens never disagree (31.10.2026: phone 5 g, watch nothing).
        val phoneAsks = if (useOwn) null else phoneFresh?.carbsRequiredG
        // Without the phone's own figure (an older phone build) the phone's rule is run here on its forecast;
        // alone, the watch has run the same rule on its own forecast (WatchRegulator, carbsToTargetG).
        val phoneLike = if (useOwn || phoneAsks != null) null
        else phoneFresh?.let { s -> forecast?.series?.takeIf { it.isNotEmpty() }?.let { CarbsNeeded.likeThePhone(it, s.targetMgdl, s.sensitivityMgdlPerU, s.carbRatioGPerU) } }
        val needed = when {
            useOwn            -> own?.optInt("carbsToTargetG", 0)?.takeIf { it > 0 }
            phoneAsks != null -> phoneAsks.takeIf { it > 0 }
            else              -> phoneLike?.grams?.takeIf { it > 0 }
        }
        val neededWithin = when {
            useOwn            -> own?.optInt("carbsWithinMin", 0)?.takeIf { it > 0 }
            phoneAsks != null -> phoneFresh?.carbsRequiredWithinMin
            else              -> phoneLike?.withinMinutes
        }
        // Carbohydrates entered on this watch after that forecast are not in it yet: they come off
        // the hint at once, and off the phone's carbs-on-board figure, which it gets with the next
        // lease and counts at its next loop, up to five minutes later.
        val ownCarbsSinceForecast = autonomy.carbs().filter { it.atEpochMs > forecastAt }.sumOf { it.grams }
        val carbsNeeded = needed?.let { it - ownCarbsSinceForecast }?.takeIf { it > 0 }
        if (carbsNeeded != lastFaceCarbsLogged) {
            lastFaceCarbsLogged = carbsNeeded
            android.util.Log.i("ComboFace", "face: carbs needed ${carbsNeeded ?: 0} g within ${neededWithin ?: 0} min (${if (useOwn) "the phone's rule on the watch's forecast" else if (phoneAsks != null) "the phone's own figure" else if (phoneFresh == null) "no fresh forecast" else "the phone's rule on the phone's forecast"})")
        }
        // Insulin on board: the phone's figure (the watch's own when alone) plus the boluses the pump
        // reported after that figure was made. A dose given from this watch, or by hand on the pump,
        // is in the pump's history the next time the watch reads it, long before the phone's next
        // snapshot (19 Oct 2026: the face kept the old IOB for up to ten minutes after a bolus).
        // Decay over those few minutes is ignored, as with the carbohydrates below; once the phone
        // has counted a bolus its snapshot is newer than the bolus and it leaves this sum.
        val phoneForIob = phoneSnapshot?.takeIf { FaceFreshness.phoneIobUsable(now, it.madeAtEpochMs) }
        val iobBaseAt = if (useOwn) own?.optLong("at", 0L) ?: 0L else phoneForIob?.madeAtEpochMs ?: 0L
        val unreportedBoluses = outbox.pending().filter { it.type == PumpEvent.Type.BOLUS_INFUSED }.map { it.timestampEpochMs }.toSet()
        // Each with what is left of it by the phone's insulin curve: minutes old it is all there, hours old - the
        // phone back after an afternoon away, its first figure still without them - most of it has acted.
        val insulinCurve = phoneSnapshot?.insulinRemaining.orEmpty()
        val bolusesSinceIobBase = autonomy.delivery().boluses.filter {
            FaceFreshness.bolusMissingFromFigure(
                it.learnedAtEpochMs, iobBaseAt, byPhone = !useOwn, reportPending = it.atEpochMs in unreportedBoluses, phoneFiledAtEpochMs = bolusFiledAt[it.atEpochMs]
            )
        }.sumOf { it.units * FaceFreshness.leftOfBolus(now - it.atEpochMs, insulinCurve) }
        // The phone's figure is that of its run, carried on to now by the run's own insulin curve.
        val phoneIobNow = phoneForIob?.let { s -> FaceFreshness.phoneIobNow(s.iobU, s.madeAtEpochMs, now, s.insulinActivity).takeIf { it.isFinite() } }
        val iob = (if (useOwn) own?.optDouble("iobU")?.takeIf { it.isFinite() } else phoneIobNow)?.let { it + bolusesSinceIobBase }
        // What was entered here after the phone's run and is not in its figure yet. An entry the phone has filed is in
        // the figure of the very next snapshot, though that one is still stamped with the run before the entry
        // (09.12.2026: 8 g entered at 08:07 showed as 16 for half an hour); see OwnCarbs.
        val ownCarbsSinceSnapshot = phoneSnapshot?.let { s -> OwnCarbs.missingFrom(s, autonomy.carbs()).sumOf { it.grams } } ?: 0
        // Alone, the watch's own count of them: the forecast's, and what was entered after that forecast.
        val cob = FaceFreshness.carbsOnBoardG(
            ownFigure = useOwn, ownCobG = own?.optDouble("cobG"), enteredSinceOwnG = ownCarbsSinceForecast,
            phoneCobG = phoneFresh?.cobG, enteredSincePhoneG = ownCarbsSinceSnapshot
        )
        noteFace(now, useOwn, iob, cob, carbsNeeded, bolusesSinceIobBase, iobBaseAt, phoneSnapshot?.madeAtEpochMs)
        return FaceFacts(
            heldPump = held,
            phoneHeardEpochMs = phoneLastHeardEpochMs,
            leaseLive = lease?.liveAt(now) == true,
            // "Answers" means the last reading of it succeeded and no attempt has failed since. No age
            // limit: alone, the watch may rightly leave the pump untouched for hours, and a cross
            // would then only say that nobody asked. A failed attempt flips it at once.
            pumpReachable = pump?.readAtEpochMs?.let { readAt -> pumpNotReachedAtEpochMs < readAt } == true,
            pumpReadAtEpochMs = pump?.readAtEpochMs,
            tbr = tbr,
            reservoirUnits = pump?.reservoirUnits,
            mode = autonomy.mode(),
            alone = alone,
            leader = led?.leader ?: if (alone) LeadershipLog.Leader.WATCH else LeadershipLog.Leader.PHONE,
            leaderSinceEpochMs = led?.atEpochMs ?: 0L,
            forecast = forecast,
            readings = allReadings.filter { it.atEpochMs >= now - FACE_HISTORY_MS },
            deltaPer5Min = GlucoseTrend.from(allReadings, now)?.takeIf { it.known }?.delta,
            iobU = iob,
            cobG = cob,
            carbsNeededByPhone = !alone && phoneAsks != null,
            carbsNeededWithinMin = neededWithin,
            targetMgdl = phoneSnapshot?.targetMgdl?.takeIf { it.isFinite() && it > 0 },
            activity = activity,
            carbsNeededG = carbsNeeded,
            pumpScreenWord = pumpScreen?.let { PumpAlerts.faceWord(it, null, null) },
            pumpScreenWords = pumpScreen?.let { PumpAlerts.faceWords(it, null, null) },
            pumpSupplyWord = PumpAlerts.faceWord(null, pump?.batteryState, pump?.reservoirUnits, pumpTold()),
            pumpSupplyWords = PumpAlerts.faceWords(null, pump?.batteryState, pump?.reservoirUnits, pumpTold())
        )
    }

    private var lastFaceLine: String? = null

    /**
     * What the face showed for insulin and carbohydrates on board, one line per change, so that a figure
     * the owner saw jump can be traced afterwards: whose figure it was, how old, and what was added to it.
     */
    private fun noteFace(now: Long, own: Boolean, iob: Double?, cob: Double?, carbsNeeded: Int?, added: Double, baseAt: Long, phoneAt: Long?) {
        val line = "${if (own) "watch" else "phone"} iob=${iob?.let { "%.2f".format(java.util.Locale.US, it) } ?: "-"} " +
            "cob=${cob?.let { "%.0f".format(java.util.Locale.US, it) } ?: "-"} need=${carbsNeeded ?: 0} added=${"%.2f".format(java.util.Locale.US, added)}"
        if (line == lastFaceLine) return
        lastFaceLine = line
        runCatching {
            val file = java.io.File(context.filesDir, FACE_LOG_FILE)
            if (file.length() > FACE_LOG_MAX_BYTES) file.writeText(file.readLines().takeLast(FACE_LOG_KEPT_LINES).joinToString("\n", postfix = "\n"))
            file.appendText("$now $line base=${if (baseAt > 0) (now - baseAt) / 1000 else -1}s phone=${phoneAt?.let { (now - it) / 1000 } ?: -1}s\n")
        }
    }

    /** Tell the face its complications have something new. Cheap: one broadcast per complication. */
    fun refreshFace() = FaceComplications.requestUpdate(context)

    fun stateJson(): JSONObject = JSONObject()
        .put("busy", executor.isBusy)
        .put("awaitingReconciliation", executor.awaitingReconciliation)
        .put("lease", lease?.toJson() ?: JSONObject.NULL)
        .put("leaseLive", lease?.liveAt(System.currentTimeMillis()) == true)
        .put("heldPump", heldPump() ?: JSONObject.NULL)
        .put("autonomyMode", autonomy.mode().name)
        .put("autonomyStanding", (runner.standing() as? AutonomyPolicy.Standing.NotAlone)?.reason ?: "alone")
        .put("readings", autonomy.readings().size)
        .put("snapshotAt", autonomy.snapshot()?.madeAtEpochMs ?: JSONObject.NULL)
        .put("pendingEvents", outbox.pending().size)
        .put("droppedEvents", outbox.droppedCount)
        .put("journal", JSONArray().apply { journal.entries().takeLast(12).forEach { put(entryJson(it)) } })

    // ---- limits ----------------------------------------------------------------------------------

    private fun maxBolusTenthsIU(): Int = runCatching {
        if (files.exists(LIMITS_FILE)) files.read(LIMITS_FILE).getInt("maxBolusTenthsIU") else CommandGate.DEFAULT_MAX_BOLUS_TENTHS_IU
    }.getOrDefault(CommandGate.DEFAULT_MAX_BOLUS_TENTHS_IU)

    // ---- persistence -----------------------------------------------------------------------------

    private fun entryJson(entry: CommandJournal.Entry) = JSONObject()
        .put("id", entry.id).put("startedAt", entry.startedAtEpochMs)
        .put("outcome", entry.outcome?.name ?: JSONObject.NULL)
        .put("reason", entry.reason ?: JSONObject.NULL)
        .put("kind", entry.kind?.name ?: JSONObject.NULL)
        .put("bolusTenthsIU", entry.bolusTenthsIU ?: JSONObject.NULL)
        .put("tbrPercentage", entry.tbrPercentage ?: JSONObject.NULL)
        .put("basalProfileFactors", entry.basalProfileFactors?.let { JSONArray(it) } ?: JSONObject.NULL)
        .put("abandoned", entry.abandoned)

    private fun saveJournal(entries: List<CommandJournal.Entry>) {
        files.write(JOURNAL_FILE, JSONObject().put("entries", JSONArray().apply { entries.forEach { put(entryJson(it)) } }))
    }

    private fun loadJournal(): List<CommandJournal.Entry> {
        if (!files.exists(JOURNAL_FILE)) return emptyList()
        // A journal that cannot be read must not be mistaken for an empty one: that would forget
        // an unresolved command. Let it throw; the controller then refuses to start.
        val array = files.read(JOURNAL_FILE).getJSONArray("entries")
        return List(array.length()) { index ->
            val json = array.getJSONObject(index)
            CommandJournal.Entry(
                id = json.getString("id"),
                startedAtEpochMs = json.getLong("startedAt"),
                outcome = if (json.isNull("outcome")) null else Outcome.valueOf(json.getString("outcome")),
                reason = if (json.isNull("reason")) null else json.getString("reason"),
                kind = if (json.isNull("kind")) null else CommandKind.valueOf(json.getString("kind")),
                bolusTenthsIU = if (json.isNull("bolusTenthsIU")) null else json.getInt("bolusTenthsIU"),
                tbrPercentage = if (json.isNull("tbrPercentage")) null else json.getInt("tbrPercentage"),
                basalProfileFactors = json.optJSONArray("basalProfileFactors")?.let { factors -> List(factors.length()) { factors.getInt(it) } },
                abandoned = json.optBoolean("abandoned", false)
            )
        }
    }

    private fun loadOutbox(): EventOutbox {
        val persist = { events: List<PumpEvent>, nextSeq: Long ->
            files.write(OUTBOX_FILE, PumpEvent.listToJson(events).put("nextSeq", nextSeq))
        }
        if (!files.exists(OUTBOX_FILE)) return EventOutbox(persist = persist)
        val saved = files.read(OUTBOX_FILE)
        return EventOutbox(PumpEvent.listFromJson(saved), saved.getLong("nextSeq"), persist = persist)
    }

    private fun loadLease(): ControlLease? =
        if (files.exists(LEASE_FILE)) runCatching { ControlLease.fromJson(files.read(LEASE_FILE)) }.getOrNull() else null

    companion object {

        const val ACTION_FROM_PHONE = "app.aaps.combo.action.FROM_PHONE"
        const val ACTION_TO_PHONE = "app.aaps.combo.action.TO_PHONE"
        const val PERMISSION_RELAY = "app.aaps.combo.permission.RELAY"
        const val EXTRA_PATH = "path"
        const val EXTRA_PAYLOAD = "payload"

        /** The relay lives in the AAPS watch app, the only app the phone's AAPS can reach. */
        private const val RELAY_PACKAGE = "info.nightscout.androidaps"
        private const val RELAY_RECEIVER = "app.aaps.wear.combo.ComboRelayReceiver"

        private const val JOURNAL_FILE = "controller-journal.json"
        private const val OUTBOX_FILE = "controller-outbox.json"
        private const val FACE_LOG_FILE = "face-log.txt"
        private const val FACE_LOG_MAX_BYTES = 200_000L
        private const val FACE_LOG_KEPT_LINES = 1_500
        private const val LEASE_FILE = "controller-lease.json"
        private const val LIMITS_FILE = "controller-limits.json"
        const val RESULT_FILE = "controller-result.json"
        const val HEARTBEAT_FILE = "controller-heartbeat.json"
        const val REHEARSAL_FILE = "autonomy-rehearsal.json"
        private const val PHONE_HEARD_FILE = "controller-phone-heard.json"
        private const val LEADERSHIP_FILE = "leadership-log.json"

        /** How far back the face's graph reaches. */
        private const val FACE_HISTORY_MS = 90 * 60_000L

        /** Filing times are kept for boluses of the last day; older ones have long been in every figure. */
        private const val BOLUS_FILED_KEPT_MS = 24 * 60 * 60_000L
        private const val CARBS_CHANNEL = "combo-autonomy-carbs"
        /** The phone's carbs ask buzzes the wrist only when wanted within this many minutes, and once per figure per this long. */
        private const val PHONE_CARBS_ASK_URGENT_MIN = 60
        private const val PHONE_CARBS_ASK_REPEAT_MS = 20 * 60_000L


        /** The longest the pump is held back for the sensor; a window and a session, with room to spare. */
        private const val MAX_SENSOR_WAIT_MS = 2 * 60_000L

        private const val TRIALS_SEEN_FILE = "trials-seen.json"
        private const val TRIAL_CHANNEL = "combo-trials"
        private const val TRIAL_BUZZ_CHANNEL = "combo-trials-warning"
        private const val TRIAL_CAP_NOTIFICATION_ID = 46
        private const val TRIAL_WARN_NOTIFICATION_ID = 47

        /** What a trial rule did longer ago than this is written down without a notice. */
        private const val TRIAL_NOTE_FRESH_MS = 20 * 60_000L

        /** A reading the owner asked for that has not finished by then is taken for lost, and another may be asked for. */
        private const val OWNER_READ_GIVE_UP_MS = 6 * 60_000L

        /**
         * How long after a reading the low-glucose hold looks at the pump. The phone's own command for the same
         * reading reaches the watch within half a minute to a minute and, while it is carried out, holds the pump's
         * lock - so by then it is either done, or under way and finished before the watch looks, or not coming.
         */
        private const val LOW_HOLD_AFTER_READING_MS = 90_000L
        const val LOW_HOLD_REHEARSAL_FILE = "low-hold-rehearsal.json"

        /** Heard within this long, the phone is taken to be in touch and to get the records at once. */
        private const val PHONE_IN_TOUCH_MS = 5 * 60_000L
        private const val SENSOR_WAIT_SLICE_MS = 5_000L
        private const val CARBS_NOTIFICATION_ID = 42
        private const val ACTIVITY_CHANNEL = "combo-activity"
        private const val ACTIVITY_NOTIFICATION_ID = 44
        const val SENSED_SESSIONS_FILE = "sensed-sessions.jsonl"
        const val SENSING_SILENCE_MS = 60 * 60_000L
        private const val SENSING_PERMISSION_NOTIFICATION_ID = 45
        private const val SENSING_FILE = "autonomy-activity-sensing.json"
        private const val SAMPLES_FILE = "activity-samples.json"
        private const val WATCHDOG_FILE = "controller-watchdog.json"
        private const val SESSION_RECORDS_KEEP_MS = 14 * 24 * 60 * 60_000L
        private const val SAMPLES_DIR = "activity-samples"
        private const val SAMPLES_FLUSH_MS = 15 * 60_000L
        private const val SAMPLES_SAVE_MS = 5 * 60_000L
        private const val SAMPLES_KEEP_DAYS = 14
        private const val PUMP_ALERTS_FILE = "pump-alerts.json"
        private const val PUMP_STOPPED_CHANNEL = "combo-pump-stopped"
        private const val PUMP_SUPPLY_CHANNEL = "combo-pump-supplies"
        private const val PUMP_SCREEN_NOTIFICATION_ID = 48
        private const val PUMP_BATTERY_NOTIFICATION_ID = 49
        private const val PUMP_RESERVOIR_NOTIFICATION_ID = 50
        private const val WATCH_BATTERY_NOTIFICATION_ID = 51
        private const val WATCH_BATTERY_FILE = "watch-battery.json"
        private const val INSULIN_CHANNEL = "combo-insulin-check"
        private const val INSULIN_NOTIFICATION_ID = 43

        /** After a set change the new insulin needs time before anything can be said; the look comes an hour on. */
        private const val QUIET_AFTER_SET_CHANGE_MIN = 90
        private const val RECHECK_AFTER_SET_CHANGE_MS = 60 * 60_000L
        private const val SET_CHANGE_FALL_MGDL = 30
        private const val QUIET_AFTER_RESISTANCE_MIN = 90

        /** Written by the driver session each time it reads the profile off the pump. */
        private const val BASAL_PROFILE_FILE = "manual-basal-profile.json"

        /** Far below any real generation, which is a wall-clock timestamp from the phone. */
        private const val DEBUG_GENERATION = 1L

        @Volatile private var instance: ControllerHost? = null

        fun get(context: Context): ControllerHost =
            instance ?: synchronized(this) { instance ?: ControllerHost(context).also { instance = it } }
    }
}
