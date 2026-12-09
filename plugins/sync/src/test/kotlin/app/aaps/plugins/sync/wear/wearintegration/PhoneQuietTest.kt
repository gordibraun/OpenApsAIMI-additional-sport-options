package app.aaps.plugins.sync.wear.wearintegration

import android.content.Context
import app.aaps.core.interfaces.aps.APSResult
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.interfaces.ui.UiInteraction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class PhoneQuietTest {

    private val loop = mock(Loop::class.java)
    private val ui = mock(UiInteraction::class.java)
    private lateinit var quiet: PhoneQuiet
    private var noticeShowing = false
    private var xdripAsked = 0
    private var xdripListens = true

    @BeforeEach fun setup() {
        quiet = PhoneQuiet(mock(Context::class.java), loop, ui, mock(AAPSLogger::class.java))
        quiet.carbsNoticeShowing = { noticeShowing }
        quiet.askXdripToSnooze = { xdripAsked++; xdripListens }
    }

    private fun theLoopAsksForCarbs(asks: Boolean) {
        val result = mock(APSResult::class.java)
        `when`(result.isCarbsRequired).thenReturn(asks)
        `when`(loop.lastRun).thenReturn(Loop.LastRun().apply { constraintsProcessed = result })
    }

    @Test fun `the alarm of AAPS is stopped and xDrip is asked, whatever else is going on`() {
        val answer = quiet.quiet(EventData.SnoozeAlert(1_000L))
        verify(ui).stopAlarm("Muted from wear")
        assertEquals(1, xdripAsked)
        assertTrue(answer.xdripAsked)
    }

    @Test fun `the answer names the press it answers`() {
        assertEquals(1_796_800_000_123L, quiet.quiet(EventData.SnoozeAlert(1_796_800_000_123L)).timeStamp)
    }

    @Test fun `nothing is done about carbohydrates when the loop asks for none`() {
        theLoopAsksForCarbs(false)
        val answer = quiet.quiet(EventData.SnoozeAlert(1_000L))
        verify(loop, never()).disableCarbSuggestions(anyInt())
        assertEquals(0, answer.carbsHiddenMinutes)
    }

    @Test fun `no loop run yet is not a request for carbohydrates`() {
        `when`(loop.lastRun).thenReturn(null)
        assertEquals(0, quiet.quiet(EventData.SnoozeAlert(1_000L)).carbsHiddenMinutes)
        verify(loop, never()).disableCarbSuggestions(anyInt())
    }

    @Test fun `the carbohydrates notice is put off as its own longest button does when the loop asks for carbohydrates`() {
        theLoopAsksForCarbs(true)
        val answer = quiet.quiet(EventData.SnoozeAlert(1_000L))
        verify(loop).disableCarbSuggestions(30)
        assertEquals(30, answer.carbsHiddenMinutes)
    }

    @Test fun `a notice still on the screen is put off though the last run no longer asks`() {
        theLoopAsksForCarbs(false)
        noticeShowing = true
        val answer = quiet.quiet(EventData.SnoozeAlert(1_000L))
        verify(loop).disableCarbSuggestions(30)
        assertEquals(30, answer.carbsHiddenMinutes)
    }

    @Test fun `xDrip that is not there is said so`() {
        xdripListens = false
        assertFalse(quiet.quiet(EventData.SnoozeAlert(1_000L)).xdripAsked)
    }

    @Test fun `a failure in one part does not keep the others from being done, and is not reported as done`() {
        theLoopAsksForCarbs(true)
        doThrow(IllegalStateException("no notification manager")).`when`(loop).disableCarbSuggestions(30)
        val answer = quiet.quiet(EventData.SnoozeAlert(1_000L))
        verify(ui).stopAlarm("Muted from wear")
        assertEquals(0, answer.carbsHiddenMinutes)
        assertEquals(1, xdripAsked)
        assertTrue(answer.xdripAsked)
    }

    @Test fun `xDrip that cannot be asked is said so, with the rest done`() {
        theLoopAsksForCarbs(true)
        quiet.askXdripToSnooze = { error("no package manager") }
        val answer = quiet.quiet(EventData.SnoozeAlert(1_000L))
        verify(loop).disableCarbSuggestions(30)
        assertEquals(30, answer.carbsHiddenMinutes)
        assertFalse(answer.xdripAsked)
    }

    @Test fun `a notification manager that cannot be read does not stop the quiet`() {
        theLoopAsksForCarbs(false)
        quiet.carbsNoticeShowing = { error("not available") }
        val answer = quiet.quiet(EventData.SnoozeAlert(1_000L))
        assertEquals(0, answer.carbsHiddenMinutes)
        assertTrue(answer.xdripAsked)
    }
}
