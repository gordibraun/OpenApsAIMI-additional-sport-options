package app.aaps.combobench.controller

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import app.aaps.combobench.BuildConfig
import app.aaps.pump.combowatch.protocol.BolusKind
import app.aaps.pump.combowatch.protocol.ComboCommand
import app.aaps.pump.combowatch.protocol.ComboWatchProtocol
import app.aaps.pump.combowatch.protocol.CommandKind
import app.aaps.pump.combowatch.protocol.TbrKind
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps the controller alive while it works and runs its work strictly one item at a time.
 *
 * It is a foreground service of the connected-device kind for the length of the work and stops
 * itself afterwards; nothing runs and nothing is held between commands, which is what keeps the
 * controller cheap on the watch's battery.
 */
class ControllerService : Service() {

    private val worker = Executors.newSingleThreadExecutor()
    private val pending = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Управление помпой", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(
            NOTIFICATION_ID,
            Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Combo: контроллер")
                .setContentText("Сеанс связи с помпой")
                .setOngoing(true).build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val path = intent?.getStringExtra(ControllerHost.EXTRA_PATH)
        val payload = intent?.getStringExtra(ControllerHost.EXTRA_PAYLOAD)
        pending.incrementAndGet()
        worker.execute {
            // Held for the whole item: the wait before a healing read must not be stretched by the
            // CPU going to sleep, and the pump session takes its own lock on top of this one.
            val wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ComboController:work")
            try {
                wake.acquire(WORK_WAKE_LOCK_MS)
                handle(path, payload)
            } catch (t: Throwable) {
                // Nothing here may take the process down: an unclear ending is already recorded in
                // the journal by the executor, and the next item must still be able to run.
                Log.e(TAG, "controller work failed: ${t.javaClass.simpleName}")
            } finally {
                runCatching { if (wake.isHeld) wake.release() }
                if (pending.decrementAndGet() == 0) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun handle(path: String?, payload: String?) {
        val host = ControllerHost.get(this)
        when (path) {
            ComboWatchProtocol.PATH_LEASE      -> host.onLease(checkNotNull(payload))
            ComboWatchProtocol.PATH_EVENTS_ACK -> host.onEventsAck(checkNotNull(payload))
            ComboWatchProtocol.PATH_COMMAND    -> {
                host.onCommand(checkNotNull(payload))
                heal(host, attempt = 0)
            }

            PATH_HEAL                          -> heal(host, attempt = payload?.toIntOrNull() ?: 0)
            PATH_STATE                         -> { host.sendEvents(); host.sendHeartbeat() }
            PATH_GLUCOSE, PATH_TICK            -> {
                // The tick stands in for a sensor gone quiet. It is set five minutes after the last look ended, so it
                // usually fires a second or a minute after the next reading - and decided on that reading once more.
                // 11.12.2026, the phone away: a minute after each of its micro-doses the watch looked again at the same
                // glucose, now with the dose counted, and took back the raise of basal that had come with the dose.
                if (path == PATH_TICK && host.readingCameWithin(TICK_MS)) {
                    host.scheduleTickIfAlone()
                    return
                }
                // Alone with a command whose outcome is not known: nobody else will read the pump
                // back. One try per reading; while it fails, nothing is decided on top of it.
                val settled = !host.awaitingReconciliation || host.healIfNeeded()
                if (settled) {
                    host.regulate()
                    heal(host, attempt = 0)
                }
                // Next look in five minutes unless a reading comes first; see [ControllerHost.scheduleTickIfAlone].
                host.scheduleTickIfAlone()
            }
            PATH_REHEARSAL                     -> host.regulate(rehearsal = true)
            PATH_OWNER_READ                    -> host.readPumpForOwner(checkNotNull(payload))
            PATH_TRIAGE_CHECK                  -> host.triageCheckAfterSetChange()
            PATH_LOW_HOLD                      -> host.holdOnLow()
            PATH_LOW_HOLD_REHEARSAL            -> host.holdOnLow(rehearsal = true)
            PATH_PUMP_ALERT_REHEARSAL          -> Log.i(TAG, "pump alert rehearsal: ${host.rehearsePumpAlert(payload ?: "BATTERY_LOW")}")
        }
    }

    /**
     * An unclear ending is settled by reading the pump, without waiting for anybody to ask. The
     * first read follows shortly, once the Bluetooth link has had time to close; if the pump
     * cannot be reached, later reads are spaced out with an alarm rather than a held wake lock.
     */
    private fun heal(host: ControllerHost, attempt: Int) {
        if (!host.awaitingReconciliation) return
        if (attempt == 0) SystemClock.sleep(FIRST_HEAL_DELAY_MS)
        if (host.healIfNeeded()) return
        if (attempt + 1 < MAX_HEAL_ATTEMPTS)
            schedule(this, PATH_HEAL, (attempt + 1).toString(), HEAL_RETRY_DELAYS_MS[attempt.coerceAtMost(HEAL_RETRY_DELAYS_MS.lastIndex)])
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {

        private const val TAG = "ComboController"
        private const val CHANNEL = "combo-controller"
        private const val NOTIFICATION_ID = 41
        private const val WORK_WAKE_LOCK_MS = 12 * 60_000L
        private const val FIRST_HEAL_DELAY_MS = 15_000L
        private const val MAX_HEAL_ATTEMPTS = 5
        private val HEAL_RETRY_DELAYS_MS = longArrayOf(60_000L, 180_000L, 300_000L, 600_000L)

        internal const val PATH_HEAL = "/controller/heal"
        internal const val PATH_STATE = "/controller/state"
        internal const val PATH_GLUCOSE = "/controller/glucose"
        internal const val PATH_REHEARSAL = "/controller/rehearsal"
        internal const val PATH_TICK = "/controller/tick"
        /** The owner pressed «Обновить с помпы»: read the pump now; the payload names the request. */
        internal const val PATH_OWNER_READ = "/controller/owner-read"
        /** An hour after the owner changed the infusion set: did glucose turn? */
        internal const val PATH_TRIAGE_CHECK = "/controller/triage-check"

        /** The low-glucose hold's look at the pump, a little after the reading that called for it; see [ControllerHost.holdOnLow]. */
        internal const val PATH_LOW_HOLD = "/controller/low-hold"
        internal const val PATH_LOW_HOLD_REHEARSAL = "/controller/low-hold-rehearsal"

        /** A notice about the pump shown from here, where the real ones come from: this service is in the foreground while it works. */
        internal const val PATH_PUMP_ALERT_REHEARSAL = "/controller/pump-alert-rehearsal"

        /** How often the watch looks by itself while it leads and the sensor is silent. */
        internal const val TICK_MS = 5 * 60_000L

        /**
         * Start the service for one item. From the background this is allowed only for an app
         * that is exempt from battery optimisation or acting on an exact alarm, so when the direct
         * start is refused the item is handed to an alarm that fires at once.
         */
        internal fun start(context: Context, path: String, payload: String?) {
            val intent = Intent(context, ControllerService::class.java)
                .putExtra(ControllerHost.EXTRA_PATH, path).putExtra(ControllerHost.EXTRA_PAYLOAD, payload)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "direct service start refused (${e.javaClass.simpleName}); using an alarm")
                schedule(context, path, payload, delayMs = 250L)
            }
        }

        internal fun schedule(context: Context, path: String, payload: String?, delayMs: Long) {
            val pendingIntent = PendingIntent.getBroadcast(
                context, path.hashCode(),
                Intent(context, ControllerAlarmReceiver::class.java)
                    .putExtra(ControllerHost.EXTRA_PATH, path).putExtra(ControllerHost.EXTRA_PAYLOAD, payload),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarms = context.getSystemService(AlarmManager::class.java)
            val at = SystemClock.elapsedRealtime() + delayMs
            if (alarms.canScheduleExactAlarms())
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pendingIntent)
            else
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pendingIntent)
        }
    }
}

