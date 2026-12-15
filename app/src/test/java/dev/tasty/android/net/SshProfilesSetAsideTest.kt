package dev.tasty.android.net

import dev.tasty.android.core.FileChange
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.core.ProfilesSetAside
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.SshProfileException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * A profile file that read to its end but cannot be used is set aside by whichever call reads it
 * first; one that could not be read stays where it is. The file is a fake here; the device test
 * `SshProfilesTest` runs the real one.
 */
class SshProfilesSetAsideTest {
    /** The profile file as the store sees it, and what was done to it. */
    private class Disk {
        var failure: SshProfileException? = null
        var stored = emptyList<SshProfile>()
        var moveFails = false
        var saveFailure: SshProfileException? = null
        val stamps = mutableListOf<String>()
        val noted = mutableListOf<String>()

        fun store(): SshProfiles =
            SshProfiles(
                File("unused-profiles"),
                loadFile = { failure?.let { cause -> throw cause } ?: stored },
                saveFile = { _, profiles ->
                    saveFailure?.let { throw it }
                    stored = profiles
                    FileChange.Published
                },
                setAside = { _, stamp ->
                    if (moveFails) throw SshProfileException.Io("the rename failed, for the test")
                    stamps += stamp
                    failure = null
                    stored = emptyList()
                    ProfilesSetAside("profiles.toml.broken-$stamp", FileChange.Published)
                },
                clock = { AT },
                onSetAside = { noted += it },
            )
    }

    @Test
    fun anUnusableFileIsSetAsideOnceAndTheCallGoesOnWithNoProfiles() {
        for (failure in listOf(SshProfileException.BadFile("bad"), SshProfileException.TooLarge("large"))) {
            val disk = Disk().apply { this.failure = failure }
            val profiles = disk.store()
            assertEquals(emptyList<SshProfile>(), profiles.list())
            assertEquals(listOf("20261204-103000"), disk.stamps)
            assertEquals(listOf("profiles.toml.broken-20261204-103000"), disk.noted)
            // The empty file reads: nothing more is moved or noted.
            assertEquals(emptyList<SshProfile>(), profiles.list())
            assertEquals(1, disk.stamps.size)
            assertEquals(1, disk.noted.size)
        }
    }

    @Test
    fun aFileThatCouldNotBeReadIsNeverMoved() {
        val failure = SshProfileException.Io("permission denied, for the test")
        val disk = Disk().apply { this.failure = failure }
        val thrown = assertThrows(SshProfileException.Io::class.java) { disk.store().list() }
        assertSame(failure, thrown)
        assertEquals(emptyList<String>(), disk.stamps)
        assertEquals(emptyList<String>(), disk.noted)
    }

    @Test
    fun aMoveThatFailsKeepsTheFailureOfTheReadingAndNotesNothing() {
        val failure = SshProfileException.BadFile("bad")
        val disk =
            Disk().apply {
                this.failure = failure
                moveFails = true
            }
        val thrown = assertThrows(SshProfileException.BadFile::class.java) { disk.store().list() }
        assertSame(failure, thrown)
        assertEquals(emptyList<String>(), disk.noted)
    }

    @Test
    fun aChangeThatSetTheFileAsideFindsNoProfile() {
        val disk = Disk().apply { failure = SshProfileException.BadFile("bad") }
        val profiles = disk.store()
        val stale = SshProfile("p1", "box", emptyList(), ProfileShell.AUTO, SshProfiles.NO_DISCOVERY)
        assertEquals(ProfileSave.Unchanged, profiles.rename("p1", "box-2"))
        assertEquals(ProfileSave.Unchanged, profiles.update(stale))
        assertEquals(ProfileSave.Unchanged, profiles.remove("p1"))
        assertEquals(1, disk.noted.size)
    }

    @Test
    fun aSaveRefusedAsTooLargeMovesNothing() {
        val box = SshProfile("p1", "box", emptyList(), ProfileShell.AUTO, SshProfiles.NO_DISCOVERY)
        val disk = Disk().apply { stored = listOf(box) }
        val failure = SshProfileException.TooLarge("the new file would pass the limit, for the test")
        disk.saveFailure = failure
        val save = disk.store().rename("p1", "box-2")
        assertEquals(ProfileSave.NotPublished(failure), save)
        assertEquals(listOf(box), disk.stored)
        assertEquals(emptyList<String>(), disk.stamps)
        assertEquals(emptyList<String>(), disk.noted)
    }

    @Test
    fun onlyAFileThatReadToItsEndIsSetAside() {
        val cases =
            mapOf(
                SshProfileException.BadFile("") to true,
                SshProfileException.TooLarge("") to true,
                SshProfileException.Io("") to false,
                SshProfileException.Invalid("") to false,
                SshProfileException.Random("") to false,
                SshProfileException.Unsupported("") to false,
            )
        for ((failure, moved) in cases) assertEquals(failure.toString(), moved, SshProfiles.setsAside(failure))
    }

    @Test
    fun theStampIsTheUtcTimeToTheSecond() {
        assertEquals("20261204-103000", SshProfiles.setAsideStamp(AT))
        assertEquals("20261231-235959", SshProfiles.setAsideStamp(Instant.parse("2026-12-31T23:59:59.999Z")))
        assertTrue(Regex("""\d{8}-\d{6}""").matches(SshProfiles.setAsideStamp(Instant.now())))
    }

    private companion object {
        val AT: Instant = Instant.parse("2026-12-04T10:30:00Z")
    }
}
