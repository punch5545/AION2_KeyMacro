package app.aion2keymacro

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import app.aion2keymacro.data.Keymap
import app.aion2keymacro.data.LoopMode
import app.aion2keymacro.data.Macro
import app.aion2keymacro.data.MacroStep
import app.aion2keymacro.data.MacroStore
import app.aion2keymacro.data.StepType
import app.aion2keymacro.data.TriggerType
import app.aion2keymacro.databinding.ActivityMainBinding
import app.aion2keymacro.databinding.ItemMacroBinding
import app.aion2keymacro.inject.KeyInjectionEngine
import app.aion2keymacro.inject.MacroRuntime
import app.aion2keymacro.inject.ShizukuInjector
import app.aion2keymacro.trigger.TriggerAccessibilityService
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Dashboard and macro editor.
 *
 * The editor is a second panel inside this Activity rather than a separate screen, so the status
 * cards it depends on (Shizuku, accessibility) are never more than a back press away while tuning
 * timings.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: MacroStore

    /** Off-main-thread lane for the one-shot smoke test; the engine has its own worker. */
    private val injectExecutor = Executors.newSingleThreadExecutor()

    private val logLines = ArrayDeque<String>()

    // Editor state — non-null only while the editor panel is showing.
    private var editingMacro: Macro? = null
    private var editingSteps = mutableListOf<MacroStep>()
    private var stepAdapter: StepAdapter? = null
    private var stepTouchHelper: ItemTouchHelper? = null

    private var editorBackCallback: OnBackPressedCallback? = null

    private val storeListener = MacroStore.Listener { runOnUiThread { refreshDashboard() } }

    private val engineStateListener: (KeyInjectionEngine.State) -> Unit = { state ->
        log("엔진 상태: $state")
    }

    private val permissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == ShizukuInjector.SHIZUKU_PERMISSION_REQUEST_CODE) {
                log("Shizuku 권한 결과: $grantResult")
                refreshDashboard()
            }
        }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        log("Shizuku 바인더 연결됨")
        runOnUiThread { refreshDashboard() }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        log("Shizuku 바인더 종료됨 — 매크로 정지")
        runOnUiThread { refreshDashboard() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        store = MacroStore.get(this)
        MacroRuntime.init(this)

        Shizuku.addRequestPermissionResultListener(permissionListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        store.addListener(storeListener)
        MacroRuntime.addStateListener(engineStateListener)

        setUpDashboard()
        setUpEditor()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                closeEditor()
            }
        }.also { editorBackCallback = it })

        refreshDashboard()
    }

    override fun onResume() {
        super.onResume()
        refreshDashboard()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        store.removeListener(storeListener)
        MacroRuntime.removeStateListener(engineStateListener)
        injectExecutor.shutdownNow()
        super.onDestroy()
    }

    // ===========================================================================================
    // Dashboard
    // ===========================================================================================

    private fun setUpDashboard() {
        binding.btnRefresh.setOnClickListener { refreshDashboard() }

        binding.btnAccessibilitySettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnAddMacro.setOnClickListener {
            openEditor(Macro(name = getString(R.string.macro_new_name), steps = defaultSteps()))
        }

        binding.btnTestActiveMacro.setOnClickListener {
            val macro = store.activeMacro()
            if (macro == null || macro.steps.isEmpty()) {
                toast(getString(R.string.editor_empty_steps))
            } else {
                log("현재 매크로 1회 실행: ${macro.name}")
                MacroRuntime.testOnce(macro)
            }
        }

        binding.btnInjectTest.setOnClickListener { runSingleKeySmokeTest() }
    }

    private fun refreshDashboard() {
        refreshShizukuCard()
        refreshAccessibilityCard()
        refreshEnableSwitch()
        refreshMacroList()
    }

    private fun refreshShizukuCard() {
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

        // With Shizuku missing entirely, a "권한 요청" button can do nothing useful — send the user
        // to the download page instead.
        if (status == ShizukuInjector.Status.NOT_INSTALLED) {
            binding.btnRequestPermission.setText(R.string.shizuku_install)
            binding.btnRequestPermission.isEnabled = true
            binding.btnRequestPermission.setOnClickListener { openUrl(SHIZUKU_DOWNLOAD_URL) }
        } else {
            binding.btnRequestPermission.setText(R.string.shizuku_request_permission)
            binding.btnRequestPermission.isEnabled =
                status == ShizukuInjector.Status.PERMISSION_REQUIRED
            binding.btnRequestPermission.setOnClickListener { ShizukuInjector.requestPermission() }
        }

        binding.btnInjectTest.isEnabled = status == ShizukuInjector.Status.READY
        binding.btnTestActiveMacro.isEnabled = status == ShizukuInjector.Status.READY
    }

    private fun refreshAccessibilityCard() {
        val on = TriggerAccessibilityService.isEnabled(this)
        binding.accessibilityStatus.text =
            getString(if (on) R.string.accessibility_on else R.string.accessibility_off)
        binding.accessibilityStatus.setTextColor(
            getColor(if (on) R.color.status_ok else R.color.status_warn),
        )
    }

    private fun refreshEnableSwitch() {
        val ready = ShizukuInjector.status(this) == ShizukuInjector.Status.READY &&
            TriggerAccessibilityService.isEnabled(this)

        // Detach the listener so a programmatic sync does not write back to the store.
        binding.switchEnabled.setOnCheckedChangeListener(null)
        binding.switchEnabled.isChecked = store.enabled && ready
        binding.switchEnabled.isEnabled = ready
        binding.switchEnabled.setOnCheckedChangeListener { _, isChecked ->
            store.enabled = isChecked
            log(if (isChecked) "매크로 사용 켜짐" else "매크로 사용 꺼짐")
        }

        binding.enableHint.text =
            getString(if (ready) R.string.enable_hint else R.string.enable_blocked)
    }

    private fun refreshMacroList() {
        val container = binding.macroListContainer
        container.removeAllViews()
        val macros = store.macros()
        val activeId = store.activeMacro()?.id

        macros.forEach { macro ->
            val row = ItemMacroBinding.inflate(LayoutInflater.from(this), container, false)
            row.macroName.text = macro.name
            row.macroSummary.text = summarize(macro)
            row.radioActive.isChecked = macro.id == activeId

            row.root.setOnClickListener {
                store.activeMacroId = macro.id
                log("사용 매크로 변경: ${macro.name}")
            }
            row.btnEditMacro.setOnClickListener { openEditor(macro) }
            row.btnDeleteMacro.setOnClickListener { confirmDelete(macro) }

            container.addView(row.root)
        }
    }

    private fun summarize(macro: Macro): String {
        val keys = macro.steps
            .filter { it.type != StepType.DELAY }
            .joinToString(" → ") { Keymap.labelOf(it.keyCode) }
            .ifEmpty { "(단계 없음)" }
        val trigger = when (macro.triggerType) {
            TriggerType.VOLUME_KEY ->
                if (macro.triggerKeyCode == KeyEvent.KEYCODE_VOLUME_UP) "볼륨 상" else "볼륨 하"

            TriggerType.FLOATING_BUTTON -> "플로팅 버튼"
        }
        return "$keys · ${macro.loopMode} · $trigger"
    }

    private fun confirmDelete(macro: Macro) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.macro_delete_confirm))
            .setPositiveButton(R.string.macro_delete) { _, _ ->
                store.delete(macro.id)
                log("매크로 삭제: ${macro.name}")
            }
            .setNegativeButton(R.string.editor_cancel, null)
            .show()
    }

    private fun runSingleKeySmokeTest() {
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

    // ===========================================================================================
    // Editor
    // ===========================================================================================

    private fun setUpEditor() {
        binding.spLoopMode.adapter = spinnerAdapter(R.array.loop_mode_labels)
        binding.spTriggerType.adapter = spinnerAdapter(R.array.trigger_type_labels)
        binding.spTriggerKey.adapter = spinnerAdapter(R.array.trigger_key_labels)
        binding.spInjectSource.adapter = spinnerAdapter(R.array.inject_source_labels)

        binding.stepList.layoutManager = LinearLayoutManager(this)

        // The volume-key picker is meaningless for a floating-button trigger.
        binding.spTriggerType.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    syncTriggerKeyVisibility()
                }

                override fun onNothingSelected(p: AdapterView<*>?) = Unit
            }

        binding.btnAddStep.setOnClickListener {
            stepAdapter?.addStep(
                MacroStep(StepType.KEY_PRESS, keyCode = KeyEvent.KEYCODE_1, holdMs = 30, delayMs = 120),
            )
        }

        binding.btnEditorCancel.setOnClickListener { closeEditor() }
        binding.btnEditorSave.setOnClickListener { saveEditor() }
        binding.btnEditorTest.setOnClickListener {
            val macro = collectMacro() ?: return@setOnClickListener
            log("편집 중 매크로 1회 테스트: ${macro.name}")
            if (!MacroRuntime.testOnce(macro)) {
                toast("이미 실행 중이거나 단계가 없습니다.")
            }
        }
    }

    private fun openEditor(macro: Macro) {
        editingMacro = macro
        editingSteps = macro.steps.toMutableList()

        binding.editName.setText(macro.name)
        binding.spLoopMode.setSelection(macro.loopMode.ordinal, false)
        binding.spTriggerType.setSelection(macro.triggerType.ordinal, false)
        binding.spTriggerKey.setSelection(
            if (macro.triggerKeyCode == KeyEvent.KEYCODE_VOLUME_UP) 1 else 0,
            false,
        )
        binding.spInjectSource.setSelection(
            if (macro.injectSource == InputDevice.SOURCE_GAMEPAD) 1 else 0,
            false,
        )
        // Same typed-field treatment as the per-step timings; clamped on focus loss.
        StepAdapter.bindNumberField(
            field = binding.editLoopGap,
            value = macro.loopGapMs,
            clamp = { it.coerceIn(0, Macro.LOOP_GAP_MS_MAX) },
            onChange = { /* read back from the field in collectMacro() */ },
        )

        val adapter = StepAdapter(editingSteps) { /* edits are collected on save */ }
        stepAdapter = adapter
        binding.stepList.adapter = adapter
        // Detach the previous helper first: attachToRecyclerView installs an item-touch listener,
        // and re-opening the editor would otherwise stack one per open.
        stepTouchHelper?.attachToRecyclerView(null)
        stepTouchHelper = StepAdapter.attachDragReorder(binding.stepList, adapter)

        syncTriggerKeyVisibility()
        binding.dashboardPanel.visibility = View.GONE
        binding.editorPanel.visibility = View.VISIBLE
        editorBackCallback?.isEnabled = true
    }

    private fun closeEditor() {
        editingMacro = null
        stepAdapter = null
        stepTouchHelper?.attachToRecyclerView(null)
        stepTouchHelper = null
        binding.stepList.adapter = null
        binding.editorPanel.visibility = View.GONE
        binding.dashboardPanel.visibility = View.VISIBLE
        editorBackCallback?.isEnabled = false
        refreshDashboard()
    }

    private fun syncTriggerKeyVisibility() {
        val isVolume = binding.spTriggerType.selectedItemPosition == TriggerType.VOLUME_KEY.ordinal
        val visibility = if (isVolume) View.VISIBLE else View.GONE
        binding.labelTriggerKey.visibility = visibility
        binding.spTriggerKey.visibility = visibility
    }

    /** Reads the editor fields back into a [Macro]. Returns null (and warns) if it has no steps. */
    private fun collectMacro(): Macro? {
        val base = editingMacro ?: return null
        // A field that still has focus never ran its focus-loss clamp; drop focus so what the user
        // sees matches what gets stored.
        currentFocus?.clearFocus()
        if (editingSteps.isEmpty()) {
            toast(getString(R.string.editor_empty_steps))
            return null
        }
        return base.copy(
            name = binding.editName.text.toString().ifBlank { getString(R.string.macro_new_name) },
            // Normalized here rather than trusting the fields: timings are typed freely and only
            // clamped on focus loss, so a value committed straight from the keyboard can be
            // out of range.
            steps = editingSteps.map {
                it.copy(holdMs = it.holdMsClamped(), delayMs = it.delayMsClamped())
            },
            loopMode = LoopMode.entries[binding.spLoopMode.selectedItemPosition],
            triggerType = TriggerType.entries[binding.spTriggerType.selectedItemPosition],
            triggerKeyCode = if (binding.spTriggerKey.selectedItemPosition == 1) {
                KeyEvent.KEYCODE_VOLUME_UP
            } else {
                KeyEvent.KEYCODE_VOLUME_DOWN
            },
            loopGapMs = (binding.editLoopGap.text.toString().toLongOrNull() ?: 0L)
                .coerceIn(0, Macro.LOOP_GAP_MS_MAX),
            injectSource = if (binding.spInjectSource.selectedItemPosition == 1) {
                InputDevice.SOURCE_GAMEPAD
            } else {
                InputDevice.SOURCE_KEYBOARD
            },
        )
    }

    private fun saveEditor() {
        val macro = collectMacro() ?: return
        store.upsert(macro)
        if (store.activeMacroId == null) store.activeMacroId = macro.id
        toast(getString(R.string.editor_saved))
        log("매크로 저장: ${macro.name} (${macro.steps.size}단계)")
        closeEditor()
    }

    private fun spinnerAdapter(arrayRes: Int) = ArrayAdapter(
        this,
        android.R.layout.simple_spinner_dropdown_item,
        resources.getStringArray(arrayRes),
    )

    private fun defaultSteps() = listOf(
        MacroStep(StepType.KEY_PRESS, keyCode = KeyEvent.KEYCODE_1, holdMs = 30, delayMs = 120),
        MacroStep(StepType.KEY_PRESS, keyCode = KeyEvent.KEYCODE_2, holdMs = 30, delayMs = 120),
        MacroStep(StepType.KEY_PRESS, keyCode = KeyEvent.KEYCODE_3, holdMs = 30, delayMs = 200),
    )

    // ===========================================================================================
    // Misc
    // ===========================================================================================

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun openUrl(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        // No browser is unlikely but not impossible; a crash here would be absurd.
        runCatching { startActivity(intent) }
            .onFailure { toast("브라우저를 열 수 없습니다: $url") }
    }

    private fun log(message: String) {
        runOnUiThread {
            val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            logLines.addLast("$stamp  $message")
            while (logLines.size > 60) logLines.removeFirst()
            binding.logView.text = logLines.joinToString("\n")
        }
    }

    private companion object {
        const val SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/download/"
    }
}
