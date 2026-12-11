package dev.tasty.android.ui.remote

import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.SftpResult
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.StopReason
import dev.tasty.android.remote.files.FakeSource
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.FileSource
import dev.tasty.android.remote.files.RemoteFiles
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.ViewerFailure
import dev.tasty.android.remote.viewer.BlockedKind
import dev.tasty.android.remote.viewer.DocDrawn
import dev.tasty.android.remote.viewer.DocEvent
import dev.tasty.android.remote.viewer.DocKind
import dev.tasty.android.remote.viewer.DocPage
import dev.tasty.android.remote.viewer.DocPlaceholder
import dev.tasty.android.remote.viewer.DocRenderer
import dev.tasty.android.remote.viewer.DocRendering
import dev.tasty.android.remote.viewer.DocReply
import dev.tasty.android.remote.viewer.DocResource
import dev.tasty.android.remote.viewer.DocRoute
import dev.tasty.android.remote.viewer.Refusal
import dev.tasty.android.remote.viewer.ResourceKind
import dev.tasty.android.remote.viewer.ResourceType
import dev.tasty.android.remote.viewer.WebViewFailure
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The rules of the document viewer, with a fake line and a renderer that gives a made-up page. */
class DocViewerModelTest {
    private class Session(
        source: FileSource,
    ) : FilesSession {
        override val files = RemoteFiles(source)
        val closes = AtomicInteger()

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private class Open : FilesAttempt {
        override val status = MutableStateFlow<AttemptStatus>(AttemptStatus.Running)
        val result = CompletableFuture<OpenResult<FilesSession>>()
        val cancelled = CopyOnWriteArrayList<String>()

        override fun cancel() {
            cancelled += "self"
        }

        override fun cancelAhead(ahead: AttemptInfo) {
            cancelled += "ahead ${ahead.number}"
        }

        override fun await(): OpenResult<FilesSession> = result.get(5, TimeUnit.SECONDS)
    }

    private class Line : FilesLine {
        val opens = LinkedBlockingQueue<Open>()
        val released = CopyOnWriteArrayList<SshOwner>()

        @Volatile var foreground = false

        override fun start(owner: SshOwner): FilesAttempt = Open().also { opens += it }

        override fun release(owner: SshOwner) {
            released += owner
        }

        override fun foreground() = foreground
    }

    private val line = Line()
    private val text = "# Notes\n\n![shot](shots/a.png)\n".toByteArray()
    private val source = FakeSource().apply { files[PATH] = text }
    private val rendered = CopyOnWriteArrayList<ByteArray>()

    /** What the renderer gives: a page, or a failure. */
    @Volatile private var rendering: (ByteArray) -> DocRendering = { bytes ->
        val page = DocPage(DocKind.Markdown, PATH, "<p>${bytes.size}</p>")
        DocRendering.Drawn(DocDrawn(page, listOf("#top"), listOf("notes"), listOf(BlockedKind.Web)))
    }
    private val renderer =
        DocRenderer { format, path, bytes ->
            assertEquals(FileFormat.Markdown, format)
            assertEquals(PATH, path)
            rendered += bytes
            rendering(bytes)
        }
    private val ends = AtomicInteger()
    private var model = viewer()

    private fun viewer(file: ViewerFile = ViewerFile(PATH, "README.md", text.size.toULong())) =
        DocViewerModel(file, FileFormat.Markdown, line, renderer, WORDS, onEnd = { ends.incrementAndGet() })

    @After
    fun end() = model.end()

    private fun waitFor(what: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!what()) {
            check(System.nanoTime() < until) { "timed out" }
            Thread.sleep(5)
        }
    }

    private fun nextOpen(): Open = checkNotNull(line.opens.poll(5, TimeUnit.SECONDS)) { "no open" }

    private val body get() = model.state.value.body

    private fun fault(): DocFault? = (body as? DocBody.Failed)?.fault

    /** A session whose real paths are the paths themselves. */
    private class Mirror(
        private val inner: FakeSource,
    ) : FileSource by inner {
        override fun canonicalize(path: String): SftpResult<String> = SftpResult.Ok(path)
    }

