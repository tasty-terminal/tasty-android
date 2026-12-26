package dev.tasty.android.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What each answer to a sign-in leads to, and the small rules around it. */
class HubLoginFlowTest {
    private val drop = CallbackAct.Drop

    @Test
    fun anAddressWithoutAWaitingAttemptIsDropped() {
        assertEquals(CallbackStep(drop, toFront = true), beforeCheck(null, alone = true))
        assertEquals(CallbackStep(drop, toFront = false), beforeCheck(null, alone = false))
        for (alone in listOf(true, false)) {
            assertEquals(CallbackStep(drop, toFront = true), beforeCheck(LoginStage.Exchanging, alone))
            assertEquals(CallbackStep(drop, toFront = true), beforeCheck(LoginStage.Storing, alone))
            assertNull(beforeCheck(LoginStage.Waiting, alone))
        }
    }

    @Test
    fun aCheckedAddressEndsTheWaitUnlessItIsNotForIt() {
        fun ends(end: LoginEnd) = CallbackStep(CallbackAct.End(end), toFront = true)
        assertEquals(CallbackStep(CallbackAct.KeepWaiting, toFront = false), afterCheck(CallbackCheck.Ignored))
        assertEquals(ends(LoginEnd.TimedOut), afterCheck(CallbackCheck.Ended))
        assertEquals(ends(LoginEnd.Cancelled), afterCheck(CallbackCheck.Refused(accessDenied = true)))
        assertEquals(ends(LoginEnd.Unfinished), afterCheck(CallbackCheck.Refused(accessDenied = false)))
        val grant =
            object : GrantHandle {
                override fun close() = Unit
            }
        assertEquals(CallbackStep(CallbackAct.Exchange, toFront = true), afterCheck(CallbackCheck.Approved(grant)))
    }

    @Test
    fun eachEndHasItsWordsAndRevokesOnlyWhatNobodyUses() {
        val expected =
            mapOf(
                LoginEnd.Late to Triple(true, null, null),
                LoginEnd.Cancelled to Triple(false, LoginNotice.Cancelled, null),
                LoginEnd.Unfinished to Triple(false, LoginNotice.Unfinished, null),
                LoginEnd.TimedOut to Triple(false, LoginNotice.TimedOut, null),
                LoginEnd.Offline to Triple(false, LoginNotice.Offline, null),
                LoginEnd.Failed to Triple(false, LoginNotice.Failed, null),
                LoginEnd.OtherAccount to Triple(true, LoginNotice.OtherAccount, null),
                LoginEnd.NotKept to Triple(true, LoginNotice.NotKept, null),
                LoginEnd.KeyLocked to Triple(true, null, SecretsWhy.Store),
                LoginEnd.KeyUnread to Triple(true, null, SecretsWhy.Unread),
                LoginEnd.Done to Triple(false, null, null),
            )
        assertEquals(expected, LoginEnd.entries.associateWith { Triple(it.revokes, it.notice, it.secrets) })
    }

    @Test
    fun whatFailedSaysHowItEnds() {
        val exchanges =
            mapOf(
                ExchangeFailure.Offline to LoginEnd.Offline,
                ExchangeFailure.InvalidGrant to LoginEnd.Failed,
                ExchangeFailure.Other to LoginEnd.Unfinished,
            )
        assertEquals(exchanges, ExchangeFailure.entries.associateWith { it.end() })
        val stores =
            mapOf(
                LoginStore.Stored to LoginEnd.Done,
                LoginStore.Refused to LoginEnd.NotKept,
                LoginStore.Locked to LoginEnd.NotKept,
                LoginStore.Failed to LoginEnd.NotKept,
                LoginStore.SlotKeyLocked to LoginEnd.KeyLocked,
                LoginStore.SlotKeyUnread to LoginEnd.KeyUnread,
            )
        assertEquals(stores, LoginStore.entries.associateWith { it.end() })
    }

    @Test
    fun aProbeLeadsBackOnceTheKeyIsNotInTheWay() {
        for (read in listOf(VaultRead.Found(Unit), VaultRead.Missing, VaultRead.KeyLost)) {
            assertEquals("$read", AfterProbe.Back, afterProbe(read))
        }
        assertEquals(AfterProbe.Stay(SecretsWhy.Store), afterProbe(VaultRead.Locked))
        assertEquals(AfterProbe.Stay(SecretsWhy.Unread), afterProbe(VaultRead.Failed))
    }

    @Test
    fun theWaitIsOverAfterTenMinutes() {
        assertFalse(timedOut(startedAt = 5, now = 5 + 599_999))
        assertTrue(timedOut(startedAt = 5, now = 5 + 600_000))
    }

    @Test
    fun theWindowOfTheSignInComesFirstAndTheCallbackIsNone() {
        assertEquals(WindowPick.MoveTo(2), pickWindow(listOf(9, 1, 2), own = 9, wanted = 2))
        assertEquals(WindowPick.MoveTo(1), pickWindow(listOf(9, 1, 2), own = 9, wanted = 5))
        assertEquals(WindowPick.MoveTo(1), pickWindow(listOf(1), own = 9, wanted = null))
        assertEquals(WindowPick.Launch, pickWindow(listOf(9), own = 9, wanted = 9))
        assertEquals(WindowPick.Launch, pickWindow(emptyList(), own = 9, wanted = 1))
    }

    @Test
    fun onlyANameTheHubTakesIsSent() {
        fun sent(stored: String?) = sendableDeviceName(stored, "Model 1", maxChars = 4)
        assertEquals("Model 1", sendableDeviceName(null, "Model 1", maxChars = 64))
        // The model has to fit too.
        assertNull(sent(null))
        assertNull(sent(""))
        assertEquals("a b", sent("a b"))
        assertEquals("abcd", sent("abcd"))
        assertNull(sent("abcde"))
        // Four code points, eight chars.
        val phones = "\uD83D\uDCF1".repeat(4)
        assertEquals(phones, sent(phones))
        assertNull(sent(phones + "a"))
        for (space in listOf(" ", "\u00a0", "\u3000")) {
            assertNull(sent(space))
            assertNull(sent("${space}a"))
            assertNull(sent("a$space"))
        }
        val refused =
            "\u0000\n\u007f\u0085\u061c\u200e\u200f\u2028\u2029\u202a\u202e\u2066\u2069\uD83D"
        for (char in refused) assertNull("${char.code}", sent("a${char}b"))
    }

    @Test
    fun aChangeToConfirmDoesNotShowItsAccount() {
        assertFalse(ACCOUNT_A in "${Confirming(ACCOUNT_A, UnsureWhat.SlotSave)}")
    }
}
