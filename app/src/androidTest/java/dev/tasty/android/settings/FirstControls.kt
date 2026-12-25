package dev.tasty.android.settings

/** Puts Easy controls and the floating keys back to what the app starts with, without the icons of others. */
fun AppSettings.firstControls() {
    updateEasy { EasyControls.FIRST }
    updatePad { FloatingKeys.FIRST }
    sweepIcons()
}
