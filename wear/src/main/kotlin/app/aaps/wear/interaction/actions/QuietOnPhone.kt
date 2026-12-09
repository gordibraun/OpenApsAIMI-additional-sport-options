package app.aaps.wear.interaction.actions

import app.aaps.core.interfaces.rx.weardata.EventData

/**
 * What the «Тихо на телефоне» screen says, apart from the screen itself so that it can be checked without one.
 *
 * The screen asks the phone to silence what is ringing there and then tells what came of it. It must never
 * say "done" on its own word: the request travels over a link that is known to go deaf while looking alive,
 * so "the phone took it" is shown only when the phone has answered this very press.
 */
object QuietOnPhone {

    /** The phone's builds that answer a snooze at all; see `WatchControlCapabilities`. */
    const val ANSWERING_PROTOCOL = 3

    /** How long the answer is waited for. The two apps exchange a message in well under a second when linked. */
    const val ANSWER_TIMEOUT_MS = 10_000L

    data class Shown(val head: String, val note: String, val settled: Boolean, val failed: Boolean = false)

    val SENT = Shown(head = "Отправляю телефону…", note = "", settled = false)

    /** [request] is the timestamp of the press on screen; an answer to another press says nothing about this one. */
    fun answered(request: Long, result: EventData.SnoozeAlertResult): Shown? {
        if (result.timeStamp != request) return null
        val lines = mutableListOf("AAPS: звук тревоги выключен.")
        if (result.carbsHiddenMinutes > 0) lines += "Подсказка углеводов молчит ${result.carbsHiddenMinutes} мин."
        lines += if (result.xdripAsked) "xDrip: просьба отложить отправлена." else "xDrip на телефоне не найден."
        return Shown(head = "✓ Телефон принял", note = lines.joinToString("\n"), settled = true)
    }

    /** Nothing came back in time. A phone too old to answer may still have obeyed; a newer one did not hear. */
    fun unanswered(phoneProtocol: Int): Shown =
        if (phoneProtocol < ANSWERING_PROTOCOL)
            Shown(head = "Отправлено", note = "Эта сборка AAPS на телефоне не подтверждает получение.", settled = true)
        else
            Shown(head = "Телефон не ответил", note = "Звук там мог не выключиться. Проверьте связь и нажмите ещё раз.", settled = true, failed = true)
}
