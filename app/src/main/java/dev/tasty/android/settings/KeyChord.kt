package dev.tasty.android.settings

import android.view.KeyEvent

/**
 * A key combination, kept as the desktop keeps it: the modifiers in the order ctrl, alt, extra,
 * shift, then the key's name, joined by `+` and in lower case, such as `alt+shift+w`. `extra` is
 * the key beside Alt that Android calls Meta (Windows, Super or Command on other systems).
 *
 * [label] is how a page shows it: Ctrl, Alt, Shift and Meta, in that order, then the key, such as
 * `Alt+Shift+W`. Key names are values and are not translated.
 */
data class KeyChord(
    val ctrl: Boolean = false,
    val alt: Boolean = false,
    val meta: Boolean = false,
    val shift: Boolean = false,
    val key: String,
) {
    /** The stored form. */
    val token: String
        get() =
            buildList {
                if (ctrl) add("ctrl")
                if (alt) add("alt")
                if (meta) add("extra")
                if (shift) add("shift")
                add(key)
            }.joinToString("+")

    /** The shown form. */
    val label: String
        get() = (modifierNames(ctrl, alt, shift, meta) + keyLabel(key)).joinToString("+")

    /** The Android key of [key], or null for a name no key here has. */
    val keyCode: Int?
        get() = KEY_CODES[key]

    /** The meta state of a key event with the modifiers of this combination held. */
    val metaState: Int
        get() =
            (if (ctrl) KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON else 0) or
                (if (alt) KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON else 0) or
                (if (shift) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0) or
                (if (meta) KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON else 0)

    /** The shown name of [key] alone. */
    val keyName: String
        get() = keyLabel(key)

    override fun toString(): String = token

    companion object {
        /**
         * The combination stored as [token], or null for one that names no key. Modifier names are
         * read in any order and case; Meta's other names (`meta`, `super`, `win`) read as `extra`.
         * A key given by its character where the desktop records a name (`-`) reads as that name.
         */
        fun parse(token: String): KeyChord? {
            var rest = token.trim().lowercase()
            var ctrl = false
            var alt = false
            var meta = false
            var shift = false
            while (true) {
                val plus = rest.indexOf('+')
                // The last part is the key, even when it is `+` itself (`ctrl++`).
                if (plus <= 0 || plus == rest.lastIndex) break
                when (rest.substring(0, plus)) {
                    "ctrl", "control" -> ctrl = true
                    "alt" -> alt = true
                    "extra", "meta", "super", "win" -> meta = true
                    "shift" -> shift = true
                    else -> return null
                }
                rest = rest.substring(plus + 1)
            }
            if (rest.isEmpty()) return null
            return KeyChord(ctrl, alt, meta, shift, KEY_ALIASES[rest] ?: rest)
        }

        /**
         * The combination of a key that went down with [metaState] held, or null when [keyCode] is
         * a modifier or a key with no name here.
         */
        fun of(
            keyCode: Int,
            metaState: Int,
        ): KeyChord? {
            val key = keyName(keyCode) ?: return null
            return KeyChord(
                ctrl = metaState and KeyEvent.META_CTRL_ON != 0,
                alt = metaState and KeyEvent.META_ALT_ON != 0,
                meta = metaState and KeyEvent.META_META_ON != 0,
                shift = metaState and KeyEvent.META_SHIFT_ON != 0,
                key = key,
            )
        }

        /** The modifiers of [metaState] as a page shows them, such as `Ctrl+Alt`, or null when none is held. */
        fun heldLabel(metaState: Int): String? {
            val names =
                modifierNames(
                    ctrl = metaState and KeyEvent.META_CTRL_ON != 0,
                    alt = metaState and KeyEvent.META_ALT_ON != 0,
                    shift = metaState and KeyEvent.META_SHIFT_ON != 0,
                    meta = metaState and KeyEvent.META_META_ON != 0,
                )
            return names.takeIf { it.isNotEmpty() }?.joinToString("+")
        }

        /** Whether [keyCode] is a modifier or a lock, which only adds to a combination. */
        fun isModifier(keyCode: Int): Boolean = keyCode in MODIFIERS

        /** The desktop's name of [keyCode], or null for a key with no name here. */
        fun keyName(keyCode: Int): String? =
            when (keyCode) {
                in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> ('a' + (keyCode - KeyEvent.KEYCODE_A)).toString()
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> ('0' + (keyCode - KeyEvent.KEYCODE_0)).toString()
                in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> "f${keyCode - KeyEvent.KEYCODE_F1 + 1}"
                else -> NAMED[keyCode]
            }

        /** The keys the terminal takes as typing: a combination of one of them needs Ctrl, Alt or Meta. */
        fun isTyping(key: String): Boolean = key in TYPING

        private fun modifierNames(
            ctrl: Boolean,
            alt: Boolean,
            shift: Boolean,
            meta: Boolean,
        ): List<String> =
            buildList {
                if (ctrl) add("Ctrl")
                if (alt) add("Alt")
                if (shift) add("Shift")
                if (meta) add("Meta")
            }

        private fun keyLabel(key: String): String =
            KEY_LABELS[key]
                ?: when {
                    key.length > 1 && key[0] == 'f' && key.drop(1).all(Char::isDigit) -> key.uppercase()
                    else -> key.replaceFirstChar(Char::uppercaseChar)
                }

        private val NAMED =
            mapOf(
                KeyEvent.KEYCODE_ESCAPE to "escape",
                KeyEvent.KEYCODE_TAB to "tab",
                KeyEvent.KEYCODE_SPACE to "space",
                KeyEvent.KEYCODE_ENTER to "enter",
                KeyEvent.KEYCODE_NUMPAD_ENTER to "enter",
                KeyEvent.KEYCODE_DEL to "backspace",
                KeyEvent.KEYCODE_FORWARD_DEL to "delete",
                KeyEvent.KEYCODE_INSERT to "insert",
                KeyEvent.KEYCODE_MOVE_HOME to "home",
                KeyEvent.KEYCODE_MOVE_END to "end",
                KeyEvent.KEYCODE_PAGE_UP to "pageup",
                KeyEvent.KEYCODE_PAGE_DOWN to "pagedown",
                KeyEvent.KEYCODE_DPAD_UP to "up",
                KeyEvent.KEYCODE_DPAD_DOWN to "down",
                KeyEvent.KEYCODE_DPAD_LEFT to "left",
                KeyEvent.KEYCODE_DPAD_RIGHT to "right",
                KeyEvent.KEYCODE_MINUS to "minus",
                KeyEvent.KEYCODE_EQUALS to "=",
                KeyEvent.KEYCODE_COMMA to ",",
                KeyEvent.KEYCODE_PERIOD to ".",
                KeyEvent.KEYCODE_SEMICOLON to ";",
                KeyEvent.KEYCODE_APOSTROPHE to "'",
                KeyEvent.KEYCODE_LEFT_BRACKET to "[",
                KeyEvent.KEYCODE_RIGHT_BRACKET to "]",
                KeyEvent.KEYCODE_BACKSLASH to "\\",
                KeyEvent.KEYCODE_GRAVE to "`",
                KeyEvent.KEYCODE_SLASH to "/",
            )

        /** The key of each name; Enter is the main one, not the number pad's. */
        private val KEY_CODES: Map<String, Int> =
            buildMap {
                for (i in 0..25) put(('a' + i).toString(), KeyEvent.KEYCODE_A + i)
                for (i in 0..9) put(i.toString(), KeyEvent.KEYCODE_0 + i)
                for (i in 1..12) put("f$i", KeyEvent.KEYCODE_F1 + i - 1)
                for ((code, name) in NAMED) putIfAbsent(name, code)
            }

        private val MODIFIERS =
            setOf(
                KeyEvent.KEYCODE_SHIFT_LEFT,
                KeyEvent.KEYCODE_SHIFT_RIGHT,
                KeyEvent.KEYCODE_CTRL_LEFT,
                KeyEvent.KEYCODE_CTRL_RIGHT,
                KeyEvent.KEYCODE_ALT_LEFT,
                KeyEvent.KEYCODE_ALT_RIGHT,
                KeyEvent.KEYCODE_META_LEFT,
                KeyEvent.KEYCODE_META_RIGHT,
                KeyEvent.KEYCODE_SYM,
                KeyEvent.KEYCODE_FUNCTION,
                KeyEvent.KEYCODE_NUM,
                KeyEvent.KEYCODE_CAPS_LOCK,
                KeyEvent.KEYCODE_NUM_LOCK,
                KeyEvent.KEYCODE_SCROLL_LOCK,
            )

        private val TYPING = (('a'..'z') + ('0'..'9')).map(Char::toString).toSet() + setOf("space", "minus", "=")

        private val KEY_ALIASES = mapOf("-" to "minus", "esc" to "escape", "return" to "enter")

        private val KEY_LABELS =
            mapOf(
                "escape" to "Esc",
                "tab" to "Tab",
                "space" to "Space",
                "enter" to "Enter",
                "backspace" to "Backspace",
                "delete" to "Delete",
                "insert" to "Insert",
                "home" to "Home",
                "end" to "End",
                "pageup" to "PageUp",
                "pagedown" to "PageDown",
                "up" to "Up",
                "down" to "Down",
                "left" to "Left",
                "right" to "Right",
                "minus" to "-",
            )
    }
}

