package dev.tasty.android.settings

import android.annotation.SuppressLint
import android.content.SharedPreferences

/**
 * Makes [change] on the disk before it returns; false when the disk did not take it. The memory
 * has it either way. The KTX `edit(commit = true)` does not say which it was.
 */
@SuppressLint("UseKtx")
internal fun SharedPreferences.commit(change: SharedPreferences.Editor.() -> Unit): Boolean =
    edit().apply(change).commit()
