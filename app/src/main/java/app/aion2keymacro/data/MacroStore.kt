package app.aion2keymacro.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import android.view.KeyEvent
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.concurrent.CopyOnWriteArrayList

/**
 * SharedPreferences + JSON persistence for macros and global settings.
 *
 * Process-wide singleton: the Activity and the AccessibilityService live in the same process but
 * are separate components, and both must see the same state the instant it changes — flipping the
 * global toggle in the UI has to stop a running macro immediately. Writes are committed
 * synchronously (`commit`, not `apply`) for the same reason: the toggle is a safety control.
 */
class MacroStore private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Explicit serializer: unambiguous across kotlinx-serialization versions. */
    private val macroListSerializer = ListSerializer(Macro.serializer())

    private val listeners = CopyOnWriteArrayList<Listener>()

    fun interface Listener {
        fun onStoreChanged()
    }

    init {
        if (!prefs.contains(KEY_MACROS)) seedDefaults()
    }

    // -----------------------------------------------------------------------------------------
    // Global settings
    // -----------------------------------------------------------------------------------------

    /**
     * Master switch. While false the accessibility service consumes nothing and the engine never
     * starts, so volume keys behave completely normally.
     */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).commit()
            notifyChanged()
        }

    var activeMacroId: String?
        get() = prefs.getString(KEY_ACTIVE_ID, null)
        set(value) {
            prefs.edit().putString(KEY_ACTIVE_ID, value).commit()
            notifyChanged()
        }

    /**
     * Last position of the floating trigger, in window-manager coordinates.
     *
     * Written on every drag release, so it uses `apply` and does not notify listeners — nudging the
     * button must not trigger a dashboard rebuild.
     */
    var floatingX: Int
        get() = prefs.getInt(KEY_FLOATING_X, 0)
        set(value) = prefs.edit().putInt(KEY_FLOATING_X, value).apply()

    var floatingY: Int
        get() = prefs.getInt(KEY_FLOATING_Y, 300)
        set(value) = prefs.edit().putInt(KEY_FLOATING_Y, value).apply()

    // -----------------------------------------------------------------------------------------
    // Macros
    // -----------------------------------------------------------------------------------------

    fun macros(): List<Macro> {
        val raw = prefs.getString(KEY_MACROS, null) ?: return emptyList()
        return try {
            json.decodeFromString(macroListSerializer, raw)
        } catch (t: Throwable) {
            // Corrupt or incompatible payload: better to start clean than to leave the app unable
            // to open at all.
            Log.e(TAG, "macro list unreadable, resetting", t)
            emptyList()
        }
    }

    fun activeMacro(): Macro? {
        val macros = macros()
        val id = activeMacroId
        return macros.firstOrNull { it.id == id } ?: macros.firstOrNull()
    }

    fun upsert(macro: Macro) {
        val macros = macros().toMutableList()
        val index = macros.indexOfFirst { it.id == macro.id }
        if (index >= 0) macros[index] = macro else macros.add(macro)
        writeMacros(macros)
    }

    fun delete(id: String) {
        writeMacros(macros().filterNot { it.id == id })
        if (activeMacroId == id) activeMacroId = macros().firstOrNull()?.id
    }

    private fun writeMacros(macros: List<Macro>) {
        prefs.edit().putString(KEY_MACROS, json.encodeToString(macroListSerializer, macros)).commit()
        notifyChanged()
    }

    private fun seedDefaults() {
        val sample = Macro(
            name = "기본 스킬 사이클 (1-2-3)",
            steps = listOf(
                MacroStep(StepType.KEY_PRESS, keyCode = KeyEvent.KEYCODE_1, holdMs = 30, delayMs = 120),
                MacroStep(StepType.KEY_PRESS, keyCode = KeyEvent.KEYCODE_2, holdMs = 30, delayMs = 120),
                MacroStep(StepType.KEY_PRESS, keyCode = KeyEvent.KEYCODE_3, holdMs = 30, delayMs = 200),
            ),
            loopMode = LoopMode.WHILE_HELD,
            triggerType = TriggerType.VOLUME_KEY,
            triggerKeyCode = KeyEvent.KEYCODE_VOLUME_DOWN,
        )
        prefs.edit()
            .putString(KEY_MACROS, json.encodeToString(macroListSerializer, listOf(sample)))
            .putString(KEY_ACTIVE_ID, sample.id)
            .putBoolean(KEY_ENABLED, false)
            .commit()
    }

    // -----------------------------------------------------------------------------------------
    // Change notification
    // -----------------------------------------------------------------------------------------

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        listeners.forEach {
            try {
                it.onStoreChanged()
            } catch (t: Throwable) {
                Log.e(TAG, "store listener threw", t)
            }
        }
    }

    companion object {
        private const val TAG = "MacroStore"
        private const val PREFS_NAME = "aion2_keymacro"
        private const val KEY_MACROS = "macros"
        private const val KEY_ACTIVE_ID = "active_macro_id"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_FLOATING_X = "floating_x"
        private const val KEY_FLOATING_Y = "floating_y"

        @Volatile
        private var instance: MacroStore? = null

        fun get(context: Context): MacroStore =
            instance ?: synchronized(this) {
                instance ?: MacroStore(context.applicationContext).also { instance = it }
            }
    }
}