/** What a key does to a recording in progress. */
sealed interface Recording {
    /** Nothing to show: no modifier is held, or the key has no name here. */
    data object Waiting : Recording

    /** Modifiers are held and no key has ended the combination; [label] such as `Ctrl+Alt`. */
    data class Held(
        val label: String,
    ) : Recording

    /** A typing key came with no Ctrl, Alt or Meta: refused, the recording keeps waiting. */
    data object Plain : Recording

    /** Esc: the recording ends with nothing taken. */
    data object Cancel : Recording

    /** A combination ended by a key that is not a modifier. */
    data class Taken(
        val chord: KeyChord,
    ) : Recording

    companion object {
        /**
         * What a key that went [down] or up does. Modifiers going down or up change what is held; a
         * key that is not a modifier ends the combination when it goes down. Esc cancels. A to Z,
         * 0 to 9, Space, - and = need Ctrl, Alt or Meta: alone or with Shift only they are refused.
         */
        fun of(
            keyCode: Int,
            metaState: Int,
            down: Boolean,
        ): Recording {
            if (KeyChord.isModifier(keyCode) || !down) {
                return KeyChord.heldLabel(metaState)?.let(::Held) ?: Waiting
            }
            if (keyCode == KeyEvent.KEYCODE_ESCAPE) return Cancel
            val chord = KeyChord.of(keyCode, metaState) ?: return Waiting
            if (KeyChord.isTyping(chord.key) && !chord.ctrl && !chord.alt && !chord.meta) return Plain
            return Taken(chord)
        }
    }
}
