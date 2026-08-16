package app.aion2keymacro.trigger

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.WindowManager
import app.aion2keymacro.databinding.OverlayStatusIndicatorBinding
import app.aion2keymacro.inject.KeyInjectionEngine

/**
 * Small always-on badge telling the user whether the macro is armed and whether it is running.
 *
 * Not touchable: it is a readout, and it must never intercept a tap meant for the game underneath.
 * Worth having precisely because the dangerous failure mode of this app is silent — a macro still
 * looping, or keys still held, with the game in the foreground.
 */
class StatusIndicatorOverlay(private val service: AccessibilityService) {

    private val windowManager =
        service.getSystemService(AccessibilityService.WINDOW_SERVICE) as WindowManager

    private var binding: OverlayStatusIndicatorBinding? = null

    val isShowing: Boolean get() = binding != null

    fun show() {
        if (binding != null) return
        val view = OverlayStatusIndicatorBinding.inflate(LayoutInflater.from(service))

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 8
            y = 8
        }

        try {
            windowManager.addView(view.root, lp)
            binding = view
            update(KeyInjectionEngine.State.IDLE)
        } catch (t: Throwable) {
            Log.e(TAG, "could not add status indicator", t)
        }
    }

    fun hide() {
        val view = binding ?: return
        runCatching { windowManager.removeView(view.root) }
            .onFailure { Log.e(TAG, "could not remove status indicator", it) }
        binding = null
    }

    fun update(state: KeyInjectionEngine.State) {
        val dot = binding?.statusDot ?: return
        when (state) {
            KeyInjectionEngine.State.IDLE -> {
                dot.text = "매크로 대기"
                dot.setTextColor(Color.parseColor("#B0BEC5"))
            }

            KeyInjectionEngine.State.RUNNING -> {
                dot.text = "매크로 실행 중"
                dot.setTextColor(Color.parseColor("#9BE7A2"))
            }

            KeyInjectionEngine.State.STOPPING -> {
                dot.text = "매크로 정지 중"
                dot.setTextColor(Color.parseColor("#FFCC80"))
            }
        }
    }

    private companion object {
        const val TAG = "StatusIndicator"
    }
}
