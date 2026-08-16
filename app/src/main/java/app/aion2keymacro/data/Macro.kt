package app.aion2keymacro.data

import android.view.InputDevice
import android.view.KeyEvent
import kotlinx.serialization.Serializable
import java.util.UUID

enum class StepType {
    /** DOWN, hold for [MacroStep.holdMs], then UP. The normal "tap a skill key" step. */
    KEY_PRESS,

    /** DOWN only — the key stays held until a matching KEY_UP or until the run stops. */
    KEY_DOWN,

    /** UP only — releases a key opened by KEY_DOWN. */
    KEY_UP,

    /** Pure wait for [MacroStep.delayMs]. */
    DELAY,
}

@Serializable
data class MacroStep(
    val type: StepType,
    /** `KeyEvent.KEYCODE_*`, used by KEY_PRESS / KEY_DOWN / KEY_UP. */
    val keyCode: Int = 0,
    /** KEY_PRESS only: DOWN→UP gap. Clamped to [HOLD_MS_MIN]..[HOLD_MS_MAX] at run time. */
    val holdMs: Long = 30,
    /** DELAY step duration, or the post-step wait of a KEY_PRESS. Clamped to 0..[DELAY_MS_MAX]. */
    val delayMs: Long = 0,
    /** Modifier state for combos, e.g. `KeyEvent.META_SHIFT_ON`. */
    val metaState: Int = 0,
) {
    /**
     * Clamped rather than validated: these values arrive from sliders and from JSON written by
     * older builds, and a macro that silently runs with a sane hold time is better than one that
     * throws on load.
     */
    fun holdMsClamped(): Long = holdMs.coerceIn(HOLD_MS_MIN, HOLD_MS_MAX)

    fun delayMsClamped(): Long = delayMs.coerceIn(0, DELAY_MS_MAX)

    companion object {
        const val HOLD_MS_MIN = 10L
        const val HOLD_MS_MAX = 500L
        const val DELAY_MS_MAX = 5000L
    }
}

enum class LoopMode {
    /** Run the sequence once per trigger press. */
    ONCE,

    /** Loop while the trigger is held; stop at the next step boundary on release. Default. */
    WHILE_HELD,

    /** Trigger press starts the loop, the next trigger press stops it. */
    TOGGLE,
}

enum class TriggerType { VOLUME_KEY, FLOATING_BUTTON }

@Serializable
data class Macro(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val steps: List<MacroStep> = emptyList(),
    val loopMode: LoopMode = LoopMode.WHILE_HELD,
    val triggerType: TriggerType = TriggerType.VOLUME_KEY,
    val triggerKeyCode: Int = KeyEvent.KEYCODE_VOLUME_DOWN,
    /** Gap between WHILE_HELD/TOGGLE repeats. Clamped to 0..[LOOP_GAP_MS_MAX]. */
    val loopGapMs: Long = 0,
    /** `InputDevice.SOURCE_KEYBOARD`; switchable to `SOURCE_GAMEPAD` if the game prefers pad input. */
    val injectSource: Int = InputDevice.SOURCE_KEYBOARD,
) {
    fun loopGapMsClamped(): Long = loopGapMs.coerceIn(0, LOOP_GAP_MS_MAX)

    /** True when the sequence should keep repeating until the trigger says otherwise. */
    fun isLooping(): Boolean = loopMode == LoopMode.WHILE_HELD || loopMode == LoopMode.TOGGLE

    companion object {
        const val LOOP_GAP_MS_MAX = 2000L
    }
}
