package app.aion2keymacro.inject

/**
 * Key action injected into the system.
 *
 * Deliberately *not* [android.view.KeyEvent.ACTION_DOWN]/`ACTION_UP` ints: the engine
 * ([KeyInjectionEngine]) must stay free of Android framework types so it can be unit tested on
 * a plain JVM. The mapping to the framework constants happens inside [ShizukuInjector].
 */
enum class KeyAction { DOWN, UP }

/**
 * Abstraction over "put a keyboard key event into the system".
 *
 * The only production implementation is [ShizukuInjector]; unit tests substitute a recording fake.
 */
interface KeyInjector {

    /**
     * Injects a single key [action].
     *
     * @param downTime uptime millis of the DOWN event that opened this key's press. The matching UP
     *   **must** reuse the same value so the framework/game sees one coherent press.
     * @return true when the event was accepted by the system, false otherwise. A false return is
     *   treated by the engine as a fatal injection failure (stop + release everything).
     */
    fun injectKey(
        action: KeyAction,
        keyCode: Int,
        metaState: Int,
        source: Int,
        downTime: Long,
    ): Boolean

    /** Human-readable reason the last injection failed, surfaced by the engine and the UI. */
    val lastError: String?
        get() = null
}
