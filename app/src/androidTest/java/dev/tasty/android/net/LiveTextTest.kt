package dev.tasty.android.net

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.ExecFailure
import uniffi.tasty_net.SetupFailure
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshFailure
import uniffi.tasty_net.SshSessionCauseKind
import uniffi.tasty_net.SshSessionStateKind
import java.time.Duration

/** The live tests' log text keeps out what the run and the server gave; no server is needed. */
@RunWith(AndroidJUnit4::class)
class LiveTextTest {
    private val mark = "live-text-mark-5e1d"

    @Test
    fun aFailureOrAResultCarriesNoTextTheServerSent() {
        val failure = SftpFailure.EndedBeforeSftp(null, mark)
        // The failure itself carries it.
        assertTrue(failure.message.orEmpty().contains(mark))
        assertFalse(LiveText.describe(OpenResult.Failed(OpenFailure.Sftp(failure))).contains(mark))
        assertFalse(LiveText.kind(SftpResult.Failed(failure)).contains(mark))
        assertFalse(LiveText.kind(SftpResult.Ok(mark)).contains(mark))
    }

    @Test
    fun aCheckCarriesNoValueOfTheRun() {
        val check = LiveText.check(mark, mark, Thread.currentThread(), looper = false, userSet = true)
        assertFalse(check.toString().contains(mark))
    }

    @Test
    fun aListingOfTheHomeCarriesNoPath() {
        val text = LiveText.line(LiveText.Label.Home, LiveText.listing("/home/$mark", 3))
        assertFalse(text.contains(mark))
        assertEquals("home length=${"/home/$mark".length} entries=3", text)
    }

    @Test
    fun aFailureOfEveryBranchCarriesNoTextItHolds() {
        val timedOut = SshFailure.TimedOut(mark, Duration.ofSeconds(1))
        val failures =
            listOf(
                OpenFailure.Setup(SetupFailure.InvalidSetting(mark)),
                OpenFailure.Exec(ExecFailure.Ssh(timedOut)),
                OpenFailure.Ssh(sshCause(timedOut)),
                OpenFailure.Sftp(SftpFailure.EndedBeforeSftp(null, mark)),
            )
        for (failure in failures) {
            val text = LiveText.describe(OpenResult.Failed(failure))
            assertFalse(text, text.contains(mark))
        }
    }

    @Test
    fun aLineTakesNoStringButItsLabel() {
        // A host or a home written into a label or a field does not compile: the line takes a
        // label, keys and values, and no value is made of a string.
        val line = LiveText::class.java.methods.filter { it.name == "line" }
        assertEquals(1, line.size)
        assertEquals(
            listOf(LiveText.Label::class.java, List::class.java),
            line.single().parameterTypes.toList(),
        )
        // The constructor is private; the one public constructor is the compiler's synthetic access
        // for the makers, which source cannot call.
        val visible = LiveText.Value::class.java.constructors
        assertTrue(visible.toList().toString(), visible.all { it.isSynthetic })
        val makers = LiveText.Value.Companion::class.java.methods.filter { it.returnType == LiveText.Value::class.java }
        assertTrue(makers.size >= 10)
        // Each argument is of a type that shows no text of the run: numbers, truth values, enums,
        // threads, results, values, and the one maker of a class name. A new maker of another type
        // must be added here on purpose.
        val allowed =
            setOf(
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Enum::class.java,
                Thread::class.java,
                Any::class.java,
                OpenResult::class.java,
                SftpResult::class.java,
                Array<LiveText.Value>::class.java,
                List::class.java,
            )
        for (maker in makers) {
            for (type in maker.parameterTypes) {
                assertTrue(maker.toString(), type in allowed)
                assertFalse(maker.toString(), CharSequence::class.java.isAssignableFrom(type))
            }
        }
        // The check sees a maker of a string where there is one.
        assertFalse(String::class.java in allowed)
        // The one maker that takes anything shows its class name only.
        assertEquals("String", LiveText.Value.kindOf("/root").toString())
    }

    @Test
    fun aListShowsItsValuesNotItsOwnText() {
        val items = listOf(LiveText.Value.of(1), LiveText.Value.of(true))
        // A list of a class whose own text holds a value of the run.
        val telling =
            object : AbstractList<LiveText.Value>() {
                override val size = items.size

                override fun get(index: Int) = items[index]

                override fun toString() = mark
            }
        assertTrue(telling.toString().contains(mark))
        assertEquals("[1, true]", LiveText.Value.list(telling).toString())
        assertEquals("[]", LiveText.Value.list(emptyList()).toString())
    }

    @Test
    fun theLabelsAndTheKeysHoldNoValueOfTheRun() {
        val words = LiveText.Label.entries.map { it.text } + LiveText.Key.entries.map { it.text }
        for (value in listOf(HOST, "/root", mark)) {
            assertTrue(value, words.none { it.contains(value) })
        }
    }

    @Test
    fun valuesOfTheRunSpelledLikeTheLinesWordsLeaveTheLinesAsTheyAre() {
        // The run's user is "failed", its home is "/root" and holds entries named "1", "true" and
        // "OPEN": the lines are written all the same, word for word.
        val denied = OpenResult.Failed(OpenFailure.Ssh(sshCause(SshFailure.LocalNetworkDenied("failed.local"))))
        assertEquals(
            "refused by the gate result=failed Ssh LocalNetworkDenied",
            LiveText.line(LiveText.Label.RefusedByTheGate, listOf(LiveText.Key.Result to LiveText.Value.of(denied))),
        )
        assertEquals("home length=5 entries=3", LiveText.line(LiveText.Label.Home, LiveText.listing("/root", 3)))
        val sessions =
            listOf(
                LiveText.Value.row(
                    LiveText.Value.of(1uL),
                    LiveText.Value.of(SshSessionStateKind.CLOSED),
                    LiveText.Value.kindOf(SshSessionCauseKind.Released),
                ),
                LiveText.Value.row(
                    LiveText.Value.of(2uL),
                    LiveText.Value.of(SshSessionStateKind.OPEN),
                    LiveText.Value.kindOf(null),
                ),
            )
        assertEquals(
            "session list after the close closed=true list=[1 CLOSED Released, 2 OPEN null]",
            LiveText.line(
                LiveText.Label.SessionsAfterTheClose,
                listOf(
                    LiveText.Key.Closed to LiveText.Value.of(true),
                    LiveText.Key.Sessions to LiveText.Value.list(sessions),
                ),
            ),
        )
        val check = LiveText.check(HOST, null, Thread.currentThread(), looper = false, userSet = true)
        assertEquals(
            "check addrGiven=false thread=${Thread.currentThread().name} looper=false userSet=true",
            LiveText.line(LiveText.Label.Check, LiveText.fields(check)),
        )
    }

    private companion object {
        // An address of the documentation range (RFC 5737).
        const val HOST = "192.0.2.12"
    }
}
