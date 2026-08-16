package app.aion2keymacro.trigger

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import app.aion2keymacro.data.Macro
import app.aion2keymacro.data.MacroStore
import app.aion2keymacro.data.TriggerType
import app.aion2keymacro.inject.KeyInjectionEngine
import app.aion2keymacro.inject.MacroRuntime

/**
 * Input **capture**. Filters the volume key so a press can start a macro instead of changing the
 * volume, and hosts the floating trigger/indicator overlays.
 *
 * It never injects anything — output is [app.aion2keymacro.inject.ShizukuInjector]'s job. Keeping
 * capture and output apart is what lets this app avoid the touch-conflict problems of the
 * `dispatchGesture` approach entirely.
 */
class TriggerAccessibilityService : AccessibilityService() {

    /** The key we consumed a DOWN for, so its UP is consumed and delivered to the same macro. */
    private var consumingKeyCode: Int? = null

    private var lastEmergencyTapAt = 0L

    private val main = Handler(Looper.getMainLooper())

    private var floatingTrigger: FloatingTriggerOverlay? = null
    private var statusIndicator: StatusIndicatorOverlay? = null

    private val storeListener = MacroStore.Listener { main.post { syncOverlays() } }

    private val engineStateListener: (KeyInjectionEngine.State) -> Unit = { state ->
        floatingTrigger?.updateRunningState(state)
        statusIndicator?.update(state)
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                // The trigger's UP will never arrive once the screen is off — a WHILE_HELD loop
                // would run forever with keys down.
                MacroRuntime.emergencyStop("화면 꺼짐")
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        MacroRuntime.init(this)
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))

        floatingTrigger = FloatingTriggerOverlay(this)
        statusIndicator = StatusIndicatorOverlay(this)
        MacroStore.get(this).addListener(storeListener)
        MacroRuntime.addStateListener(engineStateListener)
        syncOverlays()

        Log.i(TAG, "accessibility service connected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // Losing the trigger source must never leave a key held.
        MacroRuntime.stop()
        teardown()
        Log.i(TAG, "accessibility service unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        MacroRuntime.stop()
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        runCatching { unregisterReceiver(screenOffReceiver) }
        MacroStore.get(this).removeListener(storeListener)
        MacroRuntime.removeStateListener(engineStateListener)
        floatingTrigger?.hide()
        statusIndicator?.hide()
        floatingTrigger = null
        statusIndicator = null
        instance = null
    }

    /**
     * The only event type this service subscribes to. Used as a cheap re-sync point: Shizuku can
     * become ready (or die) without the store changing, and a window switch is the moment the
     * overlays' correctness starts to matter again.
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) syncOverlays()
    }

    /**
     * Shows the floating trigger only when it is actually usable — armed, selected as the active
     * macro's trigger, and backed by a working Shizuku connection. A button that silently does
     * nothing is worse than no button.
     */
    private fun syncOverlays() {
        val store = MacroStore.get(this)
        val macro = store.activeMacro()

        val wantTrigger = store.enabled &&
            macro?.triggerType == TriggerType.FLOATING_BUTTON &&
            MacroRuntime.canRun()
        val wantIndicator = store.enabled

        floatingTrigger?.let { if (wantTrigger) it.show() else if (it.isShowing) it.hide() }
        statusIndicator?.let {
            if (wantIndicator) {
                it.show()
                it.update(MacroRuntime.engine.state)
            } else if (it.isShowing) {
                it.hide()
            }
        }
    }

    override fun onInterrupt() {
        MacroRuntime.stop()
    }

    /**
     * @return true to swallow the event (volume does not change), false to let it through.
     *
     * Every early `return false` here is deliberate: whenever the macro cannot or should not run,
     * the volume keys must behave exactly as they normally do.
     */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        // Verbose by default: if One UI's media volume panel turns out to win the race on real
        // hardware, this log is the first thing to check (`adb logcat -s TriggerAccessibility`).
        Log.v(
            TAG,
            "onKeyEvent code=${event.keyCode} action=${event.action} repeat=${event.repeatCount}",
        )

        val store = MacroStore.get(this)
        val macro = store.activeMacro()

        // 1) An in-flight press must always get its release, even if the master switch was turned
        //    off or the macro was edited while the key was down.
        if (event.action == KeyEvent.ACTION_UP && consumingKeyCode == event.keyCode) {
            consumingKeyCode = null
            if (macro != null) MacroRuntime.onTriggerUp(macro) else MacroRuntime.stop()
            return true
        }

        // 2) Emergency stop: double-tap the key opposite the trigger. Never consumed — the volume
        //    key it rides on keeps working normally.
        if (store.enabled &&
            event.keyCode == emergencyKeyCode(macro) &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0
        ) {
            val now = SystemClock.uptimeMillis()
            if (now - lastEmergencyTapAt <= EMERGENCY_DOUBLE_TAP_MS) {
                lastEmergencyTapAt = 0L
                MacroRuntime.emergencyStop("볼륨 키 두 번 누름")
            } else {
                lastEmergencyTapAt = now
            }
            return false
        }

        // 3) Trigger.
        if (!store.enabled || macro == null) return false
        if (macro.triggerType != TriggerType.VOLUME_KEY) return false
        if (event.keyCode != macro.triggerKeyCode) return false
        // Shizuku unusable: leave the key alone rather than swallowing it into a no-op.
        if (!MacroRuntime.canRun()) return false

        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    consumingKeyCode = event.keyCode
                    MacroRuntime.onTriggerDown(macro)
                }
                // Auto-repeats are consumed too, otherwise a long hold pops the volume panel.
                true
            }

            KeyEvent.ACTION_UP -> {
                consumingKeyCode = null
                MacroRuntime.onTriggerUp(macro)
                true
            }

            else -> false
        }
    }

    /**
     * The key that arms the emergency stop: whichever volume key is *not* the trigger, defaulting
     * to volume up when the active macro is not volume-triggered at all.
     */
    private fun emergencyKeyCode(macro: Macro?): Int =
        if (macro?.triggerType == TriggerType.VOLUME_KEY &&
            macro.triggerKeyCode == KeyEvent.KEYCODE_VOLUME_UP
        ) {
            KeyEvent.KEYCODE_VOLUME_DOWN
        } else {
            KeyEvent.KEYCODE_VOLUME_UP
        }

    companion object {
        private const val TAG = "TriggerAccessibility"
        private const val EMERGENCY_DOUBLE_TAP_MS = 400L

        @Volatile
        var instance: TriggerAccessibilityService? = null
            private set

        /** True when the user has actually enabled the service in system settings. */
        fun isEnabled(context: Context): Boolean {
            val expected = "${context.packageName}/${TriggerAccessibilityService::class.java.name}"
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            return enabledServices.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
