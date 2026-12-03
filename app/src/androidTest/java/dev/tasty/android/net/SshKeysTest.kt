package dev.tasty.android.net

import android.content.Context
import android.net.Uri
import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshKeyException
import dev.tasty.android.core.opensshPublicLine
import dev.tasty.android.core.sshProfilesLoad
import dev.tasty.android.core.sshProfilesSave
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import kotlin.concurrent.thread

/**
 * Makes and imports SSH keys through the key vault (Android Keystore), the SSH folder and the
 * Rust core on a device. Each test uses its own folders and Keystore alias and removes only
 * them; the app's alias and folders are never touched.
 */
@RunWith(AndroidJUnit4::class)
class SshKeysTest {
    private lateinit var context: Context
    private lateinit var parent: File
    private lateinit var alias: String
    private lateinit var vault: KeyVault
    private lateinit var folder: SshFolder
    private lateinit var profiles: SshProfiles
    private lateinit var keys: SshKeys

    @Before
    fun makeFolders() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        parent = File(context.cacheDir, "tasty-sshkeys-test-${System.nanoTime()}")
        check(parent.mkdirs()) { "cannot create $parent" }
        alias = "tasty-key-vault-test-${System.nanoTime()}"
        check(alias != KeyVault.APP_ALIAS)
        vault = KeyVault(File(parent, KeyVault.DIR_NAME), alias)
        folder = SshFolder(File(parent, SshFolder.DIR_NAME))
        profiles = SshProfiles(File(parent, SshProfiles.DIR_NAME))
        keys = SshKeys(vault, folder, profiles)
    }

    @After
    fun removeFoldersAndAlias() {
        parent.deleteRecursively()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }

    private fun mode(file: File): String = (Os.stat(file.path).st_mode and 0b111_111_111).toString(8)

    private fun keyWords(line: String): String = line.split(' ').take(2).joinToString(" ")

    /** The files under the app's data folders whose bytes contain [needle]. */
    private fun filesContaining(needle: ByteArray): List<File> =
        listOf(context.noBackupFilesDir, context.filesDir, context.cacheDir)
            .flatMap { it.walkTopDown().filter(File::isFile).toList() }
            .filter { file -> file.readBytes().indexOf(needle) >= 0 }

    private fun ByteArray.indexOf(needle: ByteArray): Int {
        if (needle.isEmpty()) return 0
        for (i in 0..size - needle.size) {
            if (needle.indices.all { this[i + it] == needle[it] }) return i
        }
        return -1
    }

    @Test
    fun aMadeKeyIsOpenSshAndItsPublicLineMatches() {
        val added = keys.make("made", "phone key")
        assertEquals(KeyVault.StoreResult.Inserted, added.stored)
        val line = added.publicLine!!
        assertTrue(line, line.startsWith("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAI"))
        assertTrue(line, line.endsWith(" phone key"))
        val text = vault.useSecret("made") { String(it, Charsets.UTF_8) }!!
        assertTrue(text.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----\n"))
        assertTrue(text.endsWith("-----END OPENSSH PRIVATE KEY-----\n"))
        assertEquals(line, vault.useSecret("made") { opensshPublicLine(it) })
        assertEquals("$line\n", folder.publicKeyFile("made").readText())
        assertEquals(line, keys.publicLine("made"))
        val modes =
            listOf(folder.dir, folder.publicKeyFile("made"), File(parent, "keys"), File(parent, "keys/made.wrapped"))
        Log.i(TAG, "made: line=$line modes=${modes.map(::mode)}")
        assertEquals(listOf("700", "600", "700", "600"), modes.map(::mode))
        // Two made keys differ.
        assertNotEquals(keyWords(line), keyWords(keys.make("other", "phone key").publicLine!!))
    }

    @Test
    fun aSecondMakeUnderTheNameKeepsTheFirstKey() {
        val first = keys.make("k", "first")
        val wrapped = File(parent, "keys/k.wrapped").readBytes()
        val second = keys.make("k", "second")
        assertEquals(KeyVault.StoreResult.Exists, second.stored)
        assertEquals(first.publicLine, second.publicLine)
        assertArrayEquals(wrapped, File(parent, "keys/k.wrapped").readBytes())
        assertEquals("${first.publicLine}\n", folder.publicKeyFile("k").readText())
    }

    @Test
    fun aMissingOrWrongPublicKeyFileIsWrittenAgainFromTheStoredKey() {
        val line = keys.make("k", "c").publicLine!!
        val pub = folder.publicKeyFile("k")

        // The wrapped key was stored but the public key file was not (a failed second step).
        assertTrue(pub.delete())
        assertEquals(line, keys.publicLine("k"))
        assertEquals("$line\n", pub.readText())

        // A retried make finds the key and also writes the file again.
        assertTrue(pub.delete())
        assertEquals(KeyVault.StoreResult.Exists, keys.make("k", "c").stored)
        assertEquals("$line\n", pub.readText())

        // Anything else than the line and one LF is replaced: another key, the same key with
        // another comment, the line with more lines after it, a file over the size limit, bytes
        // that are not UTF-8, the line without a line break, with CRLF and with CR only.
        val others =
            listOf(
                "${SshKeyFixtures.OPENSSH_PLAIN_PUB}\n".toByteArray(),
                "${keyWords(line)} renamed\n".toByteArray(),
                "$line\nssh-ed25519 AAAA extra\n".toByteArray(),
                ByteArray(16 * 1024 + 1) { 'a'.code.toByte() },
                byteArrayOf(-1, -2, '\n'.code.toByte()),
                line.toByteArray(),
                "$line\r\n".toByteArray(),
                "$line\r".toByteArray(),
            )
        for ((i, other) in others.withIndex()) {
            pub.writeBytes(other)
            assertEquals("case $i", line, keys.publicLine("k"))
            assertEquals("case $i", "$line\n", pub.readText())
        }

        // A link is not followed or replaced.
        assertTrue(pub.delete())
        Os.symlink(File(folder.dir, SshFolder.CONFIG).path, pub.path)
        assertThrows(SshFileException.Io::class.java) { keys.publicLine("k") }
        assertTrue(pub.delete())

        // A name without a key has no line, and a stray file for it is left alone.
        folder.writePublicKey("none", line)
        assertNull(keys.publicLine("none"))
        assertTrue(folder.publicKeyFile("none").exists())
    }

    @Test
    fun aPublicKeyFileLeftFromAnEarlierKeyIsNotReturned() {
        val old = keys.make("k", "old").publicLine!!
        assertEquals(KeyVault.Removal.Removed, vault.delete("k"))
        // A key whose public key cannot be read, under the name of the deleted one.
        val pem = keys.importKey("k", SshKeyFixtures.PEM_EC.toByteArray())
        assertEquals(KeyVault.StoreResult.Inserted, pem.stored)
        assertNull(pem.publicLine)
        assertNull(keys.publicLine("k"))
        assertNull(keys.importKey("k", SshKeyFixtures.PEM_EC.toByteArray()).publicLine)
        // The control: the stale file is still there, so it was really not returned.
        assertEquals("$old\n", folder.publicKeyFile("k").readText())
    }

    @Test
    fun importedKeysAreStoredAsTheyAreWithThePublicKeyWhenItCanBeRead() {
        // From a file picker: the bytes come from a content resolver stream.
        val source = File(parent, "picked-key")
        source.writeText(SshKeyFixtures.OPENSSH_PLAIN)
        val plain =
            context.contentResolver.openInputStream(Uri.fromFile(source))!!.use {
                keys.importKey("plain", it)
            }
        assertTrue(source.delete())
        assertEquals(KeyVault.StoreResult.Inserted, plain.stored)
        assertEquals(SshKeyFixtures.OPENSSH_PLAIN_PUB, plain.publicLine)

        // Pasted text.
        val locked = keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        assertEquals(keyWords(SshKeyFixtures.OPENSSH_LOCKED_PUB), locked.publicLine)
        val pem = keys.importKey("pem", SshKeyFixtures.PEM_EC.toByteArray())
        assertNull(pem.publicLine)

        val results = listOf(plain, locked, pem).map { it.publicLine }
        Log.i(TAG, "import: lines=$results files=${folder.dir.list()?.sorted()}")
        val inputs =
            listOf(
                "plain" to SshKeyFixtures.OPENSSH_PLAIN,
                "locked" to SshKeyFixtures.OPENSSH_LOCKED,
                "pem" to SshKeyFixtures.PEM_EC,
            )
        for ((name, text) in inputs) {
            assertArrayEquals(name, text.toByteArray(), vault.load(name))
        }
        assertEquals("${SshKeyFixtures.OPENSSH_PLAIN_PUB}\n", folder.publicKeyFile("plain").readText())
        assertEquals("${keyWords(SshKeyFixtures.OPENSSH_LOCKED_PUB)}\n", folder.publicKeyFile("locked").readText())
        // The PEM key is stored without a public key file, and asking again finds none.
        assertFalse(folder.publicKeyFile("pem").exists())
        assertNull(keys.publicLine("pem"))
        assertFalse(folder.publicKeyFile("pem").exists())
    }

    @Test
    fun importClearsTheBytesItWasGiven() {
        val bytes = SshKeyFixtures.OPENSSH_PLAIN.toByteArray()
        keys.importKey("k", bytes)
        assertArrayEquals(ByteArray(bytes.size), bytes)
        val refused = byteArrayOf(-1, -2, 3)
        assertThrows(SshKeyImportException::class.java) { keys.importKey("bad", refused) }
        assertArrayEquals(ByteArray(3), refused)
    }

    @Test
    fun bytesThatCannotBeAKeyAreRefusedAndNothingIsStored() {
        val cases =
            listOf(
                ByteArray(0) to SshKeyImportException.Kind.Empty,
                byteArrayOf(0x30, -126, 0x01, 0x22) to SshKeyImportException.Kind.NotText,
                // Valid text first, then a byte that cannot be UTF-8.
                "-----BEGIN".toByteArray() + byteArrayOf(-1) to SshKeyImportException.Kind.NotText,
                "PuTTY-User-Key-File-3: ssh-ed25519\nEncryption: none\n".toByteArray() to
                    SshKeyImportException.Kind.Unsupported,
                "\r\n  PuTTY-User-Key-File-2: ssh-rsa\n".toByteArray() to SshKeyImportException.Kind.Unsupported,
            )
        for ((i, case) in cases.withIndex()) {
            val (bytes, kind) = case
            val error = assertThrows(SshKeyImportException::class.java) { keys.importKey("k$i", bytes) }
            assertEquals("case $i", kind, error.kind)
        }
        assertEquals(emptyList<String>(), vault.list())
        assertFalse(folder.dir.exists())
        // The control: text that only mentions PuTTY later is accepted.
        val mentioned = keys.importKey("k", "not PuTTY-User-Key-File-3".toByteArray())
        assertEquals(KeyVault.StoreResult.Inserted, mentioned.stored)
    }

    @Test
    fun aTooLongKeyFileIsRefused() {
        val tooLong = ByteArray(KeyVault.MAX_SECRET_LEN + 1) { 'a'.code.toByte() }
        val error = assertThrows(KeyVaultException::class.java) { keys.importKey("k", tooLong.inputStream()) }
        assertEquals(KeyVaultException.Kind.TooLarge, error.kind)
        assertEquals(emptyList<String>(), vault.list())
    }

    @Test
    fun aKeyOfANameBeingDeletedIsNeitherMadeNorImported() {
        check(KeyNames.beginDeleting("k"))
        try {
            assertThrows(KeyNameBusyException::class.java) { keys.make("k", "c") }
            val bytes = "-----BEGIN OPENSSH PRIVATE KEY-----\n".toByteArray()
            assertThrows(KeyNameBusyException::class.java) { keys.importKey("k", bytes) }
            // The import cleared the bytes on its way out all the same.
            assertTrue(bytes.all { it == 0.toByte() })
            assertEquals(emptyList<String>(), vault.list())
            assertFalse(folder.publicKeyFile("k").exists())
        } finally {
            KeyNames.endDeleting("k")
        }
        assertEquals(KeyVault.StoreResult.Inserted, keys.make("k", "c").stored)
    }

    @Test
    fun aPublicKeyReadWritesNothingForAKeyDeletedOrReplacedMeanwhile() {
        var meanwhile: (() -> Unit)? = null
        // Reads the line as the real one does, then lets the test change the key before the file
        // is looked at.
        val slow =
            SshKeys(vault, folder, profiles) { bytes ->
                val line = opensshPublicLine(bytes)
                val change = meanwhile
                meanwhile = null
                change?.invoke()
                line
            }
        val delete = {
            check(vault.delete("k").removed)
            folder.removePublicKey("k")
        }
        keys.make("k", "first")
        // Deleted between the read of the key and the write: the file is not brought back.
        meanwhile = { delete() }
        assertNull(slow.publicLine("k"))
        assertFalse(folder.publicKeyFile("k").exists())

        // Replaced by a new key of the name: its file keeps its own line, which is the one given.
        val second = keys.make("k", "second").publicLine!!
        var third: String? = null
        meanwhile = {
            delete()
            third = keys.make("k", "third").publicLine
        }
        val given = slow.publicLine("k")
        assertNotEquals(keyWords(second), keyWords(checkNotNull(third)))
        assertEquals(third, given)
        assertEquals("$third\n", folder.publicKeyFile("k").readText())
    }

    @Test
    fun aNameAProfileStillNamesGetsNoNewKey() {
        val owner = profiles.add("box", listOf("k"))
        val inUse = assertThrows(KeyNameInUseException::class.java) { keys.make("k", "c") }
        assertEquals(listOf(owner.id), inUse.profileIds)
        val bytes = SshKeyFixtures.OPENSSH_PLAIN.toByteArray()
        assertThrows(KeyNameInUseException::class.java) { keys.importKey("k", bytes) }
        // The import cleared the bytes on its way out all the same.
        assertTrue(bytes.all { it == 0.toByte() })
        assertEquals(emptyList<String>(), vault.list())
        assertFalse(folder.publicKeyFile("k").exists())
        assertEquals(0L, vault.generation("k"))
        // Another name is not held back.
        assertEquals(KeyVault.StoreResult.Inserted, keys.make("other", "c").stored)

        // Once no profile names it, the name takes a key.
        assertEquals(ProfileSave.Published, profiles.dropKeyName("k"))
        assertEquals(KeyVault.StoreResult.Inserted, keys.make("k", "c").stored)
        // A name that has its key is left as it is, also while a profile names it.
        assertEquals(ProfileSave.Published, profiles.update(owner.copy(keyNames = listOf("k"))))
        assertEquals(KeyVault.StoreResult.Exists, keys.make("k", "again").stored)
        val again = keys.importKey("k", SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
        assertEquals(KeyVault.StoreResult.Exists, again.stored)
    }

    @Test
    fun noProfileSaveAddsTheNameWhileItsKeyIsStored() {
        val stored = profiles.add("box")
        val test = Thread.currentThread()
        var saver: Thread? = null
        var save: ProfileSave? = null
        var savedMeanwhile = false
        // The first read of the profiles on this thread is the check of the name, in the profile
        // lock: a save that adds the name starts there and does not end before the key is stored.
        val watched =
            SshProfiles(
                profiles.dir,
                loadFile = { dir ->
                    if (saver == null && Thread.currentThread() === test) {
                        val started = thread { save = profiles.update(stored.copy(keyNames = listOf("k"))) }
                        saver = started
                        started.join(HELD_MS)
                        savedMeanwhile = !started.isAlive
                    }
                    sshProfilesLoad(dir)
                },
                saveFile = ::sshProfilesSave,
            )
        assertEquals(KeyVault.StoreResult.Inserted, SshKeys(vault, folder, watched).make("k", "c").stored)
        checkNotNull(saver).join(JOIN_MS)
        assertFalse(savedMeanwhile)
        assertEquals(ProfileSave.Published, save)
        assertEquals(listOf("k"), profiles.list().single().keyNames)
    }

    @Test
    fun badCommentsAndNamesAreRefused() {
        assertThrows(SshKeyException.InvalidComment::class.java) { keys.make("k", "two\nlines") }
        val error = assertThrows(KeyVaultException::class.java) { keys.make("bad/name", "c") }
        assertEquals(KeyVaultException.Kind.InvalidName, error.kind)
        assertEquals(emptyList<String>(), vault.list())
        assertFalse(folder.dir.exists())
    }

    @Test
    fun noPlaintextPrivateKeyIsLeftOnDisk() {
        keys.make("made", "c")
        keys.importKey("plain", SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
        keys.importKey("locked", SshKeyFixtures.OPENSSH_LOCKED.toByteArray())
        keys.importKey("pem", SshKeyFixtures.PEM_EC.toByteArray())
        val header = "BEGIN OPENSSH PRIVATE KEY".toByteArray()
        // A piece of each imported file that only that file has: 32 characters of a line in its
        // secret part (not the format header or the public key, which other files share).
        val pieces =
            listOf(
                SshKeyFixtures.OPENSSH_PLAIN.lines()[4],
                SshKeyFixtures.OPENSSH_LOCKED.lines()[4],
                SshKeyFixtures.PEM_EC.lines()[1],
            ).map { it.substring(8, 40).toByteArray() }
        val found = (listOf(header) + pieces).map { filesContaining(it) }
        Log.i(TAG, "plaintext: found=${found.map { it.size }}")
        assertEquals(listOf(0, 0, 0, 0), found.map { it.size })

        // The control: a plaintext file the test writes on purpose is found.
        val planted = File(parent, "planted")
        planted.writeText(SshKeyFixtures.OPENSSH_PLAIN)
        val control = (listOf(header) + pieces).map { filesContaining(it) }
        Log.i(TAG, "plaintext control: found=${control.map { it.size }}")
        assertEquals(listOf(1, 1, 0, 0), control.map { it.size })
        assertTrue(planted.delete())
    }

    @Test
    fun forAppUsesTheAppVaultAndFolder() {
        val app = SshKeys.forApp(context)
        assertNull(app.publicLine("forapp-test-missing-${System.nanoTime() % 1000}"))
    }

    private companion object {
        const val TAG = "SshKeysTest"
        const val HELD_MS = 300L
        const val JOIN_MS = 10_000L
    }
}
