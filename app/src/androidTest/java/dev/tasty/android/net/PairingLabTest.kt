package dev.tasty.android.net

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.net.pairing.PairingInvite
import dev.tasty.android.net.pairing.PairingRecord
import dev.tasty.android.net.pairing.requestApproval
import dev.tasty.android.pairing.decodeQr
import dev.tasty.android.pairing.verifyEcho
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import uniffi.tasty_net.CancelHandle
import java.io.File
import java.net.Socket
import java.time.Instant

class PairingLabTest {
    @Test
    fun scanApproveAndReconnect() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("pairingLab") == "yes")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "invitation.png")
        // The image is the invitation, so it goes even when it cannot be read.
        val read = runCatching { decodeQr(context, Uri.fromFile(file)) }
        file.delete()
        assertFalse(file.exists())
        val qr = read.getOrThrow()
        val invite = PairingInvite.parse(qr, Instant.now().epochSecond)
        val keyDir = File(context.noBackupFilesDir, DeviceIdentity.KEY_DIR_NAME)
        runBlocking {
            val id = DeviceIdentity.forApp(context).deviceId()
            Socket().use { requestApproval(invite, id, it) }
            CancelHandle().use { verifyEcho(invite.host, keyDir, it) }
            val directory = File(context.cacheDir, "pairing-test").apply { mkdirs() }
            val record = PairingRecord(directory)
            try {
                record.store(invite.host)
                val restored = checkNotNull(PairingRecord(directory).load())
                assertEquals(invite.host.encode(), restored.encode())
                CancelHandle().use { verifyEcho(restored, keyDir, it) }
            } finally {
                record.forget()
            }
            assertNull(record.load())
        }
    }
}
