package app.aion2keymacro

import android.annotation.SuppressLint
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import app.aion2keymacro.data.Keymap
import app.aion2keymacro.data.MacroStep
import app.aion2keymacro.data.StepType
import app.aion2keymacro.databinding.ItemStepBinding

/**
 * Editable step list for the macro editor.
 *
 * Every input inside a row is bound with its listener detached first, because RecyclerView reuses
 * views: a plain `setSelection`/`setText` on a recycled row would otherwise fire a change callback
 * and write the previous row's value into the new step.
 *
 * Timings are typed rather than dragged. A slider cannot reliably hit a specific millisecond value,
 * and these are exactly the numbers a user nudges by 10ms at a time while tuning a skill cycle.
 */
class StepAdapter(
    private val steps: MutableList<MacroStep>,
    private val onChanged: () -> Unit,
) : RecyclerView.Adapter<StepAdapter.StepViewHolder>() {

    var itemTouchHelper: ItemTouchHelper? = null

    class StepViewHolder(val binding: ItemStepBinding) : RecyclerView.ViewHolder(binding.root)

    override fun getItemCount(): Int = steps.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): StepViewHolder {
        val binding = ItemStepBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        val context = parent.context

        binding.spStepType.adapter = ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            context.resources.getStringArray(R.array.step_type_labels),
        )
        binding.spStepKey.adapter = ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            Keymap.pickerLabels,
        )
        return StepViewHolder(binding)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onBindViewHolder(holder: StepViewHolder, position: Int) {
        val binding = holder.binding
        val step = steps[position]

        binding.stepIndex.text = (position + 1).toString()

        // Spinner delivers its first selection callback during a layout pass, so both handlers
        // ignore no-op selections and defer any structural notify off the layout.
        bindSpinner(binding.spStepType, step.type.ordinal) { index ->
            val current = currentStep(holder) ?: return@bindSpinner
            val newType = StepType.entries[index]
            if (current.type == newType) return@bindSpinner
            update(holder) { it.copy(type = newType) }
            // Which fields are visible depends on the type, so redraw this row.
            binding.root.post {
                val position = holder.bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) notifyItemChanged(position)
            }
        }

        bindSpinner(binding.spStepKey, Keymap.indexOf(step.keyCode)) { index ->
            val current = currentStep(holder) ?: return@bindSpinner
            val newKeyCode = Keymap.all[index].keyCode
            if (current.keyCode == newKeyCode) return@bindSpinner
            update(holder) { it.copy(keyCode = newKeyCode) }
        }

        val showKey = step.type != StepType.DELAY
        val showHold = step.type == StepType.KEY_PRESS
        binding.spStepKey.visibility = if (showKey) View.VISIBLE else View.INVISIBLE
        binding.holdGroup.visibility = if (showHold) View.VISIBLE else View.GONE

        bindNumberField(
            field = binding.editHold,
            value = step.holdMs,
            clamp = { it.coerceIn(MacroStep.HOLD_MS_MIN, MacroStep.HOLD_MS_MAX) },
        ) { holdMs -> update(holder) { it.copy(holdMs = holdMs) } }

        bindNumberField(
            field = binding.editDelay,
            value = step.delayMs,
            clamp = { it.coerceIn(0, MacroStep.DELAY_MS_MAX) },
        ) { delayMs -> update(holder) { it.copy(delayMs = delayMs) } }

        binding.btnDeleteStep.setOnClickListener {
            val index = holder.bindingAdapterPosition
            if (index == RecyclerView.NO_POSITION) return@setOnClickListener
            steps.removeAt(index)
            notifyItemRemoved(index)
            notifyItemRangeChanged(index, steps.size - index)
            onChanged()
        }

        // Drag starts only from the handle, so the spinners and sliders inside the row stay usable.
        binding.dragHandle.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                itemTouchHelper?.startDrag(holder)
            }
            false
        }
    }

    private fun currentStep(holder: StepViewHolder): MacroStep? =
        steps.getOrNull(holder.bindingAdapterPosition)

    private inline fun update(holder: StepViewHolder, transform: (MacroStep) -> MacroStep) {
        val index = holder.bindingAdapterPosition
        if (index == RecyclerView.NO_POSITION) return
        steps[index] = transform(steps[index])
        onChanged()
    }

    /** Called by the [ItemTouchHelper] callback to reorder. */
    fun moveItem(from: Int, to: Int) {
        if (from == to) return
        val moved = steps.removeAt(from)
        steps.add(to, moved)
        notifyItemMoved(from, to)
        // Redraw so the step numbers on the left stay in sync.
        notifyItemRangeChanged(minOf(from, to), maxOf(from, to) - minOf(from, to) + 1)
        onChanged()
    }

    fun addStep(step: MacroStep) {
        steps.add(step)
        notifyItemInserted(steps.size - 1)
        onChanged()
    }

    private fun bindSpinner(
        spinner: android.widget.Spinner,
        selection: Int,
        onSelected: (Int) -> Unit,
    ) {
        spinner.onItemSelectedListener = null
        spinner.setSelection(selection, false)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                onSelected(pos)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    companion object {

        /**
         * Binds a millisecond field.
         *
         * Three things this has to get right:
         * - **Rebind safety.** The previous watcher is detached first (it is stashed on the view via
         *   a tag), so a recycled row never writes the old step's value into the new one.
         * - **Cursor safety.** The text is only rewritten when the field is not focused. Calling
         *   `setText` under the user's cursor would jump the caret to the end mid-typing.
         * - **Clamping late.** [clamp] runs on focus loss, not per keystroke. Clamping while typing
         *   makes low values impossible to enter — typing "5" toward "50" would snap to the 10ms
         *   minimum and eat the next digit. The raw value is safe to hold in the model because the
         *   engine clamps again at run time.
         */
        fun bindNumberField(
            field: EditText,
            value: Long,
            clamp: (Long) -> Long,
            onChange: (Long) -> Unit,
        ) {
            (field.getTag(R.id.tag_text_watcher) as? TextWatcher)?.let {
                field.removeTextChangedListener(it)
            }
            if (!field.hasFocus()) field.setText(value.toString())

            val watcher = object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit

                override fun afterTextChanged(s: Editable?) {
                    // An empty field is a transient state while editing; treat it as 0 and leave
                    // the text alone so the user can keep typing.
                    onChange(s?.toString()?.toLongOrNull() ?: 0L)
                }
            }
            field.addTextChangedListener(watcher)
            field.setTag(R.id.tag_text_watcher, watcher)

            field.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) return@setOnFocusChangeListener
                val edit = v as EditText
                val clamped = clamp(edit.text.toString().toLongOrNull() ?: 0L)
                if (edit.text.toString() != clamped.toString()) edit.setText(clamped.toString())
                onChange(clamped)
            }
        }

        /** Wires drag-to-reorder onto [recyclerView] and returns the helper driving it. */
        fun attachDragReorder(recyclerView: RecyclerView, adapter: StepAdapter): ItemTouchHelper {
            val callback = object : ItemTouchHelper.SimpleCallback(
                ItemTouchHelper.UP or ItemTouchHelper.DOWN,
                0,
            ) {
                override fun onMove(
                    rv: RecyclerView,
                    holder: RecyclerView.ViewHolder,
                    target: RecyclerView.ViewHolder,
                ): Boolean {
                    adapter.moveItem(holder.bindingAdapterPosition, target.bindingAdapterPosition)
                    return true
                }

                override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit

                // Long-pressing the row body would hijack the spinners; drags start from the handle.
                override fun isLongPressDragEnabled(): Boolean = false
            }
            return ItemTouchHelper(callback).also {
                it.attachToRecyclerView(recyclerView)
                adapter.itemTouchHelper = it
            }
        }
    }
}
