package dev.tasty.android.net

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.PinResult
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Runs the device key through Kotlin, the UniFFI bindings of the network library and Rust on a device. */
@RunWith(AndroidJUnit4::class)
class DeviceIdentityTest {
    private lateinit var parent: File
    private lateinit var keyDir: File

    @Before
    fun makeFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        parent = File(context.cacheDir, "tasty-net-test-${System.nanoTime()}")
        check(parent.mkdirs()) { "cannot create $parent" }
        keyDir = File(parent, "keys")
    }

    @After
    fun removeFolder() {
        parent.deleteRecursively()
    }

    /** The device ID of a new entry over [dir], closed after reading. */
    private fun deviceIdIn(dir: File): String = NetworkEntry.open(dir).use { DeviceIdentity(it).deviceId() }

    @Test
    fun createsAndReloadsTheSameDeviceId() {
        val first = deviceIdIn(keyDir)
        val second = deviceIdIn(keyDir)
        val other = deviceIdIn(File(parent, "other"))
        Log.i(TAG, "reload: first=$first second=$second other=$other")
        assertTrue(first, DEVICE_ID.matches(first))
        assertEquals(first, second)
        assertNotEquals(first, other)
        assertTrue(File(keyDir, "device_key").isFile)
    }

    @Test
    fun anExistingKeyIsNotReplaced() {
        val first = deviceIdIn(keyDir)
        val keyFile = File(keyDir, "device_key")
        val bytes = keyFile.readBytes()
        val modified = keyFile.lastModified()
        // The clock of the file system may be coarse; wait so a rewrite would move the time.
        Thread.sleep(1_100)
        val again = deviceIdIn(keyDir)
        Log.i(TAG, "keep: first=$first again=$again modified=$modified")
        assertEquals(first, again)
        assertArrayEquals(bytes, keyFile.readBytes())
        assertEquals(modified, keyFile.lastModified())
    }

    @Test
    fun threadsCreatingAtOnceGetTheSameDeviceId() {
        val threads = 8
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            // Each thread opens its own entry, not the one of the process.
            val futures =
                List(threads) {
                    pool.submit(
                        Callable {
                            barrier.await(10, TimeUnit.SECONDS)
                            deviceIdIn(keyDir)
                        },
                    )
                }
            val ids = futures.map { it.get(30, TimeUnit.SECONDS) }
            Log.i(TAG, "race: ${ids.size} threads, distinct=${ids.toSet()}")
            assertEquals(ids.toString(), 1, ids.toSet().size)
            assertTrue(ids.first(), DEVICE_ID.matches(ids.first()))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun oneFolderKeepsTheDeviceKeyAndThePeerRecords() {
        val peer = "profile-1"
        val keyFile = File(keyDir, "device_key")
        val record = File(File(keyDir, NetworkEntry.PEERS_DIR_NAME), "$peer.id")
        // The peer record holds this device's own ID; any valid ID would do.
        val first =
            NetworkEntry.open(keyDir).use { entry ->
                val id = entry.net.deviceId()
                assertEquals(PinResult.Inserted, entry.peerStore.pinIfAbsent(peer, id))
                id
            }
        val key = keyFile.readBytes()
        val recorded = record.readBytes()
        val again =
            NetworkEntry.open(keyDir).use { entry ->
                assertEquals(first, entry.peerStore.get(peer))
                entry.net.deviceId()
            }
        Log.i(TAG, "one folder: first=$first again=$again entries=${keyDir.list()?.sorted()}")
        assertEquals(first, again)
        assertArrayEquals(key, keyFile.readBytes())
        assertArrayEquals(recorded, record.readBytes())
        assertEquals("$first\n", record.readText())
    }

    @Test
    fun theAppEntryKeepsTheKeyUnderTheNoBackupFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val appKeyDir = File(context.noBackupFilesDir, "net")
        val existed = appKeyDir.exists()
        // The entry of the process stays open for the rest of the run, so its folder is not removed.
        val first = runBlocking { DeviceIdentity.forApp(context) }.deviceId()
        val entry = runBlocking { NetworkEntry.forApp(context) }
        Log.i(TAG, "forApp: dir=$appKeyDir existed=$existed first=$first")
        assertSame(entry, runBlocking { NetworkEntry.forApp(context) })
        assertTrue(File(appKeyDir, "device_key").isFile)
        assertTrue(first, DEVICE_ID.matches(first))
        assertEquals(first, entry.net.deviceId())
        // A key already in the expected folder must not hide the entry using another folder.
        assertEquals(first, deviceIdIn(appKeyDir))
    }

    @Test
    fun everyEntryGetsItsOwnInstanceId() {
        val ids = List(4) { NetworkEntry.config(keyDir).instanceId }
        Log.i(TAG, "instance IDs: $ids")
        assertTrue(ids.toString(), ids.all { INSTANCE_ID.matches(it) })
        assertEquals(ids.toString(), ids.size, ids.toSet().size)
    }

    private companion object {
        const val TAG = "DeviceIdentityTest"
        val DEVICE_ID = Regex("[0-9a-f]{64}")
        val INSTANCE_ID = Regex("[0-9a-f]{32}")
    }
}
