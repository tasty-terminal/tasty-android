package dev.tasty.android.ui.remote

import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.SftpResult
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.StopReason
import dev.tasty.android.remote.files.FakeSource
import dev.tasty.android.remote.files.FakeSource.Companion.entry
import dev.tasty.android.remote.files.FakeSource.Companion.meta
import dev.tasty.android.remote.files.FileSource
import dev.tasty.android.remote.files.LinkTarget
import dev.tasty.android.remote.files.RemoteFiles
import dev.tasty.android.remote.files.SftpSessionState
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.git.UnavailableReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.SftpEntryRecord
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord
import uniffi.tasty_net.SftpMetadataRecord
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * The rules of Explorer, with a fake line in place of the connections and files held in the test.
 * States hold library failures, whose `toString` needs the native library, so they are never
 * printed: a test compares their fields.
 */
class ExplorerModelTest {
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
        override val status = MutableStateFlow<AttemptStatus>(AttemptStatus.Waiting(null))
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

        /** The result each open gets at once, or null to leave it to the test. */
        @Volatile var answer: OpenResult<FilesSession>? = null

        override fun start(owner: SshOwner): FilesAttempt =
            Open().also { open ->
                answer?.let(open.result::complete)
                opens += open
            }

        override fun release(owner: SshOwner) {
            released += owner
        }

