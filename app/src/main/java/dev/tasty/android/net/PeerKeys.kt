package dev.tasty.android.net

import android.content.Context
import androidx.annotation.WorkerThread
import uniffi.tasty_net.PeerStoreException
import uniffi.tasty_net.SetupFailure
import uniffi.tasty_net.TastyNet

/**
 * The trusted device IDs of remote Tasty peers, as the app shows and changes them. A peer is named
 * by the ID the app gives its profile (1 to 64 of `A-Z`, `a-z`, `0-9`, `_` and `-`), not by an
 * alias the user can edit. Device IDs are 64 lowercase hex digits.
 *
 * The first record of a peer is written by the handshakes of the entry's [TastyNet] through its
 * peer key store. Records are read through that store and replaced only through
 * [TastyNet.reregisterPeer], so a re-registration goes through the same entry.
 *
 * The calls read and write files, so they must not run on the UI thread.
 */
class PeerKeys(
    private val entry: NetworkEntry,
) {
    /**
     * The recorded device ID of [peer], or null when it has no record.
     *
     * @throws PeerStoreException when the record cannot be read.
     */
    @WorkerThread
    fun get(peer: String): String? = entry.peerStore.get(peer)

    /**
     * Replaces the record of [peer] with [deviceId]. Only the user's explicit re-registration may
     * call this, after a connection was refused because the peer's key changed.
     *
     * @throws PeerStoreException when the record cannot be written.
     */
    @WorkerThread
    fun reregister(
        peer: String,
        deviceId: String,
    ) = entry.net.reregisterPeer(peer, deviceId)

    companion object {
        /**
         * The records of this app install, in the [NetworkEntry.PEERS_DIR_NAME] folder next to the
         * device key under the no-backup files folder, so they are never part of a cloud backup or a
         * device transfer.
         *
         * @throws SetupFailure when the entry of this process cannot be opened.
         */
        suspend fun forApp(context: Context): PeerKeys = PeerKeys(NetworkEntry.forApp(context))
    }
}
