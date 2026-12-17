package dev.tasty.android.workspace

import android.view.KeyEvent
import androidx.compose.runtime.staticCompositionLocalOf
import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Keybindings

/**
 * Where the activity's keys go before any view gets them ([dispatch]). While a key is being
 * recorded, every key of the keyboard goes to the [recorder]. Otherwise, while the workspace is in
 * front ([runner] is set), a combination that is set runs its action and does not reach the
 * terminal; any other key goes on as before. The system's own keys (back, volume) always go on.
 */
class AppKeys {
    /** Takes every key while a recording popup is open. */
    var recorder: ((KeyEvent) -> Unit)? = null

    /** Runs an action; set while nothing covers the workspace. */
    var runner: ((AppAction) -> Unit)? = null

    // The keys whose going down was taken here: their going up is taken too, so no view gets half a key.
    private val taken = mutableSetOf<Int>()

    /** Whether [event] was taken here. [keys] are the keys in effect. */
    fun dispatch(
        event: KeyEvent,
        keys: Keybindings,
    ): Boolean {
        if (event.isSystem) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        if (!down && event.action == KeyEvent.ACTION_UP && taken.remove(event.keyCode)) return true
        recorder?.let { record ->
            record(event)
            if (down) taken += event.keyCode
            return true
        }
        val run = runner ?: return false
        if (!down) return false
        val chord = KeyChord.of(event.keyCode, event.metaState) ?: return false
        val action = keys.actionOf(chord) ?: return false
        taken += event.keyCode
        // A key held down runs its action once.
        if (event.repeatCount == 0) run(action)
        return true
    }
}

/** The activity's [AppKeys]. */
val LocalAppKeys = staticCompositionLocalOf { AppKeys() }