        override fun foreground() = foreground
    }

    /** [inner] with calls that wait at a gate of their path until the test opens it. */
    private class Gated(
        private val inner: FakeSource,
    ) : FileSource by inner {
        val gates = ConcurrentHashMap<String, CountDownLatch>()
        val lists = AtomicInteger()

        /** Run once a list of its path has its answer, before the answer is given back. */
        val answered = ConcurrentHashMap<String, () -> Unit>()

        private fun pass(path: String) {
            gates[path]?.await(5, TimeUnit.SECONDS)
        }

        override fun list(path: String): SftpResult<List<SftpEntryRecord>> {
            lists.incrementAndGet()
            pass(path)
            val listed = synchronized(inner) { inner.list(path) }
            answered.remove(path)?.invoke()
            return listed
        }

        override fun stat(path: String): SftpResult<SftpMetadataRecord> {
            pass(path)
            return synchronized(inner) { inner.stat(path) }
        }
    }

    /** Runs what is sent to it only when the test says, on the test's thread. */
    private class Manual : CoroutineDispatcher() {
        private val tasks = LinkedBlockingQueue<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks += block
        }

        fun runAll() {
            while (true) (tasks.poll() ?: return).run()
        }
    }

    private val line = Line()
    private val source =
        FakeSource().apply {
            folders["/home/dev"] =
                listOf(
                    entry("src", SftpFileKindRecord.DIR),
                    entry("photo.png", size = 2048u),
                    entry("notes.txt"),
                )
            folders["/home/dev/src"] = listOf(entry("main.rs"))
        }
    private var model = ExplorerModel(line)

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

    private val state get() = model.state.value

    private fun names(): List<String> = (state.body as ExplorerBody.Listing).entries.map { it.entry.name }

    private fun listed(): Boolean = (state.body as? ExplorerBody.Listing)?.rereading == false

    private fun shown(name: String): ShownEntry =
        (state.body as ExplorerBody.Listing).entries.first { it.entry.name == name }

    /** Starts Explorer and opens its session on [source]; gives back the session. */
    private fun opened(): Session {
        model.start()
        val session = Session(source)
        nextOpen().result.complete(OpenResult.Opened(session))
        waitFor { listed() }
        return session
    }

    @Test
    fun theHomeFolderShowsFirst() {
        opened()
        assertEquals(listOf("/home/dev"), state.history)
        assertEquals(listOf("src", "notes.txt", "photo.png"), names())
        assertEquals(1, state.opens)
        assertTrue(state.connected)
        assertTrue(state.canGoUp)
    }

    @Test
    fun backGoesToTheFolderShownBeforeAndFromTheFirstClosesExplorer() {
        opened()
        model.tap(shown("src"))
        waitFor { state.folder == "/home/dev/src" && listed() }
        assertEquals(listOf("main.rs"), names())
        model.back()
        waitFor { state.folder == "/home/dev" && listed() }
        assertEquals(listOf("/home/dev"), state.history)
        assertFalse(model.closed.value)
        model.back()
        assertTrue(model.closed.value)
    }

    @Test
    fun upIsOneMoreStepForBack() {
        source.folders["/home"] = listOf(entry("dev", SftpFileKindRecord.DIR))
        opened()
        model.up()
        waitFor { state.folder == "/home" && listed() }
        assertEquals(listOf("/home/dev", "/home"), state.history)
        model.back()
        waitFor { state.folder == "/home/dev" && listed() }
    }

    @Test
    fun aKeptHistoryReadsItsLastFolderWithoutTheHomeFolder() {
        model = ExplorerModel(line, history = listOf("/home/dev", "/home/dev/src"))
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { listed() }
        assertEquals(listOf("main.rs"), names())
        assertEquals(listOf("list /home/dev/src"), source.calls)
    }

    @Test
    fun aCancelWhileOpeningClosesExplorerWithNoFailure() {
        model.start()
        val open = nextOpen()
        val ahead = AttemptInfo(3, {}, "p2")
        open.status.value = AttemptStatus.Waiting(ahead)
        waitFor { state.body == ExplorerBody.Opening(queued = true, ahead = ahead) }
        model.cancelAhead(ahead)
        model.cancel()
        assertEquals(listOf("ahead 3", "self"), open.cancelled)
        open.result.complete(OpenResult.Stopped(StopReason.UserCancel))
        waitFor { model.closed.value }
        assertTrue(state.body is ExplorerBody.Opening)
    }

    @Test
    fun aCancelledOpenFailureAlsoClosesExplorer() {
        model.start()
        nextOpen().result.complete(OpenResult.Failed(OpenFailure.Ssh(SshCause.Cancelled)))
        waitFor { model.closed.value }
    }

    @Test
    fun backWhileOpeningCancelsAndCloses() {
        model.start()
        val open = nextOpen()
        // The open is Explorer's once its status is watched.
        waitFor { open.status.subscriptionCount.value > 0 }
        model.back()
        assertEquals(listOf("self"), open.cancelled)
        assertTrue(model.closed.value)
    }

    @Test
    fun aFailedOpenShowsInPlaceOfTheListing() {
        model.start()
        val refused = OpenFailure.Sftp(SftpFailure.SubsystemUnavailable())
        nextOpen().result.complete(OpenResult.Failed(refused))
        waitFor { state.body is ExplorerBody.Failed }
        assertEquals(ExplorerFault.Open(refused), (state.body as ExplorerBody.Failed).fault)
        assertFalse(model.closed.value)
    }

    @Test
    fun aLostSessionIsDroppedAndReconnectReadsTheFolderTheTitleShows() {
        val first = opened()
        source.failures["/home/dev/src"] = SftpFailure.SessionLost()
        model.tap(shown("src"))
        waitFor { state.body is ExplorerBody.Failed }
        val fault = (state.body as ExplorerBody.Failed).fault as ExplorerFault.Folder
        assertEquals(SftpSessionState.Lost, fault.session)
        assertEquals(1, first.closes.get())
        assertFalse(state.connected)
        assertEquals("/home/dev/src", state.folder)

        source.failures.clear()
        model.reconnect()
        val second = Session(source)
        nextOpen().result.complete(OpenResult.Opened(second))
        waitFor { listed() }
        assertEquals(listOf("main.rs"), names())
        assertEquals(2, state.opens)
    }

    @Test
    fun aFolderThatCannotBeReadKeepsTheSessionForTryAgain() {
        val session = opened()
        source.failures["/home/dev/src"] = SftpFailure.PermissionDenied()
        model.tap(shown("src"))
        waitFor { state.body is ExplorerBody.Failed }
        assertEquals(0, session.closes.get())
        assertTrue(state.connected)
        source.failures.clear()
        model.tryAgain()
        waitFor { listed() }
        assertEquals(listOf("main.rs"), names())
        assertTrue(line.opens.isEmpty())
    }

    @Test
    fun reloadReadsAgainUnderTheListing() {
        opened()
        source.folders["/home/dev"] = listOf(entry("new.txt"))
        model.reload()
        waitFor { listed() && names() == listOf("new.txt") }
    }

    @Test
    fun aSessionClosedInTheBackgroundOpensAgainOnceOnReturn() {
        opened()
        model.onNotice(SshNotice.Closed(CloseReason.Background))
        waitFor { state.body == ExplorerBody.Failed(ExplorerFault.Background) }
        model.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { listed() }
        model.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        assertNull(line.opens.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun anOpenStoppedInTheBackgroundOpensAgainWhenTheAppIsAlreadyBack() {
        model.start()
        line.foreground = true
        nextOpen().result.complete(OpenResult.Stopped(StopReason.Background))
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { listed() }
    }

    @Test
    fun aMissingNetworkIsABandUntilTheConnectionClosesThenReconnectWaitsForOne() {
        opened()
        model.onNotice(SshNotice.NetworkMissing)
        waitFor { state.noNetwork }
        model.onNotice(SshNotice.Closed(CloseReason.NetworkLost))
        waitFor { state.body == ExplorerBody.Failed(ExplorerFault.NoNetwork(back = false)) }
        assertFalse(state.noNetwork)
        model.onNotice(SshNotice.CanReopen(ReopenReason.NetworkReturned))
        waitFor { state.body == ExplorerBody.Failed(ExplorerFault.NoNetwork(back = true)) }
    }

    @Test
    fun linksAreReadAfterTheListing() {
        source.folders["/home/dev"] =
            listOf(
                entry("to-src", SftpFileKindRecord.SYMLINK, linkTarget = "src"),
                entry("gone", SftpFileKindRecord.SYMLINK, linkTarget = "nowhere"),
            )
        source.metadata["/home/dev/to-src"] = meta(SftpFileKindRecord.DIR)
        source.folders["/home/dev/to-src"] = emptyList()
        source.failures["/home/dev/gone"] = SftpFailure.NotFound()
        opened()
        waitFor { shown("to-src").link != null && shown("gone").link != null }
        assertTrue(shown("to-src").link is LinkTarget.Folder)
        assertTrue(shown("to-src").isFolder)
        assertTrue(shown("gone").link is LinkTarget.Broken)
        assertTrue(shown("gone").closed)
        model.tap(shown("gone"))
        assertEquals(listOf("/home/dev"), state.history)
        model.tap(shown("to-src"))
        assertEquals("/home/dev/to-src", state.folder)
    }

    @Test
    fun aNameThatWasNotUtf8OpensNothing() {
        source.folders["/home/dev"] = listOf(entry("bad\uFFFDname", SftpFileKindRecord.DIR))
        opened()
        val bad = shown("bad\uFFFDname")
        assertTrue(bad.closed)
        model.tap(bad)
        assertEquals(listOf("/home/dev"), state.history)
    }

    @Test
    fun aFileWithNoViewerShowsABand() {
        opened()
        model.tap(shown("notes.txt"))
        assertEquals(ExplorerBand.Unsupported("notes.txt"), state.band)
        model.closeBand()
        assertNull(state.band)
    }

    @Test
    fun anImageOpensByItsSize() {
        val mib = 1024uL * 1024uL
        source.folders["/home/dev"] =
            listOf(entry("small.png"), entry("big.png"), entry("huge.png"), entry("unknown.png", size = null))
        source.metadata["/home/dev/small.png"] = meta(SftpFileKindRecord.FILE, 2048u)
        source.metadata["/home/dev/big.png"] = meta(SftpFileKindRecord.FILE, 20u * mib)
        source.metadata["/home/dev/huge.png"] = meta(SftpFileKindRecord.FILE, 60u * mib)
        source.metadata["/home/dev/unknown.png"] = meta(SftpFileKindRecord.FILE)
        opened()

        model.tap(shown("small.png"))
        waitFor { state.viewer != null }
        assertEquals(ViewerFile("/home/dev/small.png", "small.png", 2048u), state.viewer)
        model.back()
        assertNull(state.viewer)
        assertEquals(listOf("/home/dev"), state.history)

        model.tap(shown("unknown.png"))
        waitFor { state.viewer != null }
        assertEquals(ViewerFile("/home/dev/unknown.png", "unknown.png", null), state.viewer)
        model.closeViewer()

        model.tap(shown("huge.png"))
        waitFor { state.band != null }
        assertEquals(ExplorerBand.TooLarge("huge.png", 60u * mib, SizeLimit.IMAGE), state.band)

        model.tap(shown("big.png"))
        waitFor { state.ask != null }
        val file = ViewerFile("/home/dev/big.png", "big.png", 20u * mib)
        assertEquals(SizeAsk(file, 20u * mib, SizeLimit.IMAGE), state.ask?.copy(pick = 0L))
        model.answer(open = false)
        assertNull(state.ask)
        assertNull(state.viewer)
        model.tap(shown("big.png"))
        waitFor { state.ask != null }
        model.answer(open = true)
        assertEquals(file, state.viewer)
    }

    @Test
    fun aDocumentOpensByTheLimitOfADocument() {
        val mib = 1024uL * 1024uL
        source.folders["/home/dev"] = listOf(entry("README.md"), entry("big.html"), entry("huge.svg"))
        source.metadata["/home/dev/README.md"] = meta(SftpFileKindRecord.FILE, 2048u)
        source.metadata["/home/dev/big.html"] = meta(SftpFileKindRecord.FILE, 2u * mib)
        source.metadata["/home/dev/huge.svg"] = meta(SftpFileKindRecord.FILE, 9u * mib)
        opened()
        assertTrue(shown("README.md").opensViewer)

        model.tap(shown("README.md"))
        waitFor { state.viewer != null }
        assertEquals(ViewerFile("/home/dev/README.md", "README.md", 2048u), state.viewer)
        model.back()
        assertNull(state.viewer)

        // 9 MiB is over a document's 8 MiB, which an image's 50 MiB would let open.
        model.tap(shown("huge.svg"))
        waitFor { state.band != null }
        assertEquals(ExplorerBand.TooLarge("huge.svg", 9u * mib, SizeLimit.DOCUMENT), state.band)

        model.tap(shown("big.html"))
        waitFor { state.ask != null }
        val file = ViewerFile("/home/dev/big.html", "big.html", 2u * mib)
        assertEquals(SizeAsk(file, 2u * mib, SizeLimit.DOCUMENT), state.ask?.copy(pick = 0L))
    }

    @Test
    fun theViewerOfAFileStartsOnTopAndBackEndsIt() {
        class Recorded : FileViewer {
            val calls = CopyOnWriteArrayList<String>()

            override fun start() {
                calls += "start"
            }

            override fun end() {
                calls += "end"
            }
        }
        val made = CopyOnWriteArrayList<Recorded>()
        source.metadata["/home/dev/photo.png"] = meta(SftpFileKindRecord.FILE, 2048u)
        model = ExplorerModel(line, viewers = { Recorded().also { made += it } })
        opened()
        model.tap(shown("photo.png"))
        waitFor { model.stack.value.isNotEmpty() }
        val viewer = made.single()
        assertEquals(listOf<FileViewer>(viewer), model.stack.value)
        assertEquals(listOf("start"), viewer.calls)

        model.back()
        waitFor { "end" in viewer.calls }
        assertTrue(model.stack.value.isEmpty())
        assertNull(state.viewer)
        assertEquals(listOf("/home/dev"), state.history)
    }

    @Test
    fun aSessionLostWhileLookingAtAFileShowsInPlaceOfTheListing() {
        val session = opened()
        source.failures["/home/dev/photo.png"] = SftpFailure.SessionLost()
        model.tap(shown("photo.png"))
        waitFor { state.body is ExplorerBody.Failed }
        assertEquals(1, session.closes.get())
        assertNull(state.band)
    }

    @Test
    fun aFileThatCannotBeLookedAtShowsABandOverTheListing() {
        val denied = SftpFailure.PermissionDenied()
        source.failures["/home/dev/photo.png"] = denied
        opened()
        model.tap(shown("photo.png"))
        waitFor { state.band != null }
        assertSame(denied, (state.band as ExplorerBand.FileFailed).failure)
        assertTrue(state.body is ExplorerBody.Listing)
    }

    @Test
    fun linksAreEachReadInTheirOwnRowAndShownInBatches() {
        val links =
            (0 until 70).map { entry("link-%02d".format(it), SftpFileKindRecord.SYMLINK, linkTarget = "src") } +
                List(2) { entry("same\uFFFD", SftpFileKindRecord.SYMLINK, linkTarget = "src") }
        source.folders["/home/dev"] = links
        for (link in links) source.metadata["/home/dev/${link.name}"] = meta(SftpFileKindRecord.DIR)
        opened()
        waitFor { (state.body as ExplorerBody.Listing).entries.all { it.link != null } }
        val rows = (state.body as ExplorerBody.Listing).entries
        assertEquals(72, rows.size)
        assertEquals(List(70) { "link-%02d".format(it) } + List(2) { "same\uFFFD" }, rows.map { it.entry.name })
        assertTrue(rows.all { it.link is LinkTarget.Folder })
        assertEquals(72, source.calls.count { it.startsWith("stat ") })
    }

    @Test
    fun aSessionLostWhileReadingLinksShowsInPlaceOfTheListing() {
        source.folders["/home/dev"] =
            listOf(
                entry("first", SftpFileKindRecord.SYMLINK, linkTarget = "src"),
                entry("second", SftpFileKindRecord.SYMLINK, linkTarget = "src"),
            )
        source.failures["/home/dev/first"] = SftpFailure.SessionLost()
        source.metadata["/home/dev/second"] = meta(SftpFileKindRecord.DIR)
        model.start()
        val session = Session(source)
        nextOpen().result.complete(OpenResult.Opened(session))
        waitFor { state.body is ExplorerBody.Failed }
        val fault = (state.body as ExplorerBody.Failed).fault as ExplorerFault.Folder
        assertEquals(SftpSessionState.Lost, fault.session)
        assertTrue(fault.failure is SftpFailure.SessionLost)
        assertEquals(1, session.closes.get())
        assertFalse("stat /home/dev/second" in source.calls)
    }

    @Test
    fun tryAgainOnTheBandOfAFileLooksAtThatFileAgain() {
        source.metadata["/home/dev/photo.png"] = meta(SftpFileKindRecord.FILE, 2048u)
        source.failures["/home/dev/photo.png"] = SftpFailure.Timeout()
        opened()
        model.tap(shown("photo.png"))
        waitFor { state.band != null }
        assertEquals("/home/dev/photo.png", (state.band as ExplorerBand.FileFailed).entry.path)
        source.failures.clear()
        model.tryAgainFile()
        waitFor { state.viewer != null }
        assertEquals(ViewerFile("/home/dev/photo.png", "photo.png", 2048u), state.viewer)
        assertNull(state.band)
        assertEquals(listOf("list /home/dev"), source.calls.filter { it.startsWith("list ") })
    }

    @Test
    fun onlyTheLastFileTappedOpens() {
        val mib = 1024uL * 1024uL
        source.folders["/home/dev"] = listOf(entry("big.png"), entry("small.png"))
        source.metadata["/home/dev/big.png"] = meta(SftpFileKindRecord.FILE, 20u * mib)
        source.metadata["/home/dev/small.png"] = meta(SftpFileKindRecord.FILE, 2048u)
        val gated = Gated(source)
        val gate = CountDownLatch(1)
        gated.gates["/home/dev/big.png"] = gate
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(gated)))
        waitFor { listed() }
        model.tap(shown("big.png"))
        model.tap(shown("small.png"))
        waitFor { state.viewer != null }
        gate.countDown()
        waitFor { "stat /home/dev/big.png" in synchronized(source) { source.calls.toList() } }
        Thread.sleep(200)
        assertEquals(ViewerFile("/home/dev/small.png", "small.png", 2048u), state.viewer)
        assertNull(state.ask)
    }

    @Test
    fun aTapAfterAnAnswerCameDropsTheQuestionAndBandOfTheTapBefore() {
        val mib = 1024uL * 1024uL
        source.folders["/home/dev"] = listOf(entry("big.png"), entry("small.png"), entry("slow.png"))
        source.metadata["/home/dev/big.png"] = meta(SftpFileKindRecord.FILE, 20u * mib)
        source.metadata["/home/dev/small.png"] = meta(SftpFileKindRecord.FILE, 2048u)
        source.failures["/home/dev/slow.png"] = SftpFailure.Timeout()
        val gated = Gated(source)
        val gate = CountDownLatch(1)
        gated.gates["/home/dev/small.png"] = gate
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(gated)))
        waitFor { listed() }

        // The size of A came and asks; then B is tapped while its size is still on the way.
        model.tap(shown("big.png"))
        waitFor { state.ask != null }
        model.tap(shown("small.png"))
        assertNull(state.ask)
        model.answer(open = true)
        assertNull(state.viewer)
        gate.countDown()
        waitFor { state.viewer != null }
        assertEquals(ViewerFile("/home/dev/small.png", "small.png", 2048u), state.viewer)
        model.closeViewer()

        // The same for the failure band of A.
        val again = CountDownLatch(1)
        gated.gates["/home/dev/small.png"] = again
        model.tap(shown("slow.png"))
        waitFor { state.band != null }
        model.tap(shown("small.png"))
        assertNull(state.band)
        again.countDown()
        waitFor { state.viewer != null }
        assertNull(state.band)
    }

    @Test
    fun aListingThatComesAfterTheFolderChangedIsNotShown() {
        val gated = Gated(source)
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(gated)))
        waitFor { listed() }
        val inner = CountDownLatch(1)
        val home = CountDownLatch(1)
        gated.gates["/home/dev/src"] = inner
        model.enter("/home/dev/src")
        waitFor { gated.lists.get() == 2 }
        // Back to the first folder while the inner one is still being read.
        gated.gates["/home/dev"] = home
        model.back()
        inner.countDown()
        waitFor { gated.lists.get() == 3 }
        assertEquals("/home/dev", state.folder)
        assertEquals(ExplorerBody.Reading, state.body)
        home.countDown()
        waitFor { listed() }
        assertEquals("/home/dev", state.folder)
        assertEquals(listOf("src", "notes.txt", "photo.png"), names())
    }

    @Test
    fun aSessionClosedOnceItsListingCameKeepsReconnect() {
        val gated = Gated(source)
        model.start()
        val session = Session(gated)
        nextOpen().result.complete(OpenResult.Opened(session))
        waitFor { listed() }
        val done = CountDownLatch(1)
        // The listing came; the network changes before Explorer shows it.
        gated.answered["/home/dev"] = {
            model.onNotice(SshNotice.Closed(CloseReason.NetworkChanged))
            done.countDown()
        }
        model.reload()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals(ExplorerBody.Failed(ExplorerFault.NetworkChanged), state.body)
        assertFalse(state.connected)
    }

    @Test
    fun aFolderFailureOnAClosedSessionKeepsReconnect() {
        val gated = Gated(source)
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(gated)))
        waitFor { listed() }
        source.failures["/home/dev/src"] = SftpFailure.Timeout()
        val done = CountDownLatch(1)
        gated.answered["/home/dev/src"] = {
            model.onNotice(SshNotice.Closed(CloseReason.NetworkChanged))
            done.countDown()
        }
        model.enter("/home/dev/src")
        assertTrue(done.await(5, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals(ExplorerBody.Failed(ExplorerFault.NetworkChanged), state.body)
    }

    @Test
    fun aTapOnAFileWithNoViewerDropsTheLookBeforeIt() {
        source.folders["/home/dev"] = listOf(entry("small.png"), entry("notes.txt"))
        source.metadata["/home/dev/small.png"] = meta(SftpFileKindRecord.FILE, 2048u)
        val gated = Gated(source)
        val gate = CountDownLatch(1)
        gated.gates["/home/dev/small.png"] = gate
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(gated)))
        waitFor { listed() }
        model.tap(shown("small.png"))
        model.tap(shown("notes.txt"))
        assertEquals(ExplorerBand.Unsupported("notes.txt"), state.band)
        gate.countDown()
        waitFor { "stat /home/dev/small.png" in synchronized(source) { source.calls.toList() } }
        Thread.sleep(200)
        assertNull(state.viewer)
        assertEquals(ExplorerBand.Unsupported("notes.txt"), state.band)
    }

    @Test
    fun aTapDropsTheTooLargeBandOfTheTapBefore() {
        val mib = 1024uL * 1024uL
        source.folders["/home/dev"] = listOf(entry("huge.png"), entry("small.png"))
        source.metadata["/home/dev/huge.png"] = meta(SftpFileKindRecord.FILE, 60u * mib)
        source.metadata["/home/dev/small.png"] = meta(SftpFileKindRecord.FILE, 2048u)
        val gated = Gated(source)
        val gate = CountDownLatch(1)
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(gated)))
        waitFor { listed() }
        model.tap(shown("huge.png"))
        waitFor { state.band != null }
        assertTrue(state.band is ExplorerBand.TooLarge)
        gated.gates["/home/dev/small.png"] = gate
        model.tap(shown("small.png"))
        assertNull(state.band)
        gate.countDown()
        waitFor { state.viewer != null }
        assertEquals(ViewerFile("/home/dev/small.png", "small.png", 2048u), state.viewer)
    }

    @Test
    fun reloadWhileTheFolderIsReadAddsNoRead() {
        val gated = Gated(source)
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(gated)))
        waitFor { listed() }
        val gate = CountDownLatch(1)
        gated.gates["/home/dev"] = gate
        model.reload()
        waitFor { gated.lists.get() == 2 }
        model.reload()
        model.reload()
        gate.countDown()
        waitFor { listed() }
        Thread.sleep(200)
        assertEquals(2, gated.lists.get())

        // A newer folder drops the older read that waits for its turn.
        val again = CountDownLatch(1)
        gated.gates["/home/dev"] = again
        model.reload()
        waitFor { gated.lists.get() == 3 }
        model.enter("/home/dev/src")
        model.back()
        model.enter("/home/dev/src")
        again.countDown()
        waitFor { state.folder == "/home/dev/src" && listed() }
        Thread.sleep(200)
        assertEquals(4, gated.lists.get())
        assertEquals(listOf("main.rs"), names())
    }

    @Test
    fun aViewerClosedJustBeforeExplorerEndsIsEndedToo() {
        val manual = Manual()
        val made = CopyOnWriteArrayList<ImageViewerModel>()
        source.metadata["/home/dev/photo.png"] = meta(SftpFileKindRecord.FILE, 2048u)
        line.answer = OpenResult.Opened(Session(source))
        model =
            ExplorerModel(
                line,
                viewers = { file ->
                    ImageViewerModel(file, line, scope = CoroutineScope(SupervisorJob() + Manual())).also { made += it }
                },
                scope = CoroutineScope(SupervisorJob() + manual),
            )
        model.start()
        manual.runAll()
        assertTrue(listed())
        model.tap(shown("photo.png"))
        manual.runAll()
        val viewer = made.single()
        // Its end waits its turn on Explorer's thread, which Explorer's end stops.
        model.closeViewer()
        model.end()
        assertTrue(viewer in line.released)
        assertTrue(model in line.released)
    }

    @Test
    fun endReleasesTheOwnerAndAResultAfterItIsClosed() {
        model.start()
        val open = nextOpen()
        model.end()
        assertEquals(listOf<SshOwner>(model), line.released.toList())
        val late = Session(source)
        open.result.complete(OpenResult.Opened(late))
        waitFor { late.closes.get() == 1 }
    }

    /** A check whose answers the test gives, one per check, in order. */
    private class Check : FolderGitCheck {
        val answers = LinkedBlockingQueue<CompletableFuture<FolderGit>>()
        val checks = AtomicInteger()
        val releases = AtomicInteger()

        override fun check(): FolderGit {
            checks.incrementAndGet()
            val answer = CompletableFuture<FolderGit>()
            answers += answer
            return answer.get(5, TimeUnit.SECONDS)
        }

        override fun release() {
            releases.incrementAndGet()
        }

        fun next(): CompletableFuture<FolderGit> = checkNotNull(answers.poll(5, TimeUnit.SECONDS)) { "no check" }
    }

    @Test
    fun theWayToGitIsNotCheckedUntilTheCheckAnswersAfterTheSessionOpens() {
        val check = Check()
        model = ExplorerModel(line, git = check)
        assertEquals(FolderGit.NotChecked, state.git)
        model.start()
        // Nothing is checked before a session is there.
        assertEquals(0, check.checks.get())
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        val answer = check.next()
        waitFor { listed() }
        assertEquals(FolderGit.NotChecked, state.git)
        answer.complete(FolderGit.Off(UnavailableReason.SftpTargetDiffers))
        waitFor { state.git != FolderGit.NotChecked }
        assertEquals(FolderGit.Off(UnavailableReason.SftpTargetDiffers), state.git)
        // A folder entered keeps the answer: it holds for the host, not for a folder.
        model.tap(shown("src"))
        waitFor { state.folder == "/home/dev/src" && listed() }
        assertEquals(FolderGit.Off(UnavailableReason.SftpTargetDiffers), state.git)
        assertEquals(1, check.checks.get())
    }

    @Test
    fun aNewSessionChecksAgainAndOnlyTheLastAnswerCounts() {
        val check = Check()
        model = ExplorerModel(line, git = check)
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        val first = check.next()
        waitFor { listed() }
        model.reconnect()
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        val second = check.next()
        second.complete(FolderGit.On)
        waitFor { state.git == FolderGit.On }
        // The first check's answer comes late: dropped.
        first.complete(FolderGit.NotChecked)
        Thread.sleep(50)
        assertEquals(FolderGit.On, state.git)
    }

    @Test
    fun endReleasesTheCheckAndDropsItsAnswer() {
        val check = Check()
        model = ExplorerModel(line, git = check)
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        val answer = check.next()
        waitFor { listed() }
        model.end()
        assertEquals(1, check.releases.get())
        answer.complete(FolderGit.On)
        Thread.sleep(50)
        assertEquals(FolderGit.NotChecked, state.git)
    }
}
