package app.aaps.pump.combowatch

import app.aaps.core.data.model.BS
import app.aaps.core.data.model.CA
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.IDs
import app.aaps.core.data.model.TB
import app.aaps.core.data.model.TE
import app.aaps.core.data.ue.Action
import app.aaps.core.data.ue.Sources
import app.aaps.core.data.ue.ValueWithUnit
import app.aaps.core.data.plugin.PluginType
import app.aaps.core.data.pump.defs.ManufacturerType
import app.aaps.core.data.pump.defs.PumpDescription
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.constraints.ConstraintsChecker
import app.aaps.core.interfaces.db.PersistenceLayer
import android.content.Context
import android.content.Intent
import java.io.File
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.Notification
import app.aaps.core.interfaces.plugin.PluginDescription
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.pump.DetailedBolusInfo
import app.aaps.core.interfaces.pump.Pump
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpPluginBase
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.pump.defs.fillFor
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.ui.UiInteraction
import app.aaps.core.keys.LongNonKey
import app.aaps.core.keys.StringNonKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.objects.activity.ActivityPlanCalculator
import app.aaps.core.objects.activity.ActivitySamplesCsv
import app.aaps.core.objects.constraints.ConstraintObject
import app.aaps.pump.combowatch.protocol.BolusKind
import app.aaps.pump.combowatch.protocol.ComboResult
import app.aaps.pump.combowatch.protocol.ComboWatchProtocol
import app.aaps.pump.combowatch.protocol.CommandKind
import app.aaps.pump.combowatch.protocol.GlucoseFill
import app.aaps.pump.combowatch.protocol.Outcome
import app.aaps.pump.combowatch.protocol.ActivitySamples
import app.aaps.pump.combowatch.protocol.PumpAlerts
import app.aaps.pump.combowatch.protocol.PumpEvent
import app.aaps.pump.combowatch.protocol.PumpSnapshot
import app.aaps.pump.combowatch.protocol.TbrKind
import app.aaps.pump.combowatch.protocol.WatchOffAtNight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Drives an Accu-Chek Combo that is paired to the watch rather than to this phone.
 *
 * This plugin exists next to the direct driver, never in place of it. Which of the two is active
 * is AAPS's own single choice among [PluginType.PUMP] plugins, so returning to driving the pump
 * from the phone is a plugin switch and needs no change here - and nothing in this file is
 * reachable while the direct driver is the active one.
 *
 * The phone decides everything and touches nothing: each call below becomes one command to the
 * watch, which runs it with the same driver the direct mode uses and reports what the pump did.
 * The phone's treatment records are written from the driver events the watch forwards, with the
 * same mapping the direct driver applies, so insulin on board is computed from what the pump
 * actually delivered whether or not the command's own answer made it back.
 */
