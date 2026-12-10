package dev.tasty.android.ui.remote

import dev.tasty.android.net.AppStopReason
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.net.SshCause
import dev.tasty.android.net.StopReason
import dev.tasty.android.remote.git.CommandFailure
import dev.tasty.android.remote.git.GitFault
import dev.tasty.android.remote.git.Rejection
import dev.tasty.android.remote.git.RepoRefusal
import dev.tasty.android.remote.git.UnavailableReason
import dev.tasty.android.ui.parts.FeedbackTone
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The words and buttons of each Git fault, against a table with one row per variant. The table is
 * checked to name every variant, so a variant added later fails here until its row is written.
 */
class GitFeedbackTest {
    private val box = FeedbackPlace("build-box", 10) { FeedbackAction.RequestPermission }
    private val place = GitPlace(box, "PowerShell", "2.14.1")

    private val again = listOf(FeedbackAction.TryAgain)
    private val reconnect = listOf(FeedbackAction.Reconnect)
    private val setShell = listOf(FeedbackAction.SetShell)
    private val goToRemote = listOf(FeedbackAction.GoToRemote)
    private val none = emptyList<FeedbackAction>()

    /** A fault, the title it shows (null: nothing) and its buttons. */
    private class Row(
        val fault: GitFault,
        val title: Int?,
        val actions: List<FeedbackAction> = emptyList(),
    )

    private val rows =
        listOf(
            Row(GitFault.Connection(SshCause.Cancelled), null),
            Row(GitFault.Open(OpenFailure.ProfileMissing), R.string.conn_profile_gone_title, goToRemote),
            Row(GitFault.Stopped(StopReason.UserCancel), R.string.conn_cancelled, again),
            Row(GitFault.Closed(CloseReason.NetworkLost), R.string.conn_no_network_title, reconnect),
            Row(GitFault.AppStopped(AppStopReason.AppTimeout), R.string.file_timeout, again),
            Row(GitFault.Command(CommandFailure.NoSetup), R.string.file_no_setup, none),
            Row(GitFault.Signal("KILL", false, "Killed"), R.string.git_signal_title, again),
            Row(GitFault.SessionLost, R.string.conn_session_lost_title, reconnect),
            Row(GitFault.NoStatus, R.string.git_no_exit_title, again),
            Row(GitFault.Ambiguous255("tail"), R.string.git_exit_255_title, again),
            Row(GitFault.Exit(2), R.string.git_exit_title, again),
            Row(GitFault.Repository(RepoRefusal.NotARepository), R.string.git_not_repo_title, none),
            Row(GitFault.Unavailable(UnavailableReason.ShellUnknown), R.string.git_shell_unknown_title, setShell),
            Row(GitFault.Refused(Rejection.Character), R.string.git_path_chars_title, none),
            Row(GitFault.Unreadable("status"), R.string.git_exec_other, again),
            Row(GitFault.CombinedDiff, R.string.git_exec_other, again),
            Row(GitFault.WorktreesUnsupported, R.string.git_off_worktrees_old, none),
        )

    @Test
    fun everyFaultHasItsWordsAndButtons() {
        val names = rows.map { it.fault.javaClass.simpleName }
        val variants =
            GitFault::class.java.declaredClasses
                .filter { it != GitFault::class.java && GitFault::class.java.isAssignableFrom(it) }
                .map { it.simpleName }
                .toSet()
        assertEquals(variants, names.toSet())
        assertEquals(17, names.size)
        for (row in rows) {
            val shown = gitFeedback(row.fault, place)
            if (row.title == null) {
                assertNull(row.fault.toString(), shown)
                continue
            }
            assertEquals(row.fault.toString(), row.title, shown?.title?.id)
            assertEquals(row.fault.toString(), row.actions, shown?.actions)
        }
    }

    @Test
    fun thePathsOwnRefusalsHaveNoButtonButAnUnplacedOneTriesAgain() {
        for (reason in RepoRefusal.entries) {
            val shown = gitFeedback(GitFault.Repository(reason), place)!!
            val expected = if (reason == RepoRefusal.Other) again else none
            assertEquals(reason.name, expected, shown.actions)
        }
    }

    @Test
    fun whatTheProbeCouldNotTellAsksForTheShellButAMissingGitDoesNot() {
        for (reason in UnavailableReason.entries) {
            val shown = gitFeedback(GitFault.Unavailable(reason), place)!!
            val asks =
                reason in
                    setOf(
                        UnavailableReason.ShellUnknown,
                        UnavailableReason.GitUnknown,
                        UnavailableReason.VersionUnknown,
                        UnavailableReason.TargetDiffers,
                    )
            assertEquals(reason.name, if (asks) setShell else none, shown.actions)
        }
        val old = gitFeedback(GitFault.Unavailable(UnavailableReason.GitTooOld), place)!!
        assertEquals(listOf<Any>("2.14.1"), old.title!!.args)
    }

    @Test
    fun aCommandThatEndedBeforeTheAppStoppedItKeepsItsEndAndSaysTheStop() {
        val late = GitPlace(box, limitSeconds = 30, thenStopped = AppStopReason.AppTimeout)
        val shown = gitFeedback(GitFault.Exit(1), late)!!
        assertEquals(R.string.git_exit_title, shown.title!!.id)
        assertEquals(R.string.git_then_stopped, shown.body!!.id)
        assertEquals(listOf<Any>(words(R.string.file_timeout, 30L)), shown.body!!.args)
        assertNull(gitFeedback(GitFault.Exit(1), place)!!.body)
    }

    @Test
    fun aCancelIsNoFailure() {
        val cancels =
            listOf(
                GitFault.Stopped(StopReason.UserCancel),
                GitFault.AppStopped(AppStopReason.UserCancel),
                GitFault.Command(CommandFailure.Cancelled),
            )
        for (fault in cancels) {
            val shown = gitFeedback(fault, place)!!
            assertEquals(FeedbackTone.Empty, shown.tone)
            assertEquals(again, shown.actions)
        }
    }

    @Test
    fun aCloseThePageMadeShowsNothing() {
        for (reason in listOf(CloseReason.Owner, CloseReason.Late, CloseReason.Ended)) {
            assertNull(gitFeedback(GitFault.Closed(reason), place))
        }
        assertNull(gitFeedback(GitFault.Stopped(StopReason.OwnerGone), place))
    }

    @Test
    fun aNetworkThatCameBackOffersReconnectAsInformation() {
        val back = GitPlace(place.place, networkBack = true)
        val shown = gitFeedback(GitFault.Closed(CloseReason.NetworkLost), back)!!
        assertEquals(FeedbackTone.Info, shown.tone)
        assertEquals(reconnect, shown.actions)
    }

    @Test
    fun anOpenStoppedForWantOfANetworkSaysTooThatOneCameBack() {
        val back = GitPlace(place.place, networkBack = true)
        val shown = gitFeedback(GitFault.Stopped(StopReason.NetworkLost), back)!!
        assertEquals(FeedbackTone.Info, shown.tone)
        assertEquals(R.string.conn_reopenable_title, shown.title?.id)
        assertEquals(reconnect, shown.actions)
        val gone = gitFeedback(GitFault.Stopped(StopReason.NetworkLost), place)!!
        assertEquals(R.string.conn_no_network_title, gone.title?.id)
    }
}
