package dev.tasty.android.remote.git

/** What the path the screen opened is, for Git. */
sealed interface RepoState {
    /** In a work tree whose top is [toplevel] (Git's path). Every view can run. */
    data class WorkTree(
        val toplevel: String,
        /**
         * Git's bytes of [toplevel] are UTF-8; when not, [toplevel] has replacement characters and
         * names no folder, so it is not handed back to Git.
         */
        val toplevelIsUtf8: Boolean = true,
    ) : RepoState

    /**
     * In a repository without a work tree: a bare one ([bare]) or inside its `.git` folder. The
     * log and commit diffs run; status and uncommitted diffs are off.
     */
    data class NoWorkTree(
        val bare: Boolean,
    ) : RepoState

    /** Git refused it, or the path is not one; [reason] says which. */
    data class Refused(
        val reason: RepoRefusal,
    ) : RepoState
}

/** Why Git could not use the path. */
enum class RepoRefusal {
    /** The path does not exist. */
    PathMissing,

    /** The path cannot be read (permission). */
    PathDenied,

    /** The path is not a folder. */
    NotAFolder,

    /** Neither the path nor a folder above it is a repository. */
    NotARepository,

    /** Git refuses the repository: another user owns it and `safe.directory` does not list it. */
    UnsafeOwnership,

    /** Another failure; the remote's text is shown as it is. */
    Other,
}

/** Which views a repository state lets run. */
fun RepoState.allows(view: GitView): Boolean =
    when (this) {
        is RepoState.WorkTree -> true
        is RepoState.NoWorkTree -> view == GitView.Log || view == GitView.Worktrees
        is RepoState.Refused -> false
    }

/**
 * Places Git's failures by their text in the C locale (the commands set `LC_ALL=C`; on Windows,
 * Git for Windows writes the same English texts). The exit status alone does not tell them apart:
 * Git ends with 128 for all.
 */
object GitRepoJudge {
    /**
     * The state from the repository command ([GitCommands.repository]): its stdout, whether it
     * exited with 0, and its stderr. It prints `true`/`false` twice (bare, inside a work tree) and
     * then the top; outside a work tree the last fails after the first two.
     *
     * The top is every byte after the first two lines but the line end Git wrote after it (the
     * same as theirs: LF, or CR LF), so a top whose name holds a line break or ends with a CR
     * is kept whole.
     */
    fun judge(
        stdout: ByteArray,
        exitedWithZero: Boolean,
        stderr: ByteArray,
    ): RepoState {
        val firstEnd = stdout.indexOf(LINE_FEED)
        val secondEnd = if (firstEnd < 0) -1 else stdout.indexOfFrom(LINE_FEED, firstEnd + 1)
        val firstRaw = text(stdout.copyOfRange(0, if (firstEnd < 0) stdout.size else firstEnd))
        val bare = firstRaw.trimEnd('\r')
        val inside =
            if (firstEnd < 0) {
                null
            } else {
                text(stdout.copyOfRange(firstEnd + 1, if (secondEnd < 0) stdout.size else secondEnd)).trimEnd('\r')
            }
        if (exitedWithZero && inside == "true" && secondEnd >= 0) {
            val end = if (firstRaw.endsWith('\r')) byteArrayOf(CARRIAGE_RETURN, LINE_FEED) else byteArrayOf(LINE_FEED)
            var top = stdout.copyOfRange(secondEnd + 1, stdout.size)
            if (top.size >= end.size && top.copyOfRange(top.size - end.size, top.size).contentEquals(end)) {
                top = top.copyOfRange(0, top.size - end.size)
            }
            if (top.isNotEmpty()) return RepoState.WorkTree(text(top), isUtf8(top))
        }
        if ((bare == "true" || bare == "false") && inside == "false") {
            return RepoState.NoWorkTree(bare == "true")
        }
        return RepoState.Refused(refusal(stderr))
    }

    /** The reason a failed command gives in its stderr. */
    fun refusal(stderr: ByteArray): RepoRefusal {
        val t = text(stderr)
        return when {
            "detected dubious ownership" in t || "unsafe repository" in t -> RepoRefusal.UnsafeOwnership
            "cannot change to" in t && "No such file or directory" in t -> RepoRefusal.PathMissing
            "cannot change to" in t && "Permission denied" in t -> RepoRefusal.PathDenied
            "cannot change to" in t && "Not a directory" in t -> RepoRefusal.NotAFolder
            "not a git repository" in t -> RepoRefusal.NotARepository
            else -> RepoRefusal.Other
        }
    }

    /** Whether a log failure is only that the branch has no commits yet (an empty log). */
    fun noCommitsYet(stderr: ByteArray): Boolean = "does not have any commits yet" in text(stderr)

    /**
     * Whether Git did not know an option: it ends with 129 and says `unknown switch`,
     * `unknown option` or `Unknown option`, then prints its usage.
     */
    fun unknownOption(
        code: Int,
        stderr: ByteArray,
    ): Boolean {
        val t = text(stderr)
        return code == 129 && ("unknown switch" in t || "unknown option" in t || "Unknown option" in t)
    }

    /**
     * Whether the option Git refused (with [unknownOption]) is `-z`: Git's line about the refused
     * option says unknown switch, quoting `z`. Git says unknown option for a long option of the
     * subcommand, and Unknown option for one before the subcommand; it stops at the first one.
     * The shell may write before Git (Windows PowerShell 5.1 writes a profile error first), so
     * Git's line is looked for among the lines, not taken as the first.
     */
    fun unknownNulSwitch(stderr: ByteArray): Boolean {
        val lines = text(stderr).lineSequence().map { it.trimEnd('\r') }
        val refused = lines.firstOrNull { it.startsWith("error: unknown ") || it.startsWith("Unknown option: ") }
        return refused == "error: unknown switch `z'"
    }
}

private const val LINE_FEED = '\n'.code.toByte()
private const val CARRIAGE_RETURN = '\r'.code.toByte()

private fun ByteArray.indexOfFrom(
    byte: Byte,
    from: Int,
): Int {
    for (i in from until size) {
        if (this[i] == byte) return i
    }
    return -1
}
