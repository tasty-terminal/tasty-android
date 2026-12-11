package dev.tasty.android.remote.files

import androidx.annotation.WorkerThread
import dev.tasty.android.net.SftpResult
import uniffi.tasty_net.SftpEntryRecord
import uniffi.tasty_net.SftpFileKindRecord
import uniffi.tasty_net.SftpMetadataRecord
import java.time.Instant

/** One entry of a remote folder as the server listed it. */
data class RemoteEntry(
    /** The name in the folder; invalid UTF-8 in it came as U+FFFD. */
    val name: String,
    /** [name] joined to the folder ([SftpPath.join]). */
    val path: String,
    /** The kind; a link is [SftpFileKindRecord.SYMLINK] here, whatever it points to. */
    val kind: SftpFileKindRecord,
    val size: ULong?,
    /** Whole seconds. */
    val modified: Instant?,
    /** The permission bits of the mode. */
    val permissions: UInt?,
    /** What a link points to as the listing said it, or null when the server did not say. */
    val linkTarget: String?,
) {
    /**
     * Whether the name has U+FFFD. The library puts it in place of bytes that are not UTF-8, so the
     * name may not be the remote one and the path may name another file or none: such an entry is
     * not opened or entered. A name that really holds U+FFFD looks the same and is kept out too.
     */
    val nameReplaced: Boolean get() = REPLACEMENT in name

    /** Whether the entry is a link, to be resolved with [RemoteFiles.resolveLink]. */
    val isLink: Boolean get() = kind == SftpFileKindRecord.SYMLINK

    companion object {
        const val REPLACEMENT = '�'
    }
}

/** What a link points to. */
sealed interface LinkTarget {
    /** The target as the link holds it, null when neither the listing nor `readLink` gave it. */
    val target: String?

    data class Folder(
        override val target: String?,
    ) : LinkTarget

    data class File(
        override val target: String?,
        /** The target's size, which is what is read through the link. */
        val size: ULong?,
    ) : LinkTarget

    /** Something that is not a folder or a file (a device, a socket, a server that gave no kind). */
    data class Other(
        override val target: String?,
    ) : LinkTarget

    /** The target does not exist. */
    data class Broken(
        override val target: String?,
    ) : LinkTarget

    /** The target cannot be looked at: permission denied. */
    data class Denied(
        override val target: String?,
    ) : LinkTarget

    /** Looking at the target failed for another reason; show [failure] as it is. */
    data class Failed(
        override val target: String?,
        val failure: ViewerFailure,
    ) : LinkTarget
}

/** How [RemoteFiles.receive] reads a file. */
enum class ReadMode {
    /** Sequential reads of one server answer each (`read`): a document body. */
    Pieces,

    /** Range reads on the same reader, the offset kept by the app (`readAt`): an image file. */
    Ranges,
}

/** What receiving a file gave. */
sealed interface Received {
    class Bytes(
        val bytes: ByteArray,
    ) : Received

    data class Failed(
        val failure: ViewerFailure,
    ) : Received

    /** [Receiving.cancel] stopped it; nothing to show. */
    data object Cancelled : Received
}

/** What reading a whole small file gave ([RemoteFiles.readWhole]). */
sealed interface WholeRead {
    class Bytes(
        val bytes: ByteArray,
    ) : WholeRead

    /** The file has more than the limit; what came is dropped. */
    data class PastLimit(
        val limit: Long,
    ) : WholeRead

    data class Failed(
        val failure: ViewerFailure,
    ) : WholeRead
}

/**
 * The remote files of one SFTP session: the start folder, folder listings, links, and reading
 * files within their size limits. A screen gets the session from the app's connections and keeps
 * it while it shows the files; when a call says the session ended
 * ([SftpSessionState.Lost]/[SftpSessionState.MaybeLost]), the screen opens a new session the same
 * way and reads its current folder again.
 *
 * Every call blocks on the network and must not run on the UI thread.
 */
