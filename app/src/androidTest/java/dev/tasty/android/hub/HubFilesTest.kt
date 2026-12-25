package dev.tasty.android.hub

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.net.KeyVault
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.security.KeyStore

/**
 * The wrapped files of a Hub with the real Keystore. The addresses are of no Hub, and only their
 * folders and aliases are removed afterwards.
 */
@RunWith(AndroidJUnit4::class)
class HubFilesTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val here = "https://here-${System.nanoTime()}.invalid"
    private val there = "https://there-${System.nanoTime()}.invalid"
    private val sshAlias = "tasty-hub-files-test-${System.nanoTime()}"
    private val sshFolder = File(context.cacheDir, sshAlias)

    @Before
    fun nothingIsThere() {
        for (address in listOf(here, there)) check(!HubVault.folder(context, address).exists())
    }

    @After
    fun removeFilesAndAliases() {
        for (address in listOf(here, there)) HubVault.folder(context, address).deleteRecursively()
        sshFolder.deleteRecursively()
        for (alias in listOf(HubVault.alias(here), HubVault.alias(there), sshAlias)) keyStore().deleteEntry(alias)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun wrapped(
        address: String,
        name: String,
    ) = File(HubVault.folder(context, address), "$name.wrapped")

    private fun signIn(address: String): HubVault {
        val vault = HubVault.forHub(context, address)
        val seat = vault.newSeat()
        assertEquals(LoginStore.Stored, vault.saveLogin(seat, ACCOUNT, TOKEN.toByteArray()))
        assertTrue(vault.saveSlotKey(seat, PRINT, KEY))
        return vault
    }

    /** What a new process reads. */
    private fun login(address: String): VaultRead<StoredLogin> =
        HubVault.forHub(context, address).run { readLogin(newSeat()) }

    private fun assertSignedIn(address: String) {
        val vault = HubVault.forHub(context, address)
        val seat = vault.newSeat()
        val login = vault.readLogin(seat)
        assertTrue("$login", login is VaultRead.Found)
        (login as VaultRead.Found<StoredLogin>).value.use { assertEquals(TOKEN, String(it.refreshToken)) }
        val key = vault.readSlotKey(seat)
        assertTrue("$key", key is VaultRead.Found)
        (key as VaultRead.Found<StoredSlotKey>).value.use {
            assertTrue(it.isFor(ACCOUNT, PRINT))
            assertArrayEquals(KEY, it.key)
        }
    }

    @Test
    fun theFilesAreInTheNoBackupFolderAndDoNotShowTheSecrets() {
        signIn(here)
        assertSignedIn(here)
        val folder = HubVault.folder(context, here)
        assertEquals(File(context.noBackupFilesDir, "hub"), folder.parentFile)
        assertTrue(folder.name, Regex("[0-9a-f]{16}").matches(folder.name))
        assertEquals("tasty-hub-${folder.name}", HubVault.alias(here))
        assertEquals(listOf("login.wrapped", "slot-key.wrapped"), folder.list()?.sorted())
        for (name in listOf(HubVault.LOGIN, HubVault.SLOT_KEY)) {
            val content = String(wrapped(here, name).readBytes(), Charsets.ISO_8859_1)
            for (hidden in listOf(TOKEN.toByteArray(), KEY, PRINT, ACCOUNT.toByteArray())) {
                assertFalse(name, String(hidden, Charsets.ISO_8859_1) in content)
            }
            // The control: the search finds what is there.
            assertTrue(name, "TSKV" in content)
        }
    }

    @Test
    fun aFileUnderAnotherNameDoesNotOpen() {
        signIn(here)
        wrapped(here, HubVault.SLOT_KEY).copyTo(wrapped(here, HubVault.LOGIN), overwrite = true)
        assertEquals(VaultRead.Missing, login(here))
        assertFalse(wrapped(here, HubVault.LOGIN).exists())
        assertTrue(wrapped(here, HubVault.SLOT_KEY).exists())
    }

    @Test
    fun aFileOfAnotherHubDoesNotOpen() {
        signIn(here)
        signIn(there)
        wrapped(here, HubVault.LOGIN).copyTo(wrapped(there, HubVault.LOGIN), overwrite = true)
        assertEquals(VaultRead.Missing, login(there))
        assertFalse(wrapped(there, HubVault.LOGIN).exists())
        // The control: in its own folder it does.
        assertSignedIn(here)
    }

    @Test
    fun aLostKeystoreKeyOfOneHubLeavesTheOthersAndTheSshKeys() {
        signIn(here)
        signIn(there)
        val ssh = KeyVault(sshFolder, sshAlias)
        ssh.store("k1", byteArrayOf(1, 2, 3))
        keyStore().deleteEntry(HubVault.alias(here))
        assertEquals(VaultRead.KeyLost, login(here))
        assertEquals(emptyList<String>(), HubVault.folder(context, here).list()?.toList())
        assertSignedIn(there)
        assertArrayEquals(byteArrayOf(1, 2, 3), ssh.load("k1"))
        // Signing in again makes a new key.
        signIn(here)
        assertSignedIn(here)
    }

    @Test
    fun deletingTheKeystoreKeyDeletesOnlyThatAlias() {
        signIn(here)
        signIn(there)
        val vault = KeyVault(HubVault.folder(context, here), HubVault.alias(here))
        vault.deleteKeystoreKey()
        assertFalse(keyStore().containsAlias(HubVault.alias(here)))
        assertTrue(keyStore().containsAlias(HubVault.alias(there)))
        // There is none any more, which is no failure.
        vault.deleteKeystoreKey()
    }

    @Test
    fun aSignOutLeavesTheRecord() {
        val vault = HubVault.forHub(context, here)
        val record = HubRecordFile.forHub(context, here, vault)
        assertEquals(HubRecordState.New, record.read())
        assertTrue(record.update { it.copy(deviceName = "name") })
        val seat = vault.newSeat()
        assertEquals(LoginStore.Stored, vault.saveLogin(seat, ACCOUNT, TOKEN.toByteArray()))
        assertEquals(SignOut.Done, vault.signOut(seat))
        assertEquals(listOf(HubRecordFile.NAME), HubVault.folder(context, here).list()?.toList())
        val again = HubRecordFile.forHub(context, here, vault)
        assertEquals(HubRecordState.Ready, again.read())
        assertEquals("name", again.record().deviceName)
    }

    @Test
    fun theAppBacksNothingUp() {
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        val everything = listOf("root", "file", "database", "sharedpref", "external")
        assertEquals(mapOf("full-backup-content" to everything), excluded(R.xml.backup_rules))
        assertEquals(
            mapOf("cloud-backup" to everything, "device-transfer" to everything),
            excluded(R.xml.data_extraction_rules),
        )
    }

    /** The domains left out as a whole, by the element that leaves them out. Any other element fails. */
    private fun excluded(rules: Int): Map<String, List<String>> {
        val found = LinkedHashMap<String, MutableList<String>>()
        context.resources.getXml(rules).use { xml ->
            var section = ""
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG) continue
                when (xml.name) {
                    "data-extraction-rules" -> {}

                    "full-backup-content", "cloud-backup", "device-transfer" -> {
                        section = xml.name
                    }

                    "exclude" -> {
                        assertTrue(xml.getAttributeValue(null, "path") in listOf(null, "."))
                        found.getOrPut(section) { ArrayList() } += xml.getAttributeValue(null, "domain")
                    }

                    else -> {
                        throw AssertionError("an element that is not expected: ${xml.name}")
                    }
                }
            }
        }
        return found
    }

    private companion object {
        const val ACCOUNT = "11111111-2222-4333-8444-555555555555"
        const val TOKEN = "conspicuous-refresh-token"
        val PRINT = ByteArray(32) { (it + 1).toByte() }
        val KEY = ByteArray(32) { (it + 101).toByte() }
    }
}