/** An alarm set by [ControllerService.schedule]; an exact alarm may start a foreground service. */
class ControllerAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val path = intent.getStringExtra(ControllerHost.EXTRA_PATH) ?: return
        runCatching {
            context.startForegroundService(
                Intent(context, ControllerService::class.java)
                    .putExtra(ControllerHost.EXTRA_PATH, path)
                    .putExtra(ControllerHost.EXTRA_PAYLOAD, intent.getStringExtra(ControllerHost.EXTRA_PAYLOAD))
            )
        }
    }
}

/**
 * Sensor readings, handed over by the sensor app on this watch as it receives them.
 *
 * Guarded by a signature-level permission: only an app signed with the same key can say what the
 * glucose is. With the phone in charge a reading is stored and nothing else happens - no service
 * is started and nothing is computed.
 */
class ControllerGlucoseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MANUAL_TARGET) return
        val mgdl = intent.getIntExtra("mgdl", -1)
        val receivedAt = intent.getLongExtra("timestamp", 0L)
        if (mgdl <= 0 || receivedAt <= 0L) return
        // The sensor says how old the value was when it was received; the reading is from then.
        val ageMs = intent.getIntExtra("ageSeconds", 0).coerceIn(0, MAX_AGE_SECONDS) * 1000L
        val wake = runCatching { ControllerHost.get(context).keepReading(mgdl, receivedAt - ageMs) }
            .onFailure { Log.e("ComboController", "reading not kept: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
        if (wake) ControllerService.start(context, ControllerService.PATH_GLUCOSE, null)
    }

    private companion object {
        const val MAX_AGE_SECONDS = 600
    }
}

