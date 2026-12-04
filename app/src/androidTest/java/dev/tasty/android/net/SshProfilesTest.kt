package dev.tasty.android.net

import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.core.sshProfilesSave
import org.junit.After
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
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Runs the profile file through Kotlin, the UniFFI binding and the Rust file layer on a device. */
@RunWith(AndroidJUnit4::class)
class SshProfilesTest {
    private lateinit var parent: File
    private lateinit var profiles: SshProfiles

    @Before
    fun makeFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        parent = File(context.cacheDir, "tasty-sshprofiles-test-${System.nanoTime()}")
        check(parent.mkdirs()) { "cannot create $parent" }
        profiles = SshProfiles(File(parent, SshProfiles.DIR_NAME))
    }

    @After
    fun removeFolder() {
        parent.deleteRecursively()
    }

    private fun file(): File = File(profiles.dir, SshProfiles.FILE_NAME)

    private fun mode(file: File): String = (Os.stat(file.path).st_mode and 0b111_111_111).toString(8)

    @Test
    fun anUpdateAddingADeletingKeyNameIsRefused() {
        val stored = profiles.add("box", listOf("kept"))
        check(KeyNames.beginDeleting("going"))
        check(KeyNames.beginDeleting("kept"))
        try {
            val save = profiles.update(stored.copy(keyNames = listOf("kept", "going")))
            assertTrue(save is ProfileSave.NotPublished && save.failure is KeyNameBusyException)
            assertThrows(KeyNameBusyException::class.java) { profiles.add("other", listOf("going")) }
            // A name the profile had already is no addition.
            assertEquals(ProfileSave.Published, profiles.update(stored.copy(alias = "box-2")))
        } finally {
            KeyNames.endDeleting("going")
            KeyNames.endDeleting("kept")
        }
        assertEquals(listOf("kept"), profiles.list().single().keyNames)
        assertEquals(ProfileSave.Published, profiles.update(stored.copy(keyNames = listOf("kept", "going"))))
    }

    @Test
    fun aKeyNameIsDroppedFromEveryProfileInOneSave() {
        val a = profiles.add("a", listOf("k", "x"))
        val b = profiles.add("b", listOf("x"))
        val c = profiles.add("c", listOf("k"))
        assertEquals(listOf(a.id, c.id), profiles.usersOfKey("k"))
        assertEquals(ProfileSave.Published, profiles.dropKeyName("k"))
        assertEquals(listOf(listOf("x"), listOf("x"), emptyList()), profiles.list().map { it.keyNames })
        assertEquals(emptyList<String>(), profiles.usersOfKey("k"))
        assertEquals(ProfileSave.Unchanged, profiles.dropKeyName("k"))
        assertEquals(listOf(b.id, a.id).sorted(), profiles.usersOfKey("x").sorted())
    }

    @Test
    fun aProfileForAnAliasIsAddedOnce() {
        val first = profiles.profileFor("box", listOf("k"))
        assertEquals(ProfileSave.Published, first.save)
        // A retry after the config was published finds the profile the first try added.
        val again = profiles.profileFor("box")
        assertEquals(ProfileSave.Unchanged, again.save)
        assertEquals(first.profile, again.profile)
        assertEquals(listOf(first.profile), profiles.list())
    }

    @Test
    fun theConnectionsChangeTheRealStore() {
        // The app's connections, with a store of this test's own folder: the change boundary
        // reads the four results of the real store.
        val connections = AppNet.of(InstrumentationRegistry.getInstrumentation().targetContext).connections
        val box = profiles.add("box", listOf("k"))
        assertEquals(ProfileSave.Published, connections.renameProfile(profiles, box.id, "box-2"))
        assertEquals(ProfileSave.Published, connections.updateProfile(profiles, box.copy(alias = "box-3")))
        assertEquals(listOf("box-3"), profiles.list().map { it.alias })
        val removal = connections.removeProfile(profiles, box.id)
        assertEquals(ProfileSave.Published, removal.save)
        assertNull(removal.forgetFailure)
        assertEquals(emptyList<SshProfile>(), profiles.list())
        // A missing ID changes nothing and is still taken out of the registrations.
        assertEquals(ProfileSave.Unchanged, connections.removeProfile(profiles, box.id).save)
    }

    @Test
    fun aRenamedProfileKeepsItsId() {
        val work = profiles.add("work", listOf("phone"))
        val home = profiles.add("home")
        assertEquals(32, work.id.length)
        assertNotEquals(work.id, home.id)
        val renamed = profiles.renamed(work.id, "work-new")!!
        assertEquals(work.id, renamed.id)
        // Another instance on the same folder reads what was written.
        val loaded = SshProfiles(profiles.dir).list()
        Log.i(TAG, "rename: ids=${loaded.map { it.id }} aliases=${loaded.map { it.alias }}")
        assertEquals(listOf(work.id, home.id), loaded.map { it.id })
        assertEquals(listOf("work-new", "home"), loaded.map { it.alias })
        assertEquals(listOf("phone"), loaded[0].keyNames)
        assertEquals(ProfileSave.Unchanged, profiles.rename("0".repeat(32), "x"))
        assertEquals(listOf("700", "600"), listOf(mode(profiles.dir), mode(file())))
    }

    @Test
    fun keysAndDiscoveryValuesAreKeptAsGiven() {
        val discovery =
            SshProfiles.NO_DISCOVERY.copy(
                remoteProgram = "/opt/tasty/bin/tasty",
                remoteArgs = listOf("port", ""),
                portFile = "port",
            )
        val added = profiles.add("work", listOf("phone", "old"), discovery)
        assertEquals(added, profiles.get(added.id))
        val explicit = discovery.copy(portFile = null, explicitPortFile = "/run/tasty/port")
        assertEquals(ProfileSave.Published, profiles.update(added.copy(keyNames = listOf("old"), discovery = explicit)))
        val updated = profiles.get(added.id)!!
        assertEquals(listOf("old"), updated.keyNames)
        assertNull(updated.discovery.portFile)
        assertEquals("/run/tasty/port", updated.discovery.explicitPortFile)
        assertEquals(ProfileSave.Unchanged, profiles.update(added.copy(id = "f".repeat(32))))
        assertEquals(ProfileSave.Published, profiles.remove(added.id))
        assertEquals(ProfileSave.Unchanged, profiles.remove(added.id))
        assertEquals(emptyList<Any>(), profiles.list())
    }

    @Test
    fun aChangeThatBreaksARuleIsRefusedAndNothingChanges() {
        val work = profiles.add("work")
        val before = file().readText()
        assertThrows(SshProfileException.Invalid::class.java) { profiles.add("work") }
        assertThrows(SshProfileException.Invalid::class.java) { profiles.add("a b") }
        assertThrows(SshProfileException.Invalid::class.java) { profiles.add("x", listOf("bad/name")) }
        assertThrows(SshProfileException.Invalid::class.java) { profiles.renamed(work.id, "*") }
        val refused = profiles.update(work.copy(alias = "a b"))
        assertTrue(refused is ProfileSave.NotPublished)
        assertTrue((refused as ProfileSave.NotPublished).failure is SshProfileException.Invalid)
        assertEquals(before, file().readText())
    }

    @Test
    fun aProfileSaveWhoseSyncFailsReportsPublished() {
        val work = profiles.add("work")
        // The real save, reported as the folder sync failing after it.
        val failing =
            SshProfiles(profiles.dir) { dir, list ->
                sshProfilesSave(dir, list)
                FileChange.PublishedUnsynced("sync failed for the test")
            }
        assertTrue(failing.rename(work.id, "work-2") is ProfileSave.PublishedSyncFailed)
        assertEquals("work-2", profiles.get(work.id)!!.alias)
        assertTrue(failing.remove(work.id) is ProfileSave.PublishedSyncFailed)
        assertEquals(emptyList<Any>(), profiles.list())
        // Removing it again is the normal retry: nothing to save.
        assertEquals(ProfileSave.Unchanged, failing.remove(work.id))
        val added = failing.addProfile("home")
        assertTrue(added.save is ProfileSave.PublishedSyncFailed)
        assertEquals(listOf(added.profile), profiles.list())
    }

    @Test
    fun aFileThatCannotBeUsedIsSetAsideAndAnEmptyOneStarts() {
        val noted = mutableListOf<String>()
        val store = SshProfiles(profiles.dir) { noted += it }
        store.add("work")
        file().writeText("version = 99\n")
        assertEquals(emptyList<SshProfile>(), store.list())
        val moved = noted.single()
        assertTrue(moved, Regex("""profiles\.toml\.broken-\d{8}-\d{6}""").matches(moved))
        assertEquals("version = 99\n", File(store.dir, moved).readText())
        assertTrue(file().isFile)
        // The empty file reads, and the next host starts the new list.
        store.add("home")
        assertEquals(listOf("home"), store.list().map { it.alias })
        assertEquals(1, noted.size)
    }

    @Test
    fun aFileThatCannotBeOpenedStaysAndIsNotSetAside() {
        val noted = mutableListOf<String>()
        val store = SshProfiles(profiles.dir) { noted += it }
        // A folder at the file's name is no regular file: a failure to read it, which may pass.
        check(file().mkdirs())
        assertThrows(SshProfileException.Io::class.java) { store.list() }
        assertTrue(file().isDirectory)
        assertEquals(listOf(SshProfiles.FILE_NAME), store.dir.list()!!.toList())
        assertEquals(emptyList<String>(), noted)
    }

    @Test
    fun theSetAsideNoteIsTakenOnce() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ProfilesSetAsideNote.take(context)
        assertFalse(ProfilesSetAsideNote.take(context))
        ProfilesSetAsideNote.mark(context)
        assertTrue(ProfilesSetAsideNote.take(context))
        assertFalse(ProfilesSetAsideNote.take(context))
    }

    @Test
    fun changesFromSeveralThreadsAreAllKept() {
        val count = 8
        val start = CountDownLatch(1)
        val threads =
            (0 until count).map { i ->
                thread {
                    start.await()
                    profiles.add("host-$i")
                }
            }
        start.countDown()
        threads.forEach { it.join() }
        assertEquals((0 until count).map { "host-$it" }.toSet(), profiles.list().map { it.alias }.toSet())
    }

    @Test
    fun forAppIsUnderTheFilesFolder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(File(context.filesDir, "tasty"), SshProfiles.forApp(context).dir)
    }

    private companion object {
        const val TAG = "SshProfilesTest"
    }
}
