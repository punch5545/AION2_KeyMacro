package app.aion2keymacro.inject

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.Method

/**
 * Injects keyboard [KeyEvent]s into the system through Shizuku's shell identity.
 *
 * ## Why this works at all
 * `IInputManager.injectInputEvent` is guarded by the signature-level permission
 * `android.permission.INJECT_EVENTS`. This app can never hold it. Shizuku runs a process as uid
 * 2000 (`com.android.shell`), which *is* platform-signed and *does* hold `INJECT_EVENTS` — that is
 * precisely why `adb shell input keyevent ...` works. [ShizukuBinderWrapper] re-routes our binder
 * transactions through that process, so the system server sees shell as the caller.
 *
 * ## Why reflection instead of a bundled AIDL
 * The spec allows declaring a minimal `IInputManager.aidl` locally, but that is actively dangerous:
 * binder transaction codes are assigned by *position* in the AIDL file
 * (`FIRST_CALL_TRANSACTION + index`). A stripped-down AIDL containing only `injectInputEvent` would
 * generate transaction code 1, which on every real platform maps to some completely different
 * method. Instead we reflect against the device's own `android.hardware.input.IInputManager$Stub`,
 * so the proxy — and therefore the transaction code — is always the one this exact platform build
 * expects.
 *
 * ## Version sensitivity (verified against AOSP `IInputManager.aidl`)
 * - API 26..33: `boolean injectInputEvent(in InputEvent ev, int mode)`
 * - API 34 (U) and later: `injectInputEvent(InputEvent, int)` is still present, joined by
 *   `boolean injectInputEventToTarget(in InputEvent ev, int mode, int targetUid)`.
 * - Android 14 moved the *client-side* cache of this interface from `InputManager` into
 *   `android.hardware.input.InputManagerGlobal`. That refactor does not affect us: we never touch
 *   the client-side wrapper, we talk to the `"input"` service binder directly. It only matters if
 *   someone later tries to reflect `InputManager.getInstance()` — don't.
 *
 * [resolveInjectMethod] therefore probes for both shapes at runtime rather than assuming one, and
 * reports a clear error instead of crashing if a future platform renames them.
 *
 * ## Hard boundary — read before debugging "it does nothing in game"
 * Events injected this way carry `deviceId = KeyCharacterMap.VIRTUAL_KEYBOARD` (-1) and are not
 * backed by a real `InputDevice`. If AION2 filters input to real devices only (`deviceId >= 0`, or
 * an `InputDevice.getDevice()` lookup), **no non-root workaround exists** — the only bypass is
 * `uinput`, which requires root and is explicitly out of scope. That must be verified on real
 * hardware in M1 before anything else is built on top of this class.
 */
object ShizukuInjector : KeyInjector {

    private const val TAG = "ShizukuInjector"

    /** Shizuku manager package, used only to distinguish "not installed" from "not running". */
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    /** `InputManager.INJECT_INPUT_EVENT_MODE_ASYNC` — fire and forget, returns immediately. */
    const val INJECT_INPUT_EVENT_MODE_ASYNC = 0

    /** `InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT` — blocks until dispatch is decided. */
    const val INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT = 1

    /** `Process.INVALID_UID`, passed as `targetUid` when only the 3-arg overload exists. */
    private const val INVALID_UID = -1

    /** Shizuku permission request code, surfaced to the Activity's permission listener. */
    const val SHIZUKU_PERMISSION_REQUEST_CODE = 4001

    private var hiddenApiExempted = false

    @Volatile
    private var inputManager: Any? = null

    @Volatile
    private var injectMethod: Method? = null

    /** true when [injectMethod] is `injectInputEventToTarget(InputEvent, int, int)`. */
    @Volatile
    private var injectMethodTakesTargetUid = false

    /** Human-readable reason the last [prepare] or [injectKey] failed; shown in the UI. */
    @Volatile
    override var lastError: String? = null
        private set

    /** Describes what, if anything, is blocking injection right now. */
    enum class Status {
        NOT_INSTALLED,
        NOT_RUNNING,
        PERMISSION_REQUIRED,
        READY,
    }

