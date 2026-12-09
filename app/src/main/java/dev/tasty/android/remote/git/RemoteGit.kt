package dev.tasty.android.remote.git

import androidx.annotation.WorkerThread
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.Registered
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshDiagnosis
import dev.tasty.android.net.SshFolder
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.SshProfiles
import dev.tasty.android.net.StopReason
import uniffi.tasty_net.SshPurposeInput
import java.time.Duration

/** Which reading a command's connection value comes from. */
enum class InspectUse { Probe, Command }

/** A reading of the configuration for one command. */
sealed interface Inspected {
    /** The connection value; null when the reading cannot stand for one (no target, refused, in part). */
    data class Value(
        val value: ConnectionValue?,
    ) : Inspected

    /** A later reading began, or the registration changed, before this one came back: dropped. */
    data object Late : Inspected

    /** The user cancelled the registration the reading waited on: as an open the user cancelled. */
    data object Cancelled : Inspected
}

/** What [RemoteGit] needs of the app; [GitBackend.of] is the real one. */
interface GitBackend {
    /** The shell value of profile [profileId], or null when there is no such profile. */
    @WorkerThread
    fun shellOf(profileId: String): ProfileShell?

    /** The app's config generation now. */
    @WorkerThread
    fun configGeneration(): ULong

    /** The library's reading for [command] of [profileId], at config generation [generation]. */
    @WorkerThread
    fun inspect(
        owner: SshOwner,
        profileId: String,
        command: String,
        use: InspectUse,
        generation: ULong,
    ): Inspected

    /** Opens [command] on [profileId] with the app's time [limit]. */
    @WorkerThread
    fun exec(
        owner: SshOwner,
        profileId: String,
        command: String,
        limit: Duration,
    ): OpenResult<ExecSource>

    companion object {
        /**
         * The app's: shells from [profiles], generations from [folder], readings and commands
         * through [connections]. The probe and the Git commands have a diagnosis each, as a
         * diagnosis keeps only its last reading: within each, a later reading makes an earlier
         * one late. [started] is given each reading's registration attempt with its owner.
         */
        fun of(
            connections: SshConnections,
            profiles: SshProfiles,
            folder: SshFolder,
            started: (SshOwner, SshConnections.Attempt<Registered>) -> Unit = { _, _ -> },
        ): GitBackend =
            object : GitBackend {
                private val probes = SshDiagnosis.of(connections)
                private val commands = SshDiagnosis.of(connections)

                override fun shellOf(profileId: String) = profiles.get(profileId)?.shell

                override fun configGeneration() = folder.readConfig().generation

                override fun inspect(
                    owner: SshOwner,
                    profileId: String,
                    command: String,
                    use: InspectUse,
                    generation: ULong,
                ): Inspected {
                    val diagnosis = if (use == InspectUse.Probe) probes else commands
                    val purpose = SshPurposeInput.Exec(command)
                    return when (val result = diagnosis.run(owner, profileId, purpose) { started(owner, it) }) {
                        null -> {
                            Inspected.Late
                        }

                        is SshDiagnosis.Result.ForTarget -> {
                            Inspected.Value(ConnectionValue.of(result.record, generation))
                        }

                        is SshDiagnosis.Result.WithoutTarget -> {
                            if (result.stopped == StopReason.UserCancel) Inspected.Cancelled else Inspected.Value(null)
                        }
                    }
                }

                override fun exec(
                    owner: SshOwner,
                    profileId: String,
                    command: String,
                    limit: Duration,
                ): OpenResult<ExecSource> =
                    when (val opened = connections.openExec(owner, profileId, command, limit).await()) {
                        is OpenResult.Opened -> OpenResult.Opened(ExecSource.of(opened.value))
                        is OpenResult.Failed -> opened
                        is OpenResult.Stopped -> opened
                    }
            }
    }
}

/** What a Git call gives. [run] is the raw output of the command it ran, when one ran. */
sealed interface GitOutcome<out T> {
    data class Ok<T>(
        val value: T,
        val run: RunOutput,
    ) : GitOutcome<T>

    data class Failed(
        val fault: GitFault,
        val run: RunOutput? = null,
    ) : GitOutcome<Nothing>

    /** A newer call or a change made this one's result stale; it is dropped. */
    data object Late : GitOutcome<Nothing>
}

/** What [RemoteGit.probe] gives. */
sealed interface ProbeOutcome {
    data class Ready(
        val result: ProbeResult,
    ) : ProbeOutcome

    data class Failed(
        val fault: GitFault,
    ) : ProbeOutcome

    data object Late : ProbeOutcome
}

