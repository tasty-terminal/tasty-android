package dev.tasty.android.ui

import androidx.compose.runtime.compositionLocalOf

/**
 * Whether this activity shares the screen with another one that has the input now. The window is then
 * without focus though nothing is over it, which a window of the system over it would look like too.
 */
internal val LocalBesideAnotherApp = compositionLocalOf { false }
