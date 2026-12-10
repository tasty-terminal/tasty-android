package dev.tasty.android.ui.remote

import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshFileException
import dev.tasty.android.net.KeyDeletion
import dev.tasty.android.net.KeyNameBusyException
import dev.tasty.android.net.KeyNameInUseException
import dev.tasty.android.net.KeyVault
import dev.tasty.android.net.KeyVaultException
import dev.tasty.android.net.ProfileSave
import dev.tasty.android.net.SshKeyImportException
import dev.tasty.android.net.SshKeys
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * The bands of the Keys page, for each result of a create, an import and a delete. Built without
 * the native library.
 */
class KeysPageModelTest {
    private val io = KeyVaultException(KeyVaultException.Kind.Storage, "read-only file system")

    private fun deleted(
        references: ProfileSave = ProfileSave.Unchanged,
        key: KeyVault.Removal = KeyVault.Removal.Unchanged,
        publicKey: FileChange = FileChange.Unchanged,
    ) = KeyDeletion.Deleted(references, key, publicKey)

    @Test
    fun aDeleteWithNothingToDoSaysNothing() {
        assertNull(KeysPageModel.deleteBand("k", deleted()))
    }

    @Test
    fun aDeleteThatChangedSomethingSaysDeleted() {
        val cases =
            listOf(
                deleted(references = ProfileSave.Published),
                deleted(key = KeyVault.Removal.Removed),
                deleted(publicKey = FileChange.Published),
            )
        for (case in cases) {
            val band = checkNotNull(KeysPageModel.deleteBand("k", case))
            assertEquals(FeedbackTone.Success, band.feedback.tone)
            assertEquals(words(R.string.key_deleted_band, "k"), band.feedback.body)
            assertTrue(band.feedback.closable)
        }
    }

    @Test
    fun aSyncThatFailedAtAnyStepIsTheWarningAlone() {
        val cases =
            listOf(
                deleted(references = ProfileSave.PublishedSyncFailed(io), key = KeyVault.Removal.Removed),
                deleted(key = KeyVault.Removal.RemovedUnsynced(io)),
                deleted(key = KeyVault.Removal.Removed, publicKey = FileChange.PublishedUnsynced("fsync failed")),
            )
        for (case in cases) {
            val band = checkNotNull(KeysPageModel.deleteBand("k", case))
            assertEquals(FeedbackTone.Warning, band.feedback.tone)
            assertEquals(words(R.string.save_sync_failed), band.feedback.body)
        }
    }

    @Test
    fun aStoppedDeleteNamesItsStepAndCannotBeClosed() {
        val atKey = checkNotNull(KeysPageModel.deleteBand("k", KeyDeletion.Unfinished(ProfileSave.Published, null, io)))
        val keyStep = words(R.string.key_delete_stopped_band, "k", words(R.string.delete_step_key))
        assertEquals(keyStep, atKey.feedback.title)
        assertEquals(listOf(FeedbackAction.TryAgain), atKey.feedback.actions)
        assertFalse(atKey.feedback.closable)
        assertEquals("k", atKey.name)
        val unfinished = KeyDeletion.Unfinished(ProfileSave.Published, KeyVault.Removal.Removed, io)
        val atFile = checkNotNull(KeysPageModel.deleteBand("k", unfinished))
        val fileStep = words(R.string.key_delete_stopped_band, "k", words(R.string.delete_step_public))
        assertEquals(fileStep, atFile.feedback.title)
    }

    @Test
    fun aDeleteThatChangedNothingSaysWhyAndCloses() {
        val band = checkNotNull(KeysPageModel.deleteBand("k", KeyDeletion.NothingChanged(io)))
        assertEquals(FeedbackTone.Error, band.feedback.tone)
        assertEquals(words(R.string.key_delete_unchanged_band), band.feedback.title)
        assertEquals(words(R.string.fail_vault_storage), band.feedback.body)
        assertEquals(listOf(FeedbackAction.TryAgain), band.feedback.actions)
        assertTrue(band.feedback.closable)
    }

    @Test
    fun aDeleteOfANameBeingDeletedIsInfo() {
        val band = checkNotNull(KeysPageModel.deleteBand("k", KeyDeletion.Busy))
        assertEquals(FeedbackTone.Info, band.feedback.tone)
        assertEquals(words(R.string.key_blocked_deleting_band, "k"), band.feedback.body)
        assertTrue(band.feedback.actions.isEmpty())
    }

    @Test
    fun aCreateTellsWhetherItStoredTheKey() {
        val made =
            KeysPageModel.addBand("k", R.string.key_created_band) {
                SshKeys.Added(KeyVault.StoreResult.Inserted, "ssh-ed25519 AAAA k")
            }
        val created = Feedback(FeedbackTone.Success, body = words(R.string.key_created_band, "k"), closable = true)
        assertEquals(created, made.feedback)
        val exists = SshKeys.Added(KeyVault.StoreResult.Exists, null)
        val kept = KeysPageModel.addBand("k", R.string.key_created_band) { exists }
        val same = Feedback(FeedbackTone.Info, body = words(R.string.key_kept_band, "k"), closable = true)
        assertEquals(same, kept.feedback)
    }

    @Test
    fun aKeyStoredWithoutItsPublicKeyFileSaysBoth() {
        val failure = SshFileException.Io("no space")
        val made =
            KeysPageModel.addBand("k", R.string.key_created_band) {
                SshKeys.Added(KeyVault.StoreResult.Inserted, "ssh-ed25519 AAAA k", failure)
            }
        val stored =
            Feedback(
                FeedbackTone.Warning,
                title = words(R.string.key_created_band, "k"),
                body = words(R.string.key_public_not_written),
                detail = details("no space"),
                closable = true,
            )
        assertEquals(stored, made.feedback)
        val kept =
            KeysPageModel.addBand("k", R.string.key_imported_band) {
                SshKeys.Added(KeyVault.StoreResult.Exists, null, failure)
            }
        assertEquals(words(R.string.key_kept_band, "k"), kept.feedback.title)
        assertEquals(words(R.string.key_public_not_written), kept.feedback.body)
    }

    @Test
    fun aBlockedNameOffersTheWayToClearIt() {
        val used =
            KeysPageModel.addBand("k", R.string.key_created_band) { throw KeyNameInUseException("k", listOf("a", "b")) }
        assertEquals(words(R.string.key_blocked_used_band, "k", 2), used.feedback.body)
        assertEquals(listOf(FeedbackAction.RemoveFromHosts), used.feedback.actions)
        assertEquals("k", used.name)
        val deleting = KeysPageModel.addBand("k", R.string.key_created_band) { throw KeyNameBusyException("k") }
        assertEquals(FeedbackTone.Warning, deleting.feedback.tone)
        assertEquals(listOf(FeedbackAction.FinishDelete), deleting.feedback.actions)
    }

    @Test
    fun aFailedImportSaysNotSavedAndTheKind() {
        val band =
            KeysPageModel.addBand("k", R.string.key_imported_band) {
                throw SshKeyImportException(SshKeyImportException.Kind.Unsupported, "PuTTY")
            }
        assertEquals(words(R.string.save_failed), band.feedback.title)
        assertEquals(words(R.string.fail_import_unsupported), band.feedback.body)
        val picker = KeysPageModel.addBand("k", R.string.key_imported_band) { throw IOException("gone") }
        assertEquals(words(R.string.fail_picker), picker.feedback.title)
        assertTrue(picker.feedback.actions.isEmpty())
        assertTrue(picker.feedback.closable)
    }
}
