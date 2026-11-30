package dev.tasty.android.net

import android.content.Context
import uniffi.tasty_net.SetupFailure

/**
 * The device ID of the Tasty network that [entry] made or read in its key folder. Every entry over
 * the same folder has the same device ID; the secret key stays in the library.
 */
class DeviceIdentity(
    private val entry: NetworkEntry,
) {
    /** The device ID (the public key) as 64 lowercase hex digits. */
    fun deviceId(): String = entry.net.deviceId()

    companion object {
        /**
         * The folder under [Context.getNoBackupFilesDir] that holds the app's key, so the key is never
         * part of a cloud backup or a device transfer, and a new device gets a new device ID.
         */
        const val KEY_DIR_NAME = "net"

        /**
         * The identity of this app install, from the entry of this process ([NetworkEntry.forApp]).
         *
         * @throws SetupFailure when the device key cannot be made or read.
         */
        suspend fun forApp(context: Context): DeviceIdentity = DeviceIdentity(NetworkEntry.forApp(context))
    }
}
