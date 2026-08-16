package app.aion2keymacro

import app.aion2keymacro.data.LoopMode
import app.aion2keymacro.data.Macro
import app.aion2keymacro.data.MacroStep
import app.aion2keymacro.data.StepType
import app.aion2keymacro.data.TriggerType
import app.aion2keymacro.inject.KeyAction
import app.aion2keymacro.inject.KeyInjectionEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Engine behaviour on a plain JVM: injection is faked, the clock is a real monotonic source, and
 * sleeps are real but short — so interrupt/stop semantics are exercised for real rather than
 * simulated.
 */
class KeyInjectionEngineTest {

    private lateinit var injector: FakeKeyInjector
    private lateinit var engine: KeyInjectionEngine

    private val failures = mutableListOf<String>()
    private val stateChanges = mutableListOf<KeyInjectionEngine.State>()

    private companion object {
        const val KEY_A = 8   // KEYCODE_1
        const val KEY_B = 9   // KEYCODE_2
        const val KEY_C = 10  // KEYCODE_3
        const val SOURCE_KEYBOARD = 0x00000101
    }

    @Before
    fun setUp() {
        injector = FakeKeyInjector()
        engine = KeyInjectionEngine(injector) { System.nanoTime() / 1_000_000 }
        engine.setListener(object : KeyInjectionEngine.Listener {
            override fun onStateChanged(state: KeyInjectionEngine.State) {
                synchronized(stateChanges) { stateChanges.add(state) }
            }

            override fun onInjectionFailed(reason: String) {
                synchronized(failures) { failures.add(reason) }
            }
        })
    }

    @After
    fun tearDown() {
        engine.shutdown()
    }

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

    private fun press(keyCode: Int, holdMs: Long = 10, delayMs: Long = 0) =
        MacroStep(StepType.KEY_PRESS, keyCode = keyCode, holdMs = holdMs, delayMs = delayMs)

    private fun macro(
        vararg steps: MacroStep,
        loopMode: LoopMode = LoopMode.ONCE,
        loopGapMs: Long = 0,
    ) = Macro(
        id = "test",
        name = "test",
        steps = steps.toList(),
        loopMode = loopMode,
        triggerType = TriggerType.VOLUME_KEY,
        loopGapMs = loopGapMs,
        injectSource = SOURCE_KEYBOARD,
    )

