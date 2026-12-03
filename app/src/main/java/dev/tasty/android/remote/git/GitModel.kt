package dev.tasty.android.remote.git

/*
 * What the remote Git views give, read from Git's machine formats. The names and meanings follow
 * the desktop app's Git results where they share one; what a phone screen needs besides (both
 * status letters, the old path of a rename, the lock and prune reasons) is kept as Git gave it.
 */

/** One path of `git status --porcelain=v2`. */
data class StatusEntry(
    /** The record: tracked, renamed or copied, unmerged, untracked, ignored. */
    val record: StatusRecord,
    /** The index letter (`X`), `.` when unchanged; `?` or `!` for untracked and ignored paths. */
    val index: Char,
    /** The work tree letter (`Y`), as [index]. */
    val workTree: Char,
    /** The path, relative to the top of the work tree, as Git's bytes read as UTF-8. */
    val path: String,
    /** The path before a rename or copy; null for the other records. */
    val origPath: String? = null,
    /**
     * Git's bytes of [path] and [origPath] are UTF-8; when not, they have replacement characters
     * and name no file, so they are not handed back to Git.
     */
    val pathsAreUtf8: Boolean = true,
) {
    /** The two letters as Git gives them (`XY`). */
    val xy: String get() = "$index$workTree"

    /**
     * One status for the path, chosen as the desktop app chooses it: a conflict first, then a new
     * file in the index, an untracked file, a deletion, a rename, and any other change.
     */
    val status: FileStatus
        get() =
            when {
                record == StatusRecord.Unmerged -> FileStatus.Conflicted
                index == 'A' -> FileStatus.Added
                record == StatusRecord.Untracked -> FileStatus.Untracked
                index == 'D' || workTree == 'D' -> FileStatus.Deleted
                index == 'R' || workTree == 'R' -> FileStatus.Renamed
                else -> FileStatus.Modified
            }
}

/** The kinds of status records. */
enum class StatusRecord {
    /** `1`: a tracked path changed. */
    Changed,

    /** `2`: a tracked path renamed or copied. */
    RenamedOrCopied,

    /** `u`: an unmerged path. */
    Unmerged,

    /** `?`: an untracked path. */
    Untracked,

    /** `!`: an ignored path. */
    Ignored,
}

/** The desktop app's one status for a path. */
enum class FileStatus { Modified, Added, Deleted, Renamed, Untracked, Conflicted }

/** The branch headers of `git status --porcelain=v2 --branch`. */
data class BranchInfo(
    /** The commit checked out; null before the first commit (`(initial)`). */
    val oid: String?,
    /** The branch's short name; null when detached. */
    val head: String?,
    /** The upstream branch, when there is one. */
    val upstream: String?,
    /** Commits ahead of and behind the upstream, when Git gave them. */
    val ahead: Int?,
    val behind: Int?,
)

/** The result of the status view. */
data class GitStatus(
    val branch: BranchInfo,
    val entries: List<StatusEntry>,
    /** The output passed the display limit: the last record may be missing. */
    val truncated: Boolean,
    /**
     * Git is older than 2.36, where the fsmonitor setting is turned off with an empty value; that
     * this runs no hook and reads the whole tree was measured on some versions only, so the screen
     * may say the result could be incomplete.
     */
    val oldGitFsmonitorUnverified: Boolean,
)

/**
 * One commit of the log view. [oidShort] is the first seven characters of [oid]; Git does not
 * promise that they are unique.
 */
data class LogEntry(
    val oid: String,
    val oidShort: String,
    /** The first line of the message. */
    val summary: String,
    /** The author's name. */
    val author: String,
    /** The committer's time, in seconds since 1970 (the desktop app's `time`). */
    val time: Long,
    /** The committer's time zone as Git wrote it (`+0900`). */
    val timeZone: String,
    /**
     * The decorations Git gave, in its order, as written: `HEAD -> main`, `tag: v1`, `origin/main`.
     * Empty when the commit has none.
     */
    val refs: List<String>,
)

/** The result of the log view. */
data class GitLog(
    val entries: List<LogEntry>,
    /** The output passed the display limit; the last record was dropped as it may be cut. */
    val truncated: Boolean,
)

/** The kinds of diff lines. */
enum class DiffLineKind { Context, Addition, Deletion }

/** One line of a hunk, with its line numbers on the old and the new side. */
data class DiffLine(
    val kind: DiffLineKind,
    val content: String,
    val oldLineno: Int?,
    val newLineno: Int?,
)

/** One hunk; [header] is its `@@` line. */
data class DiffHunk(
    val header: String,
    val lines: List<DiffLine>,
)

/** The diff of one file. */
data class DiffData(
    /** The file's path on the new side (the old side for a deleted file). */
    val filePath: String,
    /** The old path when the file was renamed or copied. */
    val oldPath: String? = null,
    val hunks: List<DiffHunk>,
    /** Git said the file is binary; there are no hunks. */
    val binary: Boolean = false,
)

/** The result of a diff view. */
data class GitDiff(
    val files: List<DiffData>,
    /** The output passed the display limit; the last hunk may be cut. */
    val truncated: Boolean,
)

/** One worktree of `git worktree list --porcelain`. */
data class WorktreeEntry(
    /** The last part of [path]. */
    val name: String,
    /** The path as Git gave it (`C:/…` on Windows). */
    val path: String,
    /** Git's bytes of [path] are UTF-8; when not, [path] has replacement characters and names no folder. */
    val pathIsUtf8: Boolean,
    /** The branch's short name; null when detached or bare. */
    val branch: String?,
    /** The first seven characters of `HEAD`; empty for a bare entry, which has none. */
    val oid: String,
    /** The first entry is the main worktree. */
    val isMain: Boolean,
    val bare: Boolean,
    val detached: Boolean,
    val locked: Boolean,
    val lockReason: String?,
    /** Git can prune its administrative files (the worktree's folder is gone, say). */
    val prunable: Boolean,
    val prunableReason: String?,
)

/** The result of the worktree view. */
data class GitWorktrees(
    val entries: List<WorktreeEntry>,
    /**
     * Read without `-z` (Git before 2.36): a path with a line break in it cannot be told apart,
     * so such entries may be wrong.
     */
    val lineBreaksAmbiguous: Boolean,
    /** The output passed the display limit; the last record was dropped. */
    val truncated: Boolean,
)
