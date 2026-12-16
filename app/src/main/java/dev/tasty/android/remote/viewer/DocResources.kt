package dev.tasty.android.remote.viewer

import android.graphics.Bitmap
import androidx.annotation.WorkerThread
import dev.tasty.android.net.SftpResult
import dev.tasty.android.remote.files.DecodeLimit
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.FileSource
import dev.tasty.android.remote.files.ImageDecode
import dev.tasty.android.remote.files.ImageDecoderKind
import dev.tasty.android.remote.files.ImageResult
import dev.tasty.android.remote.files.ReadEnd
import dev.tasty.android.remote.files.SftpPath
import dev.tasty.android.remote.files.Viewer
import dev.tasty.android.remote.files.viewerFailure
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore

/** The most one document loads: [files] files and [bytes] bytes in all, whichever comes first. */
data class DocLoadLimit(
    val files: Int,
    val bytes: Long,
) {
    init {
        require(files > 0 && bytes > 0)
    }

    companion object {
        /** A document's: 64 files, 16 MiB. */
        val DOCUMENT = DocLoadLimit(files = 64, bytes = 16L * 1024 * 1024)
    }
}

/** What answering a document's resources tells the screen, for its bands. Called on any thread. */
interface DocResourceListener {
    /** A resource was blocked as [kind]. */
    fun blocked(kind: BlockedKind)

    /** The document passed its [DocLoadLimit]: this and every later resource get an empty answer. Told once. */
    fun emptied()
}

/**
 * The app's answers to the relative resources of one document ([DocListener.resource]), read
 * through the SFTP session the document holds.
 *
 * A resource is read only when its real path is in the real path of the document's folder, part
 * by part: the folder's is found out once a document (resources asked for while it is being found
 * out wait for it; one lost with the connection is found out again), the resource's each time, both
 * with `canonicalize`, so a
 * link in the folder cannot lead out of it. What is found out cannot change before the read only
 * as far as the server keeps it: a link changed between the two calls is read. A real path that
 * cannot be found out is not read ([BlockedKind.Unverified]).
 *
 * The document loads at most [limit]; past it, the resource that passed and every later one get an
 * empty answer and the listener hears [DocResourceListener.emptied] once. The bytes are counted as
 * they are received: each piece asked of the server is first taken from what is left of the limit,
 * and what the piece did not use is given back, so the reads at once receive no more than the
 * limit together. A file whose end is not seen before the limit is used up passed it. At most
 * [CONCURRENT_READS] resources are read at once. A TIFF is decoded by the app and answered as PNG;
 * the PNG counts in the place of the TIFF.
 *
 * What a resource that is not given gets: a style sheet or a font, an empty failure. An image of a
 * Markdown page, the failed image box ([DocPlaceholder.failedImage], with [failedImageWords] and
 * the address the document gives, [DocResource.address]), for every reason. An image of an HTML or SVG page, the placeholder ([DocPlaceholder.lostImage]) when
 * the connection was lost, and an empty failure for any other reason. Nothing of a resource, its
 * path or its bytes is logged.
 */
