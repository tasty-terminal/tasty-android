package dev.tasty.android.net

import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.wrappedKeyDelete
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
import java.io.File
import java.security.KeyStore

/**
 * Runs the key vault through the Android Keystore, Kotlin, the UniFFI binding and the Rust file
 * store on a device. Each test uses its own Keystore alias and removes only that alias; the
 * app's alias is never touched.
 */
@RunWith(AndroidJUnit4::class)
class KeyVaultTest {
    private lateinit var parent: File
    private lateinit var keysDir: File
    private lateinit var alias: String

    @Before
    fun makeFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        parent = File(context.cacheDir, "tasty-keyvault-test-${System.nanoTime()}")
        check(parent.mkdirs()) { "cannot create $parent" }
        // Not created yet, so the first store also creates the folder.
        keysDir = File(parent, "keys")
        alias = "tasty-key-vault-test-${System.nanoTime()}"
        check(alias != KeyVault.APP_ALIAS)
    }

    @After
    fun removeFolderAndAlias() {
        parent.deleteRecursively()
        keyStore().deleteEntry(alias)
    }

    private fun vault() = KeyVault(keysDir, alias)

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** [size] bytes of a pattern that no header or ciphertext is likely to contain. */
    private fun secret(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

    private fun kindOf(block: () -> Unit): KeyVaultException.Kind =
        assertThrows(KeyVaultException::class.java) { block() }.kind

    @Test
    fun secretsRoundTripAtEverySize() {
        val vault = vault()
        val sizes = listOf(0, 1, 32, KeyVault.MAX_SECRET_LEN - 1, KeyVault.MAX_SECRET_LEN)
        for (size in sizes) {
            val name = "k$size"
            assertEquals(KeyVault.StoreResult.Inserted, vault.store(name, secret(size)))
            val loaded = vault.load(name)
            assertArrayEquals("size $size", secret(size), loaded)
            // Another vault on the same folder and alias unwraps it too.
            assertArrayEquals("size $size", secret(size), KeyVault(keysDir, alias).load(name))
        }
        Log.i(TAG, "round trip: sizes=$sizes files=${keysDir.list()?.sorted()}")
        assertEquals(sizes.map { "k$it" }.sorted(), vault.list())
        assertNull(vault.load("missing"))
        val tooLarge = secret(KeyVault.MAX_SECRET_LEN + 1)
        assertEquals(KeyVaultException.Kind.TooLarge, kindOf { vault.store("big", tooLarge) })
        assertFalse(File(keysDir, "big.wrapped").exists())
    }

    @Test
    fun aSecondStoreKeepsTheFirst() {
        val vault = vault()
        assertEquals(KeyVault.StoreResult.Inserted, vault.store(NAME, byteArrayOf(1, 2, 3)))
        val file = File(keysDir, "$NAME.wrapped")
        val before = file.readBytes()
        val again = vault.store(NAME, byteArrayOf(9, 9, 9))
        Log.i(TAG, "exists: again=$again")
        assertEquals(KeyVault.StoreResult.Exists, again)
        assertArrayEquals(before, file.readBytes())
        assertArrayEquals(byteArrayOf(1, 2, 3), vault.load(NAME))
    }

    @Test
    fun aReplaceStoresOverTheOldSecret() {
        val vault = vault()
        // The first one makes the folder, the Keystore key and the file.
        vault.replace(NAME, secret(300))
        assertArrayEquals(secret(300), vault.load(NAME))
        vault.store("other", byteArrayOf(4))
        val before = File(keysDir, "$NAME.wrapped").readBytes()
        vault.replace(NAME, byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), vault.load(NAME))
        assertArrayEquals(byteArrayOf(4), vault.load("other"))
        assertEquals(listOf("$NAME.wrapped", "other.wrapped"), keysDir.list()?.sorted())
        // Another IV each time, also for the same secret.
        val once = File(keysDir, "$NAME.wrapped").readBytes()
        vault.replace(NAME, byteArrayOf(1, 2, 3))
        val twice = File(keysDir, "$NAME.wrapped").readBytes()
        assertFalse(before.copyOfRange(6, 18).contentEquals(once.copyOfRange(6, 18)))
        assertFalse(once.copyOfRange(6, 18).contentEquals(twice.copyOfRange(6, 18)))
        assertEquals(KeyVault.StoreResult.Exists, vault.store(NAME, byteArrayOf(9)))
    }

    @Test
    fun aReplaceThatFailsKeepsTheOldSecret() {
        val vault = vault()
        vault.store(NAME, byteArrayOf(1, 2, 3))
        val tooLarge = secret(KeyVault.MAX_SECRET_LEN + 1)
        assertEquals(KeyVaultException.Kind.TooLarge, kindOf { vault.replace(NAME, tooLarge) })
        assertEquals(KeyVaultException.Kind.InvalidName, kindOf { vault.replace("a/b", byteArrayOf(1)) })
        // No new file can be made in the folder.
        Os.chmod(keysDir.path, 0b101_000_000)
        try {
            assertEquals(KeyVaultException.Kind.Storage, kindOf { vault.replace(NAME, byteArrayOf(9)) })
        } finally {
            Os.chmod(keysDir.path, 0b111_000_000)
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), vault.load(NAME))
        assertEquals(1L, vault.generation(NAME))
        assertEquals(listOf("$NAME.wrapped"), keysDir.list()?.sorted())
    }

    @Test
    fun aReplaceIsCountedAndTold() {
        val vault = vault()
        val heard = mutableListOf<String>()
        val listener: (String) -> Unit = { heard += it }
        vault.addChangeListener(listener)
        try {
            vault.replace(NAME, byteArrayOf(1))
            vault.replace(NAME, byteArrayOf(2))
            assertEquals(2L, vault.generation(NAME))
            assertEquals(listOf(NAME, NAME), heard)
        } finally {
            vault.removeChangeListener(listener)
        }
    }

    @Test
    fun theFileFormatHasTheHeaderAndNoPlaintext() {
        val pattern = ByteArray(256) { (0x41 + it % 26).toByte() }
        vault().store(NAME, pattern)
        val bytes = File(keysDir, "$NAME.wrapped").readBytes()
        Log.i(TAG, "format: size=${bytes.size} head=${bytes.copyOfRange(0, 6).joinToString(",")}")
        assertArrayEquals("TSKV".toByteArray(Charsets.US_ASCII), bytes.copyOfRange(0, 4))
        assertEquals(1, bytes[4].toInt())
        assertEquals(12, bytes[5].toInt())
        assertEquals(4 + 1 + 1 + 12 + pattern.size + 16, bytes.size)
        // No 16-byte run of the secret appears in the file.
        val haystack = String(bytes, Charsets.ISO_8859_1)
        for (start in 0..pattern.size - 16 step 8) {
            val needle = String(pattern.copyOfRange(start, start + 16), Charsets.ISO_8859_1)
            assertFalse("plaintext at $start", haystack.contains(needle))
        }
    }

    @Test
    fun aFileCopiedToAnotherNameDoesNotUnwrap() {
        val vault = vault()
        vault.store(NAME, byteArrayOf(4, 5, 6))
        File(keysDir, "$NAME.wrapped").copyTo(File(keysDir, "other.wrapped"))
        val kind = kindOf { vault.load("other") }
        Log.i(TAG, "moved: kind=$kind")
        assertEquals(KeyVaultException.Kind.Unauthentic, kind)
        assertTrue(File(keysDir, "other.wrapped").exists())
        assertArrayEquals(byteArrayOf(4, 5, 6), vault.load(NAME))
    }

    @Test
    fun aChangedByteDoesNotUnwrap() {
        val vault = vault()
        vault.store(NAME, secret(64))
        val file = File(keysDir, "$NAME.wrapped")
        val original = file.readBytes()
        // Each of: an IV byte, a ciphertext byte and a tag byte.
        for (index in listOf(6, 18 + 10, original.size - 1)) {
            val changed = original.copyOf()
            changed[index] = (changed[index].toInt() xor 0x01).toByte()
            file.writeBytes(changed)
            val kind = kindOf { vault.load(NAME) }
            Log.i(TAG, "changed byte $index: kind=$kind")
            assertEquals("byte $index", KeyVaultException.Kind.Unauthentic, kind)
            assertArrayEquals(changed, file.readBytes())
        }
        // A broken header is a format error, not an unwrap attempt.
        val badHeader = original.copyOf().also { it[0] = 'X'.code.toByte() }
        file.writeBytes(badHeader)
        assertEquals(KeyVaultException.Kind.BadFormat, kindOf { vault.load(NAME) })
        file.writeBytes(original.copyOfRange(0, 20))
        assertEquals(KeyVaultException.Kind.BadFormat, kindOf { vault.load(NAME) })
        file.writeBytes(original)
        assertArrayEquals(secret(64), vault.load(NAME))
    }

    @Test
    fun aGoneKeystoreKeyIsReportedAndTheFileKept() {
        val vault = vault()
        vault.store(NAME, byteArrayOf(7))
        keyStore().deleteEntry(alias)
        val kind = kindOf { vault.load(NAME) }
        Log.i(TAG, "gone key: kind=$kind")
        assertEquals(KeyVaultException.Kind.KeyMissing, kind)
        assertTrue(File(keysDir, "$NAME.wrapped").exists())
        // A new store makes a new Keystore key; the old file still does not unwrap and stays.
        assertEquals(KeyVault.StoreResult.Inserted, vault.store("fresh", byteArrayOf(8)))
        assertEquals(KeyVaultException.Kind.Unauthentic, kindOf { vault.load(NAME) })
        assertArrayEquals(byteArrayOf(8), vault.load("fresh"))
        assertEquals(listOf("fresh", NAME).sorted(), vault.list())
    }

    @Test
    fun listAndDelete() {
        val vault = vault()
        assertEquals(emptyList<String>(), vault.list())
        assertEquals(KeyVault.Removal.Unchanged, vault.delete(NAME))
        vault.store("b", byteArrayOf(2))
        vault.store("a", byteArrayOf(1))
        check(keysDir.isDirectory)
        // What a process that died before its rename leaves behind.
        File(keysDir, ".c.1.2.3.tmp").writeBytes(byteArrayOf(3))
        assertEquals(listOf("a", "b"), vault.list())
        assertEquals(KeyVault.Removal.Removed, vault.delete("a"))
        assertEquals(KeyVault.Removal.Unchanged, vault.delete("a"))
        assertNull(vault.load("a"))
        assertEquals(listOf("b"), vault.list())
        Log.i(TAG, "list: files=${keysDir.list()?.sorted()}")
        assertEquals(listOf(".c.1.2.3.tmp", "b.wrapped"), keysDir.list()?.sorted())
        // The Keystore key stays for the other names.
        assertTrue(keyStore().containsAlias(alias))
        assertArrayEquals(byteArrayOf(2), vault.load("b"))
    }

    @Test
    fun invalidNamesAreRefused() {
        val vault = vault()
        for (name in listOf("", "a/b", "a.b", "..", "한")) {
            val invalid = KeyVaultException.Kind.InvalidName
            assertEquals(name, invalid, kindOf { vault.store(name, byteArrayOf(1)) })
            assertEquals(name, invalid, kindOf { vault.load(name) })
            assertEquals(name, invalid, kindOf { vault.delete(name) })
        }
        assertFalse(keysDir.exists())
        // The names were refused before the Keystore was used: the wrapping key was not made.
        assertFalse(keyStore().containsAlias(alias))
    }

    @Test
    fun useSecretClearsTheBytes() {
        val vault = vault()
        vault.store(NAME, byteArrayOf(5, 6, 7))
        var seen: ByteArray? = null
        val sum =
            vault.useSecret(NAME) { bytes ->
                seen = bytes
                bytes.sum()
            }
        assertEquals(18, sum)
        assertArrayEquals(ByteArray(3), seen)
        assertNull(vault.useSecret("missing") { error("not called") })
    }

    @Test
    fun useSecretClearsTheBytesAlsoWhenTheBlockThrows() {
        val vault = vault()
        vault.store(NAME, byteArrayOf(5, 6, 7))
        var seen: ByteArray? = null
        assertThrows(IllegalStateException::class.java) {
            vault.useSecret(NAME) { bytes ->
                seen = bytes
                error("stopped")
            }
        }
        assertArrayEquals(ByteArray(3), seen)
    }

    @Test
    fun theFolderAndTheFileArePrivate() {
        vault().store(NAME, byteArrayOf(1))
        val folderMode = Os.stat(keysDir.path).st_mode and 0b111_111_111
        val fileMode = Os.stat(File(keysDir, "$NAME.wrapped").path).st_mode and 0b111_111_111
        Log.i(TAG, "modes: folder=${folderMode.toString(8)} file=${fileMode.toString(8)}")
        assertEquals("700", folderMode.toString(8))
        assertEquals("600", fileMode.toString(8))
    }

    @Test
    fun forAppKeepsTheKeysUnderTheNoBackupFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val appKeysDir = File(context.noBackupFilesDir, "keys")
        // Afterwards only this test's file is removed, and the folder only when this test made it
        // and it is empty again: anything else in it stays.
        val existed = appKeysDir.exists()
        val name = "forapp-test-${System.nanoTime()}"
        val file = File(appKeysDir, "$name.wrapped")
        // The app vault's file layer with the test alias, so the app's Keystore key is untouched.
        val vault = KeyVault(appKeysDir, alias)
        // Set only when this test stored the file, so the cleanup never removes one it did not make.
        var stored = false
        try {
            Log.i(TAG, "forApp: dir=$appKeysDir existed=$existed")
            assertFalse(KeyVault.forApp(context).list().contains(name))
            assertEquals(KeyVault.StoreResult.Inserted, vault.store(name, byteArrayOf(1, 2)))
            stored = true
            assertTrue(file.isFile)
            assertTrue(KeyVault.forApp(context).list().contains(name))
        } finally {
            val fileRemoved = stored && file.delete()
            // File.delete removes a folder only when it is empty.
            val folderRemoved = !existed && appKeysDir.delete()
            Log.i(TAG, "forApp cleanup: file=$fileRemoved folder=$folderRemoved")
        }
    }

    @Test
    fun changesAreCountedPerNameOnlyWhenTheFilesChange() {
        val vault = vault()
        val heard = mutableListOf<String>()
        val listener: (String) -> Unit = { heard += it }
        vault.addChangeListener(listener)
        try {
            assertEquals(0L, vault.generation(NAME))
            assertEquals(KeyVault.StoreResult.Inserted, vault.store(NAME, secret(32)))
            assertEquals(1L, vault.generation(NAME))
            // The name has a key: nothing changes, nothing is counted.
            assertEquals(KeyVault.StoreResult.Exists, vault.store(NAME, secret(32)))
            assertEquals(1L, vault.generation(NAME))
            // Another vault over the same folder shares the counts.
            assertEquals(1L, KeyVault(keysDir, alias).generation(NAME))
            assertEquals(KeyVault.Removal.Removed, vault.delete(NAME))
            assertEquals(2L, vault.generation(NAME))
            assertEquals(KeyVault.Removal.Unchanged, vault.delete(NAME))
            assertEquals(2L, vault.generation(NAME))
            assertEquals(0L, vault.generation("key-2"))
            assertEquals(listOf(NAME, NAME), heard)
        } finally {
            vault.removeChangeListener(listener)
        }
        vault.store(NAME, secret(32))
        assertEquals(listOf(NAME, NAME), heard)
    }

    @Test
    fun aDeleteOfAMissingKeyRaisesNoGeneration() {
        val vault = vault()
        val heard = mutableListOf<String>()
        val listener: (String) -> Unit = { heard += it }
        vault.addChangeListener(listener)
        try {
            assertEquals(KeyVault.Removal.Unchanged, vault.delete(NAME))
            vault.store(NAME, secret(32))
            assertEquals(KeyVault.Removal.Removed, vault.delete(NAME))
            // Deleting again is the normal retry: no count, no notice.
            assertEquals(KeyVault.Removal.Unchanged, vault.delete(NAME))
            assertEquals(2L, vault.generation(NAME))
            assertEquals(listOf(NAME, NAME), heard)
        } finally {
            vault.removeChangeListener(listener)
        }
    }

    @Test
    fun aDeleteWhoseSyncFailsIsCountedAndToldOnce() {
        // The file store's real delete, reported as the folder sync failing after it.
        val vault =
            KeyVault(keysDir, alias) { dir, name ->
                wrappedKeyDelete(dir, name)
                FileChange.PublishedUnsynced("sync failed for the test")
            }
        val heard = mutableListOf<String>()
        val listener: (String) -> Unit = { heard += it }
        vault.addChangeListener(listener)
        try {
            vault.store(NAME, secret(32))
            val removal = vault.delete(NAME)
            assertTrue(removal is KeyVault.Removal.RemovedUnsynced)
            assertEquals(
                KeyVaultException.Kind.Storage,
                (removal as KeyVault.Removal.RemovedUnsynced).failure.kind,
            )
            assertNull(vault.load(NAME))
            assertEquals(2L, vault.generation(NAME))
            assertEquals(listOf(NAME, NAME), heard)
        } finally {
            vault.removeChangeListener(listener)
        }
    }

    @Test
    fun vaultsOverOneFolderSpelledDifferentlyShareTheCounts() {
        val vault = vault()
        val heard = mutableListOf<String>()
        val listener: (String) -> Unit = { heard += it }
        vault.addChangeListener(listener)
        try {
            val spelled = File(File(parent, "."), "keys")
            check(spelled.absolutePath != keysDir.absolutePath)
            val other = KeyVault(spelled, alias)
            assertEquals(KeyVault.StoreResult.Inserted, other.store(NAME, secret(32)))
            assertEquals(1L, vault.generation(NAME))
            assertEquals(KeyVault.Removal.Removed, other.delete(NAME))
            assertEquals(2L, vault.generation(NAME))
            assertEquals(listOf(NAME, NAME), heard)
        } finally {
            vault.removeChangeListener(listener)
        }
    }

    private companion object {
        const val TAG = "KeyVaultTest"
        const val NAME = "key-1"
    }
}
