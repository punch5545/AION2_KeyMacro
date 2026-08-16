package app.aion2keymacro

import app.aion2keymacro.data.Macro
import app.aion2keymacro.data.MacroStep
import app.aion2keymacro.data.StepType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Range clamping is the safety net behind the editor's free-typed timing fields: the text inputs
 * accept any digits and only normalize on focus loss, so anything out of range must still be
 * corrected before it reaches the engine.
 */
class MacroClampTest {

    private fun step(holdMs: Long = 30, delayMs: Long = 0) =
        MacroStep(StepType.KEY_PRESS, keyCode = 8, holdMs = holdMs, delayMs = delayMs)

    @Test
    fun holdIsClampedToItsRange() {
        assertEquals(MacroStep.HOLD_MS_MIN, step(holdMs = 0).holdMsClamped())
        assertEquals(MacroStep.HOLD_MS_MIN, step(holdMs = 3).holdMsClamped())
        assertEquals(MacroStep.HOLD_MS_MAX, step(holdMs = 99999).holdMsClamped())
        assertEquals(30L, step(holdMs = 30).holdMsClamped())
    }

    @Test
    fun delayIsClampedToItsRange() {
        assertEquals(0L, step(delayMs = 0).delayMsClamped())
        assertEquals(MacroStep.DELAY_MS_MAX, step(delayMs = 99999).delayMsClamped())
        assertEquals(120L, step(delayMs = 120).delayMsClamped())
    }

    @Test
    fun negativeValuesFromCorruptedDataAreClamped() {
        assertEquals(MacroStep.HOLD_MS_MIN, step(holdMs = -1).holdMsClamped())
        assertEquals(0L, step(delayMs = -1).delayMsClamped())
    }

    @Test
    fun loopGapIsClampedToItsRange() {
        val macro = Macro(id = "t", name = "t", steps = listOf(step()))
        assertEquals(0L, macro.copy(loopGapMs = -5).loopGapMsClamped())
        assertEquals(Macro.LOOP_GAP_MS_MAX, macro.copy(loopGapMs = 99999).loopGapMsClamped())
        assertEquals(250L, macro.copy(loopGapMs = 250).loopGapMsClamped())
    }
}