/**
 * Carbohydrates entered on the watch, handed over by the AAPS watch app's own entry screen.
 * Guarded by the relay's signature-level permission: only that app can say the owner ate.
 */
class ControllerCarbsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MANUAL_TARGET) return
        val grams = intent.getIntExtra("grams", 0)
        val at = intent.getLongExtra("timestamp", 0L).takeIf { it > 0L } ?: System.currentTimeMillis()
        if (grams <= 0 || grams > MAX_GRAMS) return
        runCatching { ControllerHost.get(context).keepCarbs(grams, at, intent.getStringExtra("foodType")) }
            .onFailure { Log.e("ComboController", "carbs not kept: ${it.javaClass.simpleName}") }
    }

    private companion object {
        const val MAX_GRAMS = 300
    }
}

/**
 * A sport session entered on this watch - the AAPS watch app's activity screen, in the
 * mode where the pump is driven through the watch. The watch keeps it and tells the phone when it
 * can; see [ControllerHost.keepActivity]. The same choices the phone offers, nothing else.
 *
 * A walk from an older screen is answered as heard but not kept (12.12.2026): left unanswered, the screen
 * would hand it to the phone, which would hold insulin back for it there.
 */
class ControllerActivityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MANUAL_TARGET) return
        val mode = intent.getStringExtra("mode")?.takeIf { it == "WALK" || it == "SPORT" } ?: return
        val duration = intent.getIntExtra("duration", 0).takeIf { it in ALLOWED_DURATIONS } ?: return
        val startOffset = intent.getIntExtra("startOffset", 0).takeIf { it in ALLOWED_START_OFFSETS } ?: return
        val at = intent.getLongExtra("timestamp", 0L).takeIf { it > 0L } ?: System.currentTimeMillis()
        val kept = runCatching { ControllerHost.get(context).keepActivity(mode, duration, startOffset, intent.getStringExtra("carbType"), at) }
            .onFailure { Log.e("ComboController", "activity not kept: ${it.javaClass.simpleName}") }
        // The watch screen sends this as an ordered broadcast and shows «Записано» only on this answer.
        if (isOrderedBroadcast) resultCode = if (kept.isSuccess) android.app.Activity.RESULT_OK else android.app.Activity.RESULT_CANCELED
        // With the phone away the basal is adjusted now, not at the next reading - on the service's thread, not here.
        if (kept.getOrDefault(false)) ControllerService.start(context, ControllerService.PATH_GLUCOSE, null)
    }

    private companion object {
        val ALLOWED_DURATIONS = setOf(30, 50, 90)
        val ALLOWED_START_OFFSETS = setOf(0, 20, 30, 50, 60)
    }
}

/** Messages from the phone, handed over by the relay in the AAPS watch app. */
class ControllerInboundReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.MANUAL_TARGET) return
        val path = intent.getStringExtra(ControllerHost.EXTRA_PATH) ?: return
        ControllerService.start(context, path, intent.getStringExtra(ControllerHost.EXTRA_PAYLOAD))
    }
}

/**
 * Drives the controller from adb, standing in for the phone, so that it can be tested against the
 * pump on its own. Guarded by the DUMP permission, which the shell holds and ordinary apps do not,
 * compiled to do nothing outside debug builds, and limited to the off-body test pump: with any
 * other pump paired only STATE, REHEARSAL, LOW_HOLD, PUMP_ALERT and OWNER_READ work. The first four touch nothing; the last
 * is the owner's «Обновить с помпы» - one reading of the pump, which changes nothing on it.
 *
 *   am broadcast -n <pkg>/app.aaps.combobench.controller.ControllerDebugReceiver --es cmd STATUS
 *   ... --es cmd TBR --ei percent 0 --ei minutes 30 [--es tbrKind EMULATED_STOP]
 *   ... --es cmd CANCEL [--ez force true]
 *   ... --es cmd BOLUS --ei tenths 1 [--es bolusKind SMB]
 *   ... --es cmd STATE
 *   ... --es cmd REHEARSAL
 *   ... --es cmd LOW_HOLD                                           (a rehearsal too: nothing is done)
 *   ... --es cmd PUMP_ALERT --es what BATTERY_LOW|BATTERY_EMPTY|RESERVOIR|E2|W4|CLEAR   (a notice as the owner gets it)
 *   ... --es cmd TRIAGE [--es screen HOME|SET|RESIST|ADVICE]
 *   ... --es cmd OWNER_READ [--ez screen true]
 *   ... --es cmd TAP [--ei taps 3] [--es plain log|controller]     (am broadcast --allow-background-activity-starts ...)
 */
class ControllerDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG || !BuildConfig.MANUAL_TARGET) return
        val host = ControllerHost.get(context)
        val now = System.currentTimeMillis()
        val kind = when (intent.getStringExtra("cmd")) {
            "STATUS" -> CommandKind.STATUS
            "TBR"    -> CommandKind.SET_TBR
            "CANCEL" -> CommandKind.CANCEL_TBR
            "BOLUS"  -> CommandKind.DELIVER_BOLUS
            "STATE"  -> { ControllerService.start(context, ControllerService.PATH_STATE, null); return }
            // Touches nothing either: shows what the watch would decide right now, into a file.
            "REHEARSAL" -> { ControllerService.start(context, ControllerService.PATH_REHEARSAL, null); return }
            // What the owner is told about the pump - battery, cartridge, an error screen - shown as the real notice is,
            // marked «ПРОВЕРКА»; nothing is remembered and the pump is not touched. --es what CLEAR takes them down.
            "PUMP_ALERT" -> { ControllerService.start(context, ControllerService.PATH_PUMP_ALERT_REHEARSAL, intent.getStringExtra("what") ?: "BATTERY_LOW"); return }
            // Touches nothing: what the low-glucose hold makes of the present moment, into files/low-hold-rehearsal.json.
            "LOW_HOLD" -> { ControllerService.start(context, ControllerService.PATH_LOW_HOLD_REHEARSAL, null); return }
            // Opens the owner's triage screen (not exported), at the sub-screen named by --es screen; for looking at it from adb.
            "TRIAGE" -> {
                context.startActivity(
                    Intent(context, app.aaps.combobench.TriageActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra("screen", intent.getStringExtra("screen"))
                )
                return
            }
            // The owner's «Обновить с помпы», as its button asks for it: the pump is read once and nothing on it
            // is changed. With --ez screen true the owner's screen is opened, which asks for the reading itself.
            "OWNER_READ" -> {
                if (intent.getBooleanExtra("screen", false))
                    context.startActivity(Intent(context, app.aaps.combobench.PumpReadActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                else host.askPumpRead()
                return
            }
            // Taps on a complication of the face, as the gate in front of them sees them: --ei taps 1 is a plain tap (opens
            // the journal, or the pump's screen with --es plain controller), --ei taps 3 is the triple tap, which reads the pump.
            "TAP" -> {
                val taps = intent.getIntExtra("taps", 1).coerceIn(1, 3)
                val plain = intent.getStringExtra("plain") ?: app.aaps.combobench.PumpTapGateActivity.PLAIN_LOG
                fun tap() = runCatching {
                    context.startActivity(
                        Intent(context, app.aaps.combobench.PumpTapGateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            .putExtra(app.aaps.combobench.PumpTapGateActivity.EXTRA_PLAIN, plain)
                    )
                }
                // The first tap goes while the broadcast is being handled: sent with `am broadcast --allow-background-activity-starts`,
                // that is when this app may open a screen from the background. The next ones reach the gate, which is in front by then,
                // as launches of the same instance - on the wrist they are touches on its window.
                tap()
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                repeat(taps - 1) { index -> handler.postDelayed({ tap() }, (index + 1) * 250L) }
                return
            }
            else     -> return
        }
        // Everything below stands in for the phone, which is allowed on the bench's test pump only.
        val lease = try {
            host.grantDebugLease(validForMs = 5 * 60_000L)
        } catch (e: IllegalStateException) {
            Log.w("ComboController", "debug command ignored: ${e.message}")
            return
        }
        val command = ComboCommand(
            id = intent.getStringExtra("id") ?: UUID.randomUUID().toString(),
            leaseGeneration = lease.generation,
            kind = kind,
            issuedAtEpochMs = now,
            expiresAtEpochMs = now + 4 * 60_000L,
            percentage = if (kind == CommandKind.SET_TBR) intent.getIntExtra("percent", -1) else null,
            durationMinutes = if (kind == CommandKind.SET_TBR) intent.getIntExtra("minutes", -1) else null,
            tbrKind = if (kind == CommandKind.SET_TBR) TbrKind.valueOf(intent.getStringExtra("tbrKind") ?: "NORMAL") else null,
            force100Percent = if (kind == CommandKind.CANCEL_TBR) intent.getBooleanExtra("force", false) else null,
            bolusTenthsIU = if (kind == CommandKind.DELIVER_BOLUS) intent.getIntExtra("tenths", -1) else null,
            bolusKind = if (kind == CommandKind.DELIVER_BOLUS) BolusKind.valueOf(intent.getStringExtra("bolusKind") ?: "SMB") else null
        )
        ControllerService.start(context, ComboWatchProtocol.PATH_COMMAND, command.toJson().toString())
    }
}
