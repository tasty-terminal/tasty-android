package dev.tasty.android.remote.viewer

import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.SftpResult
import dev.tasty.android.remote.files.FileReader
import dev.tasty.android.remote.files.FileSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.SftpEntryRecord
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpMetadataRecord
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DocResourcesTest {
    /**
     * A session over files held in the test: [real] maps a path to its real path (a path not in it
     * is its own), [files] holds the bytes by real path, and a path in [failures] fails its
     * `canonicalize` and its read. A read gives at most [PIECE] bytes a call. Every call is
     * recorded, and the bytes the reads gave are counted in [received].
     */
    private class Source : FileSource {
        val real = HashMap<String, String>()
        val files = HashMap<String, ByteArray>()
        val failures = HashMap<String, SftpFailure>()
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var closed: CloseReason? = null

        val received = AtomicLong()

        /** Runs as each file is opened, on the reading thread. */
        var duringRead: () -> Unit = {}

        /** Runs inside each `canonicalize`, on the calling thread. */
        var duringCanonicalize: (String) -> Unit = {}

        private fun <T> answer(
            call: String,
            path: String,
            value: () -> T,
        ): SftpResult<T> {
            calls += "$call $path"
            closed?.let { return SftpResult.Closed(it) }
            failures[path]?.let { return SftpResult.Failed(it) }
            return SftpResult.Ok(value())
        }

        override fun canonicalize(path: String) =
            answer("canonicalize", path) {
                duringCanonicalize(path)
                real[path] ?: path
            }

        override fun readAll(
            path: String,
            limit: ULong,
        ): SftpResult<ByteArray> = throw AssertionError("readAll")

        override fun openRead(path: String): SftpResult<FileReader> =
            answer("openRead", path) {
                duringRead()
                val bytes = files[path] ?: throw AssertionError("no file $path")
                object : FileReader {
                    var at = 0

                    override fun read(maxLen: ULong): SftpResult<ByteArray> {
                        assertTrue(maxLen > 0u)
                        closed?.let { return SftpResult.Closed(it) }
                        val piece =
                            bytes.copyOfRange(
                                at,
                                minOf(bytes.size.toLong(), at + minOf(maxLen.toLong(), PIECE)).toInt(),
                            )
                        at += piece.size
                        received.addAndGet(piece.size.toLong())
                        return SftpResult.Ok(piece)
                    }

                    override fun readAt(
                        offset: ULong,
                        len: ULong,
                    ): SftpResult<ByteArray> = throw AssertionError("readAt")

                    override fun close() {}
                }
            }

        override fun list(path: String): SftpResult<List<SftpEntryRecord>> = throw AssertionError("list")

        override fun stat(path: String): SftpResult<SftpMetadataRecord> = throw AssertionError("stat")

        override fun lstat(path: String): SftpResult<SftpMetadataRecord> = throw AssertionError("lstat")

        override fun readLink(path: String): SftpResult<String> = throw AssertionError("readLink")
    }

    private class Heard : DocResourceListener {
        val kinds: MutableList<BlockedKind> = Collections.synchronizedList(mutableListOf())
        val emptied = AtomicInteger()

        override fun blocked(kind: BlockedKind) {
            kinds += kind
        }

        override fun emptied() {
            emptied.incrementAndGet()
        }
    }

    private val source = Source()
    private val heard = Heard()

    private fun resources(
        kind: DocKind = DocKind.Html,
        limit: DocLoadLimit = DocLoadLimit.DOCUMENT,
        toPng: (ByteArray) -> ByteArray? = { null },
    ) = DocResources(source, kind, DOC, WORDS, heard, limit, toPng)

    private fun resource(
        path: String,
        type: ResourceType = PNG,
    ) = DocResource(1, DOC, path, type)

    private fun DocReply.bytes(): ByteArray = (this as DocReply.Body).stream.readBytes()

    private fun DocReply.mime(): String? = (this as DocReply.Body).mime

    @Test
    fun aFileInTheFolderIsReadAtItsRealPath() {
        source.files["$FOLDER/shots/a.png"] = byteArrayOf(1, 2, 3)
        source.files["$FOLDER/b.png"] = byteArrayOf(4)
        // A link inside the folder that stays inside it is read where it leads.
        source.real["$FOLDER/latest.png"] = "$FOLDER/b.png"
        val answers = resources()
        assertArrayEquals(byteArrayOf(1, 2, 3), answers.answer(resource("$FOLDER/shots/a.png")).bytes())
        val linked = answers.answer(resource("$FOLDER/latest.png"))
        assertArrayEquals(byteArrayOf(4), linked.bytes())
        assertEquals(null, linked.mime())
        // The folder's real path is found out once.
        assertEquals(1, source.calls.count { it == "canonicalize $FOLDER" })
        assertTrue(source.calls.toString(), "openRead $FOLDER/shots/a.png" in source.calls)
        assertTrue(source.calls.toString(), "openRead $FOLDER/b.png" in source.calls)
        assertEquals(emptyList<BlockedKind>(), heard.kinds)
    }

    @Test
    fun aLinkOutOfTheFolderIsNotRead() {
        source.real["$FOLDER/secret.png"] = "/etc/secret.png"
        // A folder link in the folder whose real path only starts with the folder's name.
        source.real["$FOLDER/sib/a.png"] = "/home/dev/docs-other/a.png"
        source.real[FOLDER] = FOLDER
        val answers = resources()
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/secret.png")))
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/sib/a.png")))
        assertEquals(listOf(BlockedKind.Outside, BlockedKind.Outside), heard.kinds)
        assertTrue(source.calls.none { it.startsWith("openRead") })
    }

    @Test
    fun theFolderItselfIsNotAFileInIt() {
        source.real["$FOLDER/here.png"] = FOLDER
        assertSame(DocReply.Failed, resources().answer(resource("$FOLDER/here.png")))
        assertEquals(listOf(BlockedKind.Outside), heard.kinds)
    }

    @Test
    fun aRealPathNotFoundOutIsNotRead() {
        source.failures["$FOLDER/gone.png"] = SftpFailure.NotFound()
        source.failures["$FOLDER/denied.png"] = SftpFailure.PermissionDenied()
        source.real["$FOLDER/odd.png"] = "relative/odd.png"
        val answers = resources()
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/gone.png")))
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/denied.png")))
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/odd.png")))
        assertEquals(listOf(BlockedKind.Read, BlockedKind.Unverified, BlockedKind.Unverified), heard.kinds)
        assertTrue(source.calls.none { it.startsWith("openRead") })
    }

    @Test
    fun aFolderNotFoundOutLeavesEveryResourceUnconfirmed() {
        source.failures[FOLDER] = SftpFailure.Other(4u, "Failure")
        val answers = resources()
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/a.png")))
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/b.png")))
        assertEquals(listOf(BlockedKind.Unverified, BlockedKind.Unverified), heard.kinds)
        // What the folder gave is kept for the document: it is not asked again.
        assertEquals(1, source.calls.count { it == "canonicalize $FOLDER" })
    }

    @Test
    fun theFolderIsFoundOutOnceForResourcesAskedForAtOnce() {
        for (i in 1..6) source.files["$FOLDER/$i.png"] = byteArrayOf(1)
        val answers = resources()
        val asking = CountDownLatch(DocResources.CONCURRENT_READS)
        source.duringCanonicalize = { path ->
            // The folder's is found out while all of them have asked.
            if (path == FOLDER) asking.await(WAIT_S, TimeUnit.SECONDS)
        }
        val pool = Executors.newFixedThreadPool(DocResources.CONCURRENT_READS)
        try {
            val replies =
                (1..6).map { i ->
                    pool.submit<DocReply> {
                        asking.countDown()
                        answers.answer(resource("$FOLDER/$i.png"))
                    }
                }
            for (reply in replies) assertTrue(reply.get(WAIT_S, TimeUnit.SECONDS) is DocReply.Body)
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, source.calls.count { it == "canonicalize $FOLDER" })
    }

    @Test
    fun aFolderLostWithTheConnectionIsFoundOutAgain() {
        source.files["$FOLDER/a.png"] = byteArrayOf(1)
        val answers = resources()
        source.closed = CloseReason.Background
        answers.answer(resource("$FOLDER/a.png"))
        source.closed = null
        assertTrue(answers.answer(resource("$FOLDER/a.png")) is DocReply.Body)
        assertEquals(2, source.calls.count { it == "canonicalize $FOLDER" })
    }

    @Test
    fun aFileNotReadWhileTheConnectionHoldsIsBlockedAsRead() {
        source.failures["$FOLDER/dir.png"] = SftpFailure.Other(4u, "Failure")
        // Its real path is found out; the read fails.
        val found =
            object : FileSource by source {
                override fun canonicalize(path: String): SftpResult<String> = SftpResult.Ok(path)
            }
        val answers = DocResources(found, DocKind.Html, DOC, WORDS, heard)
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/dir.png")))
        assertEquals(listOf(BlockedKind.Read), heard.kinds)
    }

    @Test
    fun anImageLostWithTheConnectionGetsThePlaceholderInHtmlAndSvg() {
        source.files["$FOLDER/a.png"] = byteArrayOf(1)
        for (kind in listOf(DocKind.Html, DocKind.Svg)) {
            val answers = resources(kind)
            answers.answer(resource("$FOLDER/a.png"))
            source.closed = CloseReason.Background
            val image = answers.answer(resource("$FOLDER/a.png"))
            assertEquals(DocPlaceholder.MIME, image.mime())
            assertArrayEquals(DocPlaceholder.lostImage, image.bytes())
            // A style sheet or a font has no place to mark.
            assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/a.css", CSS)))
            source.closed = null
        }
        source.failures["$FOLDER/b.png"] = SftpFailure.SessionLost()
        assertEquals(DocPlaceholder.MIME, resources().answer(resource("$FOLDER/b.png")).mime())
        // The band names none of them.
        assertEquals(emptyList<BlockedKind>(), heard.kinds)
    }

    @Test
    fun anImageOfAMarkdownPageNotGivenIsTheFailedBox() {
        source.real["$FOLDER/out.png"] = "/etc/out.png"
        source.failures["$FOLDER/shots/lost.png"] = SftpFailure.SessionLost()
        source.failures["$FOLDER/f.woff2"] = SftpFailure.NotFound()
        val answers = resources(DocKind.Markdown)
        val blocked = answers.answer(resource("$FOLDER/out.png"))
        assertEquals(DocPlaceholder.MIME, blocked.mime())
        assertArrayEquals(DocPlaceholder.failedImage(WORDS, "out.png"), blocked.bytes())
        val lost = answers.answer(resource("$FOLDER/shots/lost.png"))
        assertArrayEquals(DocPlaceholder.failedImage(WORDS, "shots/lost.png"), lost.bytes())
        // The address the document gives, when the page listed it.
        source.failures["$FOLDER/shots/a b.png"] = SftpFailure.NotFound()
        val named = answers.answer(DocResource(1, DOC, "$FOLDER/shots/a b.png", PNG, "./shots/a%20b.png"))
        assertArrayEquals(DocPlaceholder.failedImage(WORDS, "./shots/a%20b.png"), named.bytes())
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/f.woff2", FONT)))
        assertEquals(listOf(BlockedKind.Outside, BlockedKind.Read, BlockedKind.Read), heard.kinds)
    }

    @Test
    fun theSixtyFifthFileIsLeftEmptyAndEveryOneAfterIt() {
        for (i in 1..70) source.files["$FOLDER/$i.png"] = byteArrayOf(i.toByte())
        val answers = resources()
        for (i in 1..64) assertTrue("$i", answers.answer(resource("$FOLDER/$i.png")) is DocReply.Body)
        assertEquals(0, heard.emptied.get())
        for (i in 65..70) assertSame("$i", DocReply.Failed, answers.answer(resource("$FOLDER/$i.png")))
        assertEquals(1, heard.emptied.get())
        assertEquals(64, source.calls.count { it.startsWith("openRead") })
        assertEquals(emptyList<BlockedKind>(), heard.kinds)
    }

    @Test
    fun theFileThatPassesTheBytesIsLeftEmptyAndEveryOneAfterIt() {
        val limit = DocLoadLimit(files = 64, bytes = 10)
        source.files["$FOLDER/a.png"] = ByteArray(6)
        source.files["$FOLDER/b.png"] = ByteArray(5)
        source.files["$FOLDER/c.png"] = ByteArray(1)
        val answers = resources(DocKind.Markdown, limit)
        assertEquals(6, answers.answer(resource("$FOLDER/a.png")).bytes().size)
        // Four bytes are left: b gets them, has not ended and passes.
        val passed = answers.answer(resource("$FOLDER/b.png"))
        assertEquals(10L, source.received.get())
        assertArrayEquals(DocPlaceholder.failedImage(WORDS, "b.png"), passed.bytes())
        assertEquals(DocPlaceholder.MIME, answers.answer(resource("$FOLDER/c.png")).mime())
        assertEquals(1, heard.emptied.get())
        assertTrue(source.calls.none { it.endsWith("c.png") })
    }

    @Test
    fun readsAtOnceThatPassTheBytesTogetherReceiveNoMoreThanTheLimit() {
        val limit = DocLoadLimit(files = 64, bytes = 10)
        val names = (1..DocResources.CONCURRENT_READS).map { "$it" }
        for (name in names) source.files["$FOLDER/$name.png"] = ByteArray(6)
        val answers = resources(limit = limit)
        // All of them are open with ten bytes left before any reads.
        val allOpen = CountDownLatch(names.size)
        source.duringRead = {
            allOpen.countDown()
            allOpen.await(WAIT_S, TimeUnit.SECONDS)
        }
        val pool = Executors.newFixedThreadPool(names.size)
        try {
            val replies = names.map { name -> pool.submit<DocReply> { answers.answer(resource("$FOLDER/$name.png")) } }
            val given = replies.map { it.get(WAIT_S, TimeUnit.SECONDS) }
            assertTrue(source.received.toString(), source.received.get() <= limit.bytes)
            assertTrue(given.toString(), given.count { it is DocReply.Body } <= 1)
            assertEquals(1, heard.emptied.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun aTiffIsAnsweredAsPng() {
        source.files["$FOLDER/scan.tiff"] = byteArrayOf(9, 9)
        source.files["$FOLDER/bad.tif"] = byteArrayOf(0)
        val decoded = mutableListOf<ByteArray>()
        val answers =
            resources(
                toPng = { bytes ->
                    decoded += bytes
                    if (bytes.size == 2) byteArrayOf(7) else null
                },
            )
        assertArrayEquals(byteArrayOf(7), answers.answer(resource("$FOLDER/scan.tiff", TIFF)).bytes())
        assertArrayEquals(byteArrayOf(9, 9), decoded.single())
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/bad.tif", TIFF)))
        assertEquals(listOf(BlockedKind.Read), heard.kinds)
    }

    @Test
    fun aTiffWhosePngPassesTheBytesIsLeftEmpty() {
        source.files["$FOLDER/scan.tiff"] = byteArrayOf(9, 9)
        source.files["$FOLDER/a.png"] = byteArrayOf(1)
        // The TIFF's two bytes fit; the PNG answered in their place does not.
        val answers = resources(limit = DocLoadLimit(files = 64, bytes = 10), toPng = { ByteArray(11) })
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/scan.tiff", TIFF)))
        assertEquals(1, heard.emptied.get())
        assertSame(DocReply.Failed, answers.answer(resource("$FOLDER/a.png")))
        assertTrue(source.calls.none { it.endsWith("/a.png") })
    }

    @Test
    fun aResourceOfAnotherDocumentIsNotRead() {
        source.files["$FOLDER/a.png"] = byteArrayOf(1)
        val other = DocResource(1, "$FOLDER/OTHER.md", "$FOLDER/a.png", PNG)
        assertSame(DocReply.Failed, resources().answer(other))
        assertEquals(emptyList<String>(), source.calls)
    }

    @Test
    fun theFolderOfADocumentUnderTheHomeFolderIsFoundOutFromIt() {
        source.real["notes"] = "/home/dev/notes"
        source.real["notes/a.png"] = "/home/dev/notes/a.png"
        source.real["."] = "/home/dev"
        source.real["b.png"] = "/home/dev/b.png"
        source.files["/home/dev/notes/a.png"] = byteArrayOf(1)
        source.files["/home/dev/b.png"] = byteArrayOf(2)
        val inNotes = DocResources(source, DocKind.Html, "notes/README.md", WORDS, heard)
        val inNotesReply = inNotes.answer(DocResource(1, "notes/README.md", "notes/a.png", PNG))
        assertArrayEquals(byteArrayOf(1), inNotesReply.bytes())
        val atHome = DocResources(source, DocKind.Html, "README.md", WORDS, heard)
        assertArrayEquals(byteArrayOf(2), atHome.answer(DocResource(1, "README.md", "b.png", PNG)).bytes())
        assertTrue(source.calls.toString(), "canonicalize ." in source.calls)
    }

    @Test
    fun atMostSixAreReadAtOnce() {
        for (i in 1..12) source.files["$FOLDER/$i.png"] = byteArrayOf(1)
        val answers = resources()
        val inside = AtomicInteger()
        val most = AtomicInteger()
        source.duringRead = {
            val now = inside.incrementAndGet()
            most.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            Thread.sleep(READ_MS)
            inside.decrementAndGet()
        }
        val pool = Executors.newFixedThreadPool(12)
        try {
            val replies = (1..12).map { i -> pool.submit<DocReply> { answers.answer(resource("$FOLDER/$i.png")) } }
            for (reply in replies) assertTrue(reply.get(WAIT_S, TimeUnit.SECONDS) is DocReply.Body)
        } finally {
            pool.shutdownNow()
        }
        assertEquals(DocResources.CONCURRENT_READS, most.get())
    }

    private companion object {
        const val FOLDER = "/home/dev/docs"
        const val DOC = "$FOLDER/README.md"
        const val WORDS = "Failed to load image"
        const val WAIT_S = 10L
        const val READ_MS = 100L

        /** The most bytes one read of the test's session gives. */
        const val PIECE = 4L
        val PNG = ResourceType(ResourceKind.Image, "image/png")
        val CSS = ResourceType(ResourceKind.Style, "text/css")
        val FONT = ResourceType(ResourceKind.Font, "font/woff2")
        val TIFF = ResourceType(ResourceKind.Image, "image/png", toPng = true)
    }
}
