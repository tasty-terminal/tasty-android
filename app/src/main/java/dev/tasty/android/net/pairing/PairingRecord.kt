package dev.tasty.android.net.pairing

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException

/** Single-host record under noBackupFilesDir. Only the public route survives a session. */
class PairingRecord(
    directory: File,
) {
    private val file = AtomicFile(File(directory, "pairing-lab-v1"))

    @Synchronized
    fun load(): PairedHost? =
        try {
            PairedHost.parse(file.readFully().decodeToString())
        } catch (_: FileNotFoundException) {
            null
        }

    @Synchronized
    fun store(host: PairedHost) {
        val stream = file.startWrite()
        try {
            stream.write(host.encode().toByteArray())
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    @Synchronized
    fun forget() = file.delete()
}