@Singleton
class ComboWatchPlugin @Inject constructor(
    private val context: Context,
    aapsLogger: AAPSLogger,
    rh: ResourceHelper,
    preferences: Preferences,
    commandQueue: CommandQueue,
    private val link: ComboWatchLink,
    private val pumpSync: PumpSync,
    private val constraintChecker: ConstraintsChecker,
    private val uiInteraction: UiInteraction,
    private val pumpEnactResultProvider: Provider<PumpEnactResult>,
    private val snapshots: RegulationSnapshotBuilder,
    private val persistenceLayer: PersistenceLayer,
    private val watchOffAlarm: WatchOffAlarm,
    private val iobCobCalculator: dagger.Lazy<app.aaps.core.interfaces.iob.IobCobCalculator>
) : PumpPluginBase(
    pluginDescription = PluginDescription()
        .mainType(PluginType.PUMP)
        .pluginName(R.string.combowatch_plugin_name)
        .shortName(R.string.combowatch_plugin_shortname)
        .description(R.string.combowatch_plugin_description),
    ownPreferences = emptyList(),
    aapsLogger, rh, preferences, commandQueue
), Pump, app.aaps.core.interfaces.pump.PumpReadReporter, app.aaps.core.interfaces.pump.PumpNarration {

    private var scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var leaseJob: Job? = null

    private val _pumpDescription = PumpDescription().also { it.fillFor(PumpType.ACCU_CHEK_COMBO) }

    /** The pump AAPS files its records under, or null while it has none registered. */
    private val registeredPump: String?
        get() = preferences.get(StringNonKey.ActivePumpSerialNumber).takeUnless { it.isEmpty() || it == UNKNOWN_SERIAL }

    /**
     * The pump every decision of this phone is about, and the only one the watch may act on.
     *
     * Once AAPS has a pump registered, that is the one: its records are what insulin on board is
     * computed from, and AAPS accepts further records from that pump alone. Until then - right
     * after this driver has been selected, which clears the registration - it is the pump the
     * watch holds, and the first record from it registers it.
     *
     * The watch is told this name in every lease and refuses to change delivery on any other
     * pump, so pairing the watch with a different pump can never make this phone's decisions land
     * on it unnoticed. Moving to the other pump is a deliberate act on the phone: selecting the
     * driver again.
     */
    private val boundPump: String? get() = registeredPump ?: link.watchPump

    /** Set when the watch holds a pump other than the one AAPS is bound to. */
    private val otherPumpOnWatch: String?
        get() = link.watchPump?.takeIf { held -> registeredPump?.let { it != held } == true }

    /** The last thing the watch read off the bound pump, from an answer or a heartbeat. */
    private val snapshot: PumpSnapshot? get() = link.lastSnapshot?.takeIf { it.pumpSerial == boundPump }

    /** What the lease names: the bound pump, or a placeholder that matches no pump. */
    private val pumpSerial: String get() = boundPump ?: UNKNOWN_SERIAL

    @Volatile private var reportedOtherPump: String? = null

    @Volatile private var lastBolus: Pair<Long, Double>? = null

    /**
     * The order the pump reported its temporary basals in, kept across restarts: a copy of an "ended" event must
     * not cut the basal that has replaced the one it was about. See [TbrEventOrder].
     */
    private val tbrOrder by lazy {
        val kept = runCatching { context.getSharedPreferences(TBR_ORDER_PREFS, Context.MODE_PRIVATE) }.getOrNull()
        TbrEventOrder(
            load = {
                // The list of starts; from a build that kept only the newest one, that one.
                kept?.getString(TBR_ORDER_STARTS, null)?.let { TbrEventOrder.fromText(it) }
                    ?: kept?.takeIf { it.contains(TBR_ORDER_SEQ) }?.let { listOf(it.getLong(TBR_ORDER_SEQ, 0L) to it.getLong(TBR_ORDER_AT, 0L)) }
                    ?: emptyList()
            },
            save = { starts -> kept?.edit()?.putString(TBR_ORDER_STARTS, TbrEventOrder.toText(starts))?.apply() }
        )
    }

    /** One reading of the pump asked of the watch, and how it ended; for the owner's «Обновить с помпы». */
    class StatusRead(val startedAtEpochMs: Long, val finishedAtEpochMs: Long, val outcome: Outcome, val reason: String?)

    /** The last reading of the pump this phone asked for, whoever asked - the owner's button or AAPS itself. */
    @Volatile var lastStatusRead: StatusRead? = null
        private set

    /** A bolus this phone first heard of from the pump's history: when it heard, and what the pump recorded. */
    class LearnedBolus(val learnedAtEpochMs: Long, val timestampEpochMs: Long, val units: Double, val smb: Boolean)

    private val learnedBoluses = ArrayDeque<LearnedBolus>()

    /** Boluses filed since [sinceEpochMs] that the records did not hold before; what a reading of the pump brought. */
    fun bolusesLearnedSince(sinceEpochMs: Long): List<LearnedBolus> =
        synchronized(learnedBoluses) { learnedBoluses.filter { it.learnedAtEpochMs >= sinceEpochMs } }

    /**
     * What the reading the owner asked for at [askedAtEpochMs] brought, for the screens with «Обновить с помпы»:
     * whether the pump was read, the boluses that were new to the records, and insulin on board with them in it.
     */
    override fun readReport(askedAtEpochMs: Long): String {
        val read = lastStatusRead?.takeIf { it.startedAtEpochMs >= askedAtEpochMs - READ_CLOCK_SLACK_MS }
            ?: return rh.gs(R.string.combomode_refresh_busy)
        val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
        if (read.outcome != Outcome.DONE) {
            val reason = read.reason.orEmpty()
            val why = when {
                reason.contains("watch unreachable")                         -> rh.gs(R.string.combomode_refresh_no_watch)
                reason.startsWith("pump not reached")                        -> rh.gs(R.string.combomode_refresh_no_pump)
                reason.contains("busy") || reason.contains("bench is using") -> rh.gs(R.string.combomode_refresh_watch_busy)
                reason.contains("no answer from the watch")                  -> rh.gs(R.string.combomode_refresh_no_answer)
                else                                                         -> rh.gs(R.string.combomode_refresh_other)
            }
            return rh.gs(R.string.combomode_refresh_not_read, why, reason)
        }
        val lines = mutableListOf(rh.gs(R.string.combomode_refresh_read, clock.format(java.util.Date(read.finishedAtEpochMs)), (read.finishedAtEpochMs - read.startedAtEpochMs) / 1000))
        val found = bolusesLearnedSince(askedAtEpochMs)
        lines += if (found.isEmpty()) rh.gs(R.string.combomode_refresh_nothing_new)
        else rh.gs(
            R.string.combomode_refresh_found,
            found.joinToString("; ") { rh.gs(if (it.smb) R.string.combomode_refresh_bolus_smb else R.string.combomode_refresh_bolus, it.units, clock.format(java.util.Date(it.timestampEpochMs))) }
        )
        runCatching {
            val bolus = iobCobCalculator.get().calculateIobFromBolus().iob
            val basal = iobCobCalculator.get().calculateIobFromTempBasalsIncludingConvertedExtended().basaliob
            lines += rh.gs(R.string.combomode_refresh_iob, bolus + basal, bolus, basal)
        }
        return lines.joinToString("\n")
    }

    private fun rememberLearned(event: PumpEvent, amount: Double) = synchronized(learnedBoluses) {
        learnedBoluses.addLast(LearnedBolus(System.currentTimeMillis(), event.timestampEpochMs, amount, event.bolusKind == BolusKind.SMB))
        while (learnedBoluses.size > MAX_LEARNED_BOLUSES) learnedBoluses.removeFirst()
    }

    override fun onStart() {
        super.onStart()
        scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        watchOffAlarm.restoreVolumeIfLeft()
        link.eventHandler = ::handlePumpEvent
        link.keepListenerAlive()
        // Renewed well inside the lease's life so that a lost message changes nothing, while a
        // phone that stops running lets the lease lapse and the watch stand down by itself.
        leaseJob = scope.launch {
            while (isActive) {
                // What the watch answered last time is written down first, so that it is not asked for again.
                runCatching { writeDownGlucoseFill() }
                    .onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: glucose fill not written down: ${it.javaClass.simpleName}: ${it.message}") }
                val glucoseWanted = runCatching { glucoseHoles() }
                    .onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: glucose holes not looked for: ${it.javaClass.simpleName}: ${it.message}") }
                    .getOrDefault(emptyList())
                runCatching { link.renewLease(pumpSerial, LEASE_VALID_MS, snapshots.current(pumpSerial), watchBolusLimitTenths(), glucoseWanted) }
                    .onFailure { aapsLogger.debug(LTag.PUMP, "combowatch: lease renewal failed: ${it.message}") }
                runCatching { guardGlucoseRelay() }
                    .onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: glucose relay guard failed: ${it.javaClass.simpleName}: ${it.message}") }
                runCatching { guardWearLink() }
                    .onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: wear link guard failed: ${it.javaClass.simpleName}: ${it.message}") }
                runCatching { guardPumpSupplies() }
                    .onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: pump supplies guard failed: ${it.javaClass.simpleName}: ${it.message}") }
                runCatching { guardWatchOff() }
                    .onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: watch-off guard failed: ${it.javaClass.simpleName}: ${it.message}") }
                delay(LEASE_RENEW_INTERVAL_MS)
            }
        }
    }

    @Volatile private var lastRelayKickEpochMs = 0L

    @Volatile private var lastLinkResetEpochMs = 0L

    /**
     * The watch keeps talking but has not acknowledged our leases for a while: the Bluetooth link
     * is half-open (03.11.2026). The relay app on this phone restarts Bluetooth on request; the
     * owner is told. See [WearLinkGuard].
     */
    private fun guardWearLink() {
        val now = System.currentTimeMillis()
        val lastGlucose = persistenceLayer.getLastGlucoseValue()?.timestamp
        val verdict = WearLinkGuard.check(now, link.leasesUnanswered, link.lastContactEpochMs, lastGlucose, link.watchNodeSeen, lastLinkResetEpochMs)
        if (verdict !is WearLinkGuard.Verdict.Restart) return
        requestLinkReset(verdict.why)
    }

    /** From adb (debug builds): the same restart, whatever the guard thinks. */
    fun forceLinkReset(reason: String) = requestLinkReset(reason)

    private fun requestLinkReset(reason: String) {
        val now = System.currentTimeMillis()
        lastLinkResetEpochMs = now
        link.linkResetDone()
        link.note("связь с часами полуживая ($reason): перезапуск Bluetooth телефона")
        aapsLogger.warn(LTag.PUMP, "combowatch: wear link half-open ($reason); asking the relay app to restart Bluetooth")
        val intent = Intent(WearLinkGuard.RESET_ACTION).setPackage(WearLinkGuard.RELAY_PACKAGE).putExtra(WearLinkGuard.EXTRA_REASON, reason)
        runCatching {
            context.sendOrderedBroadcast(intent, null, object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val answer = when (resultCode) {
                        1    -> "restart started"
                        2    -> "refused: restarted too recently"
                        3    -> "refused: no Bluetooth adapter"
                        else -> "no answer (relay app missing, or the LINK_RESET permission not granted - reinstall AAPS after WearTester)"
                    }
                    aapsLogger.info(LTag.PUMP, "combowatch: bluetooth restart request: $answer")
                    // Turned away as too soon is not a restart: asked again in a few minutes, not in twenty.
                    if (resultCode == 2) lastLinkResetEpochMs = WearLinkGuard.lastRestartAfterRefusal(System.currentTimeMillis())
                    if (resultCode != 1) uiInteraction.addNotificationValidFor(
                        Notification.USER_MESSAGE,
                        if (resultCode == 2) "Связь с часами полуживая; Bluetooth перезапускался недавно, повторю через 3 мин. Быстрее — выключить и включить Bluetooth вручную"
                        else "Связь с часами полуживая, перезапуск Bluetooth не удался: выключите и включите Bluetooth вручную",
                        Notification.NORMAL, 30
                    )
                }
            }, null, 0, null, null)
        }.onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: could not ask for a Bluetooth restart: ${it.javaClass.simpleName}: ${it.message}") }
        uiInteraction.addNotificationValidFor(
            Notification.USER_MESSAGE, "Связь с часами полуживая ($reason): перезапускаю Bluetooth телефона", Notification.NORMAL, 30
        )
    }

    /**
     * The watch is in touch but no reading has come for a while: the relay app on this phone is
     * most likely stopped by the system (03.11.2026). Starting its exported service clears that.
     */
    private fun guardGlucoseRelay() {
        val now = System.currentTimeMillis()
        val lastGlucose = persistenceLayer.getLastGlucoseValue()?.timestamp
        if (!GlucoseRelayGuard.shouldKick(now, lastGlucose, link.lastContactEpochMs, lastRelayKickEpochMs)) return
        lastRelayKickEpochMs = now
        val age = lastGlucose?.let { (now - it) / 60_000 }
        val started = runCatching {
            context.startService(Intent().setClassName(GlucoseRelayGuard.RELAY_PACKAGE, GlucoseRelayGuard.RELAY_SERVICE)) != null
        }.onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: could not start the glucose relay: ${it.javaClass.simpleName}: ${it.message}") }.getOrDefault(false)
        // The watch answers the phone but neither reads the sensor nor reaches the pump: it is off the
        // body (on its charger, 12.11.2026 09:08–09:33), and nothing is regulated meanwhile. Saying
        // «приёмник перезапущен» there named the wrong cause twice in ten minutes.
        val watchAwayFromBody = link.lastHeartbeat?.let { now - it.atEpochMs < 5 * 60_000L && !it.pumpReachable } == true
        aapsLogger.info(
            LTag.PUMP,
            "combowatch: no glucose for ${age ?: "?"} min while the watch is in touch; relay ${if (started) "started" else "not started"}" +
                if (watchAwayFromBody) "; the watch does not reach the pump either - it is away from the body" else ""
        )
        uiInteraction.addNotificationValidFor(
            Notification.USER_MESSAGE,
            when {
                watchAwayFromBody -> "Часы не на теле ${age ?: "?"} мин (зарядка?): нет показаний и помпа часам не отвечает — регулирование стоит"
                started           -> "Показаний с часов нет ${age ?: "?"} мин: приёмник глюкозы перезапущен"
                else              -> "Показаний с часов нет ${age ?: "?"} мин, приёмник не запустился: откройте WearTester"
            },
            Notification.NORMAL, 30
        )
    }

    // ---- sensor readings this phone never got, asked back from the watch --------------------------

    /** Finds the holes in this phone's record of the sensor and writes down what the watch has for them. */
    private val glucoseFillKeeper by lazy { GlucoseFillKeeper(persistenceLayer, aapsLogger, link::note) { glucoseFillOn() } }

    private fun glucoseHoles(): List<GlucoseFill.Span> =
        glucoseFillKeeper.holes(System.currentTimeMillis(), link.lastHeartbeat?.capabilities?.contains(GlucoseFill.CAPABILITY) == true, link.glucoseFill)

    private fun writeDownGlucoseFill() {
        val answer = link.glucoseFill ?: return
        if (glucoseFillKeeper.writeDown(answer, System.currentTimeMillis())) link.glucoseFillDone(answer)
    }

    private fun glucoseFillOn(): Boolean = pumpAlertPrefs.getBoolean(GLUCOSE_FILL_ON, true)

    /** From adb (debug builds): the switch for [GlucoseFill] on this phone, and where it stands. */
    fun glucoseFillSwitch(on: Boolean?): String {
        on?.let { pumpAlertPrefs.edit().putBoolean(GLUCOSE_FILL_ON, it).apply() }
        return "on=${glucoseFillOn()} watchAnswers=${link.lastHeartbeat?.capabilities?.contains(GlucoseFill.CAPABILITY) == true} " +
            "answered=${glucoseFillKeeper.answered} waiting=${link.glucoseFill?.readings?.size ?: "none"}"
    }

    // ---- what the pump says about itself: battery, cartridge, error screens ----------------------

    private val pumpAlertPrefs by lazy { context.getSharedPreferences(PUMP_ALERT_PREFS, Context.MODE_PRIVATE) }

    @Volatile private var pumpScreenTold: PumpAlerts.Screen? = null
    @Volatile private var pumpScreenToldAtEpochMs = 0L

    /**
     * The pump's battery and cartridge, as the watch last read them: the owner is told when one runs low and
     * reminded by day. Until 29.11.2026 a low battery was "25 %" on the pump's tab and nothing else - for two
     * days, until the pump stopped with it at night. See [PumpAlerts].
     *
     * @param pumpWarned what the pump itself has just warned of (the driver on the watch confirms those screens)
     */
    @Synchronized
    private fun guardPumpSupplies(pumpWarned: Set<PumpAlerts.Supply> = emptySet()) {
        val pump = snapshot
        if (pump == null && pumpWarned.isEmpty()) return
        val told = runCatching { PumpAlerts.Told.fromJson(JSONObject(pumpAlertPrefs.getString(PUMP_ALERT_TOLD, null) ?: "{}")) }.getOrDefault(PumpAlerts.Told())
        val step = PumpAlerts.supplies(System.currentTimeMillis(), java.util.TimeZone.getDefault(), pump?.batteryState, pump?.reservoirUnits, told, pumpWarned)
        step.cleared.forEach {
            uiInteraction.dismissNotification(pumpNoticeId(it))
            link.note(if (it == PumpAlerts.Supply.BATTERY) "батарейка помпы заменена" else "картридж помпы заменён")
        }
        step.notices.forEach { (supply, notice) -> tellAboutPump(pumpNoticeId(supply), notice) }
        if (step.told != told) pumpAlertPrefs.edit().putString(PUMP_ALERT_TOLD, step.told.toJson().toString()).apply()
    }

    private fun pumpNoticeId(supply: PumpAlerts.Supply) = if (supply == PumpAlerts.Supply.BATTERY) PUMP_BATTERY_NOTICE else PUMP_RESERVOIR_NOTICE

    /**
     * The pump's own warning (W1 cartridge, W2 battery), which the driver on the watch has confirmed for the
     * owner. One that reaches the phone long after it was shown - the watch was out of touch - is history: what
     * the pump reads now is what counts.
     */
    private fun pumpWarnedOf(supply: PumpAlerts.Supply, event: PumpEvent) {
        if (System.currentTimeMillis() - event.timestampEpochMs > PUMP_WARNING_FRESH_MS) return
        guardPumpSupplies(setOf(supply))
    }

    /**
     * A command came back: did it fail on a screen of the pump - an error that stopped it, or a warning the
     * driver cannot put away? E2 on 28.11.2026 arrived as "pump not reached: AlertScreenException: RT alert
     * screen appeared with content: Error(code=2, state=ERROR_TEXT)" and that was all the phone made of it.
     * Said in the owner's words; an error as an alarm, at any hour. A command the pump carries out takes the
     * alarm away.
     */
    private fun tellAboutPumpScreen(result: ComboResult) {
        val now = System.currentTimeMillis()
        val screen = if (result.outcome == Outcome.DONE) null else PumpAlerts.screenIn(result.reason)
        if (screen == null) {
            if (result.outcome == Outcome.DONE && pumpScreenTold != null) {
                pumpScreenTold = null
                uiInteraction.dismissNotification(Notification.COMBO_PUMP_ALARM)
                link.note("помпа снова выполняет команды")
            }
            return
        }
        // The same screen again: the alarm of the first time is still on the list, or the owner has put it away
        // and is at the pump. Said anew only after a while.
        val again = screen == pumpScreenTold
        if (again && now - pumpScreenToldAtEpochMs < PumpAlerts.repeatAfterMs(screen)) return
        pumpScreenTold = screen
        pumpScreenToldAtEpochMs = now
        val notice = PumpAlerts.notice(screen)
        // An alarm that is still sounding is left to sound - it grows louder with time, and starting it over would
        // make it quiet again. Only one the owner has put away starts anew.
        tellAboutPump(Notification.COMBO_PUMP_ALARM, notice, replace = !(again && notice.urgent))
    }

    /**
     * @param replace take what stands on the list under this id away first. The list does nothing with a notice
     *   whose id it already holds but move its time - no sound, no new text - so a reminder, or an alarm that
     *   takes the place of a milder notice, has to clear the place for itself.
     */
    private fun tellAboutPump(id: Int, notice: PumpAlerts.Notice, rehearsal: Boolean = false, replace: Boolean = true) {
        val text = if (rehearsal) "ПРОВЕРКА. ${notice.full}" else notice.full
        link.note(text)
        aapsLogger.warn(LTag.PUMP, "combowatch: pump alert: $text")
        scope.launch {
            if (replace) {
                uiInteraction.dismissNotification(id)
                // The two reach the list by separate routes: without a pause the new one could be taken away instead.
                delay(NOTICE_REPLACE_PAUSE_MS)
            }
            if (notice.urgent) uiInteraction.addNotificationWithSound(id, text, Notification.URGENT, app.aaps.core.ui.R.raw.alarm)
            else uiInteraction.addNotificationValidFor(id, text, Notification.NORMAL, SUPPLY_NOTICE_VALID_MINUTES)
        }
    }

    /**
     * From adb (debug builds): a notice about the pump, shown the way the real one is and marked as a rehearsal.
     * Nothing is remembered and nothing about the pump is asked or changed. See the debug receiver.
     */
    fun rehearsePumpAlert(what: String): String {
        if (what == "CLEAR") {
            listOf(Notification.COMBO_PUMP_ALARM, PUMP_BATTERY_NOTICE, PUMP_RESERVOIR_NOTICE).forEach { uiInteraction.dismissNotification(it) }
            return "cleared"
        }
        val (id, notice) = when (what) {
            "BATTERY_LOW"   -> PUMP_BATTERY_NOTICE to PumpAlerts.batteryLow()
            "BATTERY_EMPTY" -> PUMP_BATTERY_NOTICE to PumpAlerts.batteryEmpty()
            "RESERVOIR"     -> PUMP_RESERVOIR_NOTICE to PumpAlerts.reservoirLow(18)
            else            -> Notification.COMBO_PUMP_ALARM to PumpAlerts.notice(
                Regex("^([EW])(\\d+)$").find(what)?.let { PumpAlerts.Screen(it.groupValues[1] == "E", it.groupValues[2].toInt()) } ?: return "unknown: $what"
            )
        }
        tellAboutPump(id, notice, rehearsal = true)
        return notice.full
    }

    // ---- the watch switched off at night ------------------------------------------------------

    /**
     * The watch fell silent with almost no charge left: it has switched its programs off (13.12.2026, at 10 per
     * cent, for a whole night), and nothing reads the sensor or minds the pump. At night the owner is woken; see
     * [WatchOffAtNight] for the rule and [WatchOffAlarm] for the sound. What the watch last said of itself is
     * written down, so that a restart of this app in the middle of the night forgets nothing.
     */
    @Synchronized
    private fun guardWatchOff() {
        val now = System.currentTimeMillis()
        val before = watchOffSeen()
        val heardAt = link.lastContactEpochMs
        val seen = if (heardAt > 0L) WatchOffAtNight.seen(before, heardAt, link.lastHeartbeat?.watchBatteryPercent) else before
        val told = watchOffTold()
        val step = WatchOffAtNight.step(now, java.util.TimeZone.getDefault(), seen, told)
        if (step.back) {
            watchOffAlarm.stop("the watch is heard again")
            uiInteraction.dismissNotification(WATCH_OFF_NOTICE)
            link.note("часы снова на связи")
            aapsLogger.info(LTag.PUMP, "combowatch: watch off at night: the watch is heard again")
        }
        step.alarm?.let { tellWatchOff(it) }
        val edit = pumpAlertPrefs.edit()
        if (seen != null && seen != before) edit.putString(WATCH_OFF_SEEN, seen.toJson().toString())
        if (step.told != told) edit.putString(WATCH_OFF_TOLD, step.told.toJson().toString())
        edit.apply()
    }

    private fun watchOffSeen(): WatchOffAtNight.Seen? =
        runCatching { pumpAlertPrefs.getString(WATCH_OFF_SEEN, null)?.let { WatchOffAtNight.Seen.fromJson(JSONObject(it)) } }.getOrNull()

    private fun watchOffTold(): WatchOffAtNight.Told =
        runCatching { WatchOffAtNight.Told.fromJson(JSONObject(pumpAlertPrefs.getString(WATCH_OFF_TOLD, null) ?: "{}")) }.getOrDefault(WatchOffAtNight.Told())

    private fun tellWatchOff(notice: PumpAlerts.Notice, rehearsal: Boolean = false, ringMs: Long = WatchOffAlarm.RING_MS) {
        val text = if (rehearsal) "ПРОВЕРКА. ${notice.full}" else notice.full
        link.note(text)
        aapsLogger.warn(LTag.PUMP, "combowatch: watch off at night: $text")
        scope.launch {
            // The list does nothing with a notice whose id it already holds: the place is cleared first.
            uiInteraction.dismissNotification(WATCH_OFF_NOTICE)
            delay(NOTICE_REPLACE_PAUSE_MS)
            // Without the list's own sound - that one goes through the media volume. The alarm is [WatchOffAlarm]'s.
            uiInteraction.addNotification(WATCH_OFF_NOTICE, text, Notification.URGENT)
            watchOffAlarm.start(WATCH_OFF_NOTICE, ringMs)
        }
    }

    /**
     * From adb (debug builds): `STATE` says what the rule knows and would do now; `CLEAR` stops the sound and takes
     * the notice away; anything else shows the alarm the way the real one is, marked «ПРОВЕРКА», sounding for
     * [seconds]. Nothing is remembered.
     */
    fun rehearseWatchOff(what: String, seconds: Int): String {
        val now = System.currentTimeMillis()
        val seen = watchOffSeen()
        return when (what) {
            "STATE" -> "seen=$seen told=${watchOffTold()} silentMin=${seen?.let { (now - it.heardAtEpochMs) / 60_000L }} " +
                "night=${WatchOffAtNight.isNight(now, java.util.TimeZone.getDefault())} switchedOff=${WatchOffAtNight.switchedOff(now, seen)} sounding=${watchOffAlarm.sounding}"
            "CLEAR" -> {
                watchOffAlarm.stop("cleared from adb")
                uiInteraction.dismissNotification(WATCH_OFF_NOTICE)
                "cleared"
            }
            else    -> WatchOffAtNight.notice(seen?.percent ?: 11, 12).also { tellWatchOff(it, rehearsal = true, ringMs = seconds.coerceIn(2, 120) * 1000L) }.full
        }
    }

    override fun onStop() {
        watchOffAlarm.stop("the driver was stopped")
        leaseJob = null
        link.eventHandler = null
        // Tell a watch that is in contact to stand down now rather than at lease expiry. If the
        // message does not get through, the lapsing lease does the same thing a little later.
        runCatching { runBlocking { link.revokeLease(pumpSerial) } }
        link.releaseListener()
        scope.cancel()
        super.onStop()
    }

    // ---- state, as far as the phone can know it -------------------------------------------------

    override fun isInitialized(): Boolean = snapshot != null

    // The link to the pump belongs to the watch; there is nothing for the phone to open or wait
    // for, and a command sent while the watch is away is answered as such.
    override fun isConnected(): Boolean = true
    override fun isConnecting(): Boolean = false
    override fun isHandshakeInProgress(): Boolean = false
    override fun isBusy(): Boolean = false
    override fun isSuspended(): Boolean = false
    override fun connect(reason: String) = Unit
    override fun disconnect(reason: String) = Unit
    override fun stopConnecting() = Unit
    override fun waitForDisconnectionInSeconds(): Int = 0

    override val lastDataTime: Long get() = link.lastContactEpochMs
    override val reservoirLevel: Double get() = snapshot?.reservoirUnits?.toDouble() ?: 0.0
    override val batteryLevel: Int?
        get() = when (snapshot?.batteryState) {
            "NO_BATTERY"   -> 5
            "LOW_BATTERY"  -> 25
            "FULL_BATTERY" -> 100
            else           -> null
        }
    override val lastBolusTime: Long? get() = lastBolus?.first
    override val lastBolusAmount: Double? get() = lastBolus?.second

    /** The profile AAPS last asked about in [isThisProfileSet]; it asks every five minutes, just before it compares basal rates. */
    @Volatile private var profileLastCompared: Profile? = null

    /**
     * What the pump delivers as 100 % right now, from the profile the watch read off the pump.
     *
     * Where the pump holds the active profile as closely as a Combo can (1.23 U/h is kept as 1.25), the
     * profile's own figure is given. AAPS compares this rate with the profile every five minutes and
     * reads the pump again when they are more than 0.01 U/h apart; with the pump's rounded figure that
     * was every five minutes of thirteen hours of this owner's day - some 150 status sessions of 21 s
     * (12.11.2026), each holding the pump just when a bolus might be waiting, and wearing both batteries.
     */
    override val baseBasalRate: Double
        get() {
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val onPump = snapshot?.basalProfileFactors?.getOrNull(hour) ?: return 0.0
            val asked = runCatching { profileLastCompared?.getBasalTimeFromMidnight(hour * 60 * 60) }.getOrNull()
            return baseRate(onPump, asked)
        }

    /**
     * The watch connects to the pump and reads it: what it shows, and what its history added since
     * anybody last looked - a bolus given with the pump's own buttons arrives here as a pump event
     * and is in the records before this returns. This is what «Обновить с помпы» asks for.
     */
    override fun getPumpStatus(reason: String) {
        val startedAt = System.currentTimeMillis()
        val result = dispatch(CommandKind.STATUS)
        val read = StatusRead(startedAt, System.currentTimeMillis(), result.outcome, result.reason)
        lastStatusRead = read
        aapsLogger.info(
            LTag.PUMP,
            "combowatch: pump read ($reason): ${read.outcome}${read.reason?.let { " ($it)" } ?: ""} in ${(read.finishedAtEpochMs - startedAt) / 1000} s; " +
                "boluses new to the records: ${bolusesLearnedSince(startedAt).joinToString { "${it.units} U" }.ifEmpty { "none" }}"
        )
        adoptWatchPumpIfNoneRegistered()
        // Raises the notice about a different pump on the watch as soon as it is known.
        whyNotThisPump()
    }

    // ---- temporary basal ---------------------------------------------------------------------

    override fun setTempBasalPercent(
        percent: Int, durationInMinutes: Int, profile: Profile, enforceNew: Boolean, tbrType: PumpSync.TemporaryBasalType
    ): PumpEnactResult {
        val enact = pumpEnactResultProvider.get().also { it.isPercent = true }
        val rounded = ((percent + 5) / 10) * 10
        val limited = min(rounded, _pumpDescription.maxTempPercent)
        val kind = when (tbrType) {
            PumpSync.TemporaryBasalType.NORMAL                -> TbrKind.NORMAL
            PumpSync.TemporaryBasalType.EMULATED_PUMP_SUSPEND -> TbrKind.EMULATED_STOP
            PumpSync.TemporaryBasalType.SUPERBOLUS            -> TbrKind.SUPERBOLUS
            PumpSync.TemporaryBasalType.PUMP_SUSPEND          ->
                return enact.also { it.success = false; it.enacted = false; it.comment = rh.gs(app.aaps.core.ui.R.string.error) }
        }
        // Asking for 100 % is how AAPS ends a temporary basal; the driver has its own way of
        // doing that, and the watch must take the same path the direct driver would.
        val result =
            if (limited == 100) dispatch(CommandKind.CANCEL_TBR, force100Percent = false)
            else dispatch(CommandKind.SET_TBR, percentage = limited, durationMinutes = durationInMinutes, tbrKind = kind)
        return tbrResult(result, enact)
    }

    override fun setTempBasalAbsolute(
        absoluteRate: Double, durationInMinutes: Int, profile: Profile, enforceNew: Boolean, tbrType: PumpSync.TemporaryBasalType
    ): PumpEnactResult {
        val base = baseBasalRate
        if (base == 0.0)
            return pumpEnactResultProvider.get().also {
                it.success = false; it.enacted = false
                it.comment = rh.gs(R.string.combowatch_cannot_set_absolute_tbr_if_basal_zero)
            }
        // The Combo only takes percentages, in steps of ten.
        val percent = (absoluteRate / base * 10).roundToInt() * 10
        return setTempBasalPercent(percent, durationInMinutes, profile, enforceNew, tbrType).also { it.isPercent = false }
    }

    override fun cancelTempBasal(enforceNew: Boolean): PumpEnactResult {
        val enact = pumpEnactResultProvider.get().also { it.isPercent = true; it.isTempCancel = enforceNew }
        return tbrResult(dispatch(CommandKind.CANCEL_TBR, force100Percent = enforceNew), enact)
    }

    private fun tbrResult(result: ComboResult, enact: PumpEnactResult): PumpEnactResult {
        when (result.outcome) {
            Outcome.DONE    -> {
                enact.success = true
                // The driver deliberately leaves a short 90-110 % TBR running instead of
                // cancelling; that is a success in which nothing was enacted.
                enact.enacted = result.tbrOutcome != "LETTING_EMULATED_100_TBR_FINISH" && result.tbrOutcome != "IGNORED_REDUNDANT_100_TBR"
                enact.percent = result.tbrPercentage ?: 100
                enact.duration = result.tbrDurationMinutes ?: 0
                enact.comment = result.tbrOutcome ?: ""
            }

            Outcome.REFUSED,
            Outcome.FAILED  -> {
                enact.success = false
                enact.enacted = false
                enact.comment = result.reason ?: result.outcome.name
            }

            // Reported as not enacted. AAPS then keeps believing what its records say, and the
            // records are corrected from the pump's own events once the watch has read it back.
            Outcome.UNKNOWN -> {
                enact.success = false
                enact.enacted = false
                enact.comment = rh.gs(R.string.combowatch_outcome_unknown)
            }
        }
        if (result.outcome != Outcome.DONE)
            aapsLogger.warn(LTag.PUMP, "combowatch: TBR ${result.outcome} ${result.reason ?: ""}")
        return enact
    }

    // ---- bolus -------------------------------------------------------------------------------

    override fun deliverTreatment(detailedBolusInfo: DetailedBolusInfo): PumpEnactResult {
        require(detailedBolusInfo.carbs == 0.0) { detailedBolusInfo.toString() }
        require(detailedBolusInfo.insulin > 0) { detailedBolusInfo.toString() }

        detailedBolusInfo.insulin = constraintChecker
            .applyBolusConstraints(ConstraintObject(detailedBolusInfo.insulin, aapsLogger))
            .value()

        val requestedTenths = (detailedBolusInfo.insulin * 10.0).toInt()
        val kind = when (detailedBolusInfo.bolusType) {
            BS.Type.NORMAL  -> BolusKind.NORMAL
            BS.Type.SMB     -> BolusKind.SMB
            BS.Type.PRIMING -> BolusKind.PRIMING
        }
        val enact = pumpEnactResultProvider.get()
        if (requestedTenths < 1)
            return enact.also { it.success = false; it.enacted = false; it.bolusDelivered = 0.0 }

        // A bolus that arrives late is a dosing error, so it is given less time than a TBR before
        // the watch must drop it instead of delivering it.
        val result = dispatch(
            CommandKind.DELIVER_BOLUS, bolusTenthsIU = requestedTenths, bolusKind = kind,
            validForMs = BOLUS_VALID_MS
        )
        val delivered = result.bolus
        if (delivered != null) {
            detailedBolusInfo.bolusTimestamp = delivered.timestampEpochMs
            lastBolus = delivered.timestampEpochMs to delivered.tenthsIU / 10.0
        }
        when (result.outcome) {
            Outcome.DONE    -> {
                enact.success = true
                enact.enacted = (delivered?.tenthsIU ?: 0) > 0
                enact.bolusDelivered = (delivered?.tenthsIU ?: 0) / 10.0
                enact.comment = rh.gs(R.string.combowatch_bolus_delivered, enact.bolusDelivered)
            }

            Outcome.FAILED  -> {
                enact.success = false
                enact.enacted = (delivered?.tenthsIU ?: 0) > 0
                enact.bolusDelivered = (delivered?.tenthsIU ?: 0) / 10.0
                enact.comment =
                    if (enact.enacted) rh.gs(R.string.combowatch_bolus_partial, enact.bolusDelivered, requestedTenths / 10.0)
                    else result.reason ?: result.outcome.name
            }

            Outcome.REFUSED -> {
                enact.success = false
                enact.enacted = false
                enact.bolusDelivered = 0.0
                enact.comment = result.reason ?: result.outcome.name
            }

            // Never treated as "not delivered, try again". The watch settles it from the pump's
            // history, and the bolus - if there was one - reaches the records as a pump event.
            Outcome.UNKNOWN -> {
                enact.success = false
                enact.enacted = false
                enact.bolusDelivered = 0.0
                enact.comment = rh.gs(R.string.combowatch_bolus_outcome_unknown, requestedTenths / 10.0)
            }
        }
        aapsLogger.debug(LTag.PUMP, "combowatch: bolus ${result.outcome} delivered=${enact.bolusDelivered} ${result.reason ?: ""}")
        return enact
    }

    // Once the watch has started a bolus it runs to its end; there is no channel to interrupt it.
    // 30.10.2026: a Stop button that did nothing made the owner believe the bolus had been stopped
    // and give it again by hand on the pump, so the dialog is told not to offer one.
    override fun stopBolusDelivering() = Unit
    override fun canStopBolusDelivering(): Boolean = false

    // ---- not carried by this driver ------------------------------------------------------------

    override fun setExtendedBolus(insulin: Double, durationInMinutes: Int): PumpEnactResult = refuse()
    override fun cancelExtendedBolus(): PumpEnactResult = refuse()
    override fun loadTDDs(): PumpEnactResult = refuse()

    /**
     * The profile's 24 hourly rates, as the pump holds them, are handed to the watch, which walks the pump's 24
     * screens and then reads all of them back; the answer is what that reading shows. The pump stores a new
     * profile only at the last, confirming press, so a walk that breaks off leaves the old one.
     *
     * Until 16.11.2026 this was refused and left to the direct driver: the watch's link was then too slow for a
     * walk of this length. It has since carried hundreds of temporary basals a day through the same screens. A
     * watch whose build does not know the command is not asked.
     */
    override fun setNewBasalProfile(profile: Profile): PumpEnactResult {
        val enact = pumpEnactResultProvider.get()
        val factors = basalFactors(profile)
        // A profile whose basal the pump already holds - only its target or its carb ratio changed - asks nothing
        // of the pump: AAPS is told "set, nothing written", which is what it expects of a driver in that case.
        // (16.11.2026: such a change cost a session of a minute and a half reading the pump's 24 hours over.)
        if (snapshot?.basalProfileFactors == factors) {
            aapsLogger.info(LTag.PUMP, "combowatch: the pump already holds this basal profile; nothing is written")
            profileLastCompared = profile
            return enact.also { it.success = true; it.enacted = false }
        }
        if (link.lastHeartbeat?.capabilities?.contains(ComboWatchProtocol.CAN_SET_BASAL_PROFILE) != true)
            return enact.also {
                it.success = false; it.enacted = false
                it.comment = rh.gs(R.string.combowatch_profile_needs_newer_watch)
            }
        aapsLogger.info(LTag.PUMP, "combowatch: basal profile asked of the pump: ${factors.joinToString(",")} (${factors.sum() / 1000.0} U a day)")
        val result = dispatch(CommandKind.SET_BASAL_PROFILE, basalProfileFactors = factors)
        aapsLogger.info(
            LTag.PUMP,
            "combowatch: basal profile ${result.outcome} ${result.reason ?: ""}; the pump holds ${result.snapshot?.basalProfileFactors?.joinToString(",") ?: "?"}"
        )
        when (result.outcome) {
            Outcome.DONE -> {
                enact.success = true
                enact.enacted = true
                profileLastCompared = profile
            }

            else         -> {
                enact.success = false
                enact.enacted = false
                enact.comment = when (result.outcome) {
                    Outcome.UNKNOWN -> rh.gs(R.string.combowatch_profile_unknown, result.reason ?: "")
                    else            -> rh.gs(R.string.combowatch_profile_not_set, result.reason ?: result.outcome.name)
                }
            }
        }
        return enact
    }

    /** The profile's rate in each hour from midnight, rounded the way the pump holds rates, in 0.001 U/h. */
    internal fun basalFactors(profile: Profile): List<Int> =
        (0 until 24).map { hour -> comboBasalFactor((profile.getBasalTimeFromMidnight(hour * 60 * 60) * 1000.0).roundToInt()) }

    /**
     * Compared against the profile the watch read off the pump, because every TBR percentage is
     * relative to what the pump itself delivers as 100 %. Until the watch has reported one there
     * is nothing to compare with, and AAPS is not sent into a profile write it cannot perform.
     */
    override fun isThisProfileSet(profile: Profile): Boolean {
        profileLastCompared = profile
        val onPump = snapshot?.basalProfileFactors ?: return true
        return basalFactors(profile) == onPump
    }

    // ---- identity ----------------------------------------------------------------------------

    override fun manufacturer(): ManufacturerType = ManufacturerType.Roche
    override fun model(): PumpType = PumpType.ACCU_CHEK_COMBO
    override fun serialNumber(): String = pumpSerial
    override val pumpDescription: PumpDescription get() = _pumpDescription
    override val isFakingTempsByExtendedBoluses: Boolean = false
    override fun canHandleDST(): Boolean = true

    override fun updateExtendedJsonStatus(extendedStatus: JSONObject) {
        val heartbeat = link.lastHeartbeat ?: return
        extendedStatus.put("ComboWatchLeaseLive", heartbeat.leaseLive)
        extendedStatus.put("ComboWatchPumpReachable", heartbeat.pumpReachable)
        heartbeat.watchBatteryPercent?.let { extendedStatus.put("ComboWatchBattery", it) }
    }

    /** Shown wherever AAPS shows a pump's own status, so the active mode is visible at a glance. */
    override fun pumpSpecificShortStatus(veryShort: Boolean): String {
        val heartbeat = link.lastHeartbeat ?: return rh.gs(R.string.combowatch_watch_unreachable)
        if (System.currentTimeMillis() - link.lastContactEpochMs > WATCH_STALE_MS) return rh.gs(R.string.combowatch_watch_unreachable)
        if (link.watchPumpKnown && link.watchPump == null) return rh.gs(R.string.combowatch_no_pump_on_watch)
        otherPumpOnWatch?.let { return rh.gs(R.string.combowatch_other_pump_short, it) }
        if (heartbeat.awaitingReconciliation) return rh.gs(R.string.combowatch_awaiting_reconciliation)
        val tbr = heartbeat.snapshot
            ?.takeIf { it.tbrRunning }
            ?.let { " TBR ${it.tbrPercentage}% ${it.tbrRemainingMinutes}мин" }
            ?: ""
        val battery = heartbeat.watchBatteryPercent?.let { " ⌚$it%" } ?: ""
        return "через часы$tbr$battery"
    }

    // ---- what the watch saw on the pump ------------------------------------------------------

    /**
     * The same mapping the direct driver applies to its own events. Every record is keyed on an
     * id from the pump, so an event that arrives twice changes nothing.
     */
    internal fun handlePumpEvent(event: PumpEvent) {
        aapsLogger.debug(LTag.PUMP, "combowatch: pump event $event")
        // Until it is known which pump this phone is bound to, nothing can be filed. Throwing
        // leaves the event unacknowledged, so the watch keeps it and sends it again.
        val bound = checkNotNull(boundPump) { "pump event ${event.seq} arrived before the watch said which pump it holds" }
        // A record is filed only under the pump it was observed on, and only when that is the
        // bound pump. Handing AAPS a record of any other pump would be worse than useless: with
        // no pump registered yet it would register that one, and every record of the right pump
        // would then be turned away. Such an event is passed over, and the owner is told.
        if (event.pumpSerial != bound) {
            reportEventOfOtherPump(event)
            return
        }
        val serial: String = bound
        describe(event)?.let { link.note(it) }
        when (event.type) {
            PumpEvent.Type.BOLUS_INFUSED        -> {
                val amount = checkNotNull(event.bolusTenthsIU) / 10.0
                val type = when (event.bolusKind) {
                    BolusKind.SMB     -> BS.Type.SMB
                    BolusKind.PRIMING -> BS.Type.PRIMING
                    else              -> BS.Type.NORMAL
                }
                val bolusId = checkNotNull(event.bolusId)
                var isNew = pumpSync.syncBolusWithPumpId(event.timestampEpochMs, amount, type, bolusId, PumpType.ACCU_CHEK_COMBO, serial)
                if (!isNew && historyOfAKnownPump(serial, event.timestampEpochMs)) {
                    isNew = persistenceLayer.syncPumpBolus(
                        BS(timestamp = event.timestampEpochMs, amount = amount, type = type, ids = IDs(pumpId = bolusId, pumpType = PumpType.ACCU_CHEK_COMBO, pumpSerial = serial)),
                        type
                    ).blockingGet().inserted.isNotEmpty()
                    aapsLogger.info(LTag.PUMP, "combowatch: bolus $bolusId of $amount U, from before AAPS registered $serial anew, filed all the same")
                }
                // New to the records: what the owner's «Обновить с помпы» reports back.
                if (isNew) rememberLearned(event, amount)
                lastBolus = event.timestampEpochMs to amount
            }

            PumpEvent.Type.TBR_STARTED          -> {
                val rate = checkNotNull(event.tbrPercentage).toDouble()
                val duration = checkNotNull(event.tbrDurationMinutes).toLong() * 60 * 1000
                val type = when (event.tbrType) {
                    "superbolus"        -> PumpSync.TemporaryBasalType.SUPERBOLUS
                    "emulatedComboStop" -> PumpSync.TemporaryBasalType.EMULATED_PUMP_SUSPEND
                    "comboStopped"      -> PumpSync.TemporaryBasalType.PUMP_SUSPEND
                    else                -> PumpSync.TemporaryBasalType.NORMAL
                }
                val filed = pumpSync.syncTemporaryBasalWithPumpId(
                    timestamp = event.timestampEpochMs, rate = rate, duration = duration, isAbsolute = false, type = type,
                    pumpId = event.timestampEpochMs, pumpType = PumpType.ACCU_CHEK_COMBO, pumpSerial = serial
                )
                if (!filed && historyOfAKnownPump(serial, event.timestampEpochMs)) {
                    persistenceLayer.syncPumpTemporaryBasal(
                        TB(
                            timestamp = event.timestampEpochMs, rate = rate, duration = duration, type = type.toDbType(), isAbsolute = false,
                            ids = IDs(pumpId = event.timestampEpochMs, pumpType = PumpType.ACCU_CHEK_COMBO, pumpSerial = serial)
                        ),
                        type.toDbType()
                    ).blockingGet()
                    aapsLogger.info(LTag.PUMP, "combowatch: TBR ${rate.toInt()} % from before AAPS registered $serial anew, filed all the same")
                }
                tbrOrder.started(event.seq, event.timestampEpochMs)
            }

            // An end is filed by its time alone. A copy of one that arrives after the basal it was about has been
            // replaced would end the replacement instead, twenty seconds into it, while the pump runs it on.
            PumpEvent.Type.TBR_ENDED            ->
                if (tbrOrder.endIsOfAReplacedBasal(event.seq, event.timestampEpochMs))
                    aapsLogger.info(LTag.PUMP, "combowatch: TBR end ${event.seq} is of a basal already replaced; the one running now is left as it is")
                else {
                    val filed = pumpSync.syncStopTemporaryBasalWithPumpId(
                        timestamp = event.timestampEpochMs, endPumpId = event.timestampEpochMs, pumpType = PumpType.ACCU_CHEK_COMBO, pumpSerial = serial
                    )
                    if (!filed && historyOfAKnownPump(serial, event.timestampEpochMs))
                        persistenceLayer.syncPumpCancelTemporaryBasalIfAny(event.timestampEpochMs, event.timestampEpochMs, PumpType.ACCU_CHEK_COMBO, serial).blockingGet()
                }

            PumpEvent.Type.UNKNOWN_TBR_DETECTED -> uiInteraction.addNotification(
                Notification.COMBO_UNKNOWN_TBR,
                text = rh.gs(R.string.combowatch_unknown_tbr_detected, event.tbrPercentage ?: 0, event.tbrDurationMinutes ?: 0),
                level = Notification.URGENT
            )

            PumpEvent.Type.BATTERY_LOW          -> pumpWarnedOf(PumpAlerts.Supply.BATTERY, event)

            PumpEvent.Type.RESERVOIR_LOW        -> pumpWarnedOf(PumpAlerts.Supply.RESERVOIR, event)

            // What the watch decided by itself while the phone was away, kept with the treatments
            // so that the stops it made can be read next to the glucose curve.
            PumpEvent.Type.WATCH_NOTE           -> event.note?.let { note ->
                markMealCoveredOnTheWatch(note, event.timestampEpochMs)
                val filed = pumpSync.insertTherapyEventIfNewWithTimestamp(
                    timestamp = event.timestampEpochMs,
                    type = TE.Type.NOTE,
                    note = note,
                    pumpType = PumpType.ACCU_CHEK_COMBO,
                    pumpSerial = serial
                )
                if (!filed && historyOfAKnownPump(serial, event.timestampEpochMs))
                    persistenceLayer.insertPumpTherapyEventIfNewByTimestamp(
                        therapyEvent = TE(
                            timestamp = event.timestampEpochMs, type = TE.Type.NOTE, duration = 0, note = note, glucoseUnit = GlucoseUnit.MGDL,
                            ids = IDs(pumpType = PumpType.ACCU_CHEK_COMBO, pumpSerial = serial)
                        ),
                        timestamp = event.timestampEpochMs, action = Action.CAREPORTAL, source = Sources.Pump, note = note,
                        listValues = listOf(ValueWithUnit.Timestamp(event.timestampEpochMs), ValueWithUnit.TEType(TE.Type.NOTE))
                    ).blockingGet()
            }

            // Carbohydrates the owner entered on the watch. Not pump history, so not gated by the
            // pump's registration; keyed on their time, so a copy that arrives twice is filed once.
            PumpEvent.Type.CARBS                -> event.carbsGrams?.takeIf { it > 0 }?.let { grams ->
                persistenceLayer.insertPumpCarbsIfNewByTimestamp(
                    CA(
                        timestamp = event.timestampEpochMs, duration = 0, amount = grams.toDouble(),
                        notes = event.note?.let { rh.gs(R.string.combowatch_carbs_from_watch, it) },
                        ids = IDs(pumpType = PumpType.ACCU_CHEK_COMBO, pumpSerial = serial)
                    )
                ).blockingGet()
                aapsLogger.info(LTag.PUMP, "combowatch: $grams g of carbohydrates entered on the watch filed")
            }

            // A walk or a sport session entered on the watch. Filed as the phone files one entered
            // through it - an EXERCISE event with the algorithm's own note - so that the loop counts
            // it from its next run. No carbohydrates are planned here: the watch asks for those
            // itself when its forecast needs them.
            PumpEvent.Type.ACTIVITY             -> {
                val mode = event.activityMode?.takeIf { it == "WALK" || it == "SPORT" }
                val duration = event.activityDurationMinutes?.takeIf { it in 5..240 }
                if (mode == null || duration == null) {
                    aapsLogger.warn(LTag.PUMP, "combowatch: activity event ${event.seq} without a mode or a duration, skipped")
                } else {
                    val start = event.timestampEpochMs - event.timestampEpochMs % 1000
                    val note = ActivityPlanCalculator.note(
                        mode, ActivityPlanCalculator.effectPercent(mode), event.activityStartOffsetMinutes ?: 0, duration,
                        ActivityPlanCalculator.tailMinutes(mode, duration), 0, event.note
                    )
                    // A session the watch sensed grows while it runs and is finished when it ends: the
                    // same start again means the record is to be brought up to date, not doubled.
                    val existing = activityRecordAt(start)
                    if (existing != null) {
                        if (existing.duration != duration * 60_000L || existing.note != note) {
                            persistenceLayer.insertOrUpdateTherapyEvent(existing.copy(duration = duration * 60_000L, note = note)).blockingGet()
                            aapsLogger.info(LTag.PUMP, "combowatch: activity at $start updated to $mode $duration min")
                        }
                        return
                    }
                    persistenceLayer.insertPumpTherapyEventIfNewByTimestamp(
                        therapyEvent = TE(
                            timestamp = start, type = TE.Type.EXERCISE, duration = duration * 60_000L, note = note, glucoseUnit = GlucoseUnit.MGDL,
                            ids = IDs(pumpType = PumpType.ACCU_CHEK_COMBO, pumpSerial = serial)
                        ),
                        timestamp = start, action = Action.CAREPORTAL, source = Sources.Pump, note = note,
                        listValues = listOf(ValueWithUnit.Timestamp(start), ValueWithUnit.TEType(TE.Type.EXERCISE), ValueWithUnit.Minute(duration))
                    ).blockingGet()
                    aapsLogger.info(LTag.PUMP, "combowatch: activity $mode $duration min entered on the watch filed")
                    val clock = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    val tail = ActivityPlanCalculator.tailMinutes(mode, duration)
                    uiInteraction.addNotificationValidFor(
                        Notification.USER_MESSAGE,
                        "Нагрузка с часов записана: ${if (mode == "SPORT") "спорт" else "прогулка"} $duration мин, " +
                            "${clock.format(java.util.Date(start))}–${clock.format(java.util.Date(start + duration * 60_000L))}" +
                            (if (tail > 0) ", хвост до ${clock.format(java.util.Date(start + (duration + tail) * 60_000L))}" else ""),
                        Notification.INFO, 60
                    )
                }
            }

            PumpEvent.Type.ACTIVITY_PROFILE     -> {
                val start = event.timestampEpochMs - event.timestampEpochMs % 1000
                val existing = activityRecordAt(start)
                val tokens = event.note?.takeIf { it.contains("hr_avg=") }
                if (existing == null || tokens == null) {
                    aapsLogger.debug(LTag.PUMP, "combowatch: heart-rate profile for $start has no record to join")
                } else {
                    val note = existing.note.orEmpty().split(' ').filterNot { it.startsWith("hr_") }.joinToString(" ") + " " + tokens
                    persistenceLayer.insertOrUpdateTherapyEvent(existing.copy(note = note)).blockingGet()
                    aapsLogger.info(LTag.PUMP, "combowatch: heart-rate profile joined to the activity at $start: $tokens")
                }
            }

            // The watch's minute-by-minute pulse and steps, for the record beside the log. Never a
            // dosing input: the loop's own pulse and step tables stay empty on purpose (02.11.2026).
            PumpEvent.Type.ACTIVITY_SAMPLES     -> {
                val samples = ActivitySamples.decode(event.note)
                val file = ActivitySamplesCsv.file(context)
                if (file == null) {
                    aapsLogger.warn(LTag.PUMP, "combowatch: no external files directory for the pulse and step record; ${samples.size} minutes dropped")
                } else {
                    val written = ActivitySamplesCsv.append(file, samples.map { ActivitySamplesCsv.Row(it.minuteEpochMs, it.heartRateBpm, it.steps) })
                    val last = samples.lastOrNull()
                    aapsLogger.info(
                        LTag.PUMP, "combowatch: pulse and steps from the watch: ${samples.size} minutes, $written new" +
                            (last?.let { ", last ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(it.minuteEpochMs))} pulse ${it.heartRateBpm ?: "-"} steps ${it.steps ?: "-"}" } ?: "")
                    )
                }
            }

            PumpEvent.Type.SOS                  -> {
                // The watch's own diagnostic pack goes to the «Связь» tab's inbox; the bridge sends it on.
                runCatching {
                    val dir = File(context.filesDir, "bridge/inbox").also { it.mkdirs() }
                    File(dir, "watch-${event.timestampEpochMs}.json").writeText(event.note ?: "{}")
                    context.sendBroadcast(Intent("app.aaps.bridge.WATCH_SOS").setPackage(context.packageName))
                }.onFailure { aapsLogger.error(LTag.PUMP, "combowatch: the watch's SOS pack was not stored", it) }
                uiInteraction.addNotificationValidFor(Notification.USER_MESSAGE, "Сигнал с часов принят: смотрите вкладку «Связь»", Notification.INFO, 60)
            }

            PumpEvent.Type.ACTIVITY_CANCELLED   -> {
                val start = event.timestampEpochMs - event.timestampEpochMs % 1000
                val existing = activityRecordAt(start)
                if (existing == null) {
                    aapsLogger.debug(LTag.PUMP, "combowatch: no activity record at $start to cancel")
                } else {
                    persistenceLayer.invalidateTherapyEvent(
                        existing.id, Action.CAREPORTAL_REMOVED, Sources.Pump, "Не нагрузка: ответ на часах",
                        listOf(ValueWithUnit.Timestamp(start), ValueWithUnit.TEType(TE.Type.EXERCISE))
                    ).blockingGet()
                    uiInteraction.addNotificationValidFor(Notification.USER_MESSAGE, "Нагрузка отменена: на часах отвечено «не нагрузка»", Notification.INFO, 30)
                    snapshots.noteCancelled(start)
                    aapsLogger.info(LTag.PUMP, "combowatch: activity at $start cancelled from the watch")
                }
            }

            PumpEvent.Type.UNKNOWN              -> aapsLogger.debug(LTag.PUMP, "combowatch: event ${event.seq} is of a kind this build does not know")
        }
    }

    /** The phone's Activity v2 record that starts at this second, if there is one. */
    private fun activityRecordAt(start: Long): TE? =
        persistenceLayer.getTherapyEventDataFromTime(start - 2_000L, TE.Type.EXERCISE, true)
            .firstOrNull { it.isValid && it.note?.startsWith("AIMI_ACTIVITY_V2 ") == true && Math.abs(it.timestamp - start) < 2_000L }

    /** One line for the link's log on the owner's screen; null for an event not worth one. */
    private fun describe(event: PumpEvent): String? = when (event.type) {
        PumpEvent.Type.BOLUS_INFUSED        -> "помпа: болюс %.1f ЕД%s".format(
            (event.bolusTenthsIU ?: 0) / 10.0, if (event.bolusKind == BolusKind.SMB) " (SMB)" else ""
        )
        PumpEvent.Type.TBR_STARTED          -> "помпа: временный базал ${event.tbrPercentage} % на ${event.tbrDurationMinutes} мин"
        PumpEvent.Type.TBR_ENDED            -> "помпа: временный базал закончился"
        PumpEvent.Type.UNKNOWN_TBR_DETECTED -> "помпа: неизвестный временный базал ${event.tbrPercentage} %"
        PumpEvent.Type.BATTERY_LOW          -> "помпа: батарея разряжена"
        PumpEvent.Type.RESERVOIR_LOW        -> "помпа: мало инсулина"
        PumpEvent.Type.WATCH_NOTE           -> "часы сами: ${event.note}"
        PumpEvent.Type.CARBS                -> "часы: углеводы ${event.carbsGrams} г"
        PumpEvent.Type.ACTIVITY             -> "часы: нагрузка ${if (event.activityMode == "SPORT") "спорт" else "прогулка"} ${event.activityDurationMinutes} мин"
        PumpEvent.Type.SOS                  -> "часы: сигнал владельца Claude"
        PumpEvent.Type.ACTIVITY_CANCELLED   -> "часы: нагрузка отменена (ответ «не нагрузка»)"
        PumpEvent.Type.ACTIVITY_PROFILE     -> "часы: пульс за нагрузку ${event.note?.substringAfter("hr_avg=")?.substringBefore(' ') ?: "?"} в среднем"
        else                                -> null
    }

    /**
     * AAPS files a pump's records only from the moment it registered that pump, so that the old
     * history of a newly chosen pump is not taken for insulin given under the loop. That moment
     * moves whenever the pump is registered anew - after a restored configuration, a change of
     * driver and back, a reinstall - and from then on AAPS turns away everything older, including
     * what this very pump delivered in the hours before: the boluses the owner gave on it while
     * the phone was away, which are the whole point of carrying the pump's history. When the
     * records already hold this pump's insulin from before that moment, the pump was plainly in
     * use with this phone, and such a record is filed by the same path AAPS itself takes once its
     * gate is passed. A pump never seen before is left to AAPS's rule.
     */
    /**
     * «Болюс с часов: 0,7 ЕД на 10 г — подан»: the watch worked out and gave the dose for these
     * carbohydrates itself. Their record, filed a moment earlier as plain carbs from the watch, is marked
     * as covered - with the tokens the wizard writes for its own meals - so that the phone's wizard does
     * not add insulin for them again as carbs on board nobody dosed (12.11.2026 17:28: +1.4 U).
     */
    private fun markMealCoveredOnTheWatch(note: String, timestamp: Long) {
        val grams = gramsCoveredOnTheWatch(note) ?: return
        runCatching {
            val record = persistenceLayer.getCarbsFromTimeToTimeExpanded(timestamp - WATCH_MEAL_MATCH_MS, timestamp + WATCH_MEAL_MATCH_MS, true)
                .firstOrNull { it.isValid && it.amount.roundToInt() == grams && it.notes?.contains("AIMI_COB_HANDLED") != true && it.ids.pumpSerial != null }
                ?: return
            val type = watchCarbType(record.notes)
            val marked = "С часов AIMI_CARB_TYPE type=$type AIMI_COB_HANDLED grams=$grams"
            persistenceLayer.insertOrUpdateCarbs(record.copy(notes = marked), Action.CARBS, Sources.Pump, marked).blockingGet()
            aapsLogger.info(LTag.PUMP, "combowatch: $grams g entered on the watch marked as covered by the watch's own bolus")
        }.onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: could not mark the watch's meal as covered: ${it.message}") }
    }

    /** The watch's notes are filed with the pump's serial; those that say nothing of insulin only narrate. */
    override fun onlyNarrates(event: TE): Boolean =
        event.type == TE.Type.NOTE && event.ids.pumpSerial != null && !speaksOfInsulin(event.note)

    private fun historyOfAKnownPump(serial: String, timestamp: Long): Boolean {
        val registeredAt = preferences.get(LongNonKey.ActivePumpChangeTimestamp)
        if (registeredAt <= 0L || timestamp >= registeredAt) return false
        val from = timestamp - KNOWN_PUMP_LOOKBACK_MS
        return runCatching {
            persistenceLayer.getBolusesFromTimeToTime(from, registeredAt, true).any { it.ids.pumpSerial == serial } ||
                persistenceLayer.getTemporaryBasalsStartingFromTimeToTime(from, registeredAt, true).any { it.ids.pumpSerial == serial }
        }.getOrDefault(false)
    }

    /**
     * With no pump registered - this driver has just been selected - the pump the watch holds is
     * made the one AAPS keeps records for, before anything is asked of it.
     *
     * Left alone, AAPS registers the pump from the first record it is handed and discards that
     * very record if it is more than a minute old - which the record of a TBR that took a while
     * to set is, and then AAPS would not know about a TBR the pump is running. Registered
     * beforehand, every record made afterwards is accepted.
     *
     * AAPS has no call that only registers a pump. Reporting "no temporary basal is running as
     * of now" does, and changes nothing else: selecting a driver has already closed whatever the
     * records said was running.
     */
    private fun adoptWatchPumpIfNoneRegistered() {
        if (registeredPump != null) return
        val held = link.watchPump ?: return
        val now = System.currentTimeMillis()
        pumpSync.syncStopTemporaryBasalWithPumpId(timestamp = now, endPumpId = now, pumpType = PumpType.ACCU_CHEK_COMBO, pumpSerial = held)
        aapsLogger.info(LTag.PUMP, "combowatch: $held is now the pump AAPS keeps records for")
    }

    private fun reportEventOfOtherPump(event: PumpEvent) {
        aapsLogger.warn(LTag.PUMP, "combowatch: event ${event.seq} is from ${event.pumpSerial ?: "an unnamed pump"}, not from $boundPump; not recorded")
        // Only insulin is worth interrupting the owner for.
        if (event.type == PumpEvent.Type.BOLUS_INFUSED)
            uiInteraction.addNotification(
                Notification.WRONG_PUMP_DATA,
                text = rh.gs(
                    R.string.combowatch_bolus_of_other_pump,
                    (event.bolusTenthsIU ?: 0) / 10.0, event.pumpSerial ?: "?", boundPump ?: "?"
                ),
                level = Notification.NORMAL
            )
    }

    /**
     * Why a command that changes delivery cannot be sent right now, in the owner's language, or
     * null when it can. The watch enforces the same thing on its side from the name in the
     * lease; checking here as well gives a refusal that says what to do about it.
     */
    private fun whyNotThisPump(): String? {
        if (link.watchPumpKnown && link.watchPump == null) return rh.gs(R.string.combowatch_no_pump_on_watch)
        val other = otherPumpOnWatch ?: run { reportedOtherPump = null; return null }
        val text = rh.gs(R.string.combowatch_other_pump, other, registeredPump ?: "?")
        if (reportedOtherPump != other) {
            reportedOtherPump = other
            uiInteraction.addNotification(Notification.WRONG_PUMP_DATA, text = text, level = Notification.URGENT)
        }
        return text
    }

    // ---- plumbing ----------------------------------------------------------------------------

    private fun dispatch(
        kind: CommandKind,
        percentage: Int? = null,
        durationMinutes: Int? = null,
        tbrKind: TbrKind? = null,
        force100Percent: Boolean? = null,
        bolusTenthsIU: Int? = null,
        bolusKind: BolusKind? = null,
        validForMs: Long = COMMAND_VALID_MS,
        basalProfileFactors: List<Int>? = null
    ): ComboResult = runBlocking {
        // Reading the pump is always allowed: it is how the phone finds out which pump is there.
        if (kind != CommandKind.STATUS) {
            whyNotThisPump()?.let {
                return@runBlocking ComboResult("not-sent", Outcome.REFUSED, System.currentTimeMillis(), reason = it)
            }
            // Before the command, so that the record of what it does is not the one AAPS
            // spends on registering the pump.
            adoptWatchPumpIfNoneRegistered()
        }
        link.execute(
            kind = kind,
            pumpSerial = pumpSerial,
            leaseValidForMs = LEASE_VALID_MS,
            validForMs = validForMs,
            timeoutMs = COMMAND_TIMEOUT_MS,
            percentage = percentage,
            durationMinutes = durationMinutes,
            tbrKind = tbrKind,
            force100Percent = force100Percent,
            bolusTenthsIU = bolusTenthsIU,
            bolusKind = bolusKind,
            snapshot = snapshots.current(pumpSerial),
            maxBolusTenthsIU = watchBolusLimitTenths(),
            basalProfileFactors = basalProfileFactors
        )
    }.also { result -> runCatching { tellAboutPumpScreen(result) } }

    /**
     * The owner's "max bolus" from the phone's safety settings, in tenths of a unit, for the
     * watch's gate. Every bolus above is held to it before it is asked for, so this only tells the
     * watch what the phone already keeps to. Without it the watch's own 3 U would stand, which is
     * meant for the loop's microboluses and once turned a 4 U meal bolus away.
     */
    private fun watchBolusLimitTenths(): Int? =
        runCatching { (constraintChecker.getMaxBolusAllowed().value() * 10).roundToInt() }.getOrNull()?.takeIf { it > 0 }

    private fun refuse(): PumpEnactResult = pumpEnactResultProvider.get().apply {
        success = false
        enacted = false
        comment = rh.gs(R.string.combowatch_not_supported)
    }

    companion object {

        /**
         * A basal rate as the Combo can hold it, in 0.001 U/h: in steps of 0.01 U/h up to 1 U/h,
         * of 0.05 up to 10 U/h and of 0.1 above. It is the rounding the driver applies whenever
         * it writes or compares a profile (comboctl's BasalProfile), repeated here because this
         * module does not depend on the driver. Without it a profile asking for 1.23 U/h never
         * equals the 1.25 the pump holds for it, and AAPS keeps asking for a profile write.
         */
        /**
         * The rate to report as the pump's 100 %: the profile's own figure when the pump's factor is that
         * figure rounded the Combo's way, else what the pump holds.
         */
        internal fun baseRate(onPumpFactor: Int, profileRate: Double?): Double =
            if (profileRate != null && profileRate.isFinite() && profileRate > 0.0 &&
                comboBasalFactor((profileRate * 1000.0).toInt()) == onPumpFactor
            ) profileRate else onPumpFactor / 1000.0

        private val WATCH_MEAL_BOLUS = Regex("""^Болюс с часов: [0-9]+(?:[.,][0-9]+)? ЕД на ([0-9]+) г — подан""")
        private const val WATCH_MEAL_MATCH_MS = 3_000L

        /**
         * Whether a note of the watch speaks of insulin given or tried: a bolus the owner gave on the watch
         * («Болюс с часов: … — подан / исход не выяснен / FAILED») or a microbolus of the watch's own («Часы без
         * телефона: микродоза 0.5 ЕД …»). Such a note is not narration: a dose being confirmed on the phone may
         * have been calculated without that insulin. What the watch noticed («Часы: Инсулин действует хуже…: за
         * 2 ч подано 3.7 ЕД болюсами», «Часы без телефона: сахар 108 … базал остановлен») speaks of insulin the
         * records already hold, or of basal. A note without text counts as speaking of insulin - what is not
         * known is not waved through.
         */
        internal fun speaksOfInsulin(note: String?): Boolean =
            note.isNullOrBlank() || note.trimStart().startsWith("Болюс с часов", ignoreCase = true) || note.contains("микродоз", ignoreCase = true)

        /** Grams of a meal the watch dosed itself and the pump delivered for, from the watch's note; null for any other note. */
        internal fun gramsCoveredOnTheWatch(note: String): Int? =
            WATCH_MEAL_BOLUS.find(note.trim())?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }

        /** The food type in a carb record filed from the watch («С часов: fast»); ordinary food when it says nothing. */
        internal fun watchCarbType(notes: String?): String = when {
            notes == null                                   -> "balanced"
            Regex("""\bfast\b""").containsMatchIn(notes)  -> "fast"
            Regex("""\bslow\b""").containsMatchIn(notes)  -> "slow"
            else                                            -> "balanced"
        }

        internal fun comboBasalFactor(factor: Int): Int {
            val granularity = when (factor) {
                in 0..50       -> 50
                in 50..1000    -> 10
                in 1000..10000 -> 50
                else           -> 100
            }
            return ((factor + granularity / 2) / granularity) * granularity
        }

        private const val UNKNOWN_SERIAL = "неизвестна"

        /** The driver stamps the start of a reading a moment after the button's press was noted. */
        private const val READ_CLOCK_SLACK_MS = 2_000L

        /** A day's worth and more; the owner's screen only asks for the last minutes. */
        private const val MAX_LEARNED_BOLUSES = 100

        // Five minutes after the phone was last heard from, the watch takes basal into its own
        // care; renewing every two leaves room for one lost renewal without that happening.
        private const val LEASE_VALID_MS = 5 * 60_000L
        private const val LEASE_RENEW_INTERVAL_MS = 2 * 60_000L

        private const val WATCH_STALE_MS = 20 * 60_000L

        /** How far back records of the pump are looked for to tell a pump in use from one newly chosen. */
        private const val KNOWN_PUMP_LOOKBACK_MS = 7 * 24 * 60 * 60_000L

        // A command older than this is dropped by the watch instead of applied: a change that
        // lands this late is a dosing error, not a slow success. A session on the watch takes
        // about a minute, a staged TBR up to a few.
        private const val COMMAND_VALID_MS = 4 * 60_000L
        private const val BOLUS_VALID_MS = 2 * 60_000L
        private const val COMMAND_TIMEOUT_MS = 12 * 60_000L

        private const val GLUCOSE_FILL_ON = "glucose_fill_on"

        private const val PUMP_ALERT_PREFS = "combowatch_pump_alerts"
        private const val PUMP_ALERT_TOLD = "told"
        private const val PUMP_BATTERY_NOTICE = 9751
        private const val PUMP_RESERVOIR_NOTICE = 9752
        private const val WATCH_OFF_NOTICE = 9753
        private const val WATCH_OFF_SEEN = "watchOffSeen"
        private const val WATCH_OFF_TOLD = "watchOffTold"

        /** A reminder stays on the list until the next one is due. */
        private const val SUPPLY_NOTICE_VALID_MINUTES = 6 * 60
        private const val NOTICE_REPLACE_PAUSE_MS = 2_000L
        private const val PUMP_WARNING_FRESH_MS = 30 * 60_000L

        private const val TBR_ORDER_PREFS = "combowatch_tbr_order"
        private const val TBR_ORDER_SEQ = "newestStartSeq"
        private const val TBR_ORDER_AT = "newestStartAtEpochMs"
        private const val TBR_ORDER_STARTS = "starts"
    }
}