    fun status(context: Context): Status = when {
        !isShizukuInstalled(context) -> Status.NOT_INSTALLED
        !pingSafely() -> Status.NOT_RUNNING
        !hasPermission() -> Status.PERMISSION_REQUIRED
        else -> Status.READY
    }

    @Volatile
    private var shizukuInstalled: Boolean? = null

    /**
     * Cached: this is a package-manager binder round-trip, and [status] is polled from the UI.
     * A false result is not cached, so installing Shizuku while the app is open is picked up.
     */
    private fun isShizukuInstalled(context: Context): Boolean {
        shizukuInstalled?.let { if (it) return true }
        return try {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            shizukuInstalled = true
            true
        } catch (e: PackageManager.NameNotFoundException) {
            shizukuInstalled = false
            false
        }
    }

    /**
     * Lightweight readiness probe for the key-event hot path.
     *
     * Deliberately skips the package-manager lookup [status] does: this runs on the
     * AccessibilityService's main thread for every volume key event while the macro is armed, and
     * "installed but not running" is indistinguishable from "not installed" for the purpose of
     * deciding whether to consume a key.
     */
    fun isUsable(): Boolean = pingSafely() && hasPermission()

    /** [Shizuku.pingBinder] throws if the binder was never received; treat that as "not running". */
    private fun pingSafely(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        false
    }

    private fun hasPermission(): Boolean = try {
        if (Shizuku.isPreV11()) {
            false
        } else {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }
    } catch (t: Throwable) {
        false
    }

    fun requestPermission() {
        try {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        } catch (t: Throwable) {
            Log.e(TAG, "requestPermission failed", t)
        }
    }

    /**
     * Resolves the hidden `IInputManager` proxy and the `injectInputEvent` method.
     *
     * Safe to call repeatedly; work is done once and cached. Call again after a Shizuku
     * reconnect — [invalidate] drops the cache when the binder dies.
     *
     * @return true when injection is ready to use.
     */
    @Synchronized
    fun prepare(): Boolean {
        if (injectMethod != null && inputManager != null) return true
        lastError = null
        return try {
            exemptHiddenApis()

            val rawBinder: IBinder = SystemServiceHelper.getSystemService("input")
                ?: throw IllegalStateException("ServiceManager.getService(\"input\") returned null")

            val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val im = asInterface.invoke(null, ShizukuBinderWrapper(rawBinder))
                ?: throw IllegalStateException("IInputManager.Stub.asInterface returned null")

            val method = resolveInjectMethod(Class.forName("android.hardware.input.IInputManager"))
            method.isAccessible = true

            inputManager = im
            injectMethod = method
            Log.i(TAG, "prepared: using ${method.name}/${method.parameterTypes.size} args")
            true
        } catch (t: Throwable) {
            inputManager = null
            injectMethod = null
            lastError = "IInputManager 준비 실패: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "prepare failed", t)
            false
        }
    }

    /**
     * Picks the platform's injection method.
     *
     * Preference order matters: the 2-arg [injectInputEvent] exists on every API level we support
     * and needs no uid, so it wins. `injectInputEventToTarget` is the API 34+ addition and is only
     * used if a future platform ever drops the 2-arg form.
     */
    private fun resolveInjectMethod(iface: Class<*>): Method {
        val methods = iface.declaredMethods

        methods.firstOrNull { m ->
            m.name == "injectInputEvent" &&
                m.parameterTypes.size == 2 &&
                m.parameterTypes[0].isAssignableFrom(InputEvent::class.java) &&
                m.parameterTypes[1] == Int::class.javaPrimitiveType
        }?.let {
            injectMethodTakesTargetUid = false
            return it
        }

        methods.firstOrNull { m ->
            m.name == "injectInputEventToTarget" &&
                m.parameterTypes.size == 3 &&
                m.parameterTypes[0].isAssignableFrom(InputEvent::class.java) &&
                m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                m.parameterTypes[2] == Int::class.javaPrimitiveType
        }?.let {
            injectMethodTakesTargetUid = true
            return it
        }

        val seen = methods.filter { it.name.startsWith("injectInputEvent") }
            .joinToString { "${it.name}(${it.parameterTypes.size})" }
        throw NoSuchMethodException(
            "No known injectInputEvent overload on this platform (API ${Build.VERSION.SDK_INT}). " +
                "Candidates seen: [$seen]"
        )
    }

