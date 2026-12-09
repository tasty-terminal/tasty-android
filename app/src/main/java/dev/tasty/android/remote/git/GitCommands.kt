package dev.tasty.android.remote.git

import java.time.Duration

/** The four views of the Git screen. */
enum class GitView { Status, Log, Diff, Worktrees }

/** A Git version, from `git version 2.55.0.windows.2` and the like. */
data class GitVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<GitVersion> {
    override fun compareTo(other: GitVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    /** The app's common arguments need it: `--no-optional-locks` came in 2.15. */
    val supported: Boolean get() = this >= MINIMUM

    /** `core.fsmonitor` takes a boolean from 2.36; before, `false` would name a hook. */
    val booleanFsmonitor: Boolean get() = this >= V2_36

    /** `git worktree list -z` came in 2.36. */
    val worktreeNul: Boolean get() = this >= V2_36

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        val MINIMUM = GitVersion(2, 15, 0)
        val V2_36 = GitVersion(2, 36, 0)
        private val LINE = Regex("""^git version (\d+)\.(\d+)(?:\.(\d+))?\b.*$""")

        /** Reads one `git version …` line; null for anything else. */
        fun parse(line: String): GitVersion? {
            val m = LINE.matchEntire(line.trim()) ?: return null
            return GitVersion(
                m.groupValues[1].toIntOrNull() ?: return null,
                m.groupValues[2].toIntOrNull() ?: return null,
                m.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: return null,
            )
        }
    }
}

/**
 * The kinds of remote commands, each with the app's time limit (the connection layer stops the
 * command with `AppTimeout` past it) and its display limit (the bytes of stdout the screen takes;
 * past it the app stops the command with `DisplayLimit` and shows what came as cut).
 */
enum class CommandKind(
    val timeLimit: Duration,
    val displayLimit: Int,
) {
    /** The shell probe, with `git --version`. */
    Probe(Duration.ofSeconds(20), 16 * 1024),

    /** Whether the path is in a repository, and where its top is. */
    Repository(Duration.ofSeconds(20), 64 * 1024),
    Status(Duration.ofSeconds(60), 8 * 1024 * 1024),
    Log(Duration.ofSeconds(60), 4 * 1024 * 1024),
    Diff(Duration.ofSeconds(60), 4 * 1024 * 1024),
    Worktrees(Duration.ofSeconds(30), 1024 * 1024),
    ;

    companion object {
        /** The stderr the app keeps of any command, to place a failure and to show as the remote's text. */
        const val STDERR_LIMIT = 64 * 1024
    }
}

/** A command the screen can send: its kind and its full text. */
data class GitCommand(
    val kind: CommandKind,
    val text: String,
)

/** What a command builder gives. */
sealed interface CommandBuild {
    data class Ok(
        val command: GitCommand,
    ) : CommandBuild

    /** The path or another value cannot be handed through the shell. */
    data class Refused(
        val rejection: Rejection,
    ) : CommandBuild
}

/**
 * The Git commands of the views. Each runs as `git <common> -C <path> <view>`: the common part is
 * `--no-optional-locks` (a read takes no index lock), `-c core.quotepath=false` (paths as bytes),
 * fsmonitor off (`-c core.fsmonitor=false` from 2.36, the empty value before, which runs no hook)
 * and `--literal-pathspecs` (a path is a path, not a pattern). Outputs are machine formats; the log
 * and the diffs add `--no-ext-diff --no-textconv --no-color`, so no program of the repository's runs.
 */
