package app.aaps.wear.interaction.actions

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.aaps.core.interfaces.rx.AapsSchedulers
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventWearToMobile
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.interfaces.sharedPreferences.SP
import app.aaps.shared.impl.extensions.safeGetPackageInfo
import dagger.android.DaggerActivity
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.kotlin.plusAssign
import javax.inject.Inject
import kotlin.math.roundToInt

/**
 * «Тихо на телефоне»: silences what is ringing on the phone - the alarm of AAPS, its "carbohydrates
 * suggested" notice, the alert of xDrip - and tells what the phone answered. Opening it is the press: it is
 * meant to be reached in one step (the app list, or a button the watch lets one bind to an app).
 *
 * 09.12.2026: the owner could not silence the phone from the watch. The phone's notifications had stopped
 * being mirrored to the watch (the watch maker's companion app had dropped its own link days before), and the
 * old form of this screen - a toast and nothing else - never told whether the phone had heard. This one does
 * not depend on the mirroring and does not say "done" until the phone has answered; see [QuietOnPhone].
 */
class QuickSnoozeActivity : DaggerActivity() {

    @Inject lateinit var rxBus: RxBus
    @Inject lateinit var aapsSchedulers: AapsSchedulers
    @Inject lateinit var sp: SP

    private val handler = Handler(Looper.getMainLooper())
    private val disposable = CompositeDisposable()
    private lateinit var head: TextView
    private lateinit var note: TextView
    private lateinit var again: Button
    private var request = 0L
    private var settled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
        head = TextView(this).apply {
            gravity = Gravity.CENTER; setTypeface(typeface, android.graphics.Typeface.BOLD); maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(13, 20, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        note = TextView(this).apply { textSize = 13f; gravity = Gravity.CENTER; setTextColor(0xFFD0D0D0.toInt()) }
        again = Button(this).apply {
            text = "Ещё раз"; isAllCaps = false; textSize = 13f; visibility = View.GONE
            setOnClickListener { ask() }
        }
        val close = Button(this).apply {
            text = "Закрыть"; isAllCaps = false; textSize = 13f
            setOnClickListener { finish() }
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(34), dp(28), dp(40))
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(TextView(this@QuickSnoozeActivity).apply {
                text = "Тихо на телефоне"; textSize = 14f; gravity = Gravity.CENTER; setTextColor(android.graphics.Color.WHITE)
            })
            addView(head, LinearLayout.LayoutParams(-1, dp(36)).apply { topMargin = dp(4) })
            addView(note, LinearLayout.LayoutParams(-1, -2))
            addView(again, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(close, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        setContentView(ScrollView(this).apply { setBackgroundColor(android.graphics.Color.BLACK); isFillViewport = true; addView(column) })

        disposable += rxBus.toObservable(EventData.SnoozeAlertResult::class.java)
            .observeOn(aapsSchedulers.main)
            .subscribe({ result -> QuietOnPhone.answered(request, result)?.let { show(it) } }, { Log.e("WEAR", "quiet: answer not shown", it) })
        ask()
    }

    /** The one instance is opened again: that is another press. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        ask()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        disposable.clear()
        super.onDestroy()
    }

    private fun ask() {
        handler.removeCallbacksAndMessages(null)
        request = System.currentTimeMillis()
        settled = false
        show(QuietOnPhone.SENT)
        rxBus.send(EventWearToMobile(EventData.SnoozeAlert(request)))
        snoozeXdripOnThisWatch()
        val asked = request
        handler.postDelayed({
            if (!settled && asked == request) show(QuietOnPhone.unanswered(sp.getInt("watch_control_api_version", 0)))
        }, QuietOnPhone.ANSWER_TIMEOUT_MS)
    }

    private fun show(shown: QuietOnPhone.Shown) {
        // What stands on the screen, for the times it cannot be looked at (on the charger the watch covers every screen).
        Log.i(TAG, "shown: ${shown.head} | ${shown.note.replace('\n', ' ')}")
        settled = shown.settled
        head.text = shown.head
        head.setTextColor(if (shown.failed) 0xFFFFC107.toInt() else android.graphics.Color.WHITE)
        note.text = shown.note
        note.visibility = if (shown.note.isEmpty()) View.GONE else View.VISIBLE
        again.visibility = if (shown.failed) View.VISIBLE else View.GONE
        if (shown.settled && !shown.failed) handler.postDelayed({ finish() }, CLOSE_AFTER_MS)
    }

    /** An xDrip installed on the watch itself has its own snooze; the one on the phone is asked by the phone. */
    private fun snoozeXdripOnThisWatch() {
        val xDripPackageName = "com.eveningoutpost.dexdrip"
        if (isPackageExisted(xDripPackageName)) {
            try {
                val i = Intent()
                i.setClassName(xDripPackageName, "$xDripPackageName.QuickSnooze")
                startActivity(i)
            } catch (e: Exception) {
                Log.e("WEAR", "failed to snooze xDrip: ", e)
            }
        } else {
            Log.d("WEAR", "Package $xDripPackageName not available for snooze")
        }
    }

    @Suppress("SameParameterValue")
    private fun isPackageExisted(targetPackage: String): Boolean {
        try {
            packageManager.safeGetPackageInfo(targetPackage, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return false
        }
        return true
    }

    private companion object {

        const val TAG = "WatchQuiet"

        /** Long enough to read three short lines at a glance. */
        const val CLOSE_AFTER_MS = 7_000L
    }
}