/**
 * The remote Git of one screen: it probes the profile's shell once (kept in [memory]), checks
 * that each Git command reaches the host the probe ran on, runs the command and reads its output.
 * The calls block on the network: call them off the UI thread. One screen's calls run one at a
 * time: a later call's reading makes an earlier call's reading late ([GitOutcome.Late]).
 *
 * Paths are Git's: a folder from Explorer goes through [gitPathOf] first, a worktree to Explorer
 * through [sftpPathOf].
 */
class RemoteGit(
    private val backend: GitBackend,
    private val memory: ProbeMemory,
) {
    /**
     * The probe of [profileId]: the kept one when it was found for the profile's shell value and the
     * config generation now, else a new one. A probe whose own reading cannot stand for a connection
     * gives [UnavailableReason.TargetDiffers]: no command could be matched to it.
     */
    @WorkerThread
    fun probe(
        owner: SshOwner,
        profileId: String,
    ): ProbeOutcome {
        val shell =
            backend.shellOf(profileId) ?: return ProbeOutcome.Failed(GitFault.Open(OpenFailure.ProfileMissing))
        val generation = backend.configGeneration()
        val kept = memory.get(profileId, shell)
        if (kept != null && kept.connection.configGeneration == generation) return ProbeOutcome.Ready(kept)
        val number = memory.begin(profileId)
        val command = ShellProbe.commandFor(shell)
        val connection =
            when (val read = backend.inspect(owner, profileId, command, InspectUse.Probe, generation)) {
                Inspected.Late -> {
                    return ProbeOutcome.Late
                }

                is Inspected.Value -> {
                    read.value ?: return ProbeOutcome.Failed(GitFault.Unavailable(UnavailableReason.TargetDiffers))
                }

                Inspected.Cancelled -> {
                    return ProbeOutcome.Failed(gitFault(StopReason.UserCancel))
                }
            }
        val output =
            when (val opened = backend.exec(owner, profileId, command, CommandKind.Probe.timeLimit)) {
                is OpenResult.Opened -> GitRun.collect(opened.value, CommandKind.Probe.displayLimit)
                is OpenResult.Failed -> return ProbeOutcome.Failed(gitFault(opened.failure))
                is OpenResult.Stopped -> return ProbeOutcome.Failed(gitFault(opened.reason))
            }
        // The markers decide, not the exit status: only a command that did not run through fails here.
        gitFault(output)?.takeUnless { it is GitFault.Exit }?.let { return ProbeOutcome.Failed(it) }
        val result = ProbeResult(ShellProbe.read(output.stdout, ShellProbe.chosen(shell)), shell, connection)
        val stored = memory.keep(profileId, number, result, backend.shellOf(profileId), backend.configGeneration())
        return if (stored) ProbeOutcome.Ready(result) else ProbeOutcome.Late
    }

    /**
     * The command a diagnosis of the Git screen is to read: the probe's while no probe result is
     * kept for the profile's shell value, else [request]'s, built as it would be sent.
     */
    @WorkerThread
    fun diagnosisCommand(
        profileId: String,
        request: (GitCommands) -> CommandBuild,
    ): String? {
        val shell = backend.shellOf(profileId) ?: return null
        val probe = memory.get(profileId, shell) ?: return ShellProbe.commandFor(shell)
        val commands = commandsOf(probe) ?: return ShellProbe.commandFor(shell)
        return (request(commands) as? CommandBuild.Ok)?.command?.text
    }

    /** Whether the path is in a repository, and which views it allows. */
    @WorkerThread
    fun repository(
        owner: SshOwner,
        profileId: String,
        path: String,
    ): GitOutcome<RepoState> =
        execute(owner, profileId) { it.repository(path) }.then { output, _ ->
            GitOutcome.Ok(GitRepoJudge.judge(output.stdout, exitCode(output) == 0L, output.stderr), output)
        }

    @WorkerThread
    fun status(
        owner: SshOwner,
        profileId: String,
        path: String,
    ): GitOutcome<GitStatus> =
        execute(owner, profileId) { it.status(path) }.then { output, version ->
            parsedOrRefused(output) { parseStatus(output.stdout, output.stdoutCut, !version.booleanFsmonitor) }
        }

    @WorkerThread
    fun log(
        owner: SshOwner,
        profileId: String,
        path: String,
    ): GitOutcome<GitLog> =
        execute(owner, profileId) { it.log(path) }.then { output, _ ->
            if (exitCode(output) != 0L && GitRepoJudge.noCommitsYet(output.stderr)) {
                GitOutcome.Ok(GitLog(emptyList(), truncated = false), output)
            } else {
                parsedOrRefused(output) { parseLog(output.stdout, output.stdoutCut) }
            }
        }

    /**
     * The uncommitted diff of a status [entry] of the work tree [worktree] ([repository]'s state
     * of the path the status ran at, which may be a folder below the top); [hasHead] is false
     * before the first commit. An untracked entry shows the whole file as added lines. An entry
     * whose paths, or a top whose path, were not UTF-8 is refused before anything runs: its text
     * names no file.
     */
    @WorkerThread
    fun uncommittedDiff(
        owner: SshOwner,
        profileId: String,
        worktree: RepoState.WorkTree,
        entry: StatusEntry,
        hasHead: Boolean,
    ): GitOutcome<GitDiff> {
        if (!entry.pathsAreUtf8 || !worktree.toplevelIsUtf8) {
            return GitOutcome.Failed(GitFault.Refused(Rejection.Character))
        }
        val untracked = entry.record == StatusRecord.Untracked
        val build = { c: GitCommands ->
            if (untracked) {
                c.untrackedDiff(worktree.toplevel, entry.path)
            } else {
                c.uncommittedDiff(worktree.toplevel, entry.path, entry.origPath, hasHead)
            }
        }
        return execute(owner, profileId, build).then { output, _ ->
            // Against nothing, Git ends with 1 when it wrote the file's diff; 1 with nothing
            // written is a failure, such as a file that went away.
            val differs = untracked && exitCode(output) == 1L && output.stdout.isNotEmpty()
            parsedOrRefused(output, exitOk = differs) {
                val parsed = parseDiff(output.stdout, output.stdoutCut)
                if (untracked) namedAsAsked(parsed, entry.path) else parsed
            }
        }
    }

    // The untracked file was named from the top (`./<path>`), and a header-only diff of an empty
    // file may not read back whole: its one file is shown as the status path [path].
    private fun namedAsAsked(
        parsed: Parsed<GitDiff>,
        path: String,
    ): Parsed<GitDiff> {
        if (parsed !is Parsed.Ok) return parsed
        val files = parsed.value.files
        val named =
            if (files.size == 1) {
                listOf(files.single().copy(filePath = path))
            } else {
                // One asked path gives one file; were it not one, only the `./` is taken off.
                files.map { it.copy(filePath = it.filePath.removePrefix("./")) }
            }
        return Parsed.Ok(parsed.value.copy(files = named))
    }

    @WorkerThread
    fun commitDiff(
        owner: SshOwner,
        profileId: String,
        path: String,
        oid: String,
    ): GitOutcome<GitDiff> =
        execute(owner, profileId) { it.commitDiff(path, oid) }.then { output, _ ->
            parsedOrRefused(output) { parseDiff(output.stdout, output.stdoutCut) }
        }

    /**
     * The worktree list: with `-z` where the version has it; when Git refuses only `-z`, read again
     * without it (paths with line breaks then cannot be told apart). A Git that refuses another of
     * the command's options, or the list without `-z`, gives [GitFault.WorktreesUnsupported] and is
     * not asked again.
     */
    @WorkerThread
    fun worktrees(
        owner: SshOwner,
        profileId: String,
        path: String,
    ): GitOutcome<GitWorktrees> {
        val first = execute(owner, profileId) { it.worktrees(path) }
        if (first !is Executed.Ran) return first.then { o, v -> readWorktrees(o, v.worktreeNul) }
        val nul = first.version.worktreeNul
        if (!unknownOption(first.output)) return readWorktrees(first.output, nul)
        if (!(nul && GitRepoJudge.unknownNulSwitch(first.output.stderr))) {
            return GitOutcome.Failed(GitFault.WorktreesUnsupported, first.output)
        }
        val second = execute(owner, profileId) { it.worktrees(path, nul = false) }
        if (second is Executed.Ran && unknownOption(second.output)) {
            return GitOutcome.Failed(GitFault.WorktreesUnsupported, second.output)
        }
        return second.then { o, _ -> readWorktrees(o, nul = false) }
    }

    private fun readWorktrees(
        output: RunOutput,
        nul: Boolean,
    ): GitOutcome<GitWorktrees> = parsedOrRefused(output) { parseWorktrees(output.stdout, nul, output.stdoutCut) }

    private fun unknownOption(output: RunOutput): Boolean {
        val code = exitCode(output) ?: return false
        return GitRepoJudge.unknownOption(code.toInt(), output.stderr)
    }

    /**
     * A ran command's result, or the fault of its exit: Git's refusal of the path first. [exitOk]
     * takes the exit as a result whatever its code, for a command whose code is not a failure.
     */
    private inline fun <T> parsedOrRefused(
        output: RunOutput,
        exitOk: Boolean = false,
        parse: () -> Parsed<T>,
    ): GitOutcome<T> {
        val code = exitCode(output)
        if (code != 0L && !output.stdoutCut && !exitOk) {
            val refusal = GitRepoJudge.refusal(output.stderr)
            val fault = if (refusal == RepoRefusal.Other) GitFault.Exit(code ?: -1) else GitFault.Repository(refusal)
            return GitOutcome.Failed(fault, output)
        }
        return when (val parsed = parse()) {
            is Parsed.Ok -> GitOutcome.Ok(parsed.value, output)
            is Parsed.Unreadable -> GitOutcome.Failed(GitFault.Unreadable(parsed.what), output)
            Parsed.CombinedDiff -> GitOutcome.Failed(GitFault.CombinedDiff, output)
        }
    }

    /** What [execute] gives. */
    private sealed interface Executed {
        /** The command ran to an end with an exit status (any) or a cut at the display limit. */
        data class Ran(
            val output: RunOutput,
            val version: GitVersion,
        ) : Executed

        data class Failed(
            val fault: GitFault,
            val output: RunOutput?,
        ) : Executed

        data object Late : Executed
    }

    private inline fun <T> Executed.then(read: (RunOutput, GitVersion) -> GitOutcome<T>): GitOutcome<T> =
        when (this) {
            is Executed.Ran -> read(output, version)
            is Executed.Failed -> GitOutcome.Failed(fault, output)
            Executed.Late -> GitOutcome.Late
        }

    private fun commandsOf(probe: ProbeResult): GitCommands? {
        val shell = (probe.finding.shell as? Probed.Known)?.value ?: return null
        val version = probe.finding.version ?: return null
        return GitCommands(shell, (probe.finding.path as? Probed.Known)?.value, version)
    }

    /**
     * Probes (or takes the kept probe), builds the command, checks that its reading reaches the
     * probe's hosts at the probe's config generation and that the generation is still that one
     * after the reading, runs it and reads it to its end. A probe found at an older config
     * generation is probed again once.
     */
    private fun execute(
        owner: SshOwner,
        profileId: String,
        build: (GitCommands) -> CommandBuild,
    ): Executed {
        repeat(2) {
            val probe =
                when (val p = probe(owner, profileId)) {
                    is ProbeOutcome.Ready -> p.result
                    is ProbeOutcome.Failed -> return Executed.Failed(p.fault, null)
                    ProbeOutcome.Late -> return Executed.Late
                }
            val ready = GitUse.views(probe, probe.connection)
            if (ready is Availability.Unavailable) return Executed.Failed(GitFault.Unavailable(ready.reason), null)
            val commands =
                commandsOf(probe) ?: return Executed.Failed(GitFault.Unavailable(UnavailableReason.ShellUnknown), null)
            val command =
                when (val built = build(commands)) {
                    is CommandBuild.Ok -> built.command
                    is CommandBuild.Refused -> return Executed.Failed(GitFault.Refused(built.rejection), null)
                }
            val generation = backend.configGeneration()
            if (generation != probe.connection.configGeneration) {
                memory.forget(profileId)
                return@repeat
            }
            val value =
                when (val read = backend.inspect(owner, profileId, command.text, InspectUse.Command, generation)) {
                    Inspected.Late -> return Executed.Late
                    Inspected.Cancelled -> return Executed.Failed(gitFault(StopReason.UserCancel), null)
                    is Inspected.Value -> read.value
                }
            val use = GitUse.views(probe, value)
            if (use is Availability.Unavailable) return Executed.Failed(GitFault.Unavailable(use.reason), null)
            // The open reads the configuration again: one the app changed during the reading may
            // send the command elsewhere.
            if (backend.configGeneration() != generation) {
                return Executed.Failed(GitFault.Unavailable(UnavailableReason.TargetDiffers), null)
            }
            val output =
                when (val opened = backend.exec(owner, profileId, command.text, command.kind.timeLimit)) {
                    is OpenResult.Opened -> GitRun.collect(opened.value, command.kind.displayLimit)
                    is OpenResult.Failed -> return Executed.Failed(gitFault(opened.failure), null)
                    is OpenResult.Stopped -> return Executed.Failed(gitFault(opened.reason), null)
                }
            val fault = gitFault(output)
            if (fault != null && fault !is GitFault.Exit) return Executed.Failed(fault, output)
            return Executed.Ran(output, checkNotNull(probe.finding.version))
        }
        return Executed.Failed(GitFault.Unavailable(UnavailableReason.TargetDiffers), null)
    }
}
