package app.aion2keymacro

import app.aion2keymacro.inject.KeyAction
import app.aion2keymacro.inject.KeyInjector
import java.util.concurrent.CopyOnWriteArrayList

/** One recorded injection. */
data class InjectedEvent(
    val action: KeyAction,
    val keyCode: Int,
    val metaState: Int,
    val source: Int,
    val downTime: Long,
)

/**
 * Recording stand-in for [app.aion2keymacro.inject.ShizukuInjector].
 *
 * Keeps the engine tests on a plain JVM: no Android framework, no Shizuku, no real input.
 */
class FakeKeyInjector : KeyInjector {

    val events = CopyOnWriteArrayList<InjectedEvent>()

    /** When set, every injection from this call index onward fails. */
    @Volatile
    var failFromIndex: Int = Int.MAX_VALUE

    @Volatile
    override var lastError: String? = null

    override fun injectKey(
        action: KeyAction,
        keyCode: Int,
        metaState: Int,
        source: Int,
        downTime: Long,
    ): Boolean {
        if (events.size >= failFromIndex) {
            lastError = "fake failure"
            return false
        }
        events.add(InjectedEvent(action, keyCode, metaState, source, downTime))
        return true
    }

    fun pairs(): List<Pair<KeyAction, Int>> = events.map { it.action to it.keyCode }

    fun downCount(keyCode: Int): Int =
        events.count { it.action == KeyAction.DOWN && it.keyCode == keyCode }
}
