package app.aaps.pump.combowatch

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventDismissNotification
import io.reactivex.rxjava3.disposables.Disposable
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min

/**
 * The sound of [app.aaps.pump.combowatch.protocol.WatchOffAtNight]: an alarm meant to wake a sleeper.
 *
 * It plays the way an alarm clock does - through the alarm volume - and not the way the app's own alarms do. Those
 * go through the media volume: in the night of 13.12.2026 "missed readings" sounded from 22:46 until 05:51 on a
 * phone whose media volume stood at zero, and woke nobody. The alarm volume on that phone was low too (2 of 15),
 * so this one starts at what it finds and raises it step by step to full, and puts it back when it stops.
 *
 * It stops when the owner unlocks the phone, opens the app, turns the volume down with the phone's key, puts the
 * notice away in the system's list, when the watch is heard again, or by itself after [RING_MS] - the rule gives it
 * again later if the watch is still off.
 * An owner who has the app open before his eyes needs no waking: for him it sounds for [RING_SEEN_MS] only (the
 * app's own list takes a notice away without a word to anybody, so there would be nothing to stop it by).
 */
@Singleton
class WatchOffAlarm @Inject constructor(
    private val context: Context,
    private val aapsLogger: AAPSLogger,
    private val rxBus: RxBus
) {

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val audio get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var player: MediaPlayer? = null
    private var dismissals: Disposable? = null
    private var unlocked: BroadcastReceiver? = null

    @Volatile
    var sounding: Boolean = false
        private set

    /** Screens of this app that are in front right now. */
    @Volatile private var inFront = 0

    private val keyguard get() = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    private val power get() = context.getSystemService(Context.POWER_SERVICE) as? PowerManager

    /** The phone is unlocked and lit: whoever holds it sees what is on its screen. */
    private fun ownerAtThePhone(): Boolean = keyguard?.isKeyguardLocked == false && power?.isInteractive == true

    init {
        (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                inFront++
                // A screen that comes up over the lock by itself is nobody looking.
                if (sounding && ownerAtThePhone()) stopNow("the app was opened")
            }

            override fun onActivityPaused(activity: Activity) {
                if (inFront > 0) inFront--
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** Sounds for [forMs] at most; the notice with [noticeId] being put away stops it. */
    fun start(noticeId: Int, forMs: Long = RING_MS) {
        handler.post { startNow(noticeId, forMs) }
    }

    fun stop(why: String) {
        handler.post { stopNow(why) }
    }

    /**
     * The app was stopped while the alarm sounded and never put the alarm volume back: done now, so that the
     * owner's own alarm clock is not left at full.
     */
    fun restoreVolumeIfLeft() {
        handler.post { if (!sounding) restoreVolume() }
    }

    /** The alarm volume as this alarm last left it; lower than that is the owner's hand on the volume key. */
    private var volumeLeftAt = -1
    private var ticks = 0

    private val louder = object : Runnable {
        override fun run() {
            if (!sounding) return
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val now = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            // The way a ringing phone is hushed in the dark. He is awake, and the notice stays on the screen.
            if (volumeLeftAt >= 0 && now < volumeLeftAt) {
                stopNow("the volume was turned down by hand")
                return
            }
            ticks++
            if (now < max && ticks % LOUDER_EVERY_TICKS == 0) {
                runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, min(max, now + LOUDER_STEP), 0) }
                    .onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: watch-off alarm: volume not raised: ${it.javaClass.simpleName}: ${it.message}") }
            }
            volumeLeftAt = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            handler.postDelayed(this, TICK_MS)
        }
    }

    private val enough = Runnable { stopNow("it has sounded long enough") }

    private fun startNow(noticeId: Int, forMs: Long) {
        if (sounding) stopNow("a new alarm takes its place")
        val before = runCatching { audio.getStreamVolume(AudioManager.STREAM_ALARM) }.getOrNull()
        // Written down first: whatever happens to this app, the volume found now is the one to return to.
        if (before != null && !prefs.contains(VOLUME_BEFORE)) prefs.edit().putInt(VOLUME_BEFORE, before).apply()
        sounding = true
        volumeLeftAt = before ?: -1
        ticks = 0
        runCatching {
            val sound = context.resources.openRawResourceFd(app.aaps.core.ui.R.raw.alarm)
            val fresh = MediaPlayer()
            fresh.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            fresh.setDataSource(sound.fileDescriptor, sound.startOffset, sound.length)
            sound.close()
            fresh.isLooping = true
            fresh.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
            fresh.prepare()
            fresh.start()
            player = fresh
        }.onFailure { aapsLogger.error(LTag.PUMP, "combowatch: watch-off alarm: no sound: ${it.javaClass.simpleName}: ${it.message}") }
        runCatching {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 700, 500), 0),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            )
        }
        val seen = inFront > 0 && ownerAtThePhone()
        val ringMs = if (seen) min(forMs, RING_SEEN_MS) else forMs
        handler.postDelayed(louder, TICK_MS)
        handler.postDelayed(enough, ringMs)
        dismissals = rxBus.toObservable(EventDismissNotification::class.java)
            .subscribe({ if (it.id == noticeId) stop("the notice was put away") }, {})
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = stopNow("the phone was unlocked")
        }
        runCatching {
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, filter)
            unlocked = receiver
        }
        aapsLogger.warn(
            LTag.PUMP,
            "combowatch: watch-off alarm sounds: alarm volume $before of ${audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)}, " +
                "playing=${player?.isPlaying == true}, for ${ringMs / 1000} s at most" + if (seen) " (the app is open before the owner)" else ""
        )
    }

    private fun stopNow(why: String) {
        if (!sounding) return
        sounding = false
        handler.removeCallbacks(louder)
        handler.removeCallbacks(enough)
        dismissals?.dispose()
        dismissals = null
        unlocked?.let { runCatching { context.unregisterReceiver(it) } }
        unlocked = null
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        runCatching { @Suppress("DEPRECATION") (context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.cancel() }
        restoreVolume()
        aapsLogger.warn(LTag.PUMP, "combowatch: watch-off alarm stopped: $why")
    }

    private fun restoreVolume() {
        if (!prefs.contains(VOLUME_BEFORE)) return
        val before = prefs.getInt(VOLUME_BEFORE, -1)
        if (before >= 0) runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, before, 0) }
            .onFailure { aapsLogger.warn(LTag.PUMP, "combowatch: watch-off alarm: volume not put back: ${it.javaClass.simpleName}: ${it.message}") }
        prefs.edit().remove(VOLUME_BEFORE).apply()
    }

    companion object {

        /** How long one alarm sounds when nobody stops it. */
        const val RING_MS = 5 * 60_000L

        /** With the app open on an unlocked phone the notice is before the owner's eyes: a call for attention is enough. */
        const val RING_SEEN_MS = 15_000L

        /** Looked at every second; louder every fourth: from 2 of 15 to full in half a minute. */
        private const val TICK_MS = 1_000L
        private const val LOUDER_EVERY_TICKS = 4
        private const val LOUDER_STEP = 2

        private const val PREFS = "combowatch_watch_off_alarm"
        private const val VOLUME_BEFORE = "alarmVolumeBefore"
    }
}
