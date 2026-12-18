package dev.tasty.android.terminal

import android.view.KeyEvent

/** Modifier keys held with a key press. */
data class KeyModifiers(
    val ctrl: Boolean = false,
    val alt: Boolean = false,
    val shift: Boolean = false,
)

/** Encodes key presses into the bytes an xterm-compatible shell expects. */
object KeyEncoder {
    private const val ESC = "\u001b"
    private const val DEL: Byte = 0x7f
    private const val CTRL_MASK = 0x1f

    /**
     * Returns the bytes for [keyCode], or null when the key produces no input.
     *
     * [unicodeChar] is the character the key types without Ctrl applied (0 when none).
     * [applicationCursor] selects `ESC O x` instead of `ESC [ x` for the arrow keys.
     */
    fun encode(
        keyCode: Int,
        unicodeChar: Int,
        modifiers: KeyModifiers,
        applicationCursor: Boolean,
    ): ByteArray? {
        special(keyCode, modifiers, applicationCursor)?.let { return it }
        if (unicodeChar == 0) return null
        val typed = typedBytes(unicodeChar, modifiers.ctrl) ?: return null
        return if (modifiers.alt) ESC.toByteArray() + typed else typed
    }

    /** Text typed on the soft keyboard. A newline submits the line like the Enter key. */
    fun text(text: CharSequence): ByteArray = text.toString().replace('\n', '\r').toByteArray(Charsets.UTF_8)

    private fun special(
        keyCode: Int,
        modifiers: KeyModifiers,
        applicationCursor: Boolean,
    ): ByteArray? {
        val sequence =
            when (keyCode) {
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    "\r"
                }

                KeyEvent.KEYCODE_DEL -> {
                    return byteArrayOf(DEL)
                }

                KeyEvent.KEYCODE_TAB -> {
                    if (modifiers.shift) "$ESC[Z" else "\t"
                }

                KeyEvent.KEYCODE_ESCAPE -> {
                    ESC
                }

                KeyEvent.KEYCODE_DPAD_UP -> {
                    arrow('A', modifiers, applicationCursor)
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    arrow('B', modifiers, applicationCursor)
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    arrow('C', modifiers, applicationCursor)
                }

                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    arrow('D', modifiers, applicationCursor)
                }

                KeyEvent.KEYCODE_MOVE_HOME -> {
                    lettered('H', modifiers)
                }

                KeyEvent.KEYCODE_MOVE_END -> {
                    lettered('F', modifiers)
                }

                KeyEvent.KEYCODE_INSERT -> {
                    numbered(2, modifiers)
                }

                KeyEvent.KEYCODE_FORWARD_DEL -> {
                    numbered(3, modifiers)
                }

                KeyEvent.KEYCODE_PAGE_UP -> {
                    numbered(5, modifiers)
                }

                KeyEvent.KEYCODE_PAGE_DOWN -> {
                    numbered(6, modifiers)
                }

                in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> {
                    function(keyCode - KeyEvent.KEYCODE_F1 + 1, modifiers)
                }

                else -> {
                    return null
                }
            }
        val bytes = sequence.toByteArray()
        return if (modifiers.alt && sequence.length == 1) ESC.toByteArray() + bytes else bytes
    }

    /** xterm's modifier parameter: 1, plus 1 for Shift, 2 for Alt and 4 for Ctrl. 1 is none and is left out. */
    private fun parameter(modifiers: KeyModifiers): Int =
        1 + (if (modifiers.shift) 1 else 0) + (if (modifiers.alt) 2 else 0) + (if (modifiers.ctrl) 4 else 0)

    /** `ESC [ letter`, or `ESC [ 1 ; parameter letter` with a modifier held. */
    private fun lettered(
        letter: Char,
        modifiers: KeyModifiers,
    ): String = parameter(modifiers).let { if (it == 1) "$ESC[$letter" else "$ESC[1;$it$letter" }

    /** `ESC [ number ~`, or `ESC [ number ; parameter ~` with a modifier held. */
    private fun numbered(
        number: Int,
        modifiers: KeyModifiers,
    ): String = parameter(modifiers).let { if (it == 1) "$ESC[$number~" else "$ESC[$number;$it~" }

    /** With a modifier held an arrow is the same in application cursor mode. */
    private fun arrow(
        letter: Char,
        modifiers: KeyModifiers,
        applicationCursor: Boolean,
    ): String = if (applicationCursor && parameter(modifiers) == 1) "${ESC}O$letter" else lettered(letter, modifiers)

    private fun function(
        number: Int,
        modifiers: KeyModifiers,
    ): String {
        if (number > FUNCTION_LETTERS.length) {
            return numbered(FUNCTION_CODES[number - FUNCTION_LETTERS.length - 1], modifiers)
        }
        val letter = FUNCTION_LETTERS[number - 1]
        return if (parameter(modifiers) == 1) "${ESC}O$letter" else lettered(letter, modifiers)
    }

    /** F1 to F4 end in a letter; F5 to F12 have a number. */
    private const val FUNCTION_LETTERS = "PQRS"

    private val FUNCTION_CODES = intArrayOf(15, 17, 18, 19, 20, 21, 23, 24)

    private fun typedBytes(
        unicodeChar: Int,
        ctrl: Boolean,
    ): ByteArray? {
        if (!ctrl) return String(Character.toChars(unicodeChar)).toByteArray(Charsets.UTF_8)
        val control =
            when (unicodeChar) {
                in 'a'.code..'z'.code, in 'A'.code..'Z'.code -> unicodeChar and CTRL_MASK
                ' '.code, '@'.code, '2'.code -> 0
                '['.code, '3'.code -> 0x1b
                '\\'.code, '4'.code -> 0x1c
                ']'.code, '5'.code -> 0x1d
                '^'.code, '6'.code -> 0x1e
                '_'.code, '-'.code, '/'.code, '7'.code -> CTRL_MASK
                '?'.code, '8'.code -> DEL.toInt()
                else -> return null
            }
        return byteArrayOf(control.toByte())
    }
}
