package dev.tasty.android.remote.git

import dev.tasty.android.core.ProfileShell

/** One item of a probe: found, or not known. */
sealed interface Probed<out T> {
    data class Known<T>(
        val value: T,
    ) : Probed<T>

    /** The marker was missing, came more than once, or held another value. */
    data object Unknown : Probed<Nothing>
}

/** What a probe found; each item stands on its own. */
data class ProbeFinding(
    val shell: Probed<ShellKind>,
    val path: Probed<PathScheme>,
    /** Whether a `git` program is found, read from the marker, never from an exit status. */
    val git: Probed<Boolean>,
    /** The Git version, when exactly one `git version …` line came. */
    val version: GitVersion?,
)

/**
 * The probe: one remote command that tells the shell, how paths are written and whether `git` is
 * there, by marker lines on stdout (`TASTY-SHELL=`, `TASTY-PATH=`, `TASTY-GIT=`), plus Git's
 * version line. The commands are the app's constants, not built from values, and they were
 * measured on the shells: [AUTO] makes each of POSIX sh, PowerShell (5.1 and 7) and cmd give its
 * own markers only; the others are for a profile whose shell is chosen, and give the path and
 * Git markers.
 *
 * How [AUTO] parts: cmd reads single quotes as text, so it runs the part up to the first `&`
 * chain's `exit`; its markers are written `TASTY^-…`, so no other shell's output holds them. A
 * POSIX shell reads `\'` as one character and runs the second part; PowerShell reads `\'…'` as
 * one argument and runs the third. No double quote is used: the Windows command lines drop them.
 * The output of a stray part goes to stderr only.
 *
 * On Windows, `git` is found only when it is the `git.exe` program. A batch file (`git.cmd`,
 * `git.bat`) runs through cmd, which would read `&` and `|` in a value PowerShell hands over
 * unquoted; such a `git` gives `TASTY-GIT=other`, which leaves Git's presence unknown.
 */
object ShellProbe {
    const val AUTO: String =
        "echo '>nul& echo TASTY^-SHELL=cmd& echo TASTY^-PATH=drive& (where git >nul 2>nul && (where git 2>nul | " +
            "findstr /n . | findstr /b /c:1: | findstr /i /e /c:.exe >nul && echo TASTY^-GIT=found|| echo " +
            "TASTY^-GIT=other)|| echo TASTY^-GIT=missing)& git --version 2>nul& exit 0& ' >\$null; echo \\' " +
            ">/dev/null; command -v git >/dev/null 2>&1 && G=found || G=missing; case \$(uname -s 2>/dev/null) " +
            "in MINGW*) P=drive;; CYGWIN*) P=;; MSYS*) P=;; *) P=posix;; esac; echo TASTY-SHELL=posix; case \$P " +
            "in ?*) echo TASTY-PATH=\$P;; esac; echo TASTY-GIT=\$G; case \$G in found) git --version;; esac; " +
            "exit 0; ' >\$null; \$c=@(Get-Command git -CommandType Application -ErrorAction SilentlyContinue)[0]; " +
            "\$x=@(Get-Command git.exe -CommandType Application -ErrorAction SilentlyContinue)[0]; if (-not \$c) " +
            "{\$g=0} elseif (\$IsWindows -eq \$false -or \$c.Path -eq \$x.Path) {\$g=1} else {\$g=2}; echo " +
            "TASTY-SHELL=powershell; if (\$IsWindows -eq \$false) {echo TASTY-PATH=posix} else {echo " +
            "TASTY-PATH=drive}; if (\$g -eq 1) {echo TASTY-GIT=found; git --version} elseif (\$g) {echo " +
            "TASTY-GIT=other} else {echo TASTY-GIT=missing}; exit 0 #'"

    /**
     * For a POSIX shell: Windows POSIX shells (Git Bash: `uname -s` is `MINGW…`) write drive paths,
     * Cygwin and MSYS ones are not known.
     */
    const val POSIX: String =
        "command -v git >/dev/null 2>&1 && G=found || G=missing; case \$(uname -s 2>/dev/null) in MINGW*) P=drive;; " +
            "CYGWIN*) P=;; MSYS*) P=;; *) P=posix;; esac; case \$P in ?*) echo TASTY-PATH=\$P;; esac; " +
            "echo TASTY-GIT=\$G; case \$G in found) git --version;; esac; exit 0"

