package dev.tasty.android.ui

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry

/** Whether the on-screen keyboard shows beside the emulator's hardware one. A test puts back what it was. */
class KeyboardSetting {
    /** What it was before the first change, "null" when it was not set, and null before that. */
    private var before: String? = null

    fun show() = set(1)

    fun hide() = set(0)

    private fun set(value: Int) {
        if (before == null) before = shell("settings get secure $NAME").trim()
        shell("settings put secure $NAME $value")
    }

    fun putBack() {
        val value = before ?: return
        shell(if (value == "null") "settings delete secure $NAME" else "settings put secure $NAME $value")
    }

    companion object {
        private const val NAME = "show_ime_with_hard_keyboard"

        /** Runs [command] as the shell of the device and gives what it wrote. */
        fun shell(command: String): String {
            val out = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
            return ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes().decodeToString() }
        }
    }
}
