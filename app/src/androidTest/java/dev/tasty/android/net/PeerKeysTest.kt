package dev.tasty.android.net

import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.core.filePeerKeyStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.PeerKeyStore
import uniffi.tasty_net.PeerStoreException
import uniffi.tasty_net.PinResult
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs the peer key records through Kotlin, the UniFFI bindings of the network library and the app's
 * Rust store on a device.
 */
@RunWith(AndroidJUnit4::class)
class PeerKeysTest {
    private lateinit var parent: File
    private lateinit var keyDir: File
    private lateinit var peersDir: File

    @Before
    fun makeFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        parent = File(context.cacheDir, "tasty-peers-test-${System.nanoTime()}")
        check(parent.mkdirs()) { "cannot create $parent" }
        // Not created yet, so the first record (or the entry) also creates the folders.
        keyDir = File(parent, "net")
        peersDir = File(keyDir, NetworkEntry.PEERS_DIR_NAME)
    }

    @After
    fun removeFolder() {
        parent.deleteRecursively()
    }

    /** The app's file store over [dir], as the network bindings get it. */
    private fun store(dir: File = peersDir): PeerKeyStore = filePeerKeyStore(dir.absolutePath)

    /** [count] different valid device IDs, made as device keys in folders of this test. */
    private fun deviceIds(count: Int): List<String> =
        List(count) { NetworkEntry.open(File(parent, "key-$it")).use { entry -> entry.net.deviceId() } }

    @Test
    fun theFirstPinInsertsAndTheNextFindsIt() {
        val (first, second) = deviceIds(2)
        val store = store()
        assertNull(store.get(PEER))
        assertEquals(PinResult.Inserted, store.pinIfAbsent(PEER, first))
        assertEquals(PinResult.Existing(first), store.pinIfAbsent(PEER, first))
        val record = File(peersDir, "$PEER.id")
        val bytes = record.readBytes()
        // Another ID does not change the record.
        val other = store().pinIfAbsent(PEER, second)
        Log.i(TAG, "pin: first=$first second=$second other=$other")
        assertEquals(PinResult.Existing(first), other)
        assertEquals(first, store.get(PEER))
        assertArrayEquals(bytes, record.readBytes())
        assertEquals("$first\n", record.readText())
        assertEquals(listOf("$PEER.id"), peersDir.list()?.sorted())
    }

    @Test
    fun threadsPinningAtOnceInsertOnce() {
        val threads = 8
        val ids = deviceIds(threads)
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures =
                ids.map { id ->
                    pool.submit(
                        Callable {
                            barrier.await(10, TimeUnit.SECONDS)
                            id to store().pinIfAbsent(PEER, id)
                        },
                    )
                }
            val results = futures.map { it.get(30, TimeUnit.SECONDS) }
            val winners = results.filter { (_, pin) -> pin == PinResult.Inserted }
            Log.i(TAG, "race: ${results.size} threads, inserted=${winners.size}, results=$results")
            assertEquals(results.toString(), 1, winners.size)
            val winner = winners.single().first
            // Every call that lost got the winner's ID, not its own.
            assertEquals(
                results.toString(),
                threads - 1,
                results.count { (_, pin) -> pin == PinResult.Existing(winner) },
            )
            assertEquals(winner, store().get(PEER))
            assertEquals(listOf("$PEER.id"), peersDir.list()?.sorted())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun reregisterReplacesTheRecordThroughTheEntry() {
        val (first, second) = deviceIds(2)
        NetworkEntry.open(keyDir).use { entry ->
            val keys = PeerKeys(entry)
            assertEquals(PinResult.Inserted, entry.peerStore.pinIfAbsent(PEER, first))
            keys.reregister(PEER, second)
            Log.i(TAG, "reregister: first=$first second=$second now=${keys.get(PEER)}")
            // The same store object the entry was made with reads the new record.
            assertEquals(second, entry.peerStore.get(PEER))
            assertEquals(second, keys.get(PEER))
            assertEquals(PinResult.Existing(second), entry.peerStore.pinIfAbsent(PEER, first))
            // A peer without a record can be registered directly.
            keys.reregister("profile-2", first)
            assertEquals(first, store().get("profile-2"))
        }
        assertEquals(listOf("$PEER.id", "profile-2.id"), peersDir.list()?.sorted())
    }

    @Test
    fun aCorruptRecordIsReportedAndKept() {
        val (id) = deviceIds(1)
        check(peersDir.mkdirs()) { "cannot create $peersDir" }
        val record = File(peersDir, "$PEER.id")
        record.writeText("broken\n")
        val store = store()
        val onGet = assertThrows(PeerStoreException.Failed::class.java) { store.get(PEER) }
        val onPin = assertThrows(PeerStoreException.Failed::class.java) { store.pinIfAbsent(PEER, id) }
        Log.i(TAG, "corrupt: get=${onGet.reason} pin=${onPin.reason}")
        assertTrue(onGet.reason, onGet.reason.contains("corrupt"))
        assertTrue(onPin.reason, onPin.reason.contains("corrupt"))
        assertEquals("broken\n", record.readText())
        assertEquals(listOf("$PEER.id"), peersDir.list()?.sorted())
    }

    @Test
    fun invalidInputIsRefused() {
        val (id) = deviceIds(1)
        NetworkEntry.open(keyDir).use { entry ->
            val store = entry.peerStore
            val failures =
                listOf(
                    assertThrows(PeerStoreException.Failed::class.java) { store.pinIfAbsent("a/b", id) },
                    assertThrows(PeerStoreException.Failed::class.java) { store.get("") },
                    assertThrows(PeerStoreException.Failed::class.java) { store.pinIfAbsent(PEER, id.uppercase()) },
                    assertThrows(PeerStoreException.Failed::class.java) { PeerKeys(entry).reregister(PEER, "zz") },
                )
            Log.i(TAG, "invalid: ${failures.map { it.reason }}")
            assertTrue(failures.all { it.reason.isNotEmpty() })
        }
        assertFalse(peersDir.exists())
    }

    @Test
    fun theFirstPinCreatesTwoMissingFolders() {
        val (id) = deviceIds(1)
        val netDir = File(parent, "other")
        val nestedDir = File(netDir, "peers")
        val pin = store(nestedDir).pinIfAbsent(PEER, id)
        Log.i(TAG, "folders: net=${netDir.isDirectory} peers=${nestedDir.isDirectory} pin=$pin")
        assertEquals(PinResult.Inserted, pin)
        assertTrue(netDir.isDirectory)
        assertEquals(id, store(nestedDir).get(PEER))
        assertEquals(listOf("$PEER.id"), nestedDir.list()?.sorted())
    }

    @Test
    fun aLeftTemporaryFileIsIgnored() {
        val (left, id) = deviceIds(2)
        check(peersDir.mkdirs()) { "cannot create $peersDir" }
        // What a process that died before its rename leaves behind.
        val temp = File(peersDir, ".$PEER.1.2.3.tmp")
        temp.writeText("$left\n")
        val store = store()
        assertNull(store.get(PEER))
        val pin = store.pinIfAbsent(PEER, id)
        Log.i(TAG, "leftover: left=$left id=$id pin=$pin")
        assertEquals(PinResult.Inserted, pin)
        assertEquals(id, store.get(PEER))
        assertEquals("$left\n", temp.readText())
        assertEquals(listOf(".$PEER.1.2.3.tmp", "$PEER.id"), peersDir.list()?.sorted())
    }

    @Test
    fun theFolderAndTheRecordArePrivate() {
        val (id) = deviceIds(1)
        store().pinIfAbsent(PEER, id)
        val folderMode = Os.stat(peersDir.path).st_mode and 0b111_111_111
        val recordMode = Os.stat(File(peersDir, "$PEER.id").path).st_mode and 0b111_111_111
        Log.i(TAG, "modes: folder=${folderMode.toString(8)} record=${recordMode.toString(8)}")
        assertEquals("700", folderMode.toString(8))
        assertEquals("600", recordMode.toString(8))
    }

    @Test
    fun forAppKeepsTheRecordsUnderTheNoBackupFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val appPeersDir = File(File(context.noBackupFilesDir, "net"), "peers")
        val peer = "forapp-test-${System.nanoTime()}"
        val record = File(appPeersDir, "$peer.id")
        val (first, second) = deviceIds(2)
        // The entry of the process stays open for the rest of the run, so the folders stay. The record
        // is removed only when this test made it: a record that was already there is someone else's.
        var inserted = false
        try {
            val entry = runBlocking { NetworkEntry.forApp(context) }
            val pin = entry.peerStore.pinIfAbsent(peer, first)
            inserted = pin == PinResult.Inserted
            Log.i(TAG, "forApp: dir=$appPeersDir pin=$pin")
            assertEquals(PinResult.Inserted, pin)
            assertTrue(record.isFile)
            assertEquals(first, store(appPeersDir).get(peer))
            val keys = runBlocking { PeerKeys.forApp(context) }
            assertEquals(first, keys.get(peer))
            keys.reregister(peer, second)
            assertEquals(second, store(appPeersDir).get(peer))
        } finally {
            if (inserted) record.delete()
        }
    }

    private companion object {
        const val TAG = "PeerKeysTest"
        const val PEER = "profile-1"
    }
}