    /**
     * For PowerShell: `$IsWindows` is false only on PowerShell 7 off Windows. On Windows the `git`
     * PowerShell runs is found only when it is the `git.exe` program: a batch file named `git`
     * would hand the arguments to cmd, which reads `&` and `|` in them.
     */
    const val POWERSHELL: String =
        "\$c=@(Get-Command git -CommandType Application -ErrorAction SilentlyContinue)[0]; " +
            "\$x=@(Get-Command git.exe -CommandType Application -ErrorAction SilentlyContinue)[0]; " +
            "if (-not \$c) {\$g=0} elseif (\$IsWindows -eq \$false -or \$c.Path -eq \$x.Path) {\$g=1} else {\$g=2}; " +
            "if (\$IsWindows -eq \$false) {echo TASTY-PATH=posix} else {echo TASTY-PATH=drive}; " +
            "if (\$g -eq 1) {echo TASTY-GIT=found; git --version} elseif (\$g) {echo TASTY-GIT=other} " +
            "else {echo TASTY-GIT=missing}; exit 0"

    /** For cmd: `git` is found only when the first one `where` lists (the one cmd runs) is an `.exe`. */
    const val CMD: String =
        "echo TASTY^-PATH=drive& (where git >nul 2>nul && (where git 2>nul | findstr /n . | findstr /b /c:1: | " +
            "findstr /i /e /c:.exe >nul && echo TASTY^-GIT=found|| echo TASTY^-GIT=other)|| " +
            "echo TASTY^-GIT=missing)& git --version 2>nul& exit 0"

    /** The probe command for a profile's shell value. */
    fun commandFor(shell: ProfileShell): String =
        when (shell) {
            ProfileShell.AUTO -> AUTO
            ProfileShell.POSIX -> POSIX
            ProfileShell.POWER_SHELL -> POWERSHELL
            ProfileShell.CMD -> CMD
        }

    /** The shell a profile names, or null for `auto`. */
    fun chosen(shell: ProfileShell): ShellKind? =
        when (shell) {
            ProfileShell.AUTO -> null
            ProfileShell.POSIX -> ShellKind.Posix
            ProfileShell.POWER_SHELL -> ShellKind.PowerShell
            ProfileShell.CMD -> ShellKind.Cmd
        }

    /**
     * Reads a probe's stdout. An item is known when its marker line came exactly once with a value
     * of its own; a missing, repeated or unknown value leaves that item unknown and the others as
     * they are. Spaces and a CR around a line are not part of it. [chosen] is the profile's shell,
     * which the shell item then is (its probe has no shell marker).
     */
    fun read(
        stdout: ByteArray,
        chosen: ShellKind?,
    ): ProbeFinding {
        val lines = text(stdout).split('\n').map { it.trim(' ', '\r', '\t') }

        fun <T> item(
            key: String,
            values: Map<String, T>,
        ): Probed<T> {
            val found = lines.filter { it.startsWith("$key=") }.map { it.substringAfter('=') }
            val value = found.singleOrNull()?.let(values::get) ?: return Probed.Unknown
            return Probed.Known(value)
        }

        val shell =
            if (chosen != null) {
                Probed.Known(chosen)
            } else {
                item(
                    "TASTY-SHELL",
                    mapOf("posix" to ShellKind.Posix, "powershell" to ShellKind.PowerShell, "cmd" to ShellKind.Cmd),
                )
            }
        return ProbeFinding(
            shell = shell,
            path = item("TASTY-PATH", mapOf("posix" to PathScheme.Posix, "drive" to PathScheme.Drive)),
            git = item("TASTY-GIT", mapOf("found" to true, "missing" to false)),
            version = lines.mapNotNull(GitVersion::parse).singleOrNull(),
        )
    }
}
