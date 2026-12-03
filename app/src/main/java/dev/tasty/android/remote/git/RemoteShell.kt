package dev.tasty.android.remote.git

/** The shells a remote host runs a command in. */
enum class ShellKind { Posix, PowerShell, Cmd }

/** How the remote names files: POSIX paths, or Windows paths with a drive (`C:/…`). */
enum class PathScheme { Posix, Drive }

/** Why a value cannot be handed to Git through a shell. */
enum class Rejection {
    /** The value is empty. */
    Empty,

    /** A character the shell would change or end the value at. */
    Character,

    /** The value ends with a backslash, which would escape the closing quote. */
    TrailingBackslash,

    /** A fixed part of the app's command holds a character outside the allowed set: a defect. */
    FixedSyntax,
}

/** A part of a Git command. */
sealed interface GitArg {
    /** A part of the app's own, checked against [RemoteShell.isFixedSyntax]. */
    data class Fixed(
        val text: String,
    ) : GitArg

    /** A value from outside (a path), quoted for the shell or refused. */
    data class Value(
        val text: String,
    ) : GitArg
}

/** What [RemoteShell.command] gives. */
sealed interface BuiltCommand {
    /** The whole command line to send. */
    data class Ok(
        val command: String,
    ) : BuiltCommand

    /** A part could not be handed over; no command is made. */
    data class Refused(
        val rejection: Rejection,
    ) : BuiltCommand
}

/**
 * The command builder's contract: each fixed part of the app and each value reaches `git` as the
 * one argument it is meant to be. The fixed parts use only characters with no meaning to any of
 * the shells ([isFixedSyntax]); a value is quoted for the shell, or refused when the shell would
 * change it ([rejects]). Which values a shell keeps was measured on real shells: POSIX sh through
 * sshd, Windows PowerShell 5.1 through Windows OpenSSH, and PowerShell 7, cmd and Git Bash started
 * the way sshd starts them. What was not measured is refused.
 */
object RemoteShell {
    /** Characters a fixed part may use. */
    private val FIXED = ('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('-', '_', '=', '.', ',', '/', ':')

    /** Whether [text] uses only characters that no shell treats specially. */
    fun isFixedSyntax(text: String): Boolean = text.isNotEmpty() && text.all { it in FIXED }

    /** The single quotes PowerShell takes as a string's end: ASCII and the curly ones. */
    private val POWERSHELL_QUOTES = setOf('\'', '\u2018', '\u2019', '\u201a', '\u201b')

    private fun isControl(c: Char) = c < ' ' || c == '\u007f'

    /**
     * Why [value] cannot be passed through [shell] (with [scheme], when known), or null when it
     * can. Every shell refuses an empty value and NUL. Beyond that:
     * - POSIX keeps every other byte on a host known to use POSIX paths. On a Windows host (the
     *   drive scheme: Git Bash broke a CR and a trailing `\\`), and on a host whose scheme is not
     *   known (MSYS and Cygwin shells, not measured), it also refuses control characters and a
     *   trailing backslash.
     * - PowerShell drops `"` and an empty value from a native command's arguments and breaks a value
     *   with a space that ends with a backslash; control characters are refused as well.
     * - cmd expands `%`, and `!` where delayed expansion is on, drops `"`, cuts at a line break, and a
     *   trailing backslash escapes the closing quote.
     */
    fun rejects(
        shell: ShellKind,
        scheme: PathScheme?,
        value: String,
    ): Rejection? {
        if (value.isEmpty()) return Rejection.Empty
        if ('\u0000' in value) return Rejection.Character
        val windowsLike = shell != ShellKind.Posix || scheme != PathScheme.Posix
        if (!windowsLike) return null
        if (value.any(::isControl)) return Rejection.Character
        when (shell) {
            ShellKind.Posix -> {}

            ShellKind.PowerShell -> {
                if ('"' in value) return Rejection.Character
            }

            ShellKind.Cmd -> {
                if (value.any { it == '"' || it == '%' || it == '!' }) return Rejection.Character
            }
        }
        if (value.endsWith('\\')) return Rejection.TrailingBackslash
        return null
    }

    /** [value] quoted for [shell]; call only when [rejects] gives null. */
    fun quote(
        shell: ShellKind,
        value: String,
    ): String =
        when (shell) {
            ShellKind.Posix -> {
                "'" + value.replace("'", "'\\''") + "'"
            }

            ShellKind.PowerShell -> {
                buildString {
                    append('\'')
                    for (c in value) {
                        append(c)
                        if (c in POWERSHELL_QUOTES) append(c)
                    }
                    append('\'')
                }
            }

            ShellKind.Cmd -> {
                "\"" + value + "\""
            }
        }

    /**
     * The command line that runs `git` with [args] in [shell]. Git's messages are asked for in the
     * C locale, so a failure can be told by its text: POSIX `LC_ALL=C git …`, PowerShell
     * `$env:LC_ALL='C'; git …; exit $LASTEXITCODE` (PowerShell otherwise ends with 1 for every
     * failing native command), cmd `set LC_ALL=C&& git …`.
     */
    fun command(
        shell: ShellKind,
        scheme: PathScheme?,
        args: List<GitArg>,
    ): BuiltCommand {
        val parts = mutableListOf<String>()
        for (arg in args) {
            when (arg) {
                is GitArg.Fixed -> {
                    if (!isFixedSyntax(arg.text)) return BuiltCommand.Refused(Rejection.FixedSyntax)
                    parts += arg.text
                }

                is GitArg.Value -> {
                    rejects(shell, scheme, arg.text)?.let { return BuiltCommand.Refused(it) }
                    parts += quote(shell, arg.text)
                }
            }
        }
        val git = (listOf("git") + parts).joinToString(" ")
        return BuiltCommand.Ok(
            when (shell) {
                ShellKind.Posix -> "LC_ALL=C $git"
                ShellKind.PowerShell -> "\$env:LC_ALL='C'; $git; exit \$LASTEXITCODE"
                ShellKind.Cmd -> "set LC_ALL=C&& $git"
            },
        )
    }

    /**
     * The views a shell cannot carry, known once the shell is: none. Each view's output (NUL
     * separators, UTF-8 and other bytes) and exit status came through every measured shell as Git
     * wrote them, so this set is empty for all; a shell found to change them would list its views
     * here.
     */
    fun unsupportedViews(shell: ShellKind): Set<GitView> =
        when (shell) {
            ShellKind.Posix, ShellKind.PowerShell, ShellKind.Cmd -> emptySet()
        }
}
