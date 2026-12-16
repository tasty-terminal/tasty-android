package dev.tasty.android.ui.remote

import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.OpenFailure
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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord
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
    private val opened = CopyOnWriteArrayList<ViewerFile>()
    private val model = viewer()

    private fun viewer(file: ViewerFile = ViewerFile(PATH, "README.md", text.size.toULong())) =
        DocViewerModel(
            file,
            FileFormat.Markdown,
            line,
            renderer,
            WORDS,
            onEnd = { ends.incrementAndGet() },
            onOpen = { opened += it },
        )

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
        // Only the rows of its links that need the connection know.
        assertEquals(shown.copy(connected = false), model.state.value)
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
    fun aRendererThatEndedTakesTheDocumentsPlaceUntilItIsReceivedAgain() {
        shownDoc()
        val before = model.state.value.body
        model.observed(DocEvent.RendererGone(crashed = true))
        assertEquals(DocFault.Doc(WebViewFailure.RendererGone(crashed = true)), fault())
        model.retry()
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { body is DocBody.Shown }
        // A document of its own, so the surface gives it a new frame.
        assertNotSame(before, model.state.value.body)
    }

    @Test
    fun theRemoteTextStaysOutOfTheStatesText() {
        rendering = {
            val page = DocPage(DocKind.Markdown, PATH, "<p>$SECRET</p>")
            DocRendering.Drawn(DocDrawn(page, listOf("https://$SECRET"), listOf(SECRET), emptyList()))
        }
        shownDoc()
        model.tapLink(0)
        model.showLinkResult(LinkResult.Failed(SECRET, SftpFailure.NotFound()))
        assertTrue(model.state.value.link != null)
        val said = model.state.value.toString()
        assertFalse(said, SECRET in said)
    }

    /** The document shown with [links]. */
    private fun linked(vararg links: String): Session {
        rendering = {
            val page = DocPage(DocKind.Markdown, PATH, "<p></p>")
            DocRendering.Drawn(DocDrawn(page, links.toList(), listOf("notes"), emptyList()))
        }
        return shownDoc()
    }

    private val link get() = model.state.value.link

    @Test
    fun onlyAPathOfTheRemoteAsksTheServer() {
        source.metadata["/home/dev/docs"] = FakeSource.meta(SftpFileKindRecord.DIR)
        linked("#notes", "README.md", "https://example.com", "docs")

        fun stats() = source.calls.filter { it.startsWith("stat /home/dev/docs") || it == "stat $PATH" }

        val before = stats()
        for (number in 0..2) {
            model.tapLink(number)
            assertEquals(if (number == 1) PATH else null, checkNotNull(link).path)
            model.closeLink()
        }
        assertEquals(before, stats())
        model.tapLink(3)
        waitFor { link != null }
        assertEquals(LinkedPath.Folder, link?.linked)
        assertEquals("/home/dev/docs", link?.path)
        assertEquals(before + "stat /home/dev/docs", stats())
        // A number the page does not have opens nothing.
        model.closeLink()
        model.tapLink(4)
        assertNull(link)
    }

    @Test
    fun aLinkedFileOpensByItsSizeAtItsPlace() {
        source.metadata["/home/dev/small.md"] = FakeSource.meta(SftpFileKindRecord.FILE, 10u)
        source.metadata["/home/dev/large.md"] = FakeSource.meta(SftpFileKindRecord.FILE, 2_000_000u)
        source.metadata["/home/dev/huge.md"] = FakeSource.meta(SftpFileKindRecord.FILE, 9_000_000u)
        linked("small.md#steps", "large.md", "huge.md")

        fun open(number: Int) {
            model.tapLink(number)
            waitFor { link != null }
            model.openLinked(checkNotNull(link))
            model.closeLink()
        }

        open(0)
        val small = ViewerFile("/home/dev/small.md", "small.md", 10u, "steps")
        assertEquals(listOf(small), opened.toList())

        open(1)
        assertEquals(1, opened.size)
        assertEquals(SizeLimit.DOCUMENT, checkNotNull(model.state.value.ask).limit)
        model.answer(open = false)
        assertNull(model.state.value.ask)
        assertEquals(1, opened.size)
        open(1)
        model.answer(open = true)
        assertEquals("large.md", opened.last().name)

        open(2)
        assertEquals(LinkResult.TooLarge("huge.md", 9_000_000u, SizeLimit.DOCUMENT), model.state.value.linkResult)
        assertEquals(2, opened.size)
        // The next result takes its place, and the document is still there.
        model.showLinkResult(LinkResult.LinkCopied)
        assertEquals(LinkResult.LinkCopied, model.state.value.linkResult)
        model.closeLinkResult()
        assertNull(model.state.value.linkResult)
        assertTrue(body is DocBody.Shown)
    }

    @Test
    fun aPathThatCannotBeAskedForShowsItsBandAndKeepsTheDocument() {
        source.failures["/home/dev/gone.md"] = SftpFailure.NotFound()
        linked("gone.md")
        model.tapLink(0)
        waitFor { link != null }
        assertEquals(LinkedPath.Unknown, link?.linked)
        assertEquals("gone.md", (model.state.value.linkResult as LinkResult.Failed).text)
        assertTrue(model.state.value.connected)
        model.closeLink()
        // The band stays when the list closes.
        assertTrue(model.state.value.linkResult is LinkResult.Failed)
        assertNull(connection)
    }

    private val connection get() = model.state.value.connection

    /** The document shown with [links], its connection closed by the app and found so by a tap on the first. */
    private fun disconnected(vararg links: String): Session {
        val session = linked(*links)
        source.closed = CloseReason.Background
        model.onNotice(SshNotice.Closed(CloseReason.Background))
        // Nothing is said until a link needs it.
        assertNull(connection)
        assertFalse(model.state.value.connected)
        model.tapLink(0)
        waitFor { link != null }
        assertEquals(links.first(), (connection as DocConnection.Gone).text)
        assertNull(model.state.value.linkResult)
        model.closeLink()
        source.closed = null
        return session
    }

    @Test
    fun reconnectOpensTheConnectionAndLeavesTheDocument() {
        source.metadata["/home/dev/other.md"] = FakeSource.meta(SftpFileKindRecord.FILE, 10u)
        val session = disconnected("other.md")
        model.showLinkResult(LinkResult.LinkCopied)
        val before = body
        model.reconnect()
        assertEquals(DocConnection.Opening, connection)
        // A second tap starts nothing.
        model.reconnect()
        val open = nextOpen()
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
        waitFor { session.closes.get() == 1 }
        val next = FakeSource().apply { metadata["/home/dev/other.md"] = FakeSource.meta(SftpFileKindRecord.DIR) }
        open.result.complete(OpenResult.Opened(Session(next)))
        waitFor { connection == DocConnection.Opened }
        assertTrue(model.state.value.connected)
        assertSame(before, body)
        assertEquals(1, rendered.size)
        // The link's own band is another one, and no link is followed by itself.
        assertEquals(LinkResult.LinkCopied, model.state.value.linkResult)
        assertNull(link)
        // Links and what the document still loads go through the new connection.
        model.resource(DocResource(1, PATH, "/home/dev/late.png", PNG, "late.png"))
        assertTrue(next.calls.toString(), "canonicalize /home/dev/late.png" in next.calls)
        model.tapLink(0)
        waitFor { link != null }
        assertEquals(LinkedPath.Folder, link?.linked)
        // The list says enough: the band that the connection is there again goes.
        assertNull(connection)
    }

    @Test
    fun cancellingAReconnectShowsTheLostConnectionAgain() {
        disconnected("other.md")
        val before = body
        model.reconnect()
        val open = nextOpen()
        val ahead = AttemptInfo(5, {}, "p2")
        open.status.value = AttemptStatus.Waiting(ahead)
        waitFor { connection == DocConnection.Queued(ahead) }
        model.closeConnection()
        assertEquals(DocConnection.Queued(ahead), connection)
        model.cancelAhead(ahead)
        model.cancelReconnect()
        assertEquals(listOf("ahead 5", "self"), open.cancelled)
        assertEquals("other.md", (connection as DocConnection.Gone).text)
        // A session that comes late is closed and changes nothing.
        val late = Session(source)
        open.result.complete(OpenResult.Opened(late))
        waitFor { late.closes.get() == 1 }
        assertTrue(connection is DocConnection.Gone)
        assertFalse(model.closed.value)
        assertSame(before, body)
        model.closeConnection()
        assertNull(connection)
    }

    @Test
    fun aReconnectThatFailsKeepsTheDocumentAndCanBeTriedAgain() {
        disconnected("other.md")
        val before = body
        val failure = OpenFailure.NoSignals
        model.reconnect()
        nextOpen().result.complete(OpenResult.Failed(failure))
        waitFor { connection == DocConnection.Failed(DocFault.Open(failure)) }
        model.reconnect()
        nextOpen().result.complete(OpenResult.Stopped(StopReason.NetworkChanged))
        waitFor { connection == DocConnection.Failed(DocFault.NetworkChanged) }
        model.reconnect()
        nextOpen().result.complete(OpenResult.Stopped(StopReason.PassphraseTimedOut))
        waitFor { connection is DocConnection.Gone }
        assertSame(before, body)
        // A link that needs the connection says again that it is gone, also once a failure was closed.
        model.reconnect()
        nextOpen().result.complete(OpenResult.Failed(failure))
        waitFor { connection is DocConnection.Failed }
        model.closeConnection()
        model.tapLink(0)
        waitFor { link != null }
        assertTrue(connection is DocConnection.Gone)
        assertFalse(model.state.value.connected)
    }

    @Test
    fun aReconnectFollowsTheNetwork() {
        disconnected("other.md")
        model.onNotice(SshNotice.NetworkMissing)
        assertTrue(model.state.value.noNetwork)
        model.onNotice(SshNotice.CanReopen(ReopenReason.NetworkReturned))
        assertFalse(model.state.value.noNetwork)
        model.reconnect()
        model.onNotice(SshNotice.NetworkMissing)
        assertEquals(DocConnection.Opening, connection)
        nextOpen().result.complete(OpenResult.Stopped(StopReason.NetworkLost))
        waitFor { connection == DocConnection.Failed(DocFault.NoNetwork(back = false)) }
        model.onNotice(SshNotice.Closed(CloseReason.NetworkLost))
        assertTrue(model.state.value.noNetwork)
        model.onNotice(SshNotice.CanReopen(ReopenReason.NetworkAppeared))
        assertEquals(DocConnection.Failed(DocFault.NoNetwork(back = true)), connection)
        assertFalse(model.state.value.noNetwork)
        // It is not opened by itself.
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
        // Another network in the place of a lost one is heard of only once it settled.
        model.onNotice(SshNotice.NetworkMissing)
        model.onNotice(SshNotice.CanReopen(ReopenReason.NetworkSettled))
        assertFalse(model.state.value.noNetwork)
    }

    @Test
    fun aReconnectStoppedInTheBackgroundOpensAgainOnceOnReturn() {
        disconnected("other.md")
        val before = body
        model.reconnect()
        nextOpen().result.complete(OpenResult.Stopped(StopReason.Background))
        waitFor {
            assertEquals(DocConnection.Opening, connection)
            model.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
            line.opens.isNotEmpty()
        }
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { connection == DocConnection.Opened }
        assertSame(before, body)
        // The connection lost again takes the band away, and is not opened by itself.
        model.onNotice(SshNotice.Closed(CloseReason.Background))
        assertNull(connection)
        assertFalse(model.state.value.connected)
        model.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aReconnectCancelledBeforeTheReturnStaysCancelled() {
        disconnected("other.md")
        model.reconnect()
        nextOpen().result.complete(OpenResult.Stopped(StopReason.Background))
        Thread.sleep(50)
        model.cancelReconnect()
        assertTrue(connection is DocConnection.Gone)
        model.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aLinkTappedWhileTheConnectionOpensIsNotAsked() {
        source.metadata["/home/dev/other.md"] = FakeSource.meta(SftpFileKindRecord.FILE, 10u)
        disconnected("other.md", "README.md")
        model.reconnect()
        val open = nextOpen()

        fun wait(): LinkWait? {
            model.tapLink(0)
            waitFor { link != null }
            return link?.wait.also {
                assertEquals(LinkedPath.Unknown, link?.linked)
                model.closeLink()
            }
        }

        val asked = source.calls.size
        assertEquals(LinkWait.Opening, wait())
        open.status.value = AttemptStatus.Waiting(null)
        waitFor { connection == DocConnection.Queued(null) }
        assertEquals(LinkWait.Line, wait())
        model.onNotice(SshNotice.NetworkMissing)
        assertEquals(LinkWait.Network, wait())
        assertEquals(asked, source.calls.size)
        assertEquals(DocConnection.Queued(null), connection)
        assertNull(model.state.value.linkResult)

        // A list that is open stays as it opened.
        model.tapLink(1)
        val before = checkNotNull(link)
        assertFalse(before.connected)
        open.result.complete(OpenResult.Opened(Session(source)))
        waitFor { connection == DocConnection.Opened }
        assertSame(before, link)
        model.closeLink()
        model.tapLink(1)
        assertEquals(true, link?.connected)
    }

    @Test
    fun onlyTheLastLinkTappedOpensItsList() {
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        source.metadata["/home/dev/slow.md"] = FakeSource.meta(SftpFileKindRecord.FILE, 1u)
        val slow =
            object : FileSource by source {
                override fun stat(path: String) =
                    source.stat(path).also {
                        if (path.endsWith("slow.md")) {
                            asked.countDown()
                            answer.await(5, TimeUnit.SECONDS)
                        }
                    }
            }
        rendering = {
            val page = DocPage(DocKind.Markdown, PATH, "<p></p>")
            DocRendering.Drawn(DocDrawn(page, listOf("slow.md", "#notes"), listOf("notes"), emptyList()))
        }
        shownDoc(slow)
        model.tapLink(0)
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        // Nothing changes until the server answers.
        assertNull(link)
        model.tapLink(1)
        assertEquals("#notes", link?.text)
        answer.countDown()
        Thread.sleep(100)
        assertEquals("#notes", link?.text)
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
