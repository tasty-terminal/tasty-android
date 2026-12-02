package dev.tasty.android.net

import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshHostBlock
import dev.tasty.android.core.SshUserBlock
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

/** Runs the SSH folder through Kotlin, the UniFFI binding and the Rust file layer on a device. */
@RunWith(AndroidJUnit4::class)
class SshFolderTest {
    private lateinit var parent: File
    private lateinit var folder: SshFolder

    @Before
    fun makeFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        parent = File(context.cacheDir, "tasty-sshfolder-test-${System.nanoTime()}")
        check(parent.mkdirs()) { "cannot create $parent" }
        // Not created yet, so prepare also creates the folder.
        folder = SshFolder(File(parent, SshFolder.DIR_NAME))
    }

    @After
    fun removeFolder() {
        parent.deleteRecursively()
    }

    private fun mode(file: File): String = (Os.stat(file.path).st_mode and 0b111_111_111).toString(8)

    @Test
    fun prepareMakesPrivateEmptyFilesAndKeepsWhatIsThere() {
        folder.prepare()
        val modes = listOf(folder.dir, folder.configFile, folder.knownHostsFile).map(::mode)
        Log.i(TAG, "prepare: files=${folder.dir.list()?.sorted()} modes=$modes")
        assertEquals(listOf("700", "600", "600"), modes)
        assertEquals(0L, folder.configFile.length())
        assertEquals(0L, folder.knownHostsFile.length())
        folder.writeConfig("Host a\n".toByteArray())
        folder.prepare()
        assertEquals("Host a\n", folder.configFile.readText())
        assertEquals(listOf("config", "known_hosts"), folder.dir.list()?.sorted())
    }

    @Test
    fun pastedConfigIsStoredByteForByte() {
        // A directive OpenSSH does not know, CRLF and bytes that are not UTF-8: kept as they are.
        val pasted = "Host *\r\n  NoSuchDirective yes\n".toByteArray() + byteArrayOf(0, -1, -2)
        folder.writeConfig(pasted)
        assertArrayEquals(pasted, folder.configFile.readBytes())
        assertEquals("700", mode(folder.dir))
        assertEquals("600", mode(folder.configFile))
    }

    @Test
    fun aPublicKeyRoundTrips() {
        assertNull(folder.readPublicKey("k"))
        val line = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIA phone"
        folder.writePublicKey("k", line)
        assertEquals("$line\n", folder.publicKeyFile("k").readText())
        assertEquals("600", mode(folder.publicKeyFile("k")))
        assertEquals(line, folder.readPublicKey("k"))
    }

    @Test
    fun configChangesPublishOnlyOverTheBytesTheyRead() {
        folder.prepare()
        val first = folder.readConfig()
        val replaced = folder.replaceConfig(first.text, "Host a\n".toByteArray())
        assertEquals(FileChange.Published, replaced.change)
        assertEquals(first.generation + 1u, replaced.generation)
        // A change made from the old bytes is refused and writes nothing.
        assertThrows(SshFileException.Changed::class.java) { folder.replaceConfig(first.text, "x".toByteArray()) }
        val block = SshHostBlock("box", "example.org", null, 2222u)
        val read = folder.readConfig()
        val added = folder.addHost(read.text, block)
        assertEquals(FileChange.Published, added.change)
        assertEquals("Host box\n    HostName example.org\n    Port 2222\n\nHost a\n", folder.configFile.readText())
        // A retry with the bytes from before the add finds the block.
        assertEquals(FileChange.Unchanged, folder.addHost(read.text, block).change)
        val user = folder.setUser(folder.readConfig().text, "box", "me")
        assertEquals(FileChange.Published, user.change)
        assertEquals(added.generation + 1u, folder.readConfig().generation)
        assertThrows(SshFileException.NotEditable::class.java) { folder.setUser(folder.readConfig().text, "c", "me") }
        assertEquals(listOf("box", "a"), SshFolder.hosts(folder.configFile.readBytes()))
    }

    @Test
    fun everyPublishRaisesTheConfigGeneration() {
        folder.prepare()
        val start = folder.readConfig().generation
        folder.writeConfig("Host a\n".toByteArray())
        assertEquals(start + 1u, folder.readConfig().generation)
        folder.replaceConfig(folder.readConfig().text, "Host a\nHost b\n".toByteArray())
        assertEquals(start + 2u, folder.readConfig().generation)
        val block = SshHostBlock("box", "example.org", null, null)
        val before = folder.readConfig().text
        assertEquals(FileChange.Published, folder.addHost(before, block).change)
        assertEquals(start + 3u, folder.readConfig().generation)
        // A change that publishes nothing leaves the generation.
        assertEquals(FileChange.Unchanged, folder.addHost(before, block).change)
        assertEquals(start + 3u, folder.readConfig().generation)
        val text = folder.readConfig().text
        assertEquals(SshUserBlock.WITHOUT_USER, SshFolder.userBlock(text, "box"))
        folder.setUser(text, "box", "me")
        assertEquals(start + 4u, folder.readConfig().generation)
        assertEquals(SshUserBlock.WITH_USER, SshFolder.userBlock(folder.readConfig().text, "box"))
        assertEquals(SshUserBlock.MISSING, SshFolder.userBlock(folder.readConfig().text, "c"))
    }

    @Test
    fun aPublicKeyIsRemovedOnce() {
        folder.writePublicKey("k", "ssh-ed25519 A")
        assertEquals(FileChange.Published, folder.removePublicKey("k"))
        assertNull(folder.readPublicKey("k"))
        assertEquals(FileChange.Unchanged, folder.removePublicKey("k"))
    }

    @Test
    fun badNamesAndLinesAreRefused() {
        assertThrows(SshFileException.InvalidName::class.java) { folder.writePublicKey("../x", "ssh-ed25519 A") }
        assertThrows(SshFileException.InvalidContent::class.java) { folder.writePublicKey("k", "a\nb") }
        assertFalse(folder.publicKeyFile("k").exists())
    }

    @Test
    fun aLinkedFolderOrFileIsRefusedAndLeftAsItIs() {
        val elsewhere = File(parent, "elsewhere")
        check(elsewhere.mkdirs())
        Os.symlink(elsewhere.path, folder.dir.path)
        assertThrows(SshFileException.Unsafe::class.java) { folder.prepare() }
        assertThrows(SshFileException.Unsafe::class.java) { folder.writeConfig("Host a\n".toByteArray()) }
        assertEquals(0, elsewhere.list()?.size)
        assertTrue(folder.dir.delete())

        folder.prepare()
        assertTrue(folder.configFile.delete())
        Os.symlink(folder.knownHostsFile.path, folder.configFile.path)
        assertThrows(SshFileException.Unsafe::class.java) { folder.prepare() }
        // The control: with the file back, prepare passes.
        assertTrue(folder.configFile.delete())
        folder.prepare()
        assertEquals("600", mode(folder.configFile))
    }

    @Test
    fun forAppIsUnderTheNoBackupFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = SshFolder.forApp(context)
        assertEquals(File(context.noBackupFilesDir, "ssh"), app.dir)
        assertTrue(app.configFile.path.startsWith(context.noBackupFilesDir.path))
    }

    private companion object {
        const val TAG = "SshFolderTest"
    }
}