class RemoteFiles(
    /** The session's calls, for a reader of its own (the document viewer's resources). */
    val source: FileSource,
) {
    /** The folder to start in: the home folder, as the server names it. */
    @WorkerThread
    fun start(): SftpResult<String> = source.canonicalize(".")

    /** The entries of [folder], folders first, then by [ENTRY_ORDER]. */
    @WorkerThread
    fun list(folder: String): SftpResult<List<RemoteEntry>> =
        when (val listed = source.list(folder)) {
            is SftpResult.Ok -> SftpResult.Ok(sorted(listed.value.mapNotNull { entryOf(folder, it) }))
            is SftpResult.Failed -> listed
            is SftpResult.Closed -> listed
        }

    /**
     * The entry at [path] looked at again, with `lstat` so that a link stays a link; its link
     * target is the one [linkTarget] gave (the listing's), as `lstat` does not tell it.
     */
    @WorkerThread
    fun entryAgain(
        path: String,
        linkTarget: String? = null,
    ): SftpResult<RemoteEntry> {
        val name = SftpPath.name(path) ?: return SftpResult.Ok(rootEntry(path))
        return when (val looked = source.lstat(path)) {
            is SftpResult.Ok -> SftpResult.Ok(entryOf(path, name, looked.value, linkTarget))
            is SftpResult.Failed -> looked
            is SftpResult.Closed -> looked
        }
    }

    /**
     * What the link [entry] points to: its target as the listing gave it or, when that is empty,
     * as `readLink` gives it (when that fails too the kind is still looked at, with no text), and
     * the kind `stat` finds through the link. A link `stat` still calls a link is [LinkTarget.Other].
     */
    @WorkerThread
    fun resolveLink(entry: RemoteEntry): LinkTarget {
        require(entry.isLink) { "not a link" }
        var target = entry.linkTarget?.takeIf { it.isNotEmpty() }
        if (target == null) {
            when (val read = source.readLink(entry.path)) {
                is SftpResult.Ok -> target = read.value
                is SftpResult.Failed -> Unit
                is SftpResult.Closed -> return LinkTarget.Failed(null, ViewerFailure.Closed(read.reason))
            }
        }
        return when (val looked = source.stat(entry.path)) {
            is SftpResult.Ok -> linkTargetOf(target, looked.value)
            is SftpResult.Failed -> linkTarget(looked.failure, target)
            is SftpResult.Closed -> LinkTarget.Failed(target, ViewerFailure.Closed(looked.reason))
        }
    }

    /** The size check of [path] before receiving it within [limit]. */
    @WorkerThread
    fun sizeOf(
        path: String,
        limit: SizeLimit,
    ): SftpResult<SizeVerdict> =
        when (val looked = source.stat(path)) {
            is SftpResult.Ok -> SftpResult.Ok(limit.before(looked.value.size))
            is SftpResult.Failed -> looked
            is SftpResult.Closed -> looked
        }

    /**
     * Reads all of a small file at [path] with one call, as long as it has at most [hard] bytes.
     * `readAll` does not tell that a file had more than it gave, so it asks for one byte more.
     */
    @WorkerThread
    fun readWhole(
        path: String,
        hard: Long,
    ): WholeRead =
        when (val read = source.readAll(path, ReadEnd.readAllLimit(hard))) {
            is SftpResult.Ok -> {
                if (ReadEnd.readAllIsPast(hard, read.value.size)) {
                    WholeRead.PastLimit(hard)
                } else {
                    WholeRead.Bytes(read.value)
                }
            }

            is SftpResult.Failed -> {
                WholeRead.Failed(viewerFailure(read.failure))
            }

            is SftpResult.Closed -> {
                WholeRead.Failed(ViewerFailure.Closed(read.reason))
            }
        }

    /**
     * A receiving of the file at [path] within the hard limit of [limit], read the way [mode]
     * says. Check its size first ([sizeOf]) and ask when it says so. The bytes counted are checked
     * against the hard limit again while receiving: the file can change after it was looked at.
     * [size], the size [sizeOf] found, lets the bytes be held in one buffer of that size, so a
     * file of that size is not copied at the end; a file of another size still reads whole.
     */
    fun receive(
        path: String,
        limit: SizeLimit,
        mode: ReadMode,
        size: ULong? = null,
    ): Receiving = Receiving(source, path, limit, mode, size)

    private fun entryOf(
        folder: String,
        record: SftpEntryRecord,
    ): RemoteEntry? {
        // A server that lists a name with a separator, or `.` and `..`, gives nothing to join.
        if (!SftpPath.isEntryName(record.name)) return null
        return RemoteEntry(
            name = record.name,
            path = SftpPath.join(folder, record.name),
            kind = record.kind,
            size = record.size,
            modified = record.modified,
            permissions = record.permissions,
            linkTarget = record.linkTarget,
        )
    }

    private fun entryOf(
        path: String,
        name: String,
        metadata: SftpMetadataRecord,
        linkTarget: String?,
    ) = RemoteEntry(
        name = name,
        path = path,
        kind = metadata.kind,
        size = metadata.size,
        modified = metadata.modified,
        permissions = metadata.permissions,
        linkTarget = linkTarget.takeIf { metadata.kind == SftpFileKindRecord.SYMLINK },
    )

    private fun rootEntry(path: String) =
        RemoteEntry(
            name = path,
            path = path,
            kind = SftpFileKindRecord.DIR,
            size = null,
            modified = null,
            permissions = null,
            linkTarget = null,
        )

    private fun linkTargetOf(
        target: String?,
        metadata: SftpMetadataRecord,
    ): LinkTarget =
        when (metadata.kind) {
            SftpFileKindRecord.DIR -> LinkTarget.Folder(target)
            SftpFileKindRecord.FILE -> LinkTarget.File(target, metadata.size)
            SftpFileKindRecord.SYMLINK -> LinkTarget.Other(target)
            SftpFileKindRecord.OTHER -> LinkTarget.Other(target)
        }

    companion object {
        /**
         * The order of entries of one kind group: names compared without case, then as they are,
         * so that the order does not depend on the device's language.
         */
        val ENTRY_ORDER: Comparator<RemoteEntry> =
            compareBy<RemoteEntry, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.name }

        /**
         * Folders first, then everything else, each by [ENTRY_ORDER]. A link counts by its own
         * kind, as listed (a link to a folder is not among the folders), so the order does not wait
         * for the links' targets.
         */
        fun sorted(entries: List<RemoteEntry>): List<RemoteEntry> =
            entries.sortedWith(compareBy<RemoteEntry> { it.kind != SftpFileKindRecord.DIR }.then(ENTRY_ORDER))
    }
}

