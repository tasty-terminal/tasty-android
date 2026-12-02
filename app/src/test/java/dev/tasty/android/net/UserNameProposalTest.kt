package dev.tasty.android.net

import dev.tasty.android.core.SshConfigRead
import dev.tasty.android.core.SshUserBlock
import org.junit.Assert.assertEquals
import org.junit.Test

class UserNameProposalTest {
    private val config = SshConfigRead("Host box\n    HostName example.org\n".toByteArray(), 3uL)

    private val empty =
        UserNameFacts(target = true, resolved = true, user = null, hostname = "example.org", refusalKind = null)

    private fun decide(
        facts: UserNameFacts?,
        after: SshConfigRead = config,
        block: SshUserBlock = SshUserBlock.WITHOUT_USER,
    ): UserNameProposal = UserNameProposal.decide("box", "example.org", config, facts, after) { _, _ -> block }

    private fun reason(proposal: UserNameProposal): UserNameProposal.Reason? =
        (proposal as? UserNameProposal.EditConfig)?.reason

    @Test
    fun userEditOnlyWhenTheFinalUserIsEmptyAndUndeterminable() {
        assertEquals(UserNameProposal.Offer("box", "example.org", config), decide(empty))
        val undeterminable = empty.copy(refusalKind = UserNameProposal.UNDETERMINABLE)
        assertEquals(UserNameProposal.Offer("box", "example.org", config), decide(undeterminable))
        assertEquals(UserNameProposal.Reason.FinalUserSet, reason(decide(empty.copy(user = "me"))))
        assertEquals(UserNameProposal.Reason.Refused, reason(decide(empty.copy(refusalKind = "proxy_command"))))
    }

    @Test
    fun noOfferWithoutADiagnosisOrATarget() {
        assertEquals(UserNameProposal.Reason.NoDiagnosis, reason(decide(null)))
        assertEquals(UserNameProposal.Reason.NoTarget, reason(decide(empty.copy(target = false, resolved = false))))
        assertEquals(UserNameProposal.Reason.NoTarget, reason(decide(empty.copy(resolved = false))))
    }

    @Test
    fun aConfigChangedAroundTheDiagnosisIsNotTrusted() {
        val newer = SshConfigRead(config.text, 4uL)
        assertEquals(UserNameProposal.Reason.ConfigChanged, reason(decide(empty, after = newer)))
        val otherBytes = SshConfigRead("Host box\n".toByteArray(), 3uL)
        assertEquals(UserNameProposal.Reason.ConfigChanged, reason(decide(empty, after = otherBytes)))
    }

    @Test
    fun aHopsHostOrABlockThatCannotTakeTheLineLeadsToTheEditor() {
        assertEquals(UserNameProposal.Reason.OtherHost, reason(decide(empty.copy(hostname = "jump.example.org"))))
        assertEquals(UserNameProposal.Reason.NoSingleBlock, reason(decide(empty, block = SshUserBlock.MISSING)))
        assertEquals(UserNameProposal.Reason.NoSingleBlock, reason(decide(empty, block = SshUserBlock.SEVERAL)))
        assertEquals(UserNameProposal.Reason.BlockHasUser, reason(decide(empty, block = SshUserBlock.WITH_USER)))
    }
}
