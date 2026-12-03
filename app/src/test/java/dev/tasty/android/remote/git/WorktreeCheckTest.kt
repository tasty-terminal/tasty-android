package dev.tasty.android.remote.git

import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.SftpResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord
import uniffi.tasty_net.SftpMetadataRecord

/** A worktree's folder, as one SFTP `stat` sees it. */
class WorktreeCheckTest {
    private fun entry(
        path: String,
        utf8: Boolean = true,
    ) = WorktreeEntry(
        name = path.substringAfterLast('/'),
        path = path,
        pathIsUtf8 = utf8,
        branch = "main",
        oid = "645b8ae",
        isMain = false,
        bare = false,
        detached = false,
        locked = false,
        lockReason = null,
        prunable = false,
        prunableReason = null,
    )

    private fun kind(k: SftpFileKindRecord): SftpResult<SftpMetadataRecord> =
        SftpResult.Ok(SftpMetadataRecord(k, null, null, null))

    @Test
    fun eachStatResultGivesAValidity() {
        assertEquals(WorktreeValidity.Folder, WorktreeCheck.validity(kind(SftpFileKindRecord.DIR)))
        for (k in listOf(SftpFileKindRecord.FILE, SftpFileKindRecord.SYMLINK, SftpFileKindRecord.OTHER)) {
            assertEquals(WorktreeValidity.NotAFolder, WorktreeCheck.validity(kind(k)))
        }
        assertEquals(WorktreeValidity.Missing, WorktreeCheck.validity(SftpResult.Failed(SftpFailure.NotFound())))
        val denied = WorktreeCheck.validity(SftpResult.Failed(SftpFailure.PermissionDenied()))
        assertEquals(WorktreeValidity.Denied, denied)
        val timeout = WorktreeCheck.validity(SftpResult.Failed(SftpFailure.Timeout()))
        assertTrue((timeout as WorktreeValidity.NotChecked).failure is SftpFailure.Timeout)
        val closed = WorktreeCheck.validity(SftpResult.Closed(CloseReason.Background))
        assertEquals(WorktreeValidity.NotChecked(null), closed)
    }

    @Test
    fun aDriveHostsWorktreeIsLookedAtUnderItsSftpPath() {
        val asked = mutableListOf<String>()
        val port =
            StatPort { path ->
                asked += path
                if (path == "/C:/work/wt") kind(SftpFileKindRecord.DIR) else SftpResult.Failed(SftpFailure.NotFound())
            }
        val result = WorktreeCheck.check(port, listOf(entry("C:/work/wt"), entry("C:/work/gone")), PathScheme.Drive)
        assertEquals(listOf("/C:/work/wt", "/C:/work/gone"), asked)
        assertEquals(listOf(WorktreeValidity.Folder, WorktreeValidity.Missing), result)
    }

    @Test
    fun aPathThatCannotBeNamedToSftpIsNotLookedAt() {
        val asked = mutableListOf<String>()
        val port =
            StatPort { path ->
                asked += path
                kind(SftpFileKindRecord.DIR)
            }
        val entries = listOf(entry("/srv/wt", utf8 = false), entry("/srv/wt"))
        assertEquals(
            listOf(WorktreeValidity.NoSftpPath, WorktreeValidity.Folder),
            WorktreeCheck.check(port, entries, PathScheme.Posix),
        )
        assertEquals(
            listOf(WorktreeValidity.NoSftpPath, WorktreeValidity.NoSftpPath),
            WorktreeCheck.check(port, entries, null),
        )
        assertEquals(listOf("/srv/wt"), asked)
    }
}