    private fun shownDoc(files: FileSource = source): Session {
        model.start()
        val session = Session(files)
        nextOpen().result.complete(OpenResult.Opened(session))
        waitFor { body is DocBody.Shown }
        return session
    }

    @Test
    fun theBodyIsReceivedInPiecesRenderedAndTheSessionKeptForTheResources() {
        val session = shownDoc()
        assertArrayEquals(text, rendered.single())
        assertEquals(0, session.closes.get())
        assertTrue(source.calls.toString(), source.calls.any { it.startsWith("openRead $PATH") })
        // The renderer's own blocked kinds are in the band from the start.
        assertEquals(listOf(BlockedKind.Web), model.state.value.bands.blockedShown)
        // A resource is read through the document's session: the fake's real paths are all the
        // home folder, so this one is not in the document's folder and is blocked as outside it.
        val reply = model.resource(DocResource(1, PATH, "/home/dev/shots/a.png", PNG, "shots/a.png"))
        assertArrayEquals(DocPlaceholder.failedImage(WORDS, "shots/a.png"), (reply as DocReply.Body).stream.readBytes())
        assertTrue(source.calls.toString(), "canonicalize /home/dev/shots/a.png" in source.calls)
        assertEquals(listOf(BlockedKind.Web, BlockedKind.Outside), model.state.value.bands.blockedShown)
        model.end()
        assertEquals(listOf<SshOwner>(model), line.released)
        assertEquals(1, ends.get())
        assertSame(DocReply.Failed, model.resource(DocResource(1, PATH, "/home/dev/b.png", PNG)))
    }

    @Test
    fun aBodyThatIsNotTheFormatItsNameSaysFailsAndClosesTheSession() {
        rendering = { DocRendering.Failed(WebViewFailure.DocFailed(FileFormat.Markdown)) }
        model.start()
        val session = Session(source)
        nextOpen().result.complete(OpenResult.Opened(session))
        waitFor { fault() != null }
        assertEquals(DocFault.Doc(WebViewFailure.DocFailed(FileFormat.Markdown)), fault())
        assertEquals(1, session.closes.get())
    }

    @Test
    fun aBodyThatGrewPastTheDocumentLimitIsNotRendered() {
        source.files[PATH] = ByteArray((SizeLimit.DOCUMENT.hard + 1).toInt())
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { fault() != null }
        val failure = (fault() as DocFault.File).failure as ViewerFailure.GrewTooLarge
        assertEquals(SizeLimit.DOCUMENT, failure.limit)
        assertTrue(rendered.isEmpty())
    }

    @Test
    fun aCancelWhileReceivingStopsTheReadAndClosesTheViewer() {
        val reading = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        source.readerSetup = { reader ->
            reader.duringRead = {
                reading.countDown()
                cancelled.await(5, TimeUnit.SECONDS)
            }
        }
        model.start()
        val session = Session(source)
        nextOpen().result.complete(OpenResult.Opened(session))
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        model.cancel()
        cancelled.countDown()
        assertTrue(model.closed.value)
        waitFor { session.closes.get() == 1 }
        assertTrue(rendered.isEmpty())
        assertNull(fault())
    }

    @Test
    fun aCancelWhileInLineClosesTheViewer() {
        model.start()
        val open = nextOpen()
        val ahead = AttemptInfo(5, {}, "p2")
        open.status.value = AttemptStatus.Waiting(ahead)
        waitFor { body == DocBody.Queued(ahead) }
        model.cancelAhead(ahead)
        assertEquals(listOf("ahead 5"), open.cancelled)
        model.cancel()
        assertEquals(listOf("ahead 5", "self"), open.cancelled)
        assertTrue(model.closed.value)
    }

    @Test
    fun aShownDocumentStaysWhateverHappensToTheConnection() {
        val session = shownDoc()
        val shown = model.state.value
        for (reason in CloseReason.entries) model.onNotice(SshNotice.Closed(reason))
        model.onNotice(SshNotice.NetworkMissing)
        model.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        model.onNotice(SshNotice.CanReopen(ReopenReason.NetworkReturned))
        assertSame(shown, model.state.value)
        assertEquals(0, session.closes.get())
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
        // What it still asks for once the session is gone is a loading error.
        source.closed = CloseReason.NetworkLost
        val reply = model.resource(DocResource(1, PATH, "/home/dev/shots/b.png", PNG, "shots/b.png"))
        assertArrayEquals(DocPlaceholder.failedImage(WORDS, "shots/b.png"), (reply as DocReply.Body).stream.readBytes())
        assertEquals(listOf(BlockedKind.Web), model.state.value.bands.blockedShown)
    }

