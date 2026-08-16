package app.aion2keymacro.data

import android.view.KeyEvent

/**
 * Display label ⇄ `KeyEvent.KEYCODE_*` table used by the step editor's key picker.
 *
 * Only keys a physical keyboard would actually produce are listed. Volume keys are deliberately
 * absent: they are trigger inputs (captured by the accessibility service), never injection targets
 * — injecting one would fight the very key that started the macro.
 */
object Keymap {

    data class Entry(val label: String, val keyCode: Int)

    data class Group(val title: String, val entries: List<Entry>)

    val groups: List<Group> = listOf(
        Group(
            "숫자",
            listOf(
                Entry("1", KeyEvent.KEYCODE_1), Entry("2", KeyEvent.KEYCODE_2),
                Entry("3", KeyEvent.KEYCODE_3), Entry("4", KeyEvent.KEYCODE_4),
                Entry("5", KeyEvent.KEYCODE_5), Entry("6", KeyEvent.KEYCODE_6),
                Entry("7", KeyEvent.KEYCODE_7), Entry("8", KeyEvent.KEYCODE_8),
                Entry("9", KeyEvent.KEYCODE_9), Entry("0", KeyEvent.KEYCODE_0),
                Entry("-", KeyEvent.KEYCODE_MINUS), Entry("=", KeyEvent.KEYCODE_EQUALS),
            ),
        ),
        Group(
            "문자",
            ('A'..'Z').map { c ->
                Entry(c.toString(), KeyEvent.KEYCODE_A + (c - 'A'))
            },
        ),
        Group(
            "기능",
            listOf(
                Entry("F1", KeyEvent.KEYCODE_F1), Entry("F2", KeyEvent.KEYCODE_F2),
                Entry("F3", KeyEvent.KEYCODE_F3), Entry("F4", KeyEvent.KEYCODE_F4),
                Entry("F5", KeyEvent.KEYCODE_F5), Entry("F6", KeyEvent.KEYCODE_F6),
                Entry("F7", KeyEvent.KEYCODE_F7), Entry("F8", KeyEvent.KEYCODE_F8),
                Entry("F9", KeyEvent.KEYCODE_F9), Entry("F10", KeyEvent.KEYCODE_F10),
                Entry("F11", KeyEvent.KEYCODE_F11), Entry("F12", KeyEvent.KEYCODE_F12),
            ),
        ),
        Group(
            "특수",
            listOf(
                Entry("Space", KeyEvent.KEYCODE_SPACE),
                Entry("Enter", KeyEvent.KEYCODE_ENTER),
                Entry("Tab", KeyEvent.KEYCODE_TAB),
                Entry("Esc", KeyEvent.KEYCODE_ESCAPE),
                Entry("Backspace", KeyEvent.KEYCODE_DEL),
                Entry("Delete", KeyEvent.KEYCODE_FORWARD_DEL),
                Entry("Insert", KeyEvent.KEYCODE_INSERT),
                Entry("Home", KeyEvent.KEYCODE_MOVE_HOME),
                Entry("End", KeyEvent.KEYCODE_MOVE_END),
                Entry("PageUp", KeyEvent.KEYCODE_PAGE_UP),
                Entry("PageDown", KeyEvent.KEYCODE_PAGE_DOWN),
                Entry("`", KeyEvent.KEYCODE_GRAVE),
                Entry("[", KeyEvent.KEYCODE_LEFT_BRACKET),
                Entry("]", KeyEvent.KEYCODE_RIGHT_BRACKET),
                Entry("\\", KeyEvent.KEYCODE_BACKSLASH),
                Entry(";", KeyEvent.KEYCODE_SEMICOLON),
                Entry("'", KeyEvent.KEYCODE_APOSTROPHE),
                Entry(",", KeyEvent.KEYCODE_COMMA),
                Entry(".", KeyEvent.KEYCODE_PERIOD),
                Entry("/", KeyEvent.KEYCODE_SLASH),
            ),
        ),
        Group(
            "방향",
            listOf(
                Entry("↑", KeyEvent.KEYCODE_DPAD_UP),
                Entry("↓", KeyEvent.KEYCODE_DPAD_DOWN),
                Entry("←", KeyEvent.KEYCODE_DPAD_LEFT),
                Entry("→", KeyEvent.KEYCODE_DPAD_RIGHT),
            ),
        ),
        Group(
            "조합키",
            listOf(
                Entry("Shift", KeyEvent.KEYCODE_SHIFT_LEFT),
                Entry("Ctrl", KeyEvent.KEYCODE_CTRL_LEFT),
                Entry("Alt", KeyEvent.KEYCODE_ALT_LEFT),
            ),
        ),
    )

    /** Flat picker order, matching the order the groups are declared in. */
    val all: List<Entry> = groups.flatMap { it.entries }

    private val byKeyCode: Map<Int, Entry> = all.associateBy { it.keyCode }

    fun labelOf(keyCode: Int): String =
        byKeyCode[keyCode]?.label ?: "keyCode $keyCode"

    /** Index into [all]; falls back to the first entry for a code the table does not know. */
    fun indexOf(keyCode: Int): Int = all.indexOfFirst { it.keyCode == keyCode }.takeIf { it >= 0 } ?: 0

    /** Picker labels, prefixed with their group so a flat spinner still reads clearly. */
    val pickerLabels: List<String> = groups.flatMap { group ->
        group.entries.map { "${group.title} · ${it.label}" }
    }
}
