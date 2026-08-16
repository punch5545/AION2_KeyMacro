package app.aion2keymacro

import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import app.aion2keymacro.databinding.ActivityMainBinding
import app.aion2keymacro.inject.ShizukuInjector
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * M1 dashboard: Shizuku status + a single-shot injection smoke test.
 *
 * The whole point of this screen at M1 is the gate described in the spec: press the test button
 * with AION2's key-binding screen open and confirm the game reacts. If it does not, the project
 * stops here — see the hard-boundary note on [ShizukuInjector].
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    /** Injection must never run on the main thread — binder transactions block. */
    private val injectExecutor = Executors.newSingleThreadExecutor()

    private val logLines = ArrayDeque<String>()

    private val permissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == ShizukuInjector.SHIZUKU_PERMISSION_REQUEST_CODE) {
                log("권한 요청 결과: $grantResult")
                refreshStatus()
            }
        }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        log("Shizuku 바인더 연결됨")
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        log("Shizuku 바인더 종료됨")
        ShizukuInjector.invalidate()
        refreshStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        Shizuku.addRequestPermissionResultListener(permissionListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)

        binding.btnRequestPermission.setOnClickListener {
            ShizukuInjector.requestPermission()
        }
        binding.btnRefresh.setOnClickListener { refreshStatus() }
        binding.btnInjectTest.setOnClickListener { runInjectionTest() }

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        injectExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun refreshStatus() {
        val status = ShizukuInjector.status(this)
        val (text, color) = when (status) {
            ShizukuInjector.Status.NOT_INSTALLED ->
                getString(R.string.shizuku_not_installed) to R.color.status_error

            ShizukuInjector.Status.NOT_RUNNING ->
                getString(R.string.shizuku_not_running) to R.color.status_error

            ShizukuInjector.Status.PERMISSION_REQUIRED ->
                getString(R.string.shizuku_permission_required) to R.color.status_warn

            ShizukuInjector.Status.READY ->
                getString(R.string.shizuku_ready) to R.color.status_ok
        }
        binding.shizukuStatus.text = text
        binding.shizukuStatus.setTextColor(getColor(color))
        binding.btnRequestPermission.isEnabled =
            status == ShizukuInjector.Status.PERMISSION_REQUIRED
        binding.btnInjectTest.isEnabled = status == ShizukuInjector.Status.READY
    }

    private fun runInjectionTest() {
        log("주입 시도: KEYCODE_1 (SOURCE_KEYBOARD)")
        injectExecutor.execute {
            val ok = ShizukuInjector.pressOnce(
                keyCode = KeyEvent.KEYCODE_1,
                holdMs = 30,
                source = InputDevice.SOURCE_KEYBOARD,
            )
            val error = ShizukuInjector.lastError
            runOnUiThread {
                if (ok) {
                    log("주입 성공 (시스템이 이벤트를 수락함)")
                    log("→ 게임 키 설정 화면에서 '1' 로 인식되는지 직접 확인하세요.")
                } else {
                    log("주입 실패: ${error ?: "원인 불명"}")
                }
            }
        }
    }

    private fun log(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        logLines.addLast("$stamp  $message")
        while (logLines.size > 60) logLines.removeFirst()
        binding.logView.text = logLines.joinToString("\n")
    }
}