    @Test
    fun aSessionClosedInTheBackgroundWhileReceivingReceivesAgainOnReturn() {
        model.start()
        nextOpen().result.complete(OpenResult.Stopped(StopReason.Background))
        waitFor { fault() == DocFault.Background }
        model.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { body is DocBody.Shown }
        assertFalse(model.closed.value)
    }

    @Test
    fun aClosedBandShowsAgainOnlyWhenANewKindIsAdded() {
        shownDoc()
        val bands = { model.state.value.bands }
        model.observed(refused("https://example.com/a.png", Refusal.OtherOrigin))
        assertEquals(listOf(BlockedKind.Web), bands().blockedShown)
        model.closeBlocked()
        assertEquals(emptyList<BlockedKind>(), bands().blockedShown)
        model.observed(refused("https://example.com/b.png", Refusal.OtherOrigin))
        assertEquals(emptyList<BlockedKind>(), bands().blockedShown)
        // The band's kinds come in their fixed order, whatever order they were seen in.
        model.observed(refused("data:image/png,AAAA", Refusal.OtherOrigin))
        assertEquals(listOf(BlockedKind.Web, BlockedKind.Scheme), bands().blockedShown)
        // What the band leaves out adds nothing.
        model.observed(refused("$ORIGIN/favicon.ico", Refusal.OutsideFolder))
        model.observed(refused("$ORIGIN/l/0", Refusal.Navigation, mainFrame = true))
        assertEquals(setOf(BlockedKind.Web, BlockedKind.Scheme), bands().blocked)

        model.resource(DocResource(1, PATH, "/home/dev/x.png", PNG))
        assertEquals(
            listOf(BlockedKind.Web, BlockedKind.Scheme, BlockedKind.Outside),
            bands().blockedShown,
        )
        assertFalse(bands().emptiedShown)
    }

    @Test
    fun theEmptiedBandOnceClosedStaysClosed() {
        for (i in 0..64) source.files["/home/dev/f$i.png"] = byteArrayOf(1)
        shownDoc(Mirror(source))
        // Sixty-five resources: the sixty-fifth passes the files of the document's limit.
        for (i in 0..64) model.resource(DocResource(1, PATH, "/home/dev/f$i.png", PNG))
        waitFor { model.state.value.bands.emptiedShown }
        model.closeEmptied()
        model.resource(DocResource(1, PATH, "/home/dev/g.png", PNG))
        assertFalse(model.state.value.bands.emptiedShown)
    }

    @Test
    fun aRendererThatEndedTakesTheDocumentsPlace() {
        shownDoc()
        model.observed(DocEvent.RendererGone(crashed = true))
        assertEquals(DocFault.Doc(WebViewFailure.RendererGone(crashed = true)), fault())
    }

    @Test
    fun theRemoteTextStaysOutOfTheStatesText() {
        rendering = {
            val page = DocPage(DocKind.Markdown, PATH, "<p>$SECRET</p>")
            DocRendering.Drawn(DocDrawn(page, listOf("https://$SECRET"), listOf(SECRET), emptyList()))
        }
        shownDoc()
        val said = model.state.value.toString()
        assertFalse(said, SECRET in said)
    }

    private fun refused(
        url: String,
        reason: Refusal,
        mainFrame: Boolean = false,
    ) = DocEvent.Request(1, "GET", url, mainFrame, emptyMap(), DocRoute.Refused(reason))

    private companion object {
        const val PATH = "/home/dev/README.md"
        const val WORDS = "Image did not load"
        const val SECRET = "remote-secret-words"
        const val ORIGIN = "https://g1-abc.doc.tasty.invalid"
        val PNG = ResourceType(ResourceKind.Image, "image/png")
    }
}