class DocResources(
    source: FileSource,
    private val kind: DocKind,
    /** The document's SFTP path, as its [DocPage] has it. */
    private val documentPath: String,
    private val failedImageWords: String,
    private val listener: DocResourceListener,
    private val limit: DocLoadLimit = DocLoadLimit.DOCUMENT,
    /** The PNG of a TIFF file, or null when it cannot be decoded. */
    private val toPng: (ByteArray) -> ByteArray? = ::tiffAsPng,
) {
    /** What the resources are read from; a document whose connection was opened again gets the new one's. */
    @Volatile var source: FileSource = source

    private val reads = Semaphore(CONCURRENT_READS)
    private val lock = Any()

    /** Finding out the real path of the document's folder: the one under way or done. */
    private var folder: FutureTask<RealPath>? = null
    private var count = 0
    private var used = 0L
    private var emptied = false

    /** What finding out a real path gave: the path's parts, or what became of the resource. */
    private sealed interface RealPath {
        class Found(
            val parts: List<String>,
        ) : RealPath

        class Lost(
            val loss: ResourceLoss,
        ) : RealPath
    }

    /** What receiving a file gave. */
    private sealed interface Received {
        class Bytes(
            val bytes: ByteArray,
        ) : Received

        /** The limit was used up before the end of the file was seen. */
        data object Past : Received

        class Failed(
            val loss: ResourceLoss,
        ) : Received
    }

    /** The answer to [resource]. Blocks while the remote is read. */
    @WorkerThread
    fun answer(resource: DocResource): DocReply {
        if (resource.documentPath != documentPath) return DocReply.Failed
        reads.acquire()
        try {
            return read(resource)
        } finally {
            reads.release()
        }
    }

    private fun read(resource: DocResource): DocReply {
        if (synchronized(lock) { emptied }) return notGiven(resource, null)
        val folderParts =
            when (val found = folderPath()) {
                is RealPath.Found -> found.parts
                is RealPath.Lost -> return notGiven(resource, found.loss)
            }
        val real =
            when (val found = realPath(resource.path)) {
                is RealPath.Found -> found.parts
                is RealPath.Lost -> return notGiven(resource, found.loss)
            }
        if (real.size <= folderParts.size || real.subList(0, folderParts.size) != folderParts) {
            return notGiven(resource, ResourceLoss.Blocked(BlockedKind.Outside))
        }
        if (!countFile()) return notGiven(resource, null)
        val bytes =
            when (val got = receive(SftpPath.ROOT + real.joinToString("/"))) {
                is Received.Bytes -> got.bytes
                Received.Past -> return passed(resource)
                is Received.Failed -> return notGiven(resource, got.loss)
            }
        if (!resource.type.toPng) return DocReply.Body(ByteArrayInputStream(bytes))
        val png = toPng(bytes) ?: return notGiven(resource, ResourceLoss.Blocked(BlockedKind.Read))
        if (!countInstead(bytes.size.toLong(), png.size.toLong())) return passed(resource)
        return DocReply.Body(ByteArrayInputStream(png))
    }

    /**
     * Receives the file at [path] piece by piece, each piece within what is left of the limit.
     * The bytes received stay counted, also when the read fails.
     */
    private fun receive(path: String): Received {
        val reader =
            when (val opened = source.openRead(path)) {
                is SftpResult.Ok -> opened.value
                is SftpResult.Failed -> return Received.Failed(resourceLoss(viewerFailure(opened.failure)))
                is SftpResult.Closed -> return Received.Failed(ResourceLoss.Lost)
            }
        reader.use {
            val out = ByteArrayOutputStream()
            while (true) {
                val granted = reserve(PIECE_BYTES)
                if (granted == 0L) return Received.Past
                val piece =
                    when (val read = reader.read(granted.toULong())) {
                        is SftpResult.Ok -> {
                            read.value
                        }

                        is SftpResult.Failed -> {
                            giveBack(granted, 0)
                            return Received.Failed(resourceLoss(viewerFailure(read.failure)))
                        }

                        is SftpResult.Closed -> {
                            giveBack(granted, 0)
                            return Received.Failed(ResourceLoss.Lost)
                        }
                    }
                if (!giveBack(granted, piece.size.toLong())) return Received.Past
                if (ReadEnd.afterPiece(granted, piece.size)) return Received.Bytes(out.toByteArray())
                out.write(piece)
            }
        }
    }

    /**
     * The real path of the document's folder, found out once: a resource asked for while it is
     * being found out waits for it. One lost with the connection is not kept (it says nothing of the
     * folder) and is found out again on the next resource; any other is kept for the document.
     */
    private fun folderPath(): RealPath {
        val path = SftpPath.parent(documentPath) ?: if (documentPath.startsWith('/')) SftpPath.ROOT else "."
        var mine = false
        val task =
            synchronized(lock) {
                folder ?: FutureTask { realPath(path) }.also {
                    folder = it
                    mine = true
                }
            }
        if (mine) task.run()
        val found =
            try {
                task.get()
            } catch (e: ExecutionException) {
                synchronized(lock) { if (folder === task) folder = null }
                throw e.cause ?: e
            }
        if (found is RealPath.Lost && found.loss == ResourceLoss.Lost) {
            synchronized(lock) { if (folder === task) folder = null }
        }
        return found
    }

    private fun realPath(path: String): RealPath =
        when (val real = source.canonicalize(path)) {
            is SftpResult.Ok -> partsOf(real.value)
            is SftpResult.Failed -> RealPath.Lost(realPathLoss(real.failure))
            is SftpResult.Closed -> RealPath.Lost(ResourceLoss.Lost)
        }

    /**
     * The parts of [path], a real path the server gave; one that is not absolute or holds a `.`
     * or `..` part cannot be compared and leaves the place unconfirmed.
     */
    private fun partsOf(path: String): RealPath {
        if (!path.startsWith('/')) return RealPath.Lost(ResourceLoss.Blocked(BlockedKind.Unverified))
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.any { it == "." || it == ".." }) return RealPath.Lost(ResourceLoss.Blocked(BlockedKind.Unverified))
        return RealPath.Found(parts)
    }

    /** Counts one more file; false when that passes the limit (or the document was emptied). */
    private fun countFile(): Boolean =
        synchronized(lock) {
            if (emptied) return false
            count++
            if (count > limit.files) {
                empty()
                return false
            }
            true
        }

    /** Takes at most [want] bytes of what is left of the limit and gives how many; 0 when none is left. */
    private fun reserve(want: Long): Long =
        synchronized(lock) {
            if (emptied) return 0
            val granted = minOf(want, limit.bytes - used).coerceAtLeast(0)
            used += granted
            granted
        }

    /**
     * Gives back what of [granted] bytes a piece of [got] bytes did not use; false when the piece
     * was larger than granted and that passes the limit.
     */
    private fun giveBack(
        granted: Long,
        got: Long,
    ): Boolean = counted(got - granted)

    /** Counts [answered] bytes in the place of [received] bytes; false when that passes the limit. */
    private fun countInstead(
        received: Long,
        answered: Long,
    ): Boolean = counted(answered - received)

    /** Adds [change] to the bytes counted; false when that passes the limit. */
    private fun counted(change: Long): Boolean =
        synchronized(lock) {
            used += change
            used <= limit.bytes
        }

    private fun passed(resource: DocResource): DocReply {
        synchronized(lock) { empty() }
        return notGiven(resource, null)
    }

    /** Marks the document emptied; the listener hears it the first time. Hold [lock]. */
    private fun empty() {
        if (emptied) return
        emptied = true
        listener.emptied()
    }

    /** The answer to a resource not given: emptied when [loss] is null. */
    private fun notGiven(
        resource: DocResource,
        loss: ResourceLoss?,
    ): DocReply {
        if (loss is ResourceLoss.Blocked) listener.blocked(loss.kind)
        if (resource.type.kind != ResourceKind.Image) return DocReply.Failed
        return when (kind) {
            DocKind.Markdown -> {
                DocReply.Body(
                    ByteArrayInputStream(
                        DocPlaceholder.failedImage(failedImageWords, resource.address ?: address(resource.path)),
                    ),
                    DocPlaceholder.MIME,
                )
            }

            DocKind.Html, DocKind.Svg -> {
                if (loss == ResourceLoss.Lost) {
                    DocReply.Body(ByteArrayInputStream(DocPlaceholder.lostImage), DocPlaceholder.MIME)
                } else {
                    DocReply.Failed
                }
            }

            DocKind.Diagram -> {
                DocReply.Failed
            }
        }
    }

    /**
     * [path] from the document's folder: the address of a resource the page did not list, as near
     * to what the page gave as the app knows.
     */
    private fun address(path: String): String {
        val folder = SftpPath.parent(documentPath) ?: return path
        val prefix = if (folder.endsWith('/')) folder else "$folder/"
        return path.removePrefix(prefix)
    }

    companion object {
        /** The most resources read at once: as many as the WebView asks for at once. */
        const val CONCURRENT_READS = 6

        /** The most bytes asked of the server in one piece. */
        const val PIECE_BYTES = 256L * 1024

        /** A TIFF decoded by the app's decoder within the image viewer's limit, written as PNG. */
        @WorkerThread
        fun tiffAsPng(bytes: ByteArray): ByteArray? {
            val viewer = Viewer.Image(FileFormat.Tiff, ImageDecoderKind.App)
            val decoded = ImageDecode.decode(bytes, viewer, DecodeLimit.IMAGE) as? ImageResult.Decoded ?: return null
            return try {
                ByteArrayOutputStream().use { out ->
                    if (!decoded.bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, out)) return null
                    out.toByteArray()
                }
            } finally {
                decoded.bitmap.recycle()
            }
        }

        /** PNG is lossless; the quality is not used. */
        private const val PNG_QUALITY = 100
    }
}
