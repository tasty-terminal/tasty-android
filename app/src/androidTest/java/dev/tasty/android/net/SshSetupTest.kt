package dev.tasty.android.net

import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.core.SshFileException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.TastyNet
import java.io.File

/** The SSH setup of the network entry and the step before the first SSH connection, on a device. */
@RunWith(AndroidJUnit4::class)
class SshSetupTest {
    private lateinit var parent: File
    private lateinit var keyDir: File

    @Before
    fun makeFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        parent = File(context.cacheDir, "tasty-sshsetup-test-${System.nanoTime()}")
        check(parent.mkdirs()) { "cannot create $parent" }
        keyDir = File(parent, DeviceIdentity.KEY_DIR_NAME)
    }

    @After
    fun removeFolder() {
        parent.deleteRecursively()
    }

    private fun mode(file: File): String = (Os.stat(file.path).st_mode and 0b111_111_111).toString(8)

    @Test
    fun theLibraryShowsTheAppFoldersAndItsOwnFixedValues() {
        NetworkEntry.open(keyDir).use { entry ->
            val rows = entry.net.settings().associateBy { it.key }
            for (key in listOf(
                "embedded.home",
                "embedded.ssh_dir",
                "embedded.system_config_file",
                "ssh.backend",
                "ssh.overrides",
                "embedded.local_user",
                "embedded.prompt_timeout",
            )) {
                val row = rows[key]
                Log.i(TAG, "setting: $key = ${row?.value} (${row?.source})")
            }
            val home = rows.getValue("embedded.home")
            assertEquals(File(parent, NetworkEntry.SSH_HOME_DIR_NAME).absolutePath, home.value)
            assertEquals("configured", home.source)
            val sshDir = rows.getValue("embedded.ssh_dir")
            assertEquals(File(parent, SshFolder.DIR_NAME).absolutePath, sshDir.value)
            assertEquals("configured", sshDir.source)
            assertEquals("none", rows.getValue("embedded.system_config_file").value)
            assertEquals("embedded", rows.getValue("ssh.backend").value)
            val overrides = rows.getValue("ssh.overrides").value
            assertTrue(overrides, overrides.split(", ").first() == "GlobalKnownHostsFile=none")
            assertEquals(
                SshPromptBroker.parseDuration(rows.getValue("embedded.prompt_timeout").value),
                entry.prompts.timeout,
            )
        }
    }

    @Test
    fun theAppEntryKeepsTheSshFoldersUnderTheNoBackupFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // The entry of the process stays open for the rest of the run, so its folders are not removed.
        val entry = runBlocking { NetworkEntry.forApp(context) }
        val rows = entry.net.settings().associateBy { it.key }
        val home = File(context.noBackupFilesDir, NetworkEntry.SSH_HOME_DIR_NAME)
        val ssh = File(context.noBackupFilesDir, SshFolder.DIR_NAME)
        Log.i(TAG, "forApp: home=${rows["embedded.home"]?.value} ssh_dir=${rows["embedded.ssh_dir"]?.value}")
        assertEquals(home.absolutePath, rows.getValue("embedded.home").value)
        assertEquals(ssh.absolutePath, rows.getValue("embedded.ssh_dir").value)
        assertEquals(home.absoluteFile, entry.sshHome.absoluteFile)
        assertEquals(ssh.absoluteFile, entry.sshFolder.dir.absoluteFile)
        assertEquals(SshFolder.forApp(context).dir.absoluteFile, entry.sshFolder.dir.absoluteFile)
    }

    @Test
    fun theDeviceIdStaysTheSameWithTheSshSetup() {
        // The folder a key made without SSH: the constructor of the earlier versions.
        val before = TastyNet(NetworkEntry.config(keyDir), null).use { it.deviceId() }
        val after = NetworkEntry.open(keyDir).use { it.net.deviceId() }
        Log.i(TAG, "device ID: before=$before after=$after")
        assertEquals(before, after)
    }

    @Test
    fun theEntryOpensWhateverTheStateOfTheSshFiles() {
        val ssh = File(parent, SshFolder.DIR_NAME)
        check(ssh.mkdirs())
        Os.chmod(ssh.path, "755".toInt(8))
        val home = File(parent, NetworkEntry.SSH_HOME_DIR_NAME)
        check(home.createNewFile())
        val id = NetworkEntry.open(keyDir).use { it.net.deviceId() }
        assertTrue(id, Regex("[0-9a-f]{64}").matches(id))
        assertEquals("755", mode(ssh))
        assertTrue(home.isFile)
    }

    @Test
    fun theFirstSshStepMakesPrivateFolders() {
        NetworkEntry.open(keyDir).use { entry ->
            SshReady.prepare(entry)
            val modes = listOf(entry.sshHome, entry.sshFolder.dir, entry.sshFolder.configFile).map(::mode)
            Log.i(TAG, "ready: modes=$modes")
            assertEquals(listOf("700", "700", "600"), modes)
            assertEquals(emptyList<String>(), entry.sshHome.list()?.toList())
            SshReady.prepare(entry)
        }
    }

    @Test
    fun theFirstSshStepRefusesFoldersThatAreNotPrivate() {
        NetworkEntry.open(keyDir).use { entry ->
            check(entry.sshFolder.dir.mkdirs())
            Os.chmod(entry.sshFolder.dir.path, "755".toInt(8))
            assertThrows(SshFileException.Unsafe::class.java) { SshReady.prepare(entry) }
            assertEquals("755", mode(entry.sshFolder.dir))

            Os.chmod(entry.sshFolder.dir.path, "700".toInt(8))
            SshReady.prepare(entry)
            Os.chmod(entry.sshFolder.configFile.path, "644".toInt(8))
            assertThrows(SshFileException.Unsafe::class.java) { SshReady.prepare(entry) }

            Os.chmod(entry.sshFolder.configFile.path, "600".toInt(8))
            Os.chmod(entry.sshHome.path, "755".toInt(8))
            assertThrows(SshFileException.Unsafe::class.java) { SshReady.prepare(entry) }
            assertEquals("755", mode(entry.sshHome))
        }
    }

    private companion object {
        const val TAG = "SshSetupTest"
    }
}
