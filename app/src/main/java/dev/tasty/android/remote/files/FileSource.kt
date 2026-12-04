package dev.tasty.android.remote.files

import dev.tasty.android.net.SftpHandle
import dev.tasty.android.net.SftpReaderHandle
import dev.tasty.android.net.SftpResult
import uniffi.tasty_net.SftpEntryRecord
import uniffi.tasty_net.SftpMetadataRecord

/**
 * The calls of an open SFTP session that [RemoteFiles] makes. [SftpHandle] gives them ([of]); a
 * test gives its own. The calls block on the network.
 */
interface FileSource {
    fun canonicalize(path: String): SftpResult<String>

    fun list(path: String): SftpResult<List<SftpEntryRecord>>

    fun stat(path: String): SftpResult<SftpMetadataRecord>

    fun lstat(path: String): SftpResult<SftpMetadataRecord>

    fun readLink(path: String): SftpResult<String>

    /** At most [limit] bytes from the start; it does not tell that the file had more. */
    fun readAll(
        path: String,
        limit: ULong,
    ): SftpResult<ByteArray>

    fun openRead(path: String): SftpResult<FileReader>

    companion object {
        /** The calls of [handle]. */
        fun of(handle: SftpHandle): FileSource = HandleSource(handle)
    }
}

/** A remote file opened for reading. Close it when done; it also closes with its session. */
interface FileReader : AutoCloseable {
    /** The next piece, one server answer at most; see [ReadEnd.afterPiece]. */
    fun read(maxLen: ULong): SftpResult<ByteArray>

    /** [len] bytes from [offset], short only at the end; see [ReadEnd.afterRange]. */
    fun readAt(
        offset: ULong,
        len: ULong,
    ): SftpResult<ByteArray>

    override fun close()
}

private class HandleSource(
    private val handle: SftpHandle,
) : FileSource {
    override fun canonicalize(path: String) = handle.canonicalize(path)

    override fun list(path: String) = handle.list(path)

    override fun stat(path: String) = handle.stat(path)

    override fun lstat(path: String) = handle.lstat(path)

    override fun readLink(path: String) = handle.readLink(path)

    override fun readAll(
        path: String,
        limit: ULong,
    ) = handle.readAll(path, limit)

    override fun openRead(path: String): SftpResult<FileReader> =
        when (val opened = handle.openRead(path)) {
            is SftpResult.Ok -> SftpResult.Ok(HandleReader(opened.value))
            is SftpResult.Failed -> opened
            is SftpResult.Closed -> opened
        }
}

private class HandleReader(
    private val reader: SftpReaderHandle,
) : FileReader {
    override fun read(maxLen: ULong) = reader.read(maxLen)

    override fun readAt(
        offset: ULong,
        len: ULong,
    ) = reader.readAt(offset, len)

    override fun close() = reader.close()
}
