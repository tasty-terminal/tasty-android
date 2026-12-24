package dev.tasty.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation

/**
 * Lets a test see the windows on screen. Without it Android 12 gives an active window only after an
 * accessibility event has named one, so `rootInActiveWindow` can stay null while the app is in front.
 */
fun UiAutomation.seeWindows() {
    serviceInfo = serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
}
