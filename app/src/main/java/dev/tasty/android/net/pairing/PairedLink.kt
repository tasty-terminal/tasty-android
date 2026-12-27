package dev.tasty.android.net.pairing

import dev.tasty.android.net.NetworkEntry
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import uniffi.tasty_net.AttachLink
import uniffi.tasty_net.AttachOptions
import uniffi.tasty_net.CancelHandle
import uniffi.tasty_net.HandshakeFailure
import uniffi.tasty_net.LinkHolder
import uniffi.tasty_net.P2pSetup
import uniffi.tasty_net.TastyNet
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Scoped to a foreground verification session. Call from an I/O dispatcher after LAN consent.
 *
 * With the app's key folder as [keyDir] this opens a second [TastyNet] over that folder, with P2P on,
 * for the length of the call, and makes a `p2p.lock` file in it. Only the debug-only pairing lab calls it.
 */
suspend fun PairedHost.withLink(
    keyDir: File,
    cancel: CancelHandle,
    useLink: suspend (AttachLink) -> Unit,
) {
    val path = P2pSetup("$address:$port", serverKey, listOf(deviceId))
    val config = NetworkEntry.config(keyDir).copy(p2p = path)
    TastyNet(config, null).use { net ->
        try {
            val start = TimeSource.Monotonic.markNow()
            val options = AttachOptions(LinkHolder.DIALER, null, null, null)
            while (true) {
                coroutineContext.ensureActive()
                val link =
                    try {
                        net.openAttach(deviceId, options, cancel)
                    } catch (e: HandshakeFailure) {
                        if (!e.isRetryable() || start.elapsedNow() >= 15.seconds) throw e
                        delay(350)
                        continue
                    }
                link.use {
                    check(it.peer().deviceId == deviceId)
                    useLink(it)
                }
                return
            }
        } finally {
            net.shutdown()
        }
    }
}