/**
 * Receives one file. [run] reads it on the calling (worker) thread; [cancel], from any thread,
 * stops it after the read under way, and [run] then closes the reader and returns
 * [Received.Cancelled]. The reader is closed before [run] returns, whatever it returns, so the
 * bytes are all that is kept. The bytes are held in the app's heap: when it cannot hold them,
 * receiving stops with [ViewerFailure.OutOfMemory].
 */
class Receiving internal constructor(
    private val source: FileSource,
    private val path: String,
    private val limit: SizeLimit,
    private val mode: ReadMode,
    private val size: ULong? = null,
) {
    @Volatile private var cancelled = false

    @Volatile private var counted = 0L

    /** The bytes received so far, for a progress display. */
    val received: Long get() = counted

    fun cancel() {
        cancelled = true
    }

    /** Reads the file; [progress] hears the count after each piece. */
    @WorkerThread
    fun run(progress: (Long) -> Unit = {}): Received {
        if (cancelled) return Received.Cancelled
        val reader =
            when (val opened = source.openRead(path)) {
                is SftpResult.Ok -> opened.value
                is SftpResult.Failed -> return Received.Failed(viewerFailure(opened.failure))
                is SftpResult.Closed -> return Received.Failed(ViewerFailure.Closed(opened.reason))
            }
        try {
            return read(reader, progress)
        } catch (_: OutOfMemoryError) {
            if (cancelled) return Received.Cancelled
            return Received.Failed(ViewerFailure.OutOfMemory(counted, limit))
        } finally {
            reader.close()
        }
    }

    private fun read(
        reader: FileReader,
        progress: (Long) -> Unit,
    ): Received {
        // A stated size past the hard limit is not held whole: the limit stops the read first.
        val bytes = Growing(size?.takeIf { it <= limit.hard.toULong() + 1u }?.toInt() ?: 0)
        while (true) {
            if (cancelled) return Received.Cancelled
            // Never ask for more than one byte past the hard limit, so no more than that is kept.
            val ask = minOf(STEP, limit.hard + 1 - bytes.size)
            val piece =
                when (mode) {
                    ReadMode.Pieces -> reader.read(ask.toULong())
                    ReadMode.Ranges -> reader.readAt(bytes.size.toULong(), ask.toULong())
                }
            // A cancel during the read wins over what it gave: the last piece, a failure or a close.
            if (cancelled) return Received.Cancelled
            val got =
                when (piece) {
                    is SftpResult.Ok -> piece.value
                    is SftpResult.Failed -> return Received.Failed(viewerFailure(piece.failure))
                    is SftpResult.Closed -> return Received.Failed(ViewerFailure.Closed(piece.reason))
                }
            bytes.add(got)
            counted = bytes.size
            if (limit.isPast(bytes.size)) return Received.Failed(ViewerFailure.GrewTooLarge(bytes.size, limit))
            progress(bytes.size)
            // A cancel from the progress display of the last piece still ends it as cancelled.
            if (cancelled) return Received.Cancelled
            val end =
                when (mode) {
                    ReadMode.Pieces -> ReadEnd.afterPiece(ask, got.size)
                    ReadMode.Ranges -> ReadEnd.afterRange(ask, got.size)
                }
            if (end) return Received.Bytes(bytes.toByteArray())
        }
    }

    /** A byte buffer that starts at [initial] bytes and grows by doubling. */
    private class Growing(
        initial: Int,
    ) {
        private var data = ByteArray(initial)
        var size = 0L
            private set

        fun add(piece: ByteArray) {
            val need = size + piece.size
            check(need <= Int.MAX_VALUE) { "too large" }
            if (need > data.size) {
                val doubled = minOf(Int.MAX_VALUE.toLong(), data.size * 2L).toInt()
                data = data.copyOf(maxOf(need.toInt(), doubled))
            }
            piece.copyInto(data, size.toInt())
            size = need
        }

        /** The bytes: the buffer itself when it is full, so a file of the expected size is not copied. */
        fun toByteArray(): ByteArray = if (size == data.size.toLong()) data else data.copyOf(size.toInt())
    }

    companion object {
        /** How much one read asks for. */
        const val STEP = 1024L * 1024L
    }
}
