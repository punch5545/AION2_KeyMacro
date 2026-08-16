package app.aion2keymacro.inject

import android.os.SystemClock
import android.util.Log
import app.aion2keymacro.data.LoopMode
import app.aion2keymacro.data.Macro
import app.aion2keymacro.data.MacroStep
import app.aion2keymacro.data.StepType
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/**
 * Runs a macro's key sequence and cleans up safely on every stop path.
 *
 * This class is the heart of the app.
 *
 * ## Implementation rules (from the spec, section 7 — verbatim)
 * - **Stop safety is top priority**: no matter how it stops (trigger up, toggle, enable off,
 *   Shizuku death, screen off, exception), `releaseAllHeld()` MUST run. Wrap in try/finally. A key
 *   left down freezes the character or jams a skill in-game
 * - `sleepInterruptible`: wrap `Thread.sleep` catching InterruptedException, and return immediately
 *   on interrupt (stop responsiveness). Use target-time-based (SystemClock) correction to minimize
 *   accumulated delay drift
 * - LoopMode:
 *   - ONCE: run the sequence once, then IDLE
 *   - WHILE_HELD: start on trigger down, stop on trigger up. Stop at a step boundary (must finish
 *     the UP of the current KEY_PRESS)
 *   - TOGGLE: trigger down toggles. If ON, loop indefinitely like WHILE_HELD; stop on the next
 *     trigger down
 * - On injection-failure callback, stop() + releaseAllHeld()
 *
 * ## Threading
 * One dedicated worker thread owns the entire run. [start] and [stop] are safe to call from any
 * thread — including the AccessibilityService key-event thread, where they must never block, so
 * neither of them waits for the worker.
 *
 * [start] is ignored unless the engine is [State.IDLE]. In particular a TOGGLE press that arrives
 * while a previous run is still in [State.STOPPING] is dropped rather than queued. [stop] interrupts
 * the worker's sleep, so STOPPING normally lasts well under a millisecond — long enough to matter
 * only if injection itself is hanging, in which case dropping the press is the right call anyway.
 */
