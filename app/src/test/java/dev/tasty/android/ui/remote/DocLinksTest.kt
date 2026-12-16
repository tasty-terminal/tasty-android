package dev.tasty.android.ui.remote

import dev.tasty.android.net.OpenFailure
import dev.tasty.android.remote.viewer.DocLink
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        return linkChoices(TappedLink(text, link, path, linked, connected), listOf("settings"), handled)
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
    fun aLinkThatCouldNotBeFollowedOffersNoButton() {
        val gone = LinkResult.Failed("secret.md", SftpFailure.NotFound())
        val feedback = linkFailedFeedback(gone, place)
        assertEquals(fileFeedback(SftpFailure.NotFound(), place)?.title, feedback.title)
        assertEquals(emptyList<FeedbackAction>(), feedback.actions)
        assertFalse(gone.toString().contains("secret"))
        assertTrue(feedback.closable)
    }

    private fun band(
        connection: DocConnection,
        noNetwork: Boolean = false,
        ahead: Words? = null,
    ) = checkNotNull(connectionBandFeedback(connection, noNetwork, ahead, "README.md", place))

    @Test
    fun aConnectionUnderWayHasCancelAndNoClose() {
        val opening = band(DocConnection.Opening)
        assertEquals(words(R.string.conn_opening, "build-box"), opening.title)
        assertEquals(listOf(FeedbackAction.Cancel), opening.actions)

        val ahead = words(R.string.conn_queued_title)
        val queued = band(DocConnection.Queued(null), ahead = ahead)
        assertEquals(words(R.string.conn_queued_title) to ahead, queued.title to queued.body)
        // A band draws the first one last.
        assertEquals(listOf(FeedbackAction.Cancel, FeedbackAction.CancelOther), queued.actions)
        assertEquals(listOf(FeedbackAction.Cancel), band(DocConnection.Queued(null)).actions)

        val waiting = band(DocConnection.Opening, noNetwork = true)
        assertEquals(FeedbackTone.Warning, waiting.tone)
        assertEquals(words(R.string.conn_no_network_wait), waiting.body)
        assertEquals(listOf(FeedbackAction.Cancel), waiting.actions)
        for (feedback in listOf(opening, queued, waiting)) assertFalse(feedback.closable)
    }

    @Test
    fun aConnectionThatEndedItsTryCloses() {
        val gone = band(DocConnection.Gone("secret.md"))
        assertEquals(words(R.string.file_lost), gone.title)
        assertEquals(listOf(FeedbackAction.Reconnect), gone.actions)
        assertFalse(DocConnection.Gone("secret.md").toString().contains("secret"))

        val opened = band(DocConnection.Opened)
        assertEquals(FeedbackTone.Success, opened.tone)
        assertEquals(emptyList<FeedbackAction>(), opened.actions)

        // A failure has the words and the buttons it has in a document's place.
        val missing = DocFault.Open(OpenFailure.ProfileMissing)
        val failed = band(DocConnection.Failed(missing))
        assertEquals(docFeedback(missing, "README.md", place)?.copy(closable = true), failed)
        assertEquals(listOf(FeedbackAction.GoToRemote), failed.actions)
        val back = band(DocConnection.Failed(DocFault.NoNetwork(back = true)))
        assertEquals(words(R.string.conn_network_back_body), back.body)
        for (feedback in listOf(gone, opened, failed, back)) assertTrue(feedback.closable)
    }

    private companion object {
        const val DOCUMENT = "/home/dev/work/README.md"
    }
}
