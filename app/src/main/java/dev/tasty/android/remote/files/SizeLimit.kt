package dev.tasty.android.remote.files

/**
 * The two sizes of what a viewer receives: over [confirm] the app shows the size and asks before
 * it receives, and over [hard] it does not open the file, asked or not. The hard limit is checked
 * first, before receiving with the size the server stated and again while receiving with the
 * bytes counted, since the file can change after it was looked at.
 */
data class SizeLimit(
    val confirm: Long,
    val hard: Long,
) {
    init {
        require(confirm in 0..hard)
    }

    /** What to do before receiving a file whose stated size is [size] (null: the server gave none). */
    fun before(size: ULong?): SizeVerdict =
        when {
            size == null -> SizeVerdict.Unknown
            size > hard.toULong() -> SizeVerdict.TooLarge(size)
            size > confirm.toULong() -> SizeVerdict.Confirm(size)
            else -> SizeVerdict.Open(size)
        }

    /** Whether [counted] bytes received so far are past the hard limit. */
    fun isPast(counted: Long): Boolean = counted > hard

    companion object {
        private const val MIB = 1024L * 1024L

        /** An image file to receive. */
        val IMAGE = SizeLimit(confirm = 10 * MIB, hard = 50 * MIB)

        /** The body of a Markdown, HTML or SVG document. */
        val DOCUMENT = SizeLimit(confirm = 1 * MIB, hard = 8 * MIB)
    }
}

/** The size check before receiving. */
sealed interface SizeVerdict {
    /** Within the confirm size: open it. */
    data class Open(
        val size: ULong,
    ) : SizeVerdict

    /** Over the confirm size and within the hard limit: show [size] and ask first. */
    data class Confirm(
        val size: ULong,
    ) : SizeVerdict

    /** Over the hard limit: do not open it. */
    data class TooLarge(
        val size: ULong,
    ) : SizeVerdict

    /**
     * The server gave no size: there is nothing to confirm, so it is received with the hard limit
     * checked on the counted bytes only, and the screen says that the size is unknown.
     */
    data object Unknown : SizeVerdict
}

/** How a piece that a read returned ends the reading. */
object ReadEnd {
    /**
     * After a sequential read (`read(maxLen)`) that asked for [asked] bytes and got [got]: a short
     * piece is not the end (it is what one server answer carried), an empty piece for a positive
     * ask is.
     */
    fun afterPiece(
        asked: Long,
        got: Int,
    ): Boolean {
        require(asked > 0)
        return got == 0
    }

    /**
     * After a range read (`readAt(offset, len)`) that asked for [asked] bytes and got [got]: it is
     * short only at the end of the file, so a short piece (also an empty one) is the end.
     */
    fun afterRange(
        asked: Long,
        got: Int,
    ): Boolean {
        require(asked > 0)
        return got < asked
    }

    /**
     * The limit to ask `readAll` for, so that a file over [hard] shows itself: `readAll` gives at
     * most the limit's bytes and does not tell that there were more.
     */
    fun readAllLimit(hard: Long): ULong = hard.toULong() + 1u

    /** Whether what `readAll` returned with [readAllLimit] of [hard] is past [hard]. */
    fun readAllIsPast(
        hard: Long,
        got: Int,
    ): Boolean = got > hard
}