class KeyInjectionEngine(
    private val injector: KeyInjector,
    /** Monotonic millisecond clock. Overridden in unit tests, which have no Android framework. */
    private val clock: () -> Long = { SystemClock.uptimeMillis() },
) {

    enum class State { IDLE, RUNNING, STOPPING }

    interface Listener {
        fun onStateChanged(state: State) {}

        /** Injection failed fatally; the engine has already stopped and released every held key. */
        fun onInjectionFailed(reason: String) {}
    }

    /** A key currently DOWN and not yet UP, remembered so the UP can mirror the DOWN exactly. */
    private data class HeldKey(val keyCode: Int, val metaState: Int, val source: Int, val downTime: Long)

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    private var stopRequested = false

    @Volatile
    private var workerThread: Thread? = null

    /**
     * Insertion-ordered so [releaseAllHeld] can release in reverse (LIFO), which keeps modifier
     * combos well-formed: a Shift held around "1" is released after the "1", never before.
     * Guarded by `this`.
     */
    private val heldKeys = LinkedHashMap<Int, HeldKey>()

    @Volatile
    private var listener: Listener? = null

    private val worker = Executors.newSingleThreadExecutor(ThreadFactory { runnable ->
        Thread(runnable, "KeyInjectionEngine").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            workerThread = this
        }
    })

    /**
     * Ideal schedule position, advanced by each step's nominal duration rather than by the actual
     * elapsed time. Sleeping until this instead of for a fixed duration stops per-step overshoot
     * (scheduler jitter + binder round-trips) from accumulating over a long-running loop.
     */
    private var timeline = 0L

    fun setListener(listener: Listener?) {
        this.listener = listener
    }

    /** Key codes currently held down. Exposed for the UI and for tests asserting clean stops. */
    fun heldKeyCodes(): Set<Int> = synchronized(this) { heldKeys.keys.toSet() }

    fun isRunning(): Boolean = state == State.RUNNING

    // ---------------------------------------------------------------------------------------
    // Trigger-facing API
    // ---------------------------------------------------------------------------------------

    /**
     * Handles a trigger press (volume key DOWN, floating button DOWN).
     *
     * Encapsulates the per-[LoopMode] semantics so trigger sources stay dumb.
     */
    fun onTriggerDown(macro: Macro) {
        when (macro.loopMode) {
            LoopMode.ONCE, LoopMode.WHILE_HELD -> start(macro)
            LoopMode.TOGGLE -> if (state == State.IDLE) start(macro) else stop()
        }
    }

    /** Handles a trigger release. Only WHILE_HELD reacts; ONCE and TOGGLE ignore it by design. */
    fun onTriggerUp(macro: Macro) {
        if (macro.loopMode == LoopMode.WHILE_HELD) stop()
    }

    // ---------------------------------------------------------------------------------------
    // Core
    // ---------------------------------------------------------------------------------------

    /**
     * Starts a run. No-op (returns false) if a run is already in flight — the engine never
     * re-enters.
     */
    @Synchronized
    fun start(macro: Macro): Boolean {
        if (state != State.IDLE) return false
        if (macro.steps.isEmpty()) return false
        stopRequested = false
        setState(State.RUNNING)
        worker.execute { runMacro(macro) }
        return true
    }

    /**
     * Requests a stop and wakes the worker immediately.
     *
     * Returns without waiting: callers include the AccessibilityService key-event path, which must
     * not block. The run finishes the current step (so a KEY_PRESS always emits its UP), releases
     * everything, and returns to [State.IDLE].
     */
    fun stop() {
        if (state == State.IDLE) return
        stopRequested = true
        if (state == State.RUNNING) setState(State.STOPPING)
        workerThread?.interrupt()
    }

    /** Shuts the worker down for good. Releases any held key first. */
    fun shutdown() {
        stop()
        worker.shutdownNow()
    }

    private fun runMacro(macro: Macro) {
        // A stop() that landed between runs may have left the interrupt flag set; clear it so the
        // first sleep of this run is not cancelled by the previous run's stop.
        Thread.interrupted()
        timeline = clock()
        var failure: String? = null

        try {
            do {
                for (step in macro.steps) {
                    if (stopRequested) break
                    if (!executeStep(step, macro)) {
                        failure = injector.lastError ?: "키 이벤트 주입에 실패했습니다"
                        stopRequested = true
                        break
                    }
                }
                if (!macro.isLooping() || stopRequested) break
                val gap = macro.loopGapMsClamped()
                if (gap > 0 && !waitFor(gap)) break
            } while (true)
        } catch (t: Throwable) {
            // Never let an unexpected throw skip the release below.
            failure = "매크로 실행 중 오류: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "macro run aborted", t)
        } finally {
            releaseAllHeld(macro.injectSource)
            // Drop any interrupt raised by stop() so the pooled worker thread starts the next run
            // clean.
            Thread.interrupted()
            stopRequested = false
            setState(State.IDLE)
        }

        failure?.let {
            Log.w(TAG, "run ended with failure: $it")
            listener?.onInjectionFailed(it)
        }
    }

    /** @return false when injection failed and the run must abort. */
    private fun executeStep(step: MacroStep, macro: Macro): Boolean = when (step.type) {
        StepType.KEY_PRESS -> {
            val downTime = clock()
            if (!press(step, macro, downTime)) {
                false
            } else {
                // Wait for the hold, then send UP even if the wait was cut short by stop(): the
                // spec requires a KEY_PRESS to always finish its UP.
                waitFor(step.holdMsClamped())
                val up = injectUp(step.keyCode, step.metaState, macro.injectSource, downTime)
                if (up && step.delayMsClamped() > 0) waitFor(step.delayMsClamped())
                up
            }
        }

        StepType.KEY_DOWN -> {
            val downTime = clock()
            press(step, macro, downTime).also {
                if (it && step.delayMsClamped() > 0) waitFor(step.delayMsClamped())
            }
        }

        StepType.KEY_UP -> {
            val held = synchronized(this) { heldKeys[step.keyCode] }
            val downTime = held?.downTime ?: clock()
            val meta = held?.metaState ?: step.metaState
            injectUp(step.keyCode, meta, macro.injectSource, downTime).also {
                if (it && step.delayMsClamped() > 0) waitFor(step.delayMsClamped())
            }
        }

        StepType.DELAY -> {
            waitFor(step.delayMsClamped())
            true
        }
    }

    private fun press(step: MacroStep, macro: Macro, downTime: Long): Boolean {
        val ok = injector.injectKey(
            KeyAction.DOWN, step.keyCode, step.metaState, macro.injectSource, downTime,
        )
        if (ok) {
            synchronized(this) {
                heldKeys[step.keyCode] =
                    HeldKey(step.keyCode, step.metaState, macro.injectSource, downTime)
            }
        }
        return ok
    }

    private fun injectUp(keyCode: Int, meta: Int, source: Int, downTime: Long): Boolean {
        val ok = injector.injectKey(KeyAction.UP, keyCode, meta, source, downTime)
        // Forget the key either way: if the UP could not be delivered, retrying it during
        // releaseAllHeld would fail for the same reason, and keeping it would wedge the engine.
        synchronized(this) { heldKeys.remove(keyCode) }
        return ok
    }

    /**
     * Sends UP for every key still held, newest first.
     *
     * Runs from a `finally`, so it must not throw and must not depend on the run having gone well.
     * The map is cleared unconditionally: if the injector is dead, the keys are unreleasable and
     * holding onto them would only block the next run.
     */
    fun releaseAllHeld(source: Int) {
        val pending = synchronized(this) {
            val copy = heldKeys.values.toList().asReversed()
            heldKeys.clear()
            copy
        }
        if (pending.isEmpty()) return
        val now = clock()
        for (key in pending) {
            try {
                val ok = injector.injectKey(
                    KeyAction.UP, key.keyCode, key.metaState, key.source, now,
                )
                if (!ok) Log.w(TAG, "releaseAllHeld: UP rejected for keyCode=${key.keyCode}")
            } catch (t: Throwable) {
                Log.e(TAG, "releaseAllHeld: UP threw for keyCode=${key.keyCode}", t)
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Timing
    // ---------------------------------------------------------------------------------------

    /**
     * Advances the ideal [timeline] by [durationMs] and sleeps until it.
     *
     * @return false if the wait was cut short by a stop request or an interrupt.
     */
    private fun waitFor(durationMs: Long): Boolean {
        if (durationMs <= 0) return !stopRequested
        timeline += durationMs
        val now = clock()
        // If real time has run far past the ideal schedule (slow binder, scheduler starvation),
        // resync instead of firing a burst of already-expired steps back to back.
        if (now - timeline > RESYNC_THRESHOLD_MS) timeline = now
        return sleepUntil(timeline)
    }

    /** @return false if interrupted or stop-requested before [deadline]. */
    private fun sleepUntil(deadline: Long): Boolean {
        while (true) {
            if (stopRequested) return false
            val remaining = deadline - clock()
            if (remaining <= 0) return true
            try {
                Thread.sleep(remaining.coerceAtMost(MAX_SLEEP_SLICE_MS))
            } catch (e: InterruptedException) {
                // Re-arm the flag for anything upstream, then bail out immediately: stop
                // responsiveness beats finishing the wait.
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    private fun setState(next: State) {
        if (state == next) return
        state = next
        listener?.onStateChanged(next)
    }

    private companion object {
        const val TAG = "KeyInjectionEngine"

        /** Sleep in slices so a missed interrupt still costs at most this much stop latency. */
        const val MAX_SLEEP_SLICE_MS = 25L

        /** How far behind schedule we tolerate before abandoning drift correction. */
        const val RESYNC_THRESHOLD_MS = 250L
    }
}