package app.aion2keymacro

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.SeekBar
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
 * views: a plain `setSelection`/`setProgress` on a recycled row would otherwise fire a change
 * callback and write the previous row's value into the new step.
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
        binding.holdRow.visibility = if (showHold) View.VISIBLE else View.GONE

        binding.labelHold.text = holder.itemView.context.getString(
            R.string.editor_step_hold,
        ) + "  ${step.holdMsClamped()}ms"
        bindSeekBar(binding.seekHold, (step.holdMsClamped() - MacroStep.HOLD_MS_MIN).toInt()) { progress ->
            val holdMs = MacroStep.HOLD_MS_MIN + progress
            binding.labelHold.text =
                holder.itemView.context.getString(R.string.editor_step_hold) + "  ${holdMs}ms"
            update(holder) { it.copy(holdMs = holdMs) }
        }

        binding.labelDelay.text = holder.itemView.context.getString(
            R.string.editor_step_delay,
        ) + "  ${step.delayMsClamped()}ms"
        bindSeekBar(binding.seekDelay, (step.delayMsClamped() / DELAY_STEP_MS).toInt()) { progress ->
            val delayMs = progress * DELAY_STEP_MS
            binding.labelDelay.text =
                holder.itemView.context.getString(R.string.editor_step_delay) + "  ${delayMs}ms"
            update(holder) { it.copy(delayMs = delayMs) }
        }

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

    private fun bindSeekBar(seekBar: SeekBar, progress: Int, onChange: (Int) -> Unit) {
        seekBar.setOnSeekBarChangeListener(null)
        seekBar.progress = progress
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                if (fromUser) onChange(value)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
    }

    companion object {
        /** SeekBar granularity for delays: 0..5000ms in 10ms notches. */
        const val DELAY_STEP_MS = 10L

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
