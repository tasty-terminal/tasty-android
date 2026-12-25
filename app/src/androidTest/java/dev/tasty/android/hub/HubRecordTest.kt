package dev.tasty.android.hub

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.AccountMode
import uniffi.tasty_account.DeviceRecord
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.Locale

/** The record file of a Hub on the file system of a device, and its JSON. */
@RunWith(AndroidJUnit4::class)
class HubRecordTest {
    private lateinit var parent: File
    private lateinit var folder: File
    private lateinit var file: File

    @Before
    fun makeFolder() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        parent = File(context.cacheDir, "tasty-hub-record-test-${System.nanoTime()}")
        check(parent.mkdirs()) { "cannot create $parent" }
        // Neither is there yet, like on the first use.
        folder = File(parent, "hub/0123456789abcdef")
        file = File(folder, HubRecordFile.NAME)
    }

    @After
    fun removeFolder() {
        if (folder.parentFile?.exists() == true) Os.chmod(folder.parent, FOLDER_MODE)
        if (folder.exists()) Os.chmod(folder.path, FOLDER_MODE)
        parent.deleteRecursively()
    }

    private fun opened() = HubRecordFile(file, Any())

    private fun mode(of: File): Int = Os.stat(of.path).st_mode and 0b111_111_111

    private fun write(text: String) {
        folder.mkdirs()
        file.writeText(text)
    }

    @Test
    fun aRecordComesBackWhole() {
        val first = opened()
        assertEquals(HubRecordState.New, first.read())
        assertEquals(HubRecord(), first.record())
        assertFalse(file.exists())
        assertTrue(first.update { FULL })
        assertEquals(FOLDER_MODE, mode(folder))
        assertEquals(FOLDER_MODE, mode(checkNotNull(folder.parentFile)))
        assertEquals(FILE_MODE, mode(file))
        assertEquals(listOf(HubRecordFile.NAME), folder.list()?.toList())
        val second = opened()
        assertEquals(HubRecordState.Ready, second.read())
        assertEquals(FULL, second.record())
        // An empty name is not the same as none.
        assertTrue(second.update { it.copy(deviceName = "") })
        assertEquals("", opened().run { read().let { record().deviceName } })
        assertTrue(second.update { it.copy(deviceName = null) })
        assertEquals(null, opened().run { read().let { record().deviceName } })
    }

    @Test
    fun theFileHasTheKeysOfVersionOne() {
        assertEquals(HubRecordState.New, opened().run { read().also { update { FULL } } })
        val json = JSONObject(file.readText())
        assertEquals(1, json.get("version"))
        assertEquals("Pixel \"9\" 한글", json.get("device_name"))
        val account = json.getJSONObject("accounts").getJSONObject(A)
        assertEquals("""[4,null,1]""", account.getJSONObject("seen").getJSONArray("generations").toString())
        assertEquals("encrypted", account.getJSONObject("seen").get("mode"))
        assertEquals(3, account.getJSONObject("seen").get("key_epoch"))
        val newKey = account.getJSONArray("new_keys").getJSONObject(0)
        assertEquals(2, newKey.get("before_epoch"))
        assertEquals(6, newKey.get("expected_revision"))
        assertFalse(json.getJSONObject("accounts").getJSONObject(B).has("seen"))
        assertFalse("Pixel" in FULL.toString())
    }

    @Test
    fun onlyAMissingFileIsAFirstUse() {
        val writer = opened()
        writer.read()
        assertTrue(writer.update { FULL })
        for (blocked in listOf(file, folder, checkNotNull(folder.parentFile))) {
            val before = mode(blocked)
            Os.chmod(blocked.path, 0)
            val reader = opened()
            assertEquals("$blocked", HubRecordState.Unreadable, reader.read())
            assertThrows(IllegalStateException::class.java) { reader.record() }
            assertThrows(IllegalStateException::class.java) { reader.update { HubRecord() } }
            assertThrows(IllegalStateException::class.java) { reader.deleteDamaged() }
            Os.chmod(blocked.path, before)
            // It passed, and the generations are still there.
            assertEquals("$blocked", HubRecordState.Ready, reader.read())
            assertEquals(FULL, reader.record())
        }
        // The control: only without the file it is a first use.
        assertTrue(file.delete())
        assertEquals(HubRecordState.New, opened().read())
        assertTrue(folder.delete())
        assertEquals(HubRecordState.New, opened().read())
    }

    @Test
    fun aReadThatFailsIsNotAFirstUse() {
        write(HubRecordJson.encode(FULL))
        val failures =
            listOf<(FileDescriptor) -> ByteArray>(
                { throw IOException("asked for", ErrnoException("read", OsConstants.EIO)) },
                { throw ErrnoException("read", OsConstants.EIO) },
                // Not the error of the open, so it does not mean that there is no file.
                { throw ErrnoException("read", OsConstants.ENOENT) },
            )
        for (failure in failures) {
            assertEquals(HubRecordState.Unreadable, HubRecordFile(file, Any(), failure).read())
        }
        assertEquals(HubRecordState.Ready, opened().read())
    }

    @Test
    fun somethingElseThanAFileIsUnreadable() {
        folder.mkdirs()
        assertTrue(file.mkdir())
        assertEquals(HubRecordState.Unreadable, opened().read())
        assertTrue(file.delete())
        // A link, also one that leads nowhere.
        Os.symlink(File(parent, "nowhere").path, file.path)
        assertEquals(HubRecordState.Unreadable, opened().read())
        assertTrue(file.delete())
        // A pipe nobody writes to must not hold the read up.
        Os.mkfifo(file.path, FILE_MODE)
        assertEquals(HubRecordState.Unreadable, opened().read())
    }

    @Test
    fun aNewerRecordIsNotTouched() {
        for (text in listOf("""{"version":2}""", """{"version":9007199254740993,"accounts":[]}""")) {
            write(text)
            val record = opened()
            assertEquals(text, HubRecordState.Newer, record.read())
            assertThrows(IllegalStateException::class.java) { record.update { FULL } }
            assertThrows(IllegalStateException::class.java) { record.deleteDamaged() }
            assertEquals(text, file.readText())
        }
    }

    @Test
    fun anyWrongValueMakesTheRecordBad() {
        val good = HubRecordJson.encode(FULL)
        val print =
            FULL.accounts
                .getValue(A)
                .newKeys[0]
                .fingerprint
        val changes =
            listOf(
                "\"version\":1" to "\"version\":0",
                "\"version\":1" to "\"version\":\"1\"",
                "\"version\":1" to "\"version\":1.5",
                "\"version\":1" to "\"other\":1",
                "\"accounts\"" to "\"other\"",
                "\"device_name\":" to "\"device_name\":7,\"other\":",
                "\"device_name\":" to "\"device_name\":null,\"other\":",
                A to A.dropLast(1),
                B to B.uppercase(),
                "\"encrypted\"" to "\"Encrypted\"",
                "\"key_epoch\":3" to "\"key_epoch\":0",
                "\"key_epoch\":3" to "\"key_epoch\":\"3\"",
                "\"key_epoch\":3" to "\"key_epoch\":9007199254740992",
                "[4,null,1]" to "[4,null]",
                "[4,null,1]" to "[4,null,1,0]",
                "[4,null,1]" to "[4,null,-1]",
                "[4,null,1]" to "[4,null,9007199254740992]",
                "[4,null,1]" to "[4,null,true]",
                "\"generations\"" to "\"other\"",
                "\"seen\":{" to "\"seen\":null,\"other\":{",
                "\"new_keys\"" to "\"other\"",
                print to print.dropLast(1),
                print to print.dropLast(1) + "G",
                "\"before_epoch\":2" to "\"before_epoch\":-1",
                "\"before_epoch\":2" to "\"other\":2",
                "\"expected_revision\":6" to "\"expected_revision\":-1",
                "\"expected_revision\":6" to "\"expected_revision\":\"6\"",
                "\"expected_revision\":6" to "\"expected_revision\":9007199254740992",
                "\"expected_revision\":6" to "\"other\":6",
            ).map { (old, new) ->
                assertTrue(old, old in good)
                good.replace(old, new)
            }
        val texts = changes + listOf("", "null", "[]", "1", good.dropLast(1), "$good x", good + good)
        for (text in texts) {
            write(text)
            assertEquals(text, HubRecordState.Bad, opened().read())
            assertEquals(text, file.readText())
        }
        file.writeBytes(good.toByteArray().also { it[good.indexOf("Pixel")] = 0xFF.toByte() })
        assertEquals(HubRecordState.Bad, opened().read())
        // The controls: the text as it is, with space after it, and with a key this version does not know.
        for (text in listOf(good, "$good\n", good.replace("\"version\":1", "\"version\":1,\"other\":[]"))) {
            write(text)
            assertEquals(text, HubRecordState.Ready, opened().run { read().also { assertEquals(FULL, record()) } })
        }
    }

    @Test
    fun theLargestCountersComeBack() {
        val most = (1UL shl 53) - 1UL
        val seen = DeviceRecord(AccountMode.PLAIN, most, listOf(most, 0UL, null))
        // More new keys than one page would show: none of them is dropped.
        val keys = List(300) { UnconfirmedKey("%064x".format(Locale.ROOT, it), it.toLong(), most.toLong() - it) }
        val record = HubRecord(accounts = mapOf(A to HubAccountRecord(seen, keys)))
        opened().run { read().also { assertTrue(update { record }) } }
        assertEquals(record, opened().run { read().let { record() } })
    }

    @Test
    fun aRecordThatCannotBeWrittenIsKeptAndWrittenTheNextTime() {
        val record = opened()
        record.read()
        assertTrue(record.update { FULL })
        // A folder in the place of the temporary file: the write fails, the old file stays.
        val inTheWay = File(folder, "${HubRecordFile.NAME}.tmp")
        assertTrue(inTheWay.mkdir())
        assertFalse(record.update { it.copy(deviceName = "new") })
        assertEquals("new", record.record().deviceName)
        assertEquals(HubRecordState.Ready, record.read())
        assertEquals("new", record.record().deviceName)
        assertEquals(FULL, opened().run { read().let { record() } })
        assertFalse(record.update { it })
        assertTrue(inTheWay.delete())
        assertTrue(record.update { it })
        assertEquals("new", opened().run { read().let { record().deviceName } })
        // Nothing to write any more: a change that changes nothing leaves the file alone.
        assertTrue(inTheWay.mkdir())
        assertTrue(record.update { it })
    }

    @Test
    fun aDamagedRecordIsDeletedOnlyWhenAsked() {
        write("{")
        val record = opened()
        assertEquals(HubRecordState.Bad, record.read())
        Os.chmod(folder.path, READ_ONLY_MODE)
        assertFalse(record.deleteDamaged())
        Os.chmod(folder.path, FOLDER_MODE)
        assertEquals(HubRecordState.Bad, record.read())
        assertTrue(record.deleteDamaged())
        assertFalse(file.exists())
        assertEquals(HubRecordState.New, record.read())
        assertEquals(HubRecord(), record.record())
        assertTrue(record.update { FULL })
        assertEquals(HubRecordState.Ready, opened().read())
    }

    private companion object {
        const val A = "11111111-2222-4333-8444-555555555555"
        const val B = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
        const val FOLDER_MODE = 0b111_000_000
        const val READ_ONLY_MODE = 0b101_000_000
        const val FILE_MODE = 0b110_000_000

        val FULL =
            HubRecord(
                deviceName = "Pixel \"9\" 한글",
                accounts =
                    mapOf(
                        A to
                            HubAccountRecord(
                                seen = DeviceRecord(AccountMode.ENCRYPTED, 3UL, listOf(4UL, null, 1UL)),
                                newKeys =
                                    listOf(
                                        UnconfirmedKey(
                                            fingerprint = "0123456789abcdef".repeat(4),
                                            beforeEpoch = 2,
                                            expectedRevision = 6,
                                        ),
                                    ),
                            ),
                        B to HubAccountRecord(),
                    ),
            )
    }
}
