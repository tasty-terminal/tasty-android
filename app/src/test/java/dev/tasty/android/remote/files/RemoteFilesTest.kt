package dev.tasty.android.remote.files

import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.SftpResult
import dev.tasty.android.remote.files.FakeSource.Companion.entry
import dev.tasty.android.remote.files.FakeSource.Companion.meta
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord
import uniffi.tasty_net.SshFailure
import java.time.Duration

class RemoteFilesTest {
    private val source = FakeSource()
    private val files = RemoteFiles(source)

    private fun <T> ok(result: SftpResult<T>): T = (result as SftpResult.Ok).value

    private fun bytes(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

    @Test
    fun theStartFolderIsTheHomeFolderTheServerNames() {
        assertEquals("/home/dev", ok(files.start()))
        assertEquals(listOf("canonicalize ."), source.calls)
    }

    @Test
    fun foldersComeFirstThenNamesWithoutCase() {
        source.folders["/w"] =
            listOf(
                entry("b.txt"),
                entry("Zeta", SftpFileKindRecord.DIR),
                entry("A.png"),
                entry("alpha", SftpFileKindRecord.DIR),
                entry("link-to-dir", SftpFileKindRecord.SYMLINK, linkTarget = "../d"),
                entry("a.png"),
                entry("fifo", SftpFileKindRecord.OTHER),
            )
        val listed = ok(files.list("/w"))
        assertEquals(listOf("alpha", "Zeta", "A.png", "a.png", "b.txt", "fifo", "link-to-dir"), listed.map { it.name })
        assertEquals("/w/alpha", listed.first().path)
        assertEquals("../d", listed.last().linkTarget)
        assertTrue(listed.last().isLink)
    }

    @Test
    fun theRootJoinsWithOneSeparator() {
        source.folders["/"] = listOf(entry("etc", SftpFileKindRecord.DIR))
        assertEquals("/etc", ok(files.list("/")).single().path)
    }

    @Test
    fun namesThatAreNotOneEntryAreLeftOut() {
        source.folders["/w"] = listOf(entry("."), entry(".."), entry(""), entry("a/b"), entry("ok"))
        assertEquals(listOf("ok"), ok(files.list("/w")).map { it.name })
    }

    @Test
    fun aNameWithAReplacementCharacterIsMarked() {
        source.folders["/w"] = listOf(entry("caf�.png"), entry("café.png"), entry("d�", SftpFileKindRecord.DIR))
        val listed = ok(files.list("/w")).associateBy { it.name }
        assertTrue(listed.getValue("caf�.png").nameReplaced)
        assertTrue(listed.getValue("d�").nameReplaced)
        assertFalse(listed.getValue("café.png").nameReplaced)
    }

    @Test
    fun aFailedOrClosedListingComesAsItIs() {
        val denied = SftpFailure.PermissionDenied()
        source.failures["/denied"] = denied
        assertEquals(SftpResult.Failed(denied), files.list("/denied"))
        source.closed = CloseReason.Background
        assertEquals(SftpResult.Closed(CloseReason.Background), files.list("/w"))
    }

    private fun link(
        name: String,
        target: String? = null,
    ): RemoteEntry {
        source.folders["/w"] = listOf(entry(name, SftpFileKindRecord.SYMLINK, linkTarget = target))
        return ok(files.list("/w")).single()
    }

    @Test
    fun aLinkToAFolderOrAFile() {
        val toDir = link("d", "../shared")
        source.metadata["/w/d"] = meta(SftpFileKindRecord.DIR)
        assertEquals(LinkTarget.Folder("../shared"), files.resolveLink(toDir))
        val toFile = link("f.png", "/srv/f.png")
        source.metadata["/w/f.png"] = meta(SftpFileKindRecord.FILE, 77u)
        assertEquals(LinkTarget.File("/srv/f.png", 77u), files.resolveLink(toFile))
        val toOther = link("tty", "/dev/tty")
        source.metadata["/w/tty"] = meta(SftpFileKindRecord.OTHER)
        assertEquals(LinkTarget.Other("/dev/tty"), files.resolveLink(toOther))
        assertFalse(source.calls.any { it.startsWith("readLink") })
    }

    @Test
    fun anEmptyTargetIsReadWithReadLink() {
        val entry = link("d", "")
        source.links["/w/d"] = "elsewhere"
        source.metadata["/w/d"] = meta(SftpFileKindRecord.DIR)
        assertEquals(LinkTarget.Folder("elsewhere"), files.resolveLink(entry))
        val none = link("e")
        source.links["/w/e"] = "x"
        source.metadata["/w/e"] = meta(SftpFileKindRecord.FILE)
        assertEquals(LinkTarget.File("x", null), files.resolveLink(none))
        assertTrue("readLink /w/d" in source.calls && "readLink /w/e" in source.calls)
    }

    @Test
    fun aTargetThatReadLinkCannotGiveIsStillLookedAt() {
        val entry = link("d")
        source.failures["/w/d"] = SftpFailure.PermissionDenied()
        assertEquals(LinkTarget.Denied(null), files.resolveLink(entry))
        assertEquals(listOf("readLink /w/d", "stat /w/d"), source.calls.takeLast(2))
    }

    @Test
    fun aBrokenLinkADeniedOneAndOtherCauses() {
        val entry = link("gone", "nowhere")
        source.failures["/w/gone"] = SftpFailure.NotFound()
        assertEquals(LinkTarget.Broken("nowhere"), files.resolveLink(entry))
        source.failures["/w/gone"] = SftpFailure.PermissionDenied()
        assertEquals(LinkTarget.Denied("nowhere"), files.resolveLink(entry))
        val timeout = SftpFailure.Timeout()
        source.failures["/w/gone"] = timeout
        assertEquals(
            LinkTarget.Failed("nowhere", ViewerFailure.File(timeout, SftpSessionState.Open)),
            files.resolveLink(entry),
        )
        val lost = SftpFailure.SessionLost()
        source.failures["/w/gone"] = lost
        assertEquals(
            LinkTarget.Failed("nowhere", ViewerFailure.File(lost, SftpSessionState.Lost)),
            files.resolveLink(entry),
        )
        source.closed = CloseReason.NetworkChanged
        assertEquals(
            LinkTarget.Failed("nowhere", ViewerFailure.Closed(CloseReason.NetworkChanged)),
            files.resolveLink(entry),
        )
    }

    @Test
    fun everyFailureOfALinksTargetIsPlaced() {
        val failures =
            listOf(
                SftpFailure.PermissionDenied(),
                SftpFailure.NotFound(),
                SftpFailure.SubsystemUnavailable(),
                SftpFailure.EndedBeforeSftp(null, ""),
                SftpFailure.SessionLost(),
                SftpFailure.Timeout(),
                SftpFailure.ChannelTimeout(Duration.ofSeconds(1)),
                SftpFailure.Cancelled(),
                SftpFailure.Ssh(SshFailure.UserRequired("box")),
                SftpFailure.Other(null, ""),
                SftpFailure.UnknownSshTarget("box"),
                SftpFailure.NoSshSetup(),
                SftpFailure.AlreadyClosed(),
            )
        for (failure in failures) {
            val expected =
                when (failure) {
                    is SftpFailure.NotFound -> LinkTarget.Broken("t")
                    is SftpFailure.PermissionDenied -> LinkTarget.Denied("t")
                    else -> LinkTarget.Failed("t", viewerFailure(failure))
                }
            assertEquals(failure.javaClass.simpleName, expected, linkTarget(failure, "t"))
        }
    }

    @Test
    fun anEntryLookedAtAgainStaysALink() {
        source.metadata["lstat:/w/l"] = meta(SftpFileKindRecord.SYMLINK, 9u)
        source.metadata["/w/l"] = meta(SftpFileKindRecord.FILE, 500u)
        val again = ok(files.entryAgain("/w/l", "t"))
        assertEquals(SftpFileKindRecord.SYMLINK, again.kind)
        assertEquals("t", again.linkTarget)
        assertEquals(9uL, again.size)
        assertEquals("lstat /w/l", source.calls.single())
        assertEquals(SftpFileKindRecord.DIR, ok(files.entryAgain("/")).kind)
    }

    @Test
    fun theSizeCheckUsesStat() {
        source.metadata["/w/big.png"] = meta(SftpFileKindRecord.FILE, (20L * 1024 * 1024).toULong())
        val size = (20L * 1024 * 1024).toULong()
        assertEquals(SftpResult.Ok(SizeVerdict.Confirm(size)), files.sizeOf("/w/big.png", SizeLimit.IMAGE))
        source.metadata["/w/nosize.png"] = meta(SftpFileKindRecord.FILE, null)
        assertEquals(SftpResult.Ok(SizeVerdict.Unknown), files.sizeOf("/w/nosize.png", SizeLimit.IMAGE))
    }

    @Test
    fun readWholeAsksForOneByteMoreToSeeAnOverflow() {
        source.files["/w/s.css"] = bytes(100)
        assertArrayEquals(bytes(100), (files.readWhole("/w/s.css", 100) as WholeRead.Bytes).bytes)
        assertEquals("readAll 101 /w/s.css", source.calls.last())
        assertEquals(WholeRead.PastLimit(99), files.readWhole("/w/s.css", 99))
        val denied = SftpFailure.PermissionDenied()
        source.failures["/w/x"] = denied
        assertEquals(WholeRead.Failed(ViewerFailure.File(denied, SftpSessionState.Open)), files.readWhole("/w/x", 10))
    }

    @Test
    fun rangesComeFromOneReaderWithTheOffsetKeptByTheApp() {
        val size = (2.5 * Receiving.STEP).toInt()
        source.files["/w/i.png"] = bytes(size)
        val counts = mutableListOf<Long>()
        val received = files.receive("/w/i.png", SizeLimit.IMAGE, ReadMode.Ranges).run { counts += it }
        assertArrayEquals(bytes(size), (received as Received.Bytes).bytes)
        val reader = source.readers.single()
        val step = Receiving.STEP.toULong()
        assertEquals(listOf(0uL to step, step to step, 2uL * step to step), reader.asks)
        assertEquals(1, reader.closes)
        assertEquals(listOf(Receiving.STEP, 2 * Receiving.STEP, size.toLong()), counts)
        assertEquals(1, source.calls.count { it.startsWith("openRead") })
    }

    @Test
    fun aFileOfExactlyStepsEndsWithAnEmptyRange() {
        val size = 2 * Receiving.STEP.toInt()
        source.files["/w/i.png"] = bytes(size)
        val received = files.receive("/w/i.png", SizeLimit.IMAGE, ReadMode.Ranges).run()
        assertEquals(size, (received as Received.Bytes).bytes.size)
        val reader = source.readers.single()
        assertEquals(3, reader.asks.size)
    }

    @Test
    fun shortPiecesAreNotTheEndAnEmptyOneIs() {
        source.files["/w/a.md"] = bytes(2500)
        source.pieceSize = 1000
        val received = files.receive("/w/a.md", SizeLimit.DOCUMENT, ReadMode.Pieces).run()
        assertArrayEquals(bytes(2500), (received as Received.Bytes).bytes)
        val reader = source.readers.single()
        // 1000, 1000, 500 (short, not the end), then an empty piece.
        assertEquals(4, reader.asks.size)
        assertTrue(reader.asks.all { it.first == null })
        assertEquals(1, reader.closes)
    }

    @Test
    fun aFileThatGrewPastTheLimitWhileReceivedStops() {
        val limit = SizeLimit(confirm = 100, hard = 2500)
        source.metadata["/w/a.md"] = meta(SftpFileKindRecord.FILE, 50u)
        assertEquals(SftpResult.Ok(SizeVerdict.Open(50u)), files.sizeOf("/w/a.md", limit))
        // The file is larger by the time it is read.
        source.files["/w/a.md"] = bytes(4000)
        val received = files.receive("/w/a.md", limit, ReadMode.Pieces).run()
        assertEquals(Received.Failed(ViewerFailure.GrewTooLarge(2501, limit)), received)
        val reader = source.readers.single()
        // The asks never add up to more than one byte past the limit: 2501, 1501, then 501.
        assertEquals(listOf(2501uL, 1501uL, 501uL), reader.asks.map { it.second })
        assertEquals(1, reader.closes)
    }

    @Test
    fun aRangeReadStopsOneBytePastTheLimit() {
        val limit = SizeLimit(confirm = 10, hard = Receiving.STEP + 10)
        source.files["/w/i.png"] = bytes(3 * Receiving.STEP.toInt())
        val received = files.receive("/w/i.png", limit, ReadMode.Ranges).run()
        assertEquals(Received.Failed(ViewerFailure.GrewTooLarge(Receiving.STEP + 11, limit)), received)
        val asks = source.readers.single().asks
        assertEquals(Receiving.STEP.toULong() to 11uL, asks.last())
    }

    @Test
    fun aFileOfExactlyTheLimitIsReceived() {
        val limit = SizeLimit(confirm = 10, hard = 2000)
        source.files["/w/a.md"] = bytes(2000)
        assertEquals(2000, (files.receive("/w/a.md", limit, ReadMode.Pieces).run() as Received.Bytes).bytes.size)
        source.files["/w/i.png"] = bytes(2000)
        assertEquals(2000, (files.receive("/w/i.png", limit, ReadMode.Ranges).run() as Received.Bytes).bytes.size)
    }

    @Test
    fun anUnknownSizeIsReceivedWithTheHardLimitOnly() {
        source.metadata["/w/i.png"] = meta(SftpFileKindRecord.FILE, null)
        assertEquals(SftpResult.Ok(SizeVerdict.Unknown), files.sizeOf("/w/i.png", SizeLimit.IMAGE))
        source.files["/w/i.png"] = bytes(5000)
        val received = files.receive("/w/i.png", SizeLimit.IMAGE, ReadMode.Ranges).run()
        assertEquals(5000, (received as Received.Bytes).bytes.size)
    }

    @Test
    fun aFailureWhileReceivingClosesTheReader() {
        source.files["/w/i.png"] = bytes(3 * Receiving.STEP.toInt())
        val lost = SftpFailure.SessionLost()
        val failing =
            object : FileSource by source {
                override fun openRead(path: String): SftpResult<FileReader> {
                    val opened = source.openRead(path)
                    source.readers.last().apply {
                        failAfter = 1
                        failure = lost
                    }
                    return opened
                }
            }
        val receiving = RemoteFiles(failing).receive("/w/i.png", SizeLimit.IMAGE, ReadMode.Ranges)
        assertEquals(Received.Failed(ViewerFailure.File(lost, SftpSessionState.Lost)), receiving.run())
        assertEquals(1, source.readers.single().closes)
        assertEquals(Receiving.STEP, receiving.received)
    }

    @Test
    fun aCloseWhileReceivingIsAClosedResult() {
        source.files["/w/i.png"] = bytes(3 * Receiving.STEP.toInt())
        val closing =
            object : FileSource by source {
                override fun openRead(path: String): SftpResult<FileReader> {
                    val opened = source.openRead(path)
                    source.readers.last().closeAfter = 2
                    return opened
                }
            }
        val received = RemoteFiles(closing).receive("/w/i.png", SizeLimit.IMAGE, ReadMode.Ranges).run()
        assertEquals(Received.Failed(ViewerFailure.Closed(CloseReason.Background)), received)
        assertEquals(1, source.readers.single().closes)
    }

    @Test
    fun anOpenThatFailsOpensNoReader() {
        val missing = SftpFailure.NotFound()
        source.failures["/w/gone.png"] = missing
        val received = files.receive("/w/gone.png", SizeLimit.IMAGE, ReadMode.Ranges).run()
        assertEquals(Received.Failed(ViewerFailure.File(missing, SftpSessionState.Open)), received)
        assertTrue(source.readers.isEmpty())
    }

    @Test
    fun aCancelEndsAfterTheReadUnderWayAndClosesTheReader() {
        source.files["/w/i.png"] = bytes(5 * Receiving.STEP.toInt())
        val receiving = files.receive("/w/i.png", SizeLimit.IMAGE, ReadMode.Ranges)
        val received = receiving.run { if (it >= 2 * Receiving.STEP) receiving.cancel() }
        assertEquals(Received.Cancelled, received)
        val reader = source.readers.single()
        assertEquals(2, reader.asks.size)
        assertEquals(1, reader.closes)
        assertEquals(2 * Receiving.STEP, receiving.received)
    }

    @Test
    fun aCancelDuringTheLastShortPieceEndsAsCancelled() {
        source.pieceSize = Receiving.STEP.toInt()
        for (mode in ReadMode.entries) {
            val path = "/w/$mode.png"
            source.files[path] = bytes(Receiving.STEP.toInt() + 10)
            // A range read ends with its short piece, a sequential one with the empty piece after.
            val last = if (mode == ReadMode.Ranges) 1 else 2
            val receiving = files.receive(path, SizeLimit.IMAGE, mode)
            source.readerSetup = { reader -> reader.duringRead = { if (it == last) receiving.cancel() } }
            assertEquals("$mode", Received.Cancelled, receiving.run())
            val reader = source.readers.last()
            assertEquals("$mode", last + 1, reader.asks.size)
            assertEquals("$mode", 1, reader.closes)
        }
    }

    @Test
    fun aCancelDuringAReadThatFailsOrClosesEndsAsCancelled() {
        val setups =
            listOf<(FakeSource.FakeReader) -> Unit>(
                { it.failAfter = 0 },
                { it.closeAfter = 0 },
                { it.outOfMemoryAfter = 0 },
            )
        for ((index, setup) in setups.withIndex()) {
            val path = "/w/$index.png"
            source.files[path] = bytes(10)
            val receiving = files.receive(path, SizeLimit.IMAGE, ReadMode.Ranges)
            source.readerSetup = { reader ->
                setup(reader)
                reader.duringRead = { receiving.cancel() }
            }
            assertEquals("$index", Received.Cancelled, receiving.run())
            assertEquals("$index", 1, source.readers.last().closes)
        }
    }

    @Test
    fun aCancelFromTheProgressOfTheLastPieceEndsAsCancelled() {
        for (mode in ReadMode.entries) {
            val path = "/w/$mode.png"
            source.files[path] = bytes(10)
            val last = if (mode == ReadMode.Ranges) 1 else 2
            var heard = 0
            val receiving = files.receive(path, SizeLimit.IMAGE, mode)
            val received = receiving.run { if (++heard == last) receiving.cancel() }
            assertEquals("$mode", Received.Cancelled, received)
            val reader = source.readers.last()
            assertEquals("$mode", last, reader.asks.size)
            assertEquals("$mode", 1, reader.closes)
            assertEquals("$mode", 10L, receiving.received)
        }
    }

    @Test
    fun aCancelBeforeTheStartOpensNothing() {
        source.files["/w/i.png"] = bytes(10)
        val receiving = files.receive("/w/i.png", SizeLimit.IMAGE, ReadMode.Ranges)
        receiving.cancel()
        assertEquals(Received.Cancelled, receiving.run())
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun aFullHeapStopsReceivingWithAValueAndClosesTheReader() {
        source.files["/w/i.png"] = bytes(3 * Receiving.STEP.toInt())
        source.readerSetup = { it.outOfMemoryAfter = 1 }
        val receiving = files.receive("/w/i.png", SizeLimit.IMAGE, ReadMode.Ranges)
        val received = receiving.run()
        assertEquals(Received.Failed(ViewerFailure.OutOfMemory(Receiving.STEP, SizeLimit.IMAGE)), received)
        assertEquals(1, source.readers.single().closes)
    }

    @Test
    fun aStatedSizeGivesTheSameBytesWhateverTheFileHolds() {
        val size = 2 * Receiving.STEP.toInt() + 7
        source.files["/w/i.png"] = bytes(size)
        for (stated in listOf(size, size - 100, size + 100, 0)) {
            for (mode in ReadMode.entries) {
                val received = files.receive("/w/i.png", SizeLimit.IMAGE, mode, stated.toULong()).run()
                assertArrayEquals("$stated $mode", bytes(size), (received as Received.Bytes).bytes)
            }
        }
    }

    @Test
    fun aStatedSizePastTheLimitStillStopsOneBytePastIt() {
        val limit = SizeLimit(confirm = 10, hard = 2500)
        source.files["/w/i.png"] = bytes(4000)
        val received = files.receive("/w/i.png", limit, ReadMode.Ranges, 4000u).run()
        assertEquals(Received.Failed(ViewerFailure.GrewTooLarge(2501, limit)), received)
    }
}
