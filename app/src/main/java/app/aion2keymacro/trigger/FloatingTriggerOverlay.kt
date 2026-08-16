package app.aion2keymacro.trigger

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import app.aion2keymacro.R
import app.aion2keymacro.data.MacroStore
import app.aion2keymacro.databinding.OverlayFloatingTriggerBinding
import app.aion2keymacro.inject.KeyInjectionEngine
import app.aion2keymacro.inject.MacroRuntime
import kotlin.math.roundToInt

/**
 * Draggable on-screen trigger button.
 *
 * Added as `TYPE_ACCESSIBILITY_OVERLAY` from the accessibility service's context, so the app needs
 * no `SYSTEM_ALERT_WINDOW` permission at all.
 *
 * The handle and the body are separate views (see the layout): pressing the body starts the macro,
 * dragging the handle moves the window. Combining them would make every reposition fire a skill
 * cycle.
 */
class FloatingTriggerOverlay(private val service: AccessibilityService) {

    private val windowManager =
        service.getSystemService(AccessibilityService.WINDOW_SERVICE) as WindowManager

    private var binding: OverlayFloatingTriggerBinding? = null
    private var params: WindowManager.LayoutParams? = null

    val isShowing: Boolean get() = binding != null

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (binding != null) return
        val store = MacroStore.get(service)
        val view = OverlayFloatingTriggerBinding.inflate(LayoutInflater.from(service))

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // NOT_FOCUSABLE keeps the game focused: the overlay must never steal input focus or
            // pop the soft keyboard. NOT_TOUCH_MODAL lets touches outside the button through.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = store.floatingX
            y = store.floatingY
        }

        view.triggerBody.setOnTouchListener { v, event -> onBodyTouch(v, event) }
        view.dragHandle.setOnTouchListener { _, event -> onHandleTouch(event) }

        try {
            windowManager.addView(view.root, lp)
            binding = view
            params = lp
            updateRunningState(MacroRuntime.engine.state)
        } catch (t: Throwable) {
            Log.e(TAG, "could not add floating trigger", t)
        }
    }

    fun hide() {
        val view = binding ?: return
        // A press could be in flight; never leave the engine running without its trigger on screen.
        MacroRuntime.stop()
        runCatching { windowManager.removeView(view.root) }
            .onFailure { Log.e(TAG, "could not remove floating trigger", it) }
        binding = null
        params = null
    }

    /** Tints the body while a macro is running, so the state is visible without the dashboard. */
    fun updateRunningState(state: KeyInjectionEngine.State) {
        val body = binding?.triggerBody ?: return
        body.setBackgroundResource(
            if (state == KeyInjectionEngine.State.IDLE) {
                R.drawable.bg_floating_body
            } else {
                R.drawable.bg_floating_body_active
            },
        )
    }

    private fun onBodyTouch(view: View, event: MotionEvent): Boolean {
        val macro = MacroStore.get(service).activeMacro() ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                MacroRuntime.onTriggerDown(macro)
                view.isPressed = true
            }

            // CANCEL matters as much as UP: the window manager cancels the gesture when the pointer
            // leaves the view or another window takes the stream, and a WHILE_HELD loop would
            // otherwise keep running with no way to release it.
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                MacroRuntime.onTriggerUp(macro)
                view.isPressed = false
            }
        }
        return true
    }

    private var dragStartX = 0
    private var dragStartY = 0
    private var touchStartX = 0f
    private var touchStartY = 0f

    private fun onHandleTouch(event: MotionEvent): Boolean {
        val lp = params ?: return false
        val view = binding?.root ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartX = lp.x
                dragStartY = lp.y
                touchStartX = event.rawX
                touchStartY = event.rawY
            }

            MotionEvent.ACTION_MOVE -> {
                lp.x = dragStartX + (event.rawX - touchStartX).roundToInt()
                lp.y = dragStartY + (event.rawY - touchStartY).roundToInt()
                runCatching { windowManager.updateViewLayout(view, lp) }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val store = MacroStore.get(service)
                store.floatingX = lp.x
                store.floatingY = lp.y
            }
        }
        return true
    }

    private companion object {
        const val TAG = "FloatingTrigger"
    }
}
