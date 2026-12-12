package app.aaps.combobench

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.aaps.combobench.controller.ControllerHost
import app.aaps.pump.combowatch.protocol.Outcome
import app.aaps.pump.combowatch.regulation.WatchRegulator
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.Executors

/**
 * A meal entered on the watch with the phone away: the dose worked out here, shown line by line,
 * given only after the owner's three quick taps, and then the pump's own answer. Opened by the AAPS
 * watch app's carbohydrate screen; only an app holding the relay permission can open it.
 *
 * The dose is a question about this minute: it stands for [DoseQuestion.VALID_MS], one screen at a
 * time, and a screen the system brings back from an earlier life of the app asks nothing by itself.
 */
class WatchBolusActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var column: LinearLayout
    private lateinit var status: TextView
    private var give: Button? = null
    private var advice: WatchRegulator.BolusAdvice? = null
    private var adviceFailure: String? = null
    /** The pump's (or the record's) answer once the owner has pressed; from then on the screen shows it, not the question. */
    private var done: String? = null
    private var delivering = false
    /** When the dose on the screen was worked out. */
    private var askedAtElapsedMs = 0L
    /** The question has run out, or the screen is back from an earlier life of the app: nothing is offered until it is worked out again. */
    private var closed = false
    /** A dose confirmed on another of these screens is still on its way to the pump: it is not yet in the insulin on board. */
    private var otherInFlight = false
    private val taps = DoseTaps()
    private val tapsLapsed = Runnable { showCount() }
    private val questionLapsed = Runnable { closeIfStale() }

    private val carbsG: Int get() = intent.getIntExtra("carbs", 0)
    private val foodType: String? get() = intent.getStringExtra("foodType")
    /** A dose the owner typed in, instead of a meal to work out. */
    private val insulinTenths: Int get() = intent.getIntExtra("insulinTenths", 0)
    private val manual: Boolean get() = insulinTenths > 0 && carbsG <= 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.MANUAL_TARGET) { finish(); return }
        val dp = resources.displayMetrics.density
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (18 * dp).toInt(), (24 * dp).toInt(), (72 * dp).toInt())
        }
        val scroll = ScrollView(this).apply {
            addView(column); isFocusableInTouchMode = true
            setOnGenericMotionListener { _, event ->
                if (event.action == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
                    scrollBy(0, (-event.getAxisValue(MotionEvent.AXIS_SCROLL) * ViewConfiguration.get(this@WatchBolusActivity).scaledVerticalScrollFactor).toInt())
                    true
                } else false
            }
        }
        setContentView(scroll)
        scroll.requestFocus()
        otherInFlight = takeTheScreen()
        if (savedInstanceState != null) {
            // Back from an earlier life of the app, with the intent of that time. Working the dose out again
            // unasked would offer insulin for a meal already dealt with (the answer shown then is not kept by
            // the system unless saved here), so: the answer if there was one, otherwise a closed question.
            done = savedInstanceState.getString(STATE_DONE)
                ?: if (savedInstanceState.getBoolean(STATE_DELIVERING)) "Подача была начата, но ответа помпы этот экран не дождался. Смотрите журнал помпы. Болюс не повторять, пока не проверите!" else null
            closed = done == null
        } else if (!otherInFlight) ask()
        render()
    }

    /** One dose screen at a time: a new one closes those before it, except one that is giving its dose right now. */
    private fun takeTheScreen(): Boolean {
        val earlier = alive.mapNotNull { it.get() }
        alive.clear()
        var inFlight = false
        earlier.forEach { screen ->
            if (screen.delivering) { inFlight = true; alive += WeakReference(screen) }
            else if (!screen.isFinishing) screen.finish()
        }
        alive += WeakReference(this)
        return inFlight
    }

    /** Works the dose out now; from this moment it stands as the question on the screen. */
    private fun ask() {
        adviceFailure = null
        advice = runCatching {
            if (manual) ControllerHost.get(this).manualBolusAdvice(insulinTenths.coerceIn(1, MAX_MANUAL_TENTHS))
            else ControllerHost.get(this).bolusAdvice(carbsG.coerceIn(0, MAX_CARBS_G))
        }.onFailure { error ->
            // Seen twice as a bare "controller unavailable" (14-15 Oct): say what actually failed, and keep it.
            adviceFailure = "${error.javaClass.simpleName}: ${error.message ?: ""}"
            android.util.Log.e("WatchBolus", "advice failed (manual=$manual tenths=$insulinTenths carbs=$carbsG)", error)
            runCatching {
                java.io.File(filesDir, "watch-bolus-errors.log").appendText(
                    "${java.util.Date()} manual=$manual tenths=$insulinTenths carbs=$carbsG\n${android.util.Log.getStackTraceString(error)}\n"
                )
            }
        }.getOrNull()
        askedAtElapsedMs = SystemClock.elapsedRealtime()
        closed = false
        taps.clear()
        main.removeCallbacks(tapsLapsed)
        main.removeCallbacks(questionLapsed)
        main.postDelayed(questionLapsed, DoseQuestion.VALID_MS)
    }

    /** True when the question has run out, and the screen says so instead of offering the dose. */
    private fun closeIfStale(): Boolean {
        if (closed || delivering || done != null) return closed
        if (advice?.refusal != null || advice == null) return false
        if (!DoseQuestion.stale(askedAtElapsedMs, SystemClock.elapsedRealtime())) return false
        closed = true
        taps.clear()
        main.removeCallbacks(tapsLapsed)
        android.util.Log.i("WatchBolus", "question closed: older than ${DoseQuestion.VALID_MS / 60_000} min (manual=$manual tenths=${advice?.tenthsIU} carbs=$carbsG)")
        render()
        return true
    }

    private fun units(tenths: Int) = String.format(Locale.getDefault(), "%.1f", tenths / 10.0)

    private fun render() {
        column.removeAllViews()
        give = null
        val dp = resources.displayMetrics.density
        fun line(text: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
            column.addView(this)
        }
        fun button(text: String, color: Int, action: () -> Unit) = Button(this).apply {
            this.text = text; isAllCaps = false; textSize = 15f
            setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()), intArrayOf(Color.WHITE, Color.GRAY)))
            backgroundTintList = ColorStateList.valueOf(color)
            setOnClickListener { action() }
            column.addView(this, LinearLayout.LayoutParams(-1, (52 * dp).toInt()).apply { topMargin = (6 * dp).toInt() })
        }
        line(if (manual) "Инсулин с часов (без телефона)" else "Инсулин на еду (часы, без телефона)", 16f, bold = true)
        val advice = advice
        done?.let { result ->
            // After the press: the outcome first and large, then the arithmetic it came from, then "Закрыть".
            // (Until 15 Oct this path wiped the advice and the screen said "controller unavailable" over a recorded result.)
            line(result, 17f, Color.rgb(120, 220, 160), bold = true)
            advice?.lines?.forEach { line(it, 12f, Color.LTGRAY) }
            status = line("", 13f, AMBER)
            button("Закрыть", DARK) { finish() }
            return
        }
        if (otherInFlight) {
            line("Предыдущая доза ещё подаётся. Дождитесь ответа помпы и откройте расчёт заново.", 14f, Color.rgb(255, 140, 130))
            status = line("", 13f, AMBER)
            button("Закрыть", DARK) { finish() }
            return
        }
        if (closed) {
            line("Расчёт устарел и закрыт.", 15f, AMBER, bold = true)
            line("Сахар и активный инсулин с тех пор могли измениться.", 12f, Color.GRAY)
            status = line("", 13f, AMBER)
            button("Пересчитать", GIVE) { ask(); render() }
            button("Закрыть", DARK) { finish() }
            return
        }
        when {
            advice == null          -> {
                line("Контроллер часов недоступен", 14f, Color.rgb(255, 140, 130))
                adviceFailure?.let { line(it, 11f, Color.GRAY) }
            }
            advice.refusal != null  -> {
                line("${if (manual) "Подать нельзя" else "Рассчитать нельзя"}: ${advice.refusal}.", 14f, Color.rgb(255, 140, 130))
                if (!manual) line("Углеводы можно записать без инсулина кнопкой «Только углеводы».", 12f, Color.GRAY)
            }

            else                    -> advice.lines.forEachIndexed { index, text -> line(text, if (index == advice.lines.lastIndex) 17f else 13f, bold = index == advice.lines.lastIndex) }
        }
        status = line("", 13f, AMBER)
        if (advice != null && advice.refusal == null && !delivering) {
            // The count of taps is written into this line and this button and nowhere else, and neither changes
            // its size with it: what is tapped three times must stay where the first tap found it.
            status.maxLines = 1
            status.ellipsize = TextUtils.TruncateAt.END
            give = button("", GIVE) { onGiveTapped() }
            showCount()
        }
        if (!delivering) button("Отмена", DARK) { finish() }
    }

    /** The button and the line over it, as the count of taps stands now. */
    private fun showCount() {
        val advice = advice ?: return
        val button = give ?: return
        val counted = taps.open(SystemClock.elapsedRealtime())
        val noInsulin = advice.tenthsIU == 0
        button.text = DoseQuestion.buttonText(units(advice.tenthsIU), carbsG, manual, noInsulin, counted)
        button.backgroundTintList = ColorStateList.valueOf(if (counted >= 2) LAST_TAP else if (counted == 1) SECOND_TAP else GIVE)
        status.text = DoseQuestion.hint(noInsulin, counted)
    }

    private fun onGiveTapped() {
        val advice = advice ?: return
        if (delivering || done != null || closeIfStale()) return
        // Insulin goes on the third of three quick taps; carbohydrates alone are written down on one.
        if (advice.tenthsIU > 0 && !taps.tap(SystemClock.elapsedRealtime())) {
            showCount()
            main.removeCallbacks(tapsLapsed)
            main.postDelayed(tapsLapsed, DoseTaps.GAP_MS + 20)
            return
        }
        main.removeCallbacks(tapsLapsed)
        main.removeCallbacks(questionLapsed)
        delivering = true
        render()
        status.text = if (advice.tenthsIU > 0) "Подаём… помпа может подождать окно сенсора до двух минут" else "Записываем…"
        val tenths = advice.tenthsIU
        val grams = carbsG.coerceIn(0, MAX_CARBS_G)
        val type = foodType
        android.util.Log.i("WatchBolus", "confirmed: ${units(tenths)} U, $grams g (manual=$manual)")
        worker.execute {
            val result = runCatching { ControllerHost.get(this).deliverOwnerBolus(grams, type, tenths, calculated = !manual) }
            main.post {
                delivering = false
                val text = result.fold(
                    onSuccess = { given ->
                        val r = given.result
                        // The pump showed a bolus the calculation had not counted: the meal was worked out again
                        // with it (12.12.2026), and the screen shows that arithmetic in place of the first.
                        val found = given.withheld
                        given.recalculated?.takeIf { it.refusal == null }?.let { this@WatchBolusActivity.advice = it }
                        when {
                            tenths == 0               -> "Записано: $grams г без инсулина"
                            found != null && given.givenTenths == 0 ->
                                "Не подано: $found. " + (given.recalculated?.refusal?.let { "Пересчитать не вышло: $it." } ?: "С ним инсулин не нужен.") +
                                    " $grams г записаны"
                            r == null                 -> if (grams > 0) "Помпа не привязана; углеводы записаны" else "Помпа не привязана"
                            r.outcome == Outcome.DONE -> "Подано ${units(r.bolus?.tenthsIU ?: given.givenTenths)} ЕД" +
                                (if (found != null) " вместо ${units(tenths)}: $found" else "") + if (grams > 0) ", $grams г записаны" else ""
                            r.outcome == Outcome.UNKNOWN -> "Исход не выяснен: часы сверятся с помпой при следующем чтении. Болюс не повторять!"
                            else                      -> "Не подано (${r.outcome}): ${r.reason}." + if (grams > 0) " Углеводы записаны" else ""
                        }
                    },
                    onFailure = { "Ошибка: ${it.message ?: it.javaClass.simpleName}" }
                )
                done = text
                render()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The timer that closes the question does not run while the watch sleeps; the clock it is checked against does.
        closeIfStale()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_DONE, done)
        outState.putBoolean(STATE_DELIVERING, delivering)
    }

    override fun onDestroy() {
        main.removeCallbacks(tapsLapsed)
        main.removeCallbacks(questionLapsed)
        // Closed in the middle of giving its dose, it is still counted until the pump has answered.
        alive.removeAll { it.get().let { screen -> screen == null || (screen === this && !delivering) } }
        super.onDestroy()
    }

    private companion object {

        const val MAX_CARBS_G = 300
        const val MAX_MANUAL_TENTHS = 250
        const val STATE_DONE = "done"
        const val STATE_DELIVERING = "delivering"

        val GIVE = Color.rgb(20, 90, 70)
        val SECOND_TAP = Color.rgb(150, 100, 20)
        val LAST_TAP = Color.rgb(150, 40, 30)
        val DARK = Color.rgb(45, 45, 45)
        val AMBER = Color.rgb(255, 195, 50)

        /** The dose screens alive in this process; touched on the main thread only. */
        val alive = ArrayList<WeakReference<WatchBolusActivity>>()
    }
}
