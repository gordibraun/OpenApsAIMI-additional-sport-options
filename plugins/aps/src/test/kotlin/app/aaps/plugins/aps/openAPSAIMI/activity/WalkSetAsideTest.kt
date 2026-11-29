package app.aaps.plugins.aps.openAPSAIMI.activity

import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.TE
import app.aaps.core.objects.activity.ActivityPlanCalculator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What the loop makes of a walk the owner entered, once glucose is already high and still rising: nothing.
 * 23.11.2026: lunch at 12:10, a walk entered at 12:20; at 12:54 glucose 186, +8 in five minutes, on its way to 264.
 */
class WalkSetAsideTest {

    private val start = 1_800_000_000_000L
    private fun minutes(m: Int) = m * 60_000L

    private fun session(mode: String, duration: Int): TE = TE(
        timestamp = start, type = TE.Type.EXERCISE, duration = minutes(duration), glucoseUnit = GlucoseUnit.MGDL,
        note = ActivityPlanCalculator.note(mode, ActivityPlanCalculator.effectPercent(mode), 0, duration, ActivityPlanCalculator.tailMinutes(mode, duration), 0, "fast")
    )

    /** The loop's context [minutesIn] minutes after the start of the session. */
    private fun context(mode: String, minutesIn: Int) = ActivityManager().process(
        steps5min = 0, steps10min = 0, avgHr = 60.0, avgHrResting = 60.0, therapyEvents = listOf(session(mode, 30)), now = start + minutes(minutesIn),
        profileBasalUph = 1.0, profileIsfMgdl = 45.0
    )

    @Test fun `a walk and its tail hold new insulin back - that is what is set aside`() {
        // The premise of everything below: in the walk and half an hour into its tail the context does hold insulin back.
        for (minutesIn in listOf(10, 34, 60)) {
            val ctx = context("WALK", minutesIn)
            assertEquals("WALK", ctx.manualMode)
            assertTrue(ctx.newInsulinFactor < 0.999, "minute $minutesIn: new insulin x${ctx.newInsulinFactor}")
        }
    }

    @Test fun `at 186 and rising the walk is set aside and the loop sees rest`() {
        val entered = context("WALK", 34)
        val used = entered.unlessWalkSetAside(186.0, 8.0)
        assertNull(used.manualMode)
        assertEquals(ActivityState.REST, used.state)
        assertEquals(1.0, used.newInsulinFactor)
        assertEquals(1.0, used.isfMultiplier)
        assertEquals(0.0, used.glucoseUseMgdlPer5m)
        assertEquals(0.0, used.effectFraction)
        assertEquals(false, used.isRecovery)
        assertEquals(false, used.protectionMode)
        assertEquals(0, used.tailRemainingMinutes)
    }

    @Test fun `below 180, or no longer rising, the walk stands as entered`() {
        val entered = context("WALK", 34)
        assertSame(entered, entered.unlessWalkSetAside(170.0, 8.0))
        assertSame(entered, entered.unlessWalkSetAside(230.0, 0.0))
        assertSame(entered, entered.unlessWalkSetAside(230.0, -5.0))
    }

    @Test fun `a sport session stands whatever glucose does`() {
        val entered = context("SPORT", 34)
        assertNotNull(entered.manualMode)
        assertSame(entered, entered.unlessWalkSetAside(240.0, 12.0))
    }

    @Test fun `with nothing entered there is nothing to set aside`() {
        val rest = ActivityContext()
        assertSame(rest, rest.unlessWalkSetAside(240.0, 12.0))
    }
}
