package app.aaps.wear.interaction.actions

import app.aaps.core.interfaces.rx.weardata.EventData
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QuietOnPhoneTest {

    @Test
    fun `while the phone has not answered the screen claims nothing`() {
        assertFalse(QuietOnPhone.SENT.settled)
        assertFalse(QuietOnPhone.SENT.head.contains("принял"))
    }

    @Test
    fun `the phone's answer to this press is shown with what it silenced`() {
        val shown = QuietOnPhone.answered(5_000L, EventData.SnoozeAlertResult(timeStamp = 5_000L, carbsHiddenMinutes = 30, xdripAsked = true))!!
        assertTrue(shown.settled)
        assertFalse(shown.failed)
        assertEquals("✓ Телефон принял", shown.head)
        assertEquals("AAPS: звук тревоги выключен.\nПодсказка углеводов молчит 30 мин.\nxDrip: просьба отложить отправлена.", shown.note)
    }

    @Test
    fun `carbohydrates are not mentioned when no notice was ringing, and a missing xDrip is said`() {
        val shown = QuietOnPhone.answered(5_000L, EventData.SnoozeAlertResult(timeStamp = 5_000L))!!
        assertEquals("AAPS: звук тревоги выключен.\nxDrip на телефоне не найден.", shown.note)
    }

    @Test
    fun `an answer to an earlier press says nothing about this one`() {
        assertNull(QuietOnPhone.answered(9_000L, EventData.SnoozeAlertResult(timeStamp = 5_000L, xdripAsked = true)))
    }

    @Test
    fun `silence from a phone that answers is a failure the owner must see`() {
        val shown = QuietOnPhone.unanswered(phoneProtocol = QuietOnPhone.ANSWERING_PROTOCOL)
        assertTrue(shown.failed)
        assertEquals("Телефон не ответил", shown.head)
    }

    @Test
    fun `silence from a phone too old to answer is not called a failure`() {
        val shown = QuietOnPhone.unanswered(phoneProtocol = 2)
        assertFalse(shown.failed)
        assertTrue(shown.settled)
        assertEquals("Отправлено", shown.head)
    }

    @Test
    fun `the answer survives the trip between the two apps`() {
        val sent = EventData.SnoozeAlertResult(timeStamp = 1_796_800_000_123L, carbsHiddenMinutes = 30, xdripAsked = true)
        assertEquals(sent, EventData.deserialize(sent.serialize()))
    }
}
