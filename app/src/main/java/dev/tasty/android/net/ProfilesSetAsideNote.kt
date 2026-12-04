package dev.tasty.android.net

import android.content.Context
import androidx.core.content.edit

/**
 * The note that the app set an unusable profile file aside ([SshProfiles]), kept in the app's
 * storage until the Remote page tells the user once. Only that it happened is kept: the name of
 * the moved file is in the app's own storage, where the user cannot open it.
 */
object ProfilesSetAsideNote {
    private const val PREFERENCES = "ssh_profiles"
    private const val SET_ASIDE = "set_aside"

    /** Notes that a profile file was set aside. */
    fun mark(context: Context) {
        preferences(context).edit(commit = true) { putBoolean(SET_ASIDE, true) }
    }

    /** Whether a profile file was set aside since the note was last taken; the note stays. */
    fun peek(context: Context): Boolean = preferences(context).getBoolean(SET_ASIDE, false)

    /** Whether a profile file was set aside since the last call; the note goes with this call. */
    fun take(context: Context): Boolean {
        val preferences = preferences(context)
        if (!preferences.getBoolean(SET_ASIDE, false)) return false
        preferences.edit(commit = true) { remove(SET_ASIDE) }
        return true
    }

    private fun preferences(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}