    /**
     * Lifts the hidden-API blocklist for this process so the reflection above is allowed.
     *
     * Only needed on API 28+; earlier releases have no such restriction, and HiddenApiBypass itself
     * requires P.
     */
    private fun exemptHiddenApis() {
        if (hiddenApiExempted) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            HiddenApiBypass.addHiddenApiExemptions("")
        }
        hiddenApiExempted = true
    }

    /** Drops the cached proxy — call when the Shizuku binder dies so the next use re-resolves it. */
    @Synchronized
    fun invalidate() {
        inputManager = null
        injectMethod = null
    }

    /**
     * Builds a keyboard [KeyEvent] shaped like a hardware key press.
     *
     * `source` must be a real source (`SOURCE_KEYBOARD`, or `SOURCE_GAMEPAD` for pad-style
     * bindings). Leaving it at `SOURCE_UNKNOWN` makes many games drop the event outright.
     */
    fun keyEvent(
        action: Int,
        keyCode: Int,
        meta: Int,
        source: Int,
        downTime: Long,
    ): KeyEvent {
        val now = SystemClock.uptimeMillis()
        return KeyEvent(
            /* downTime = */ downTime,
            /* eventTime = */ now,
            /* action = */ action,
            /* code = */ keyCode,
            /* repeat = */ 0,
            /* metaState = */ meta,
            /* deviceId = */ KeyCharacterMap.VIRTUAL_KEYBOARD,
            /* scancode = */ 0,
            /* flags = */ 0,
            /* source = */ source,
        )
    }

    /**
     * Injects one key event. Blocking-ish but cheap: ASYNC mode returns as soon as the system
     * server has queued the event.
     *
     * Must not be called on the main thread — it is a synchronous binder transaction.
     */
    override fun injectKey(
        action: KeyAction,
        keyCode: Int,
        metaState: Int,
        source: Int,
        downTime: Long,
    ): Boolean {
        if (!prepare()) return false
        val im = inputManager ?: return false
        val method = injectMethod ?: return false

        val frameworkAction = when (action) {
            KeyAction.DOWN -> KeyEvent.ACTION_DOWN
            KeyAction.UP -> KeyEvent.ACTION_UP
        }
        val event = keyEvent(frameworkAction, keyCode, metaState, source, downTime)

        return try {
            val result = if (injectMethodTakesTargetUid) {
                method.invoke(im, event, INJECT_INPUT_EVENT_MODE_ASYNC, INVALID_UID)
            } else {
                method.invoke(im, event, INJECT_INPUT_EVENT_MODE_ASYNC)
            }
            // The AIDL returns boolean, but be defensive: a void-returning future variant should
            // not be read as a failure.
            val ok = result !is Boolean || result
            if (!ok) {
                lastError = "injectInputEvent가 false를 반환했습니다 (keyCode=$keyCode)"
                Log.w(TAG, "injectInputEvent returned false for keyCode=$keyCode action=$action")
            }
            ok
        } catch (t: Throwable) {
            // Unwrap InvocationTargetException so the UI shows the real cause (DeadObjectException,
            // SecurityException, ...).
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            invalidate()
            lastError = "주입 실패: ${cause.javaClass.simpleName}: ${cause.message}"
            Log.e(TAG, "injectInputEvent threw", cause)
            false
        }
    }

    /**
     * One-shot convenience press used by the M1 smoke test and the editor's "테스트" button.
     *
     * @return true when both DOWN and UP were accepted.
     */
    fun pressOnce(keyCode: Int, holdMs: Long, source: Int): Boolean {
        val downTime = SystemClock.uptimeMillis()
        if (!injectKey(KeyAction.DOWN, keyCode, 0, source, downTime)) return false
        try {
            Thread.sleep(holdMs.coerceIn(10, 500))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return injectKey(KeyAction.UP, keyCode, 0, source, downTime)
    }
}