class GitCommands(
    private val shell: ShellKind,
    private val scheme: PathScheme?,
    private val version: GitVersion,
) {
    private fun common(): List<GitArg> =
        listOf(
            "--no-optional-locks",
            "-c",
            "core.quotepath=false",
            "-c",
            if (version.booleanFsmonitor) "core.fsmonitor=false" else "core.fsmonitor=",
            "--literal-pathspecs",
        ).map(GitArg::Fixed)

    private fun build(
        kind: CommandKind,
        repo: String,
        vararg rest: GitArg,
    ): CommandBuild {
        val args = common() + GitArg.Fixed("-C") + GitArg.Value(repo) + rest.toList()
        return when (val built = RemoteShell.command(shell, scheme, args)) {
            is BuiltCommand.Ok -> CommandBuild.Ok(GitCommand(kind, built.command))
            is BuiltCommand.Refused -> CommandBuild.Refused(built.rejection)
        }
    }

    private fun fixed(vararg parts: String): Array<GitArg> = parts.map { GitArg.Fixed(it) }.toTypedArray()

    /**
     * Whether [repo] is in a repository: prints whether it is bare, whether it is in a work tree,
     * and the top of the work tree (that last one fails outside a work tree, after the first two).
     */
    fun repository(repo: String) =
        build(
            CommandKind.Repository,
            repo,
            *fixed("rev-parse", "--is-bare-repository", "--is-inside-work-tree", "--show-toplevel"),
        )

    fun status(repo: String) =
        build(CommandKind.Status, repo, *fixed("status", "--porcelain=v2", "-z", "--branch", "--untracked-files=all"))

    fun log(repo: String) =
        build(
            CommandKind.Log,
            repo,
            *fixed(
                "log",
                "-z",
                "--pretty=raw",
                "--decorate=short",
                "--no-show-signature",
                "--no-color",
                "--no-ext-diff",
                "--no-textconv",
                "--max-count=$LOG_COUNT",
            ),
        )

    /**
     * The uncommitted changes of [file] (and its old path [oldFile] for a rename), against `HEAD`
     * as the desktop app compares: the index and the work tree together. Before the first commit
     * ([hasHead] false) there is no `HEAD`, so the staged content is shown (`--cached`).
     *
     * The command runs at [toplevel], the top of the work tree: status gives paths relative to it,
     * while Git reads a path given to `diff` relative to the folder it runs in.
     */
    fun uncommittedDiff(
        toplevel: String,
        file: String,
        oldFile: String?,
        hasHead: Boolean,
    ): CommandBuild {
        val base = if (hasHead) GitArg.Fixed("HEAD") else GitArg.Fixed("--cached")
        val paths = listOfNotNull(oldFile, file).map(GitArg::Value)
        return build(
            CommandKind.Diff,
            toplevel,
            *fixed("diff", *DIFF_FLAGS, "-M"),
            base,
            GitArg.Fixed("--"),
            *paths.toTypedArray(),
        )
    }

    /**
     * The whole of the untracked [file] as added lines: Git compares it with nothing
     * (`diff --no-index` against `/dev/null`). Run at [toplevel], where status paths start. Git
     * ends this with 1 when the file has content to show, as `--exit-code` does. The path is given
     * from the top as `./<path>`: Git reads a lone `-` there as standard input.
     */
    fun untrackedDiff(
        toplevel: String,
        file: String,
    ): CommandBuild =
        build(
            CommandKind.Diff,
            toplevel,
            *fixed("diff", *DIFF_FLAGS, "--no-index", "--", NULL_FILE),
            GitArg.Value(fromTop(file)),
        )

    /** [path] from the top, `./` put before it unless it has it or starts at a root. */
    private fun fromTop(path: String): String {
        val rooted = path.startsWith("/") || path.startsWith("\\") || DRIVE.containsMatchIn(path)
        return if (rooted || path.startsWith("./")) path else "./$path"
    }

    /** The changes of commit [oid] against its first parent (a root commit against nothing). */
    fun commitDiff(
        repo: String,
        oid: String,
    ): CommandBuild {
        if (!isOid(oid)) return CommandBuild.Refused(Rejection.Character)
        return build(
            CommandKind.Diff,
            repo,
            *fixed("show", "--format=", *DIFF_FLAGS, "-M", "-m", "--first-parent", oid, "--"),
        )
    }

    /** The worktree list, NUL-separated where Git can ([nul]). */
    fun worktrees(
        repo: String,
        nul: Boolean = version.worktreeNul,
    ) = build(
        CommandKind.Worktrees,
        repo,
        *fixed("worktree", "list", "--porcelain", *(if (nul) arrayOf("-z") else emptyArray())),
    )

    companion object {
        /** The most commits the log view asks for. */
        const val LOG_COUNT = 1000

        /**
         * The prefixes are fixed so that the parser's `a/`/`b/` hold whatever `diff.mnemonicPrefix`
         * or `diff.noprefix` the remote sets.
         */
        private val DIFF_FLAGS =
            arrayOf("--no-color", "--no-ext-diff", "--no-textconv", "--src-prefix=a/", "--dst-prefix=b/")

        /** The empty side of an untracked file's diff; Git for Windows takes the same name. */
        private const val NULL_FILE = "/dev/null"

        /** A Windows drive at the start of a path, `C:`. */
        private val DRIVE = Regex("^[A-Za-z]:")
    }
}

/**
 * The SFTP path of a folder, as Git takes it: on a host whose scheme is known to be [PathScheme.Drive]
 * the leading slash of `/C:/…` is taken off; otherwise the path is given as it is. A path's form
 * never decides the scheme.
 */
fun gitPathOf(
    sftpPath: String,
    scheme: PathScheme?,
): String = if (scheme == PathScheme.Drive && DRIVE_SFTP.matches(sftpPath.take(4))) sftpPath.substring(1) else sftpPath

/**
 * The SFTP path of a path Git gave, or null when it cannot be one: on a [PathScheme.Drive] host
 * `C:/…` becomes `/C:/…`; a path whose bytes were not UTF-8 ([utf8] false), or a host whose scheme
 * is not known, gives null.
 */
fun sftpPathOf(
    gitPath: String,
    scheme: PathScheme?,
    utf8: Boolean,
): String? {
    if (!utf8) return null
    return when (scheme) {
        PathScheme.Drive -> if (DRIVE_GIT.matches(gitPath.take(3))) "/$gitPath" else null
        PathScheme.Posix -> gitPath.takeIf { it.startsWith("/") }
        null -> null
    }
}

private val DRIVE_SFTP = Regex("^/[A-Za-z]:(/.*)?$")
private val DRIVE_GIT = Regex("^[A-Za-z]:(/.*)?$")
