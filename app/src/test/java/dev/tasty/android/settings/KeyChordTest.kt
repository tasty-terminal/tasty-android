package dev.tasty.android.settings

import android.view.KeyEvent
import dev.tasty.android.ui.settings.PICKABLE_KEYS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Key combinations in the desktop's stored form and as a page shows them. */
class KeyChordTest {
    @Test
    fun aTokenReadsBackAsTheDesktopWritesIt() {
        val chord = checkNotNull(KeyChord.parse("alt+shift+w"))
        assertEquals(KeyChord(alt = true, shift = true, key = "w"), chord)
        assertEquals("alt+shift+w", chord.token)
        assertEquals("Alt+Shift+W", chord.label)
    }

    @Test
    fun modifiersAreStoredInTheDesktopOrderAndShownInThePageOrder() {
        val chord = checkNotNull(KeyChord.parse("shift+extra+alt+ctrl+f2"))
        assertEquals("ctrl+alt+extra+shift+f2", chord.token)
        assertEquals("Ctrl+Alt+Shift+Meta+F2", chord.label)
    }

    @Test
    fun metaHasOtherNamesAndAKeyMayBeItsCharacter() {
        assertEquals(KeyChord.parse("ctrl+extra+minus"), KeyChord.parse("Ctrl+Win+-"))
        assertEquals(KeyChord.parse("ctrl+extra+minus"), KeyChord.parse("control+super+minus"))
    }

    @Test
    fun aTokenThatNamesNoKeyIsRefused() {
        assertNull(KeyChord.parse(""))
        assertNull(KeyChord.parse("hyper+a"))
    }

    @Test
    fun aKeyDownGivesItsCombination() {
        val chord = KeyChord.of(KeyEvent.KEYCODE_T, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON)
        assertEquals(KeyChord(alt = true, key = "t"), chord)
        assertNull(KeyChord.of(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.META_SHIFT_ON))
    }

    @Test
    fun heldModifiersShowAsTheyWillBeShown() {
        assertEquals("Ctrl+Alt", KeyChord.heldLabel(KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON))
        assertNull(KeyChord.heldLabel(0))
    }
}

/** What each key does to a recording. */
class RecordingTest {
    @Test
    fun modifiersShowWhatIsHeld() {
        assertEquals(
            Recording.Held("Ctrl"),
            Recording.of(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.META_CTRL_ON, down = true),
        )
        assertEquals(Recording.Waiting, Recording.of(KeyEvent.KEYCODE_CTRL_LEFT, 0, down = false))
    }

    @Test
    fun aKeyThatIsNotAModifierEndsTheCombination() {
        assertEquals(
            Recording.Taken(KeyChord(ctrl = true, key = "w")),
            Recording.of(KeyEvent.KEYCODE_W, KeyEvent.META_CTRL_ON, down = true),
        )
        assertEquals(Recording.Taken(KeyChord(key = "f2")), Recording.of(KeyEvent.KEYCODE_F2, 0, down = true))
    }

    @Test
    fun aTypingKeyNeedsCtrlAltOrMeta() {
        assertEquals(Recording.Plain, Recording.of(KeyEvent.KEYCODE_A, 0, down = true))
        assertEquals(Recording.Plain, Recording.of(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON, down = true))
        assertEquals(
            Recording.Taken(KeyChord(meta = true, key = "a")),
            Recording.of(KeyEvent.KEYCODE_A, KeyEvent.META_META_ON, down = true),
        )
    }

    @Test
    fun escCancels() {
        assertEquals(Recording.Cancel, Recording.of(KeyEvent.KEYCODE_ESCAPE, 0, down = true))
    }

    @Test
    fun everyKeyThatCanBePickedHasAnAndroidKeyOfItsName() {
        for (key in PICKABLE_KEYS) {
            val code = checkNotNull(KeyChord(key = key).keyCode) { key }
            assertEquals(key, KeyChord.keyName(code))
        }
        assertEquals(PICKABLE_KEYS.size, PICKABLE_KEYS.toSet().size)
    }

    @Test
    fun theMetaStateReadsBackAsTheSameCombination() {
        val chord = KeyChord(ctrl = true, alt = true, meta = true, shift = true, key = "a")
        assertEquals(chord, KeyChord.of(checkNotNull(chord.keyCode), chord.metaState))
    }
}
