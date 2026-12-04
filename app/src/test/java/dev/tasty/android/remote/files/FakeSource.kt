package dev.tasty.android.remote.files

import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.SftpResult
import uniffi.tasty_net.SftpEntryRecord
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord
import uniffi.tasty_net.SftpMetadataRecord

/**
 * An SFTP session over files held in the test. Each call is recorded; a path in [failures] fails
 * with its failure, and once [closed] is set every call gives that close.
 */
internal class FakeSource : FileSource {
    val files = HashMap<String, ByteArray>()
    val folders = HashMap<String, List<SftpEntryRecord>>()
    val metadata = HashMap<String, SftpMetadataRecord>()
    val links = HashMap<String, String>()
    val failures = HashMap<String, SftpFailure>()
    val calls = mutableListOf<String>()
    val readers = mutableListOf<FakeReader>()
    var closed: CloseReason? = null

    /** Applied to each reader as it is opened. */
    var readerSetup: (FakeReader) -> Unit = {}

    /** The pieces a sequential read gives at most, as one server answer. */
    var pieceSize = 1000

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

    override fun canonicalize(path: String) = answer("canonicalize", path) { "/home/dev" }

    override fun list(path: String) = answer("list", path) { checkNotNull(folders[path]) }

    override fun stat(path: String) = answer("stat", path) { checkNotNull(metadata[path]) }

    override fun lstat(path: String) = answer("lstat", path) { checkNotNull(metadata["lstat:$path"] ?: metadata[path]) }

    override fun readLink(path: String) = answer("readLink", path) { checkNotNull(links[path]) }

    override fun readAll(
        path: String,
        limit: ULong,
    ) = answer("readAll $limit", path) {
        val bytes = checkNotNull(files[path])
        bytes.copyOf(minOf(bytes.size.toLong(), limit.toLong()).toInt())
    }

    override fun openRead(path: String): SftpResult<FileReader> =
        answer("openRead", path) {
            checkNotNull(files[path])
            FakeReader(path).also {
                readerSetup(it)
                readers += it
            }
        }

    inner class FakeReader(
        private val path: String,
    ) : FileReader {
        val asks = mutableListOf<Pair<ULong?, ULong>>()
        var closes = 0
        var failAfter: Int? = null
        var failure: SftpFailure = SftpFailure.SessionLost()
        var closeAfter: Int? = null

        /** The ask after which holding the bytes runs out of memory, as a full app heap does. */
        var outOfMemoryAfter: Int? = null

        /** Runs while a read is under way, with the ask's index: what another thread does then. */
        var duringRead: (Int) -> Unit = {}
        private var position = 0

        private fun bytes(): ByteArray = checkNotNull(files[path])

        private fun next(): SftpResult<ByteArray>? {
            check(closes == 0) { "read after close" }
            duringRead(asks.size - 1)
            closed?.let { return SftpResult.Closed(it) }
            if (closeAfter == asks.size - 1) return SftpResult.Closed(CloseReason.Background)
            if (failAfter == asks.size - 1) return SftpResult.Failed(failure)
            if (outOfMemoryAfter == asks.size - 1) throw OutOfMemoryError("test heap")
            return null
        }

        override fun read(maxLen: ULong): SftpResult<ByteArray> {
            asks += null to maxLen
            next()?.let { return it }
            val bytes = bytes()
            val n = minOf(maxLen.toLong(), pieceSize.toLong(), (bytes.size - position).toLong()).toInt()
            return SftpResult.Ok(bytes.copyOfRange(position, position + n).also { position += n })
        }

        override fun readAt(
            offset: ULong,
            len: ULong,
        ): SftpResult<ByteArray> {
            asks += offset to len
            next()?.let { return it }
            val bytes = bytes()
            val start = minOf(offset.toLong(), bytes.size.toLong()).toInt()
            val end = minOf(offset.toLong() + len.toLong(), bytes.size.toLong()).toInt()
            return SftpResult.Ok(bytes.copyOfRange(start, end))
        }

        override fun close() {
            closes++
        }
    }

    companion object {
        fun entry(
            name: String,
            kind: SftpFileKindRecord = SftpFileKindRecord.FILE,
            size: ULong? = 1u,
            linkTarget: String? = null,
        ) = SftpEntryRecord(name, kind, size, null, 420u, linkTarget)

        fun meta(
            kind: SftpFileKindRecord,
            size: ULong? = null,
        ) = SftpMetadataRecord(kind, size, null, null)
    }
}
