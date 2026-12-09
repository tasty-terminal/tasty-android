package dev.tasty.android.ui.remote

import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.ReopenReason
import dev.tasty.android.net.SshNotice
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.StopReason
import dev.tasty.android.remote.files.DecodeTarget
import dev.tasty.android.remote.files.FakeSource
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.ImageResult
import dev.tasty.android.remote.files.RemoteFiles
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.ViewerFailure
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The rules of the image viewer, with a fake line and a decoder that gives no pixels: a bitmap
 * cannot be made off a device, so what a decoded image shows is tested there.
 */
class ImageViewerModelTest {
    private class Session(
        source: FakeSource,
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
    private val source = FakeSource().apply { files["/w/a.png"] = ByteArray(3000) { it.toByte() } }
    private val decoded = CopyOnWriteArrayList<Pair<ByteArray, DecodeTarget>>()
    private val failure = ViewerFailure.DecodeFailed(FileFormat.Png)
    private val decoding =
        ImageDecoding { bytes, _, target ->
            decoded += bytes to target
            ImageResult.Failed(failure)
        }
    private var model = viewer(ViewerFile("/w/a.png", "a.png", 3000u))

    private fun viewer(file: ViewerFile) = ImageViewerModel(file, line, decoding, textureSide = { 4096 })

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

    private fun fault(): ImageFault? = (body as? ImageBody.Failed)?.fault

    @Test
    fun theFileIsReceivedTheSessionClosedThenTheBytesDecoded() {
        model.start()
        assertEquals(ImageBody.Receiving(0, 3000u), body)
        val session = Session(source)
        nextOpen().result.complete(OpenResult.Opened(session))
        waitFor { fault() != null }
        assertEquals(1, session.closes.get())
        val (bytes, target) = decoded.single()
        assertArrayEquals(source.files["/w/a.png"], bytes)
        assertEquals(DecodeTarget.DRAWABLE, target)
        assertEquals(ImageFault.File(failure), fault())
    }

    @Test
    fun aFileThatGrewOverTheLimitIsNotDecoded() {
        // The file is larger than the size the listing gave by the time it is read.
        source.files["/w/a.png"] = ByteArray((SizeLimit.IMAGE.hard + 1).toInt())
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { fault() != null }
        val failed = (fault() as ImageFault.File).failure
        assertTrue(failed.toString(), failed is ViewerFailure.GrewTooLarge)
        assertTrue(decoded.isEmpty())
    }

    @Test
    fun aNameWithNoImageViewerIsUnsupported() {
        source.files["/w/notes.md"] = ByteArray(10)
        model = viewer(ViewerFile("/w/notes.md", "notes.md", 10u))
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { fault() != null }
        assertEquals(ImageFault.File(ViewerFailure.Unsupported(FileFormat.Markdown)), fault())
    }

    @Test
    fun aCancelWhileOpeningClosesTheViewer() {
        model.start()
        val open = nextOpen()
        waitFor { open.status.subscriptionCount.value > 0 }
        model.cancel()
        assertEquals(listOf("self"), open.cancelled)
        assertTrue(model.closed.value)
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
        assertTrue(decoded.isEmpty())
        assertNull(fault())
    }

    @Test
    fun aWaitBehindAnotherScreenShowsTheAttemptAhead() {
        model.start()
        val open = nextOpen()
        val ahead = AttemptInfo(5, {}, "p2")
        open.status.value = AttemptStatus.Waiting(ahead)
        waitFor { body == ImageBody.Queued(ahead) }
        model.cancelAhead(ahead)
        assertEquals(listOf("ahead 5"), open.cancelled)
        open.status.value = AttemptStatus.Running
        waitFor { body == ImageBody.Receiving(0, 3000u) }
    }

    @Test
    fun anOpenStoppedInTheBackgroundReceivesAgainOnReturn() {
        model.start()
        nextOpen().result.complete(OpenResult.Stopped(StopReason.Background))
        waitFor { fault() == ImageFault.Background }
        model.onNotice(SshNotice.CanReopen(ReopenReason.Foreground))
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { decoded.size == 1 }
        assertFalse(model.closed.value)
    }

    @Test
    fun aClosedNoticeAfterTheBytesCameChangesNothing() {
        model.start()
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { fault() != null }
        model.onNotice(SshNotice.Closed(CloseReason.NetworkLost))
        assertEquals(ImageFault.File(failure), fault())
    }

    @Test
    fun retryReceivesAgainOnANewSession() {
        model.start()
        nextOpen().result.complete(OpenResult.Stopped(StopReason.NetworkChanged))
        waitFor { fault() == ImageFault.NetworkChanged }
        model.retry()
        nextOpen().result.complete(OpenResult.Opened(Session(source)))
        waitFor { decoded.size == 1 }
    }

    @Test
    fun endReleasesTheOwner() {
        model.start()
        nextOpen()
        model.end()
        assertEquals(listOf<SshOwner>(model), line.released.toList())
    }
}
