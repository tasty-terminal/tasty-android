package dev.tasty.android.ui.remote

import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.remote.files.DecodeExcess
import dev.tasty.android.remote.files.DecodeLimit
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.LinkTarget
import dev.tasty.android.remote.files.RemoteEntry
import dev.tasty.android.remote.files.SftpSessionState
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.ViewerFailure
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord

/**
 * The feedback of Explorer and the image viewer. Only feedback values are compared: a library
 * failure's `toString` needs the native library.
 */
class ExplorerFeedbackTest {
    private val place = FeedbackPlace("build-box", 10) { FeedbackAction.TryAgain }

    private fun title(feedback: Feedback?): Words? = feedback?.title

    @Test
    fun everyViewerFailureHasItsFeedbackOrNoneOnPurpose() {
        val limit = SizeLimit.IMAGE
        val failures =
            listOf(
                ViewerFailure.TooLarge(60uL, limit) to R.string.size_over_title,
                ViewerFailure.ConfirmDeclined(20uL, limit) to null,
                ViewerFailure.GrewTooLarge(limit.hard + 1, limit) to R.string.recv_over_title,
                ViewerFailure.OutOfMemory(1000, limit) to R.string.image_too_big_title,
                ViewerFailure.DecodeTooLarge(9000, 10, DecodeExcess.Side, DecodeLimit.IMAGE) to
                    R.string.image_too_big_title,
                ViewerFailure.DecodeFailed(FileFormat.Png) to R.string.image_decode_failed_title,
                ViewerFailure.Closed(CloseReason.Background) to null,
            )
        for ((failure, expected) in failures) {
            val shown = title(viewerFeedback(failure, "a.png", place))
            assertEquals(failure::class.simpleName, expected?.let { words(it) }, shown)
        }
        val unsupported = viewerFeedback(ViewerFailure.Unsupported(FileFormat.Markdown), "a.md", place)!!
        assertEquals(FeedbackTone.Info, unsupported.tone)
        assertEquals(words(R.string.explorer_unsupported_band, "a.md"), unsupported.body)
    }

    @Test
    fun theLimitAnImagePassedIsNamedExceptMemory() {
        val side = ViewerFailure.DecodeTooLarge(9000, 10, DecodeExcess.Side, DecodeLimit.IMAGE)
        assertEquals(words(R.string.image_too_big_side, 9000L, 10L, 8192), viewerFeedback(side, "a.png", place)!!.body)
        val pixels = ViewerFailure.DecodeTooLarge(8000, 8000, DecodeExcess.Pixels, DecodeLimit.IMAGE)
        assertEquals(
            words(R.string.image_too_big_pixels, 8000L, 8000L, 40L),
            viewerFeedback(pixels, "a.png", place)!!.body,
        )
        val memory = ViewerFailure.DecodeTooLarge(8000, 8000, DecodeExcess.Memory, DecodeLimit.IMAGE)
        assertNull(viewerFeedback(memory, "a.png", place)!!.body)
    }

    @Test
    fun aDecodeFailureNamesTheFilesOwnExtension() {
        val failed = viewerFeedback(ViewerFailure.DecodeFailed(FileFormat.Jpeg), "photo.JPEG", place)!!
        assertEquals(words(R.string.image_decode_failed_body, "JPEG"), failed.body)
    }

    @Test
    fun aSessionTheLibraryClosedIsLostWithReconnect() {
        val lost = sessionFileFeedback(SftpFailure.AlreadyClosed(), SftpSessionState.Lost, place)!!
        assertEquals(listOf(FeedbackAction.Reconnect), lost.actions)
        val viewer = viewerFeedback(ViewerFailure.File(SftpFailure.AlreadyClosed(), SftpSessionState.Lost), "a", place)
        assertEquals(lost, viewer)
    }

    @Test
    fun everyFaultHasItsFeedback() {
        val faults =
            listOf(
                ExplorerFault.Open(OpenFailure.ProfileMissing),
                ExplorerFault.Folder(SftpFailure.PermissionDenied()),
                ExplorerFault.Folder(SftpFailure.SessionLost()),
                ExplorerFault.Background,
                ExplorerFault.NoNetwork(back = false),
                ExplorerFault.NoNetwork(back = true),
                ExplorerFault.NetworkChanged,
            )
        for (fault in faults) assertNotNull(fault::class.simpleName, explorerFeedback(fault, place))
        val images =
            listOf(
                ImageFault.Background,
                ImageFault.NoNetwork(back = false),
                ImageFault.NetworkChanged,
                ImageFault.File(ViewerFailure.DecodeFailed(FileFormat.Png)),
            )
        for (fault in images) assertNotNull(fault::class.simpleName, imageFeedback(fault, "a.png", place))
        assertEquals(
            listOf(FeedbackAction.Reconnect),
            explorerFeedback(ExplorerFault.NoNetwork(back = true), place)!!.actions,
        )
    }

    @Test
    fun bandsAreClosable() {
        val photo = RemoteEntry("a.png", "/w/a.png", SftpFileKindRecord.FILE, 60u, null, null, null)
        val bands =
            listOf(
                ExplorerBand.Unsupported("a.md"),
                ExplorerBand.TooLarge("a.png", 60uL, SizeLimit.IMAGE),
                ExplorerBand.FileFailed(photo, SftpFailure.PermissionDenied()),
            )
        for (band in bands) assertTrue(band::class.simpleName, explorerBandFeedback(band, place).closable)
    }

    @Test
    fun aRowThatCannotOpenSaysWhy() {
        fun link(target: LinkTarget?) =
            ShownEntry(RemoteEntry("l", "/w/l", SftpFileKindRecord.SYMLINK, null, null, null, "x"), target)
        assertEquals(words(R.string.explorer_link_broken, "x"), closedRowReason(link(LinkTarget.Broken("x")), place))
        assertEquals(words(R.string.explorer_link_denied), closedRowReason(link(LinkTarget.Denied("x")), place))
        assertNull(closedRowReason(link(null), place))
        val bad = ShownEntry(RemoteEntry("a\uFFFD", "/w/a\uFFFD", SftpFileKindRecord.FILE, 1u, null, null, null))
        assertEquals(words(R.string.explorer_name_not_utf8), closedRowReason(bad, place))
    }
}
