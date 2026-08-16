package app.aion2keymacro.inject

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import app.aion2keymacro.data.Macro
import app.aion2keymacro.data.MacroStore
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide owner of the single [KeyInjectionEngine], and the place every "stop everything now"
 * path converges on.
 *
 * The engine cannot live inside [app.aion2keymacro.trigger.TriggerAccessibilityService]: the
 * Activity's live-test button drives the same engine, and the service can be torn down and
 * reconnected by the system at any moment — a macro must not survive its trigger source as a
 * detached thread holding keys down. One singleton, one engine, one set of held keys.
 *
 * Safety wiring lives here so no caller can forget it:
 * - Shizuku binder death → stop + release + drop the cached proxy
 * - global enable turned off → stop + release
 * - injection failure → stop + release + turn the global enable off, so the UI forces the user back
 *   through the Shizuku status card instead of silently doing nothing
 */
object MacroRuntime {

    private const val TAG = "MacroRuntime"

    private lateinit var appContext: Context
    private val main = Handler(Looper.getMainLooper())

    val engine: KeyInjectionEngine by lazy { KeyInjectionEngine(ShizukuInjector) }

    private val stateListeners = CopyOnWriteArrayList<(KeyInjectionEngine.State) -> Unit>()

    @Volatile
    private var initialized = false

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku binder died — stopping")
        ShizukuInjector.invalidate()
        stop()
    }

    private val storeListener = MacroStore.Listener {
        if (!MacroStore.get(appContext).enabled) stop()
    }

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        appContext = context.applicationContext
        initialized = true

        engine.setListener(object : KeyInjectionEngine.Listener {
            override fun onStateChanged(state: KeyInjectionEngine.State) {
                stateListeners.forEach { main.post { it(state) } }
            }

            override fun onInjectionFailed(reason: String) {
                Log.w(TAG, "injection failed: $reason")
                // The engine has already released everything. Drop the master switch so the user
                // is sent back to the status card rather than pressing a dead trigger.
                MacroStore.get(appContext).enabled = false
                toast("주입 실패로 매크로를 중지했습니다.\n$reason")
            }
        })

        try {
            Shizuku.addBinderDeadListener(binderDeadListener)
        } catch (t: Throwable) {
            Log.e(TAG, "could not register Shizuku binder death listener", t)
        }
        MacroStore.get(appContext).addListener(storeListener)
    }

    fun addStateListener(listener: (KeyInjectionEngine.State) -> Unit) {
        stateListeners.addIfAbsent(listener)
    }

    fun removeStateListener(listener: (KeyInjectionEngine.State) -> Unit) {
        stateListeners.remove(listener)
    }

    fun isRunning(): Boolean = engine.isRunning()

    /**
     * True when a trigger press should be acted on: master switch on and Shizuku actually usable.
     *
     * Checked before consuming a key event, so a bad Shizuku state leaves the volume keys working
     * normally instead of swallowing them into a no-op.
     */
    fun canRun(): Boolean =
        initialized &&
            MacroStore.get(appContext).enabled &&
            ShizukuInjector.status(appContext) == ShizukuInjector.Status.READY

    fun onTriggerDown(macro: Macro) {
        if (!canRun()) return
        engine.onTriggerDown(macro)
    }

    fun onTriggerUp(macro: Macro) {
        // Not gated on canRun(): if the master switch flipped off mid-press, the release still has
        // to reach the engine so the loop actually stops.
        engine.onTriggerUp(macro)
    }

    /** Runs the macro once, ignoring its loop mode. Used by the editor's live-test button. */
    fun testOnce(macro: Macro): Boolean =
        engine.start(macro.copy(loopMode = app.aion2keymacro.data.LoopMode.ONCE))

    fun stop() {
        if (initialized) engine.stop()
    }

    /**
     * Emergency stop: master switch off, engine stopped, every held key released.
     *
     * Reachable from the double-tap gesture and from screen-off.
     */
    fun emergencyStop(reason: String) {
        Log.w(TAG, "emergency stop: $reason")
        if (initialized) MacroStore.get(appContext).enabled = false
        stop()
        toast("매크로 긴급 정지: $reason")
    }

    private fun toast(message: String) {
        if (!initialized) return
        main.post { Toast.makeText(appContext, message, Toast.LENGTH_LONG).show() }
    }
}
