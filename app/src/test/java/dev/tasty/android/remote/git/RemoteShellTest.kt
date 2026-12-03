package dev.tasty.android.remote.git

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which values each shell takes and how they are quoted, as measured: each value below was sent
 * as one argument through the real shell and compared with what Git received.
 */
class RemoteShellTest {
    /** Values every measured shell handed over unchanged. */
    private val keptEverywhere =
        listOf(
            "plain",
            "two words",
            "  lead and trail  ",
            "a'b",
            "a;b&c|d",
            "\$HOME \$(x) \${y} `z`",
            "*?[a]{b}",
            "~/x",
            "#hash",
            "<lt>gt",
            "(paren)",
            "@at=eq,comma",
            "-dash-lead",
            "../dotdot",
            "한글 경로",
            "é",
            "😀",
            "mid\\back",
            "\u2018\u2019\u201a\u201b",
            "C:/Users/x",
        )

    @Test
    fun emptyAndNulAreRefusedByEveryShell() {
        for (shell in ShellKind.entries) {
            for (scheme in listOf(null, PathScheme.Posix, PathScheme.Drive)) {
                assertEquals(Rejection.Empty, RemoteShell.rejects(shell, scheme, ""))
                assertEquals(Rejection.Character, RemoteShell.rejects(shell, scheme, "a\u0000b"))
            }
        }
    }

    @Test
    fun valuesKeptByEveryShellAreAccepted() {
        for (shell in ShellKind.entries) {
            for (value in keptEverywhere) {
                assertNull("$shell $value", RemoteShell.rejects(shell, PathScheme.Drive, value))
            }
        }
    }

    @Test
    fun posixOnAPosixHostKeepsControlCharactersQuotesAndATrailingBackslash() {
        for (value in listOf("tab\there", "line\nbreak", "cr\r", "del\u007f", "q\"uote", "end\\", "%x%", "bang!")) {
            assertNull(value, RemoteShell.rejects(ShellKind.Posix, PathScheme.Posix, value))
        }
    }

    @Test
    fun posixOnADriveOrUnknownHostRefusesControlCharactersAndATrailingBackslash() {
        // An unknown scheme (MSYS, Cygwin) is refused as a Windows host is.
        for (scheme in listOf(PathScheme.Drive, null)) {
            for (value in listOf("tab\there", "line\nbreak", "cr\r", "del\u007f")) {
                assertEquals("$scheme $value", Rejection.Character, RemoteShell.rejects(ShellKind.Posix, scheme, value))
            }
            assertEquals(Rejection.TrailingBackslash, RemoteShell.rejects(ShellKind.Posix, scheme, "end\\"))
            assertNull(RemoteShell.rejects(ShellKind.Posix, scheme, "q\"uote"))
        }
    }

    @Test
    fun powerShellRefusesDoubleQuotesControlCharactersAndATrailingBackslash() {
        val ps = ShellKind.PowerShell
        assertEquals(Rejection.Character, RemoteShell.rejects(ps, null, "q\"uote"))
        assertEquals(Rejection.Character, RemoteShell.rejects(ps, null, "line\nbreak"))
        assertEquals(Rejection.Character, RemoteShell.rejects(ps, null, "tab\there"))
        assertEquals(Rejection.TrailingBackslash, RemoteShell.rejects(ps, null, "C:\\dir\\"))
        // Curly double quotes, percent and bang reach Git as they are.
        assertNull(RemoteShell.rejects(ps, null, "\u201c\u201d\u201e"))
        assertNull(RemoteShell.rejects(ps, null, "%x% bang!"))
    }

    @Test
    fun cmdRefusesQuotesPercentBangControlCharactersAndATrailingBackslash() {
        val cmd = ShellKind.Cmd
        for (value in listOf("q\"uote", "%PATH%", "50%", "bang!", "tab\there", "line\nbreak")) {
            assertEquals(value, Rejection.Character, RemoteShell.rejects(cmd, null, value))
        }
        assertEquals(Rejection.TrailingBackslash, RemoteShell.rejects(cmd, null, "dir\\"))
        assertNull(RemoteShell.rejects(cmd, null, "caret^"))
    }

    @Test
    fun quotingPerShell() {
        assertEquals("'it'\\''s'", RemoteShell.quote(ShellKind.Posix, "it's"))
        assertEquals("'it''s'", RemoteShell.quote(ShellKind.PowerShell, "it's"))
        assertEquals("'a\u2019\u2019b'", RemoteShell.quote(ShellKind.PowerShell, "a\u2019b"))
        assertEquals("'\$x'", RemoteShell.quote(ShellKind.PowerShell, "\$x"))
        assertEquals("\"two words\"", RemoteShell.quote(ShellKind.Cmd, "two words"))
    }

    @Test
    fun aCommandRunsGitInTheCLocaleAndKeepsGitsExitStatus() {
        val args = listOf(GitArg.Fixed("status"), GitArg.Value("a b"))
        assertEquals(
            BuiltCommand.Ok("LC_ALL=C git status 'a b'"),
            RemoteShell.command(ShellKind.Posix, null, args),
        )
        assertEquals(
            BuiltCommand.Ok("\$env:LC_ALL='C'; git status 'a b'; exit \$LASTEXITCODE"),
            RemoteShell.command(ShellKind.PowerShell, null, args),
        )
        assertEquals(
            BuiltCommand.Ok("set LC_ALL=C&& git status \"a b\""),
            RemoteShell.command(ShellKind.Cmd, null, args),
        )
    }

    @Test
    fun aRefusedValueOrAFixedPartOutsideTheSetMakesNoCommand() {
        assertEquals(
            BuiltCommand.Refused(Rejection.Character),
            RemoteShell.command(ShellKind.Cmd, null, listOf(GitArg.Fixed("status"), GitArg.Value("50%"))),
        )
        assertEquals(
            BuiltCommand.Refused(Rejection.FixedSyntax),
            RemoteShell.command(ShellKind.Posix, null, listOf(GitArg.Fixed("status;rm"))),
        )
        assertTrue(RemoteShell.isFixedSyntax("--porcelain=v2"))
        assertFalse(RemoteShell.isFixedSyntax(""))
        assertFalse(RemoteShell.isFixedSyntax("a b"))
    }

    @Test
    fun everyShellCarriesEveryView() {
        for (shell in ShellKind.entries) assertEquals(emptySet<GitView>(), RemoteShell.unsupportedViews(shell))
    }
}
