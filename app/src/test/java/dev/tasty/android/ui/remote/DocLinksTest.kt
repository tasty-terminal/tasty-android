package dev.tasty.android.ui.remote

import dev.tasty.android.remote.viewer.DocLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord

/** The rows of a link's list by its kind, and the words of a link that could not be followed. */
class DocLinksTest {
    private val place = FeedbackPlace("build-box", 10) { FeedbackAction.TryAgain }

    /** The rows of the link [text]; a row that cannot run starts with a minus. */
    private fun rows(
        text: String,
        linked: LinkedPath? = null,
        connected: Boolean = true,
        handled: Boolean = true,
    ): String {
        val link = DocLink.of(text, DOCUMENT)
        val path = if (link is DocLink.Remote) link.path else DOCUMENT.takeIf { link is DocLink.Self }
        return linkChoices(TappedLink(text, link, path, linked), listOf("settings"), connected, handled)
            .joinToString(" ") { (if (it.enabled) "" else "-") + it.row }
    }

    @Test
    fun placesOfTheDocument() {
        assertEquals("GoToTarget CopyLink", rows("#settings"))
        assertEquals("-GoToTarget CopyLink", rows("#gone"))
        assertEquals("GoToTop CopyLink", rows("#"))
        assertEquals("GoToTarget ShowInExplorer CopyLink CopyPath", rows("README.md#settings"))
        assertEquals("-GoToTarget ShowInExplorer CopyLink CopyPath", rows("README.md#gone"))
        assertEquals("GoToTop ShowInExplorer CopyLink CopyPath", rows("README.md"))
        assertEquals("GoToTop -ShowInExplorer CopyLink CopyPath", rows("README.md", connected = false))
    }

    @Test
    fun addressesForTheDevice() {
        assertEquals("OpenInBrowser CopyLink", rows("https://example.com"))
        assertEquals("-OpenInBrowser CopyLink", rows("https://example.com", handled = false))
        assertEquals("OpenInApp CopyLink", rows("mailto:dev@example.com"))
        assertEquals("-OpenInApp CopyLink", rows("tel:1", handled = false))
        assertEquals("CopyLink", rows("javascript:alert(1)"))
    }

    @Test
    fun pathsOfTheRemote() {
        val file = LinkedPath.of(SftpFileKindRecord.FILE, 10u)
        assertEquals("Open ShowInExplorer CopyLink CopyPath", rows("docs/a.md", file))
        assertEquals("Open ShowInExplorer CopyLink CopyPath", rows("a.png", file))
        assertEquals("-Open ShowInExplorer CopyLink CopyPath", rows("a.zip", file))
        // A special file, whatever its name.
        val socket = LinkedPath.File(regular = false, size = null)
        assertEquals("-Open ShowInExplorer CopyLink CopyPath", rows("a.md", socket))
        assertEquals("OpenInExplorer CopyLink CopyPath", rows("docs/", LinkedPath.of(SftpFileKindRecord.DIR, null)))
        assertEquals("CopyLink CopyPath", rows("gone.md", LinkedPath.Unknown))
    }

    @Test
    fun onlyALostConnectionOffersReconnect() {
        val gone = LinkResult.Failed("secret.md", SftpFailure.NotFound())
        val feedback = linkFailedFeedback(gone, place)
        assertEquals(fileFeedback(SftpFailure.NotFound(), place)?.title, feedback.title)
        assertEquals(emptyList<FeedbackAction>(), feedback.actions)
        assertFalse(gone.toString().contains("secret"))
        for (failure in listOf(null, SftpFailure.SessionLost())) {
            val lost = linkFailedFeedback(LinkResult.Failed("a.md", failure), place)
            assertEquals(lostFeedback().title, lost.title)
            assertEquals(listOf(FeedbackAction.Reconnect), lost.actions)
        }
    }

    private companion object {
        const val DOCUMENT = "/home/dev/work/README.md"
    }
}