    private fun awaitIdle(timeoutMs: Long = 3000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (engine.state == KeyInjectionEngine.State.IDLE) return
            Thread.sleep(2)
        }
        throw AssertionError("engine did not return to IDLE within ${timeoutMs}ms (state=${engine.state})")
    }

    private fun awaitEvents(count: Int, timeoutMs: Long = 3000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (injector.events.size >= count) return
            Thread.sleep(2)
        }
        throw AssertionError("expected >= $count events, got ${injector.events.size}")
    }

    /** Every key that went DOWN must have come back UP. This is the stuck-key invariant. */
    private fun assertNoKeyLeftDown() {
        assertTrue("heldKeys must be empty, was ${engine.heldKeyCodes()}", engine.heldKeyCodes().isEmpty())
        val balance = mutableMapOf<Int, Int>()
        injector.events.forEach { e ->
            balance[e.keyCode] = (balance[e.keyCode] ?: 0) + if (e.action == KeyAction.DOWN) 1 else -1
        }
        balance.forEach { (key, net) ->
            assertEquals("keyCode $key left unbalanced (net DOWNs)", 0, net)
        }
    }

    // -----------------------------------------------------------------------------------------
    // Sequence execution
    // -----------------------------------------------------------------------------------------

    @Test
    fun onceRunsEveryStepInOrderThenGoesIdle() {
        engine.start(macro(press(KEY_A), press(KEY_B), press(KEY_C)))
        awaitIdle()

        assertEquals(
            listOf(
                KeyAction.DOWN to KEY_A, KeyAction.UP to KEY_A,
                KeyAction.DOWN to KEY_B, KeyAction.UP to KEY_B,
                KeyAction.DOWN to KEY_C, KeyAction.UP to KEY_C,
            ),
            injector.pairs(),
        )
        assertNoKeyLeftDown()
        assertEquals(KeyInjectionEngine.State.IDLE, engine.state)
    }

    @Test
    fun keyPressUpReusesTheDownTimeOfItsDown() {
        engine.start(macro(press(KEY_A, holdMs = 20)))
        awaitIdle()

        assertEquals(2, injector.events.size)
        val down = injector.events[0]
        val up = injector.events[1]
        assertEquals(KeyAction.DOWN, down.action)
        assertEquals(KeyAction.UP, up.action)
        assertEquals("UP must carry the DOWN's downTime", down.downTime, up.downTime)
        assertEquals(SOURCE_KEYBOARD, down.source)
    }

    @Test
    fun metaStateIsCarriedOnBothDownAndUp() {
        val shift = 0x1 // META_SHIFT_ON
        engine.start(macro(MacroStep(StepType.KEY_PRESS, keyCode = KEY_A, metaState = shift)))
        awaitIdle()

        assertEquals(2, injector.events.size)
        assertTrue(injector.events.all { it.metaState == shift })
    }

    @Test
    fun holdAndDelayAreActuallyWaited() {
        val start = System.currentTimeMillis()
        engine.start(macro(press(KEY_A, holdMs = 60, delayMs = 60)))
        awaitIdle()
        val elapsed = System.currentTimeMillis() - start

        assertTrue("expected >= 120ms of waiting, took ${elapsed}ms", elapsed >= 110)
    }

    @Test
    fun delayStepWaitsWithoutInjectingAnything() {
        engine.start(macro(MacroStep(StepType.DELAY, delayMs = 30)))
        awaitIdle()
        assertTrue(injector.events.isEmpty())
    }

    @Test
    fun emptyMacroIsRejected() {
        assertFalse(engine.start(macro()))
        assertEquals(KeyInjectionEngine.State.IDLE, engine.state)
    }

    // -----------------------------------------------------------------------------------------
    // Held keys / stop safety
    // -----------------------------------------------------------------------------------------

    @Test
    fun keyDownWithoutKeyUpIsReleasedWhenTheRunEnds() {
        engine.start(macro(MacroStep(StepType.KEY_DOWN, keyCode = KEY_A), press(KEY_B)))
        awaitIdle()

        assertEquals(
            listOf(
                KeyAction.DOWN to KEY_A,
                KeyAction.DOWN to KEY_B, KeyAction.UP to KEY_B,
                KeyAction.UP to KEY_A,
            ),
            injector.pairs(),
        )
        assertNoKeyLeftDown()
    }

    @Test
    fun explicitKeyUpReleasesAKeyDownAndReusesItsDownTime() {
        engine.start(
            macro(
                MacroStep(StepType.KEY_DOWN, keyCode = KEY_A),
                MacroStep(StepType.DELAY, delayMs = 10),
                MacroStep(StepType.KEY_UP, keyCode = KEY_A),
            )
        )
        awaitIdle()

        assertEquals(listOf(KeyAction.DOWN to KEY_A, KeyAction.UP to KEY_A), injector.pairs())
        assertEquals(injector.events[0].downTime, injector.events[1].downTime)
        assertNoKeyLeftDown()
    }

    @Test
    fun heldKeysAreReleasedNewestFirst() {
        engine.start(
            macro(
                MacroStep(StepType.KEY_DOWN, keyCode = KEY_A),
                MacroStep(StepType.KEY_DOWN, keyCode = KEY_B),
            )
        )
        awaitIdle()

        assertEquals(
            listOf(
                KeyAction.DOWN to KEY_A, KeyAction.DOWN to KEY_B,
                KeyAction.UP to KEY_B, KeyAction.UP to KEY_A,
            ),
            injector.pairs(),
        )
    }

    @Test
    fun stopMidHoldStillEmitsTheMatchingUpAndReturnsPromptly() {
        engine.start(macro(press(KEY_A, holdMs = 400)))
        awaitEvents(1)

        val stopAt = System.currentTimeMillis()
        engine.stop()
        awaitIdle()
        val stopLatency = System.currentTimeMillis() - stopAt

        assertEquals(listOf(KeyAction.DOWN to KEY_A, KeyAction.UP to KEY_A), injector.pairs())
        assertTrue("stop took ${stopLatency}ms; sleep must be interruptible", stopLatency < 200)
        assertNoKeyLeftDown()
    }

    @Test
    fun stopDuringAKeyDownReleasesItThroughReleaseAllHeld() {
        engine.start(
            macro(
                MacroStep(StepType.KEY_DOWN, keyCode = KEY_A),
                MacroStep(StepType.DELAY, delayMs = 400),
                MacroStep(StepType.KEY_UP, keyCode = KEY_A),
            )
        )
        awaitEvents(1)
        engine.stop()
        awaitIdle()

        assertEquals(listOf(KeyAction.DOWN to KEY_A, KeyAction.UP to KEY_A), injector.pairs())
        assertNoKeyLeftDown()
    }

    // -----------------------------------------------------------------------------------------
    // Loop modes
    // -----------------------------------------------------------------------------------------

    @Test
    fun whileHeldRepeatsUntilTriggerUp() {
        val m = macro(press(KEY_A, holdMs = 10, delayMs = 10), loopMode = LoopMode.WHILE_HELD)
        engine.onTriggerDown(m)
        Thread.sleep(150)
        assertTrue("expected repeats, saw ${injector.downCount(KEY_A)}", injector.downCount(KEY_A) >= 2)

        engine.onTriggerUp(m)
        awaitIdle()
        val after = injector.events.size
        Thread.sleep(60)

        assertEquals("no events may be injected after stop", after, injector.events.size)
        assertNoKeyLeftDown()
    }

    @Test
    fun onceIgnoresTriggerUpAndDoesNotRepeat() {
        val m = macro(press(KEY_A, holdMs = 10), loopMode = LoopMode.ONCE)
        engine.onTriggerDown(m)
        engine.onTriggerUp(m)
        awaitIdle()
        Thread.sleep(60)

        assertEquals(1, injector.downCount(KEY_A))
        assertNoKeyLeftDown()
    }

    @Test
    fun toggleStartsOnFirstPressAndStopsOnSecond() {
        val m = macro(press(KEY_A, holdMs = 10, delayMs = 10), loopMode = LoopMode.TOGGLE)

        engine.onTriggerDown(m)
        engine.onTriggerUp(m) // must NOT stop a toggle
        Thread.sleep(120)
        assertTrue(engine.isRunning())
        assertTrue(injector.downCount(KEY_A) >= 2)

        engine.onTriggerDown(m)
        awaitIdle()
        val after = injector.events.size
        Thread.sleep(60)

        assertEquals(after, injector.events.size)
        assertNoKeyLeftDown()
    }

    @Test
    fun loopGapIsAppliedBetweenRepeats() {
        val m = macro(press(KEY_A, holdMs = 10), loopMode = LoopMode.WHILE_HELD, loopGapMs = 100)
        engine.onTriggerDown(m)
        Thread.sleep(150)
        engine.onTriggerUp(m)
        awaitIdle()

        // With a 100ms gap and a 10ms hold, 150ms allows at most 2 iterations.
        assertTrue("gap ignored: ${injector.downCount(KEY_A)} presses in 150ms", injector.downCount(KEY_A) <= 2)
    }

    // -----------------------------------------------------------------------------------------
    // Re-entry and failures
    // -----------------------------------------------------------------------------------------

    @Test
    fun startIsIgnoredWhileAlreadyRunning() {
        val m = macro(press(KEY_A, holdMs = 200))
        assertTrue(engine.start(m))
        assertFalse("engine must not re-enter", engine.start(m))
        engine.stop()
        awaitIdle()
    }

    @Test
    fun injectionFailureAbortsTheRunReleasesKeysAndNotifies() {
        injector.failFromIndex = 1 // the KEY_DOWN succeeds, everything after fails
        engine.start(
            macro(
                MacroStep(StepType.KEY_DOWN, keyCode = KEY_A),
                press(KEY_B),
                press(KEY_C),
            )
        )
        awaitIdle()

        assertEquals(listOf(KeyAction.DOWN to KEY_A), injector.pairs())
        assertTrue("held keys must be cleared even when the UP cannot be delivered", engine.heldKeyCodes().isEmpty())
        assertEquals(1, failures.size)
        assertNotNull(failures.first())
        assertEquals(KeyInjectionEngine.State.IDLE, engine.state)
    }

    @Test
    fun failureOnTheVeryFirstInjectionStopsImmediately() {
        injector.failFromIndex = 0
        engine.start(macro(press(KEY_A), press(KEY_B)))
        awaitIdle()

        assertTrue(injector.events.isEmpty())
        assertTrue(engine.heldKeyCodes().isEmpty())
        assertEquals(1, failures.size)
    }

    @Test
    fun engineIsReusableAfterAStop() {
        val m = macro(press(KEY_A, holdMs = 200), loopMode = LoopMode.WHILE_HELD)
        engine.onTriggerDown(m)
        awaitEvents(1)
        engine.onTriggerUp(m)
        awaitIdle()

        // A stop() interrupts the worker; the next run must not inherit that interrupt flag.
        injector.events.clear()
        val start = System.currentTimeMillis()
        engine.start(macro(press(KEY_B, holdMs = 80)))
        awaitIdle()

        assertEquals(listOf(KeyAction.DOWN to KEY_B, KeyAction.UP to KEY_B), injector.pairs())
        assertTrue(
            "second run's hold was swallowed by a stale interrupt",
            System.currentTimeMillis() - start >= 70,
        )
    }

    @Test
    fun stateTransitionsAreReported() {
        val latch = CountDownLatch(1)
        engine.setListener(object : KeyInjectionEngine.Listener {
            override fun onStateChanged(state: KeyInjectionEngine.State) {
                synchronized(stateChanges) { stateChanges.add(state) }
                if (state == KeyInjectionEngine.State.IDLE) latch.countDown()
            }
        })
        engine.start(macro(press(KEY_A, holdMs = 10)))
        assertTrue(latch.await(3, TimeUnit.SECONDS))

        synchronized(stateChanges) {
            assertEquals(KeyInjectionEngine.State.RUNNING, stateChanges.first())
            assertEquals(KeyInjectionEngine.State.IDLE, stateChanges.last())
        }
    }
}
