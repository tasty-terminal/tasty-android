package dev.tasty.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.HostKeyQuestionRecord
import uniffi.tasty_net.KeyboardInteractiveRecord
import uniffi.tasty_net.PromptLine
import uniffi.tasty_net.SettingEntry
import java.lang.reflect.Modifier
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The contract of [SshPromptBroker], with a clock the test moves and a screen that records. */
class SshPromptBrokerTest {
    private val now = AtomicLong(0)
    private val broker = SshPromptBroker(clock = { now.get() }, isMainThread = { false })
    private val pool = Executors.newCachedThreadPool()

    /** A screen that records what it is told, in order. */
    private class Screen : SshQuestionScreen {
        val shown = LinkedBlockingQueue<SshQuestionHandle>()
        val hidden = LinkedBlockingQueue<SshQuestionHandle>()

        override fun show(question: SshQuestionHandle) {
            shown.add(question)
        }

        override fun hide(question: SshQuestionHandle) {
            hidden.add(question)
        }

        fun nextShown(): SshQuestionHandle = shown.poll(WAIT_S, TimeUnit.SECONDS) ?: error("no question shown")

        fun nextHidden(): SshQuestionHandle = hidden.poll(WAIT_S, TimeUnit.SECONDS) ?: error("no question hidden")
    }

    /** Runs an attempt on another thread until [release] counts down. */
    private fun holdAttempt(release: CountDownLatch): Future<*> {
        val entered = CountDownLatch(1)
        val future =
            pool.submit {
                broker.attempt {
                    entered.countDown()
                    release.await(WAIT_S, TimeUnit.SECONDS)
                }
            }
        assertTrue(entered.await(WAIT_S, TimeUnit.SECONDS))
        return future
    }

    private fun <T> later(block: () -> T): Future<T> = pool.submit<T> { block() }

    /** Waits until the broker's state reads as [done]; fails after [WAIT_S]. */
    private fun awaitState(done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
        while (!done()) {
            check(System.nanoTime() < end) { "the broker did not reach the state" }
            Thread.sleep(POLL_MS)
        }
    }

    /** A screen whose [show] waits for [release] before it records; every call is in [events]. */
    private class SlowScreen(
        val release: CountDownLatch,
    ) : SshQuestionScreen {
        val started = LinkedBlockingQueue<SshQuestionHandle>()
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun show(question: SshQuestionHandle) {
            started.add(question)
            release.await(WAIT_S, TimeUnit.SECONDS)
            events += "show ${question.question}"
        }

        override fun hide(question: SshQuestionHandle) {
            events += "hide ${question.question}"
        }

        fun nextStarted(): SshQuestionHandle = started.poll(WAIT_S, TimeUnit.SECONDS) ?: error("no show started")
    }

    @Test
    fun anAnswerReachesTheLibraryAndTheTypedArrayIsCleared() {
        val screen = Screen()
        broker.attach(screen)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val answer = later { broker.password("me", "edge") }
        val question = screen.nextShown()
        assertEquals(SshQuestion.Password("me", "edge"), question.question)
        val typed = "secret-7".toCharArray()
        question.answer(typed)
        assertEquals("secret-7", answer.get(WAIT_S, TimeUnit.SECONDS))
        assertTrue(typed.all { it == '\u0000' })
        assertEquals(question, screen.nextHidden())
        release.countDown()
    }

    @Test
    fun eachKindOfQuestionGetsItsOwnAnswerShape() {
        val screen = Screen()
        broker.attach(screen)
        val release = CountDownLatch(1)
        holdAttempt(release)

        val phrase = later { broker.passphrase("/keys/id") }
        screen.nextShown().answer("p".toCharArray())
        assertEquals("p", phrase.get(WAIT_S, TimeUnit.SECONDS))

        val round =
            later {
                broker.keyboardInteractive(
                    KeyboardInteractiveRecord("n", "i", listOf(PromptLine("Code:", false), PromptLine("PIN:", true))),
                )
            }
        val shownRound = screen.nextShown()
        assertEquals(
            SshQuestion.KeyboardInteractive(
                "n",
                "i",
                listOf(
                    SshQuestion.KeyboardInteractive.Line("Code:", false),
                    SshQuestion.KeyboardInteractive.Line("PIN:", true),
                ),
            ),
            shownRound.question,
        )
        shownRound.answer(listOf("1".toCharArray(), "2".toCharArray()))
        assertEquals(listOf("1", "2"), round.get(WAIT_S, TimeUnit.SECONDS))

        val wrongCount =
            later { broker.keyboardInteractive(KeyboardInteractiveRecord("", "", listOf(PromptLine("a", false)))) }
        screen.nextShown().answer(listOf("1".toCharArray(), "2".toCharArray()))
        assertNull(wrongCount.get(WAIT_S, TimeUnit.SECONDS))

        val key = later { broker.confirmHostKey(HostKeyQuestionRecord("edge", "ssh-ed25519", "SHA256:abc")) }
        val keyQuestion = screen.nextShown()
        assertEquals(SshQuestion.HostKey("edge", "ssh-ed25519", "SHA256:abc"), keyQuestion.question)
        keyQuestion.confirm(true)
        assertTrue(key.get(WAIT_S, TimeUnit.SECONDS))

        // A text answer to a host key question is no answer.
        val refused = later { broker.confirmHostKey(HostKeyQuestionRecord("edge", "ssh-ed25519", "SHA256:abc")) }
        screen.nextShown().answer("yes".toCharArray())
        assertFalse(refused.get(WAIT_S, TimeUnit.SECONDS))
        release.countDown()
    }

    @Test
    fun aQuestionPastItsTimeoutGetsNoAnswerAndLeavesTheScreen() {
        val screen = Screen()
        broker.attach(screen)
        broker.timeout = Duration.ofSeconds(30)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val answer = later { broker.password("me", "edge") }
        val question = screen.nextShown()
        now.addAndGet(Duration.ofSeconds(31).toNanos())
        assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(question, screen.nextHidden())
        // A late answer does nothing.
        question.answer("late".toCharArray())
        release.countDown()
    }

    @Test
    fun anAnswerAfterTheTimeoutIsNoAnswerAlsoBeforeTheWaitSeesIt() {
        val screen = Screen()
        broker.attach(screen)
        broker.timeout = Duration.ofSeconds(30)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val answer = later { broker.password("me", "edge") }
        val question = screen.nextShown()
        // The screen answers first, with the clock already past the question's time.
        now.addAndGet(Duration.ofSeconds(31).toNanos())
        question.answer("late".toCharArray())
        assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(question, screen.nextHidden())
        release.countDown()
    }

    @Test
    fun aQuestionWhoseTimeRanOutInLineIsNotShown() {
        val screen = Screen()
        broker.attach(screen)
        broker.timeout = Duration.ofSeconds(30)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val first = later { broker.password("a", "h") }
        val firstShown = screen.nextShown()
        broker.timeout = Duration.ofSeconds(10)
        val second = later { broker.password("b", "h") }
        Thread.sleep(SETTLE_MS)
        // Past the second's time and not the first's: the answer to the first makes the second
        // next, before its own wait looks at the clock again.
        now.addAndGet(Duration.ofSeconds(11).toNanos())
        firstShown.answer("1".toCharArray())
        assertEquals("1", first.get(WAIT_S, TimeUnit.SECONDS))
        assertNull(second.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(firstShown, screen.nextHidden())
        Thread.sleep(SETTLE_MS)
        assertTrue(screen.shown.isEmpty())
        release.countDown()
    }

    @Test
    fun noScreenNoAttemptOrTheMainThreadAnswerAtOnce() {
        val release = CountDownLatch(1)
        val attempt = holdAttempt(release)
        assertNull(broker.password("me", "edge"))
        release.countDown()
        attempt.get(WAIT_S, TimeUnit.SECONDS)

        val screen = Screen()
        broker.attach(screen)
        assertNull(broker.password("me", "edge"))
        assertFalse(broker.confirmHostKey(HostKeyQuestionRecord("h", "t", "f")))
        assertTrue(screen.shown.isEmpty())

        val onMain = SshPromptBroker(clock = { now.get() }, isMainThread = { true })
        onMain.attach(screen)
        onMain.attempt { assertNull(onMain.password("me", "edge")) }
        assertTrue(screen.shown.isEmpty())
    }

    @Test
    fun theEndOfTheLastAttemptTakesEveryQuestionBackAndMovesTheGeneration() {
        val screen = Screen()
        broker.attach(screen)
        val release = CountDownLatch(1)
        val attempt = holdAttempt(release)
        val generation = broker.currentGeneration
        val first = later { broker.password("me", "edge") }
        val shown = screen.nextShown()
        val second = later { broker.passphrase("/k") }
        // The second waits in line behind the first.
        Thread.sleep(SETTLE_MS)
        assertTrue(screen.shown.isEmpty())
        release.countDown()
        attempt.get(WAIT_S, TimeUnit.SECONDS)
        assertNull(first.get(WAIT_S, TimeUnit.SECONDS))
        assertNull(second.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(shown, screen.nextHidden())
        assertTrue(screen.shown.isEmpty())
        assertEquals(generation + 1, broker.currentGeneration)
        assertEquals(0, broker.runningAttempts)
    }

    @Test
    fun theEndOfOneOfTwoAttemptsKeepsTheQuestionsOfTheOther() {
        val screen = Screen()
        broker.attach(screen)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val first = holdAttempt(releaseFirst)
        holdAttempt(releaseSecond)
        val generation = broker.currentGeneration
        val answer = later { broker.password("me", "edge") }
        val shown = screen.nextShown()
        releaseFirst.countDown()
        first.get(WAIT_S, TimeUnit.SECONDS)
        assertEquals(1, broker.runningAttempts)
        assertEquals(generation, broker.currentGeneration)
        Thread.sleep(SETTLE_MS)
        assertTrue(screen.hidden.isEmpty())
        shown.answer("kept".toCharArray())
        assertEquals("kept", answer.get(WAIT_S, TimeUnit.SECONDS))
        releaseSecond.countDown()
    }

    @Test
    fun aHideWaitsForTheShowThatIsRunning() {
        val release = CountDownLatch(1)
        val screen = SlowScreen(release)
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open)
        val answer = later { broker.password("me", "edge") }
        screen.nextStarted()
        val withdrawn = later { broker.withdraw() }
        Thread.sleep(SETTLE_MS)
        release.countDown()
        withdrawn.get(WAIT_S, TimeUnit.SECONDS)
        assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
        val question = SshQuestion.Password("me", "edge")
        assertEquals(listOf("show $question", "hide $question"), screen.events.toList())
        open.countDown()
    }

    @Test
    fun theScreenCallsRunInTheOrderTheStateChanged() {
        val release = CountDownLatch(1)
        val screen = SlowScreen(release)
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open)
        val first = later { broker.password("a", "h") }
        val firstHandle = screen.nextStarted()
        // While the first show runs, the first is answered and then a second question comes in.
        val answered = later { firstHandle.answer("1".toCharArray()) }
        awaitState { broker.shownQuestion == null }
        val second = later { broker.password("b", "h") }
        val b = SshQuestion.Password("b", "h")
        awaitState { broker.shownQuestion == b }
        release.countDown()
        screen.nextStarted().answer("2".toCharArray())
        assertEquals("1", first.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals("2", second.get(WAIT_S, TimeUnit.SECONDS))
        answered.get(WAIT_S, TimeUnit.SECONDS)
        val a = SshQuestion.Password("a", "h")
        assertEquals(listOf("show $a", "hide $a", "show $b", "hide $b"), screen.events.toList())
        open.countDown()
    }

    @Test
    fun aQuestionWhoseTimeRanOutBeforeItsShowRunsIsNotShown() {
        val release = CountDownLatch(1)
        val screen = SlowScreen(release)
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open)
        broker.timeout = Duration.ofSeconds(30)
        val first = later { broker.password("a", "h") }
        val firstHandle = screen.nextStarted()
        val answered = later { firstHandle.answer("1".toCharArray()) }
        awaitState { broker.shownQuestion == null }
        broker.timeout = Duration.ofSeconds(10)
        val second = later { broker.password("b", "h") }
        awaitState { broker.shownQuestion == SshQuestion.Password("b", "h") }
        // The second is picked to be shown and waits behind the first show; its time runs out there.
        now.addAndGet(Duration.ofSeconds(11).toNanos())
        release.countDown()
        assertEquals("1", first.get(WAIT_S, TimeUnit.SECONDS))
        assertNull(second.get(WAIT_S, TimeUnit.SECONDS))
        answered.get(WAIT_S, TimeUnit.SECONDS)
        val a = SshQuestion.Password("a", "h")
        assertEquals(listOf("show $a", "hide $a"), screen.events.toList())
        assertTrue(screen.started.isEmpty())
        open.countDown()
    }

    @Test
    fun aQuestionWithdrawnBeforeItsShowRunsIsNeverShown() {
        val release = CountDownLatch(1)
        val screen = SlowScreen(release)
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open)
        val first = later { broker.password("a", "h") }
        val firstHandle = screen.nextStarted()
        val second = later { broker.password("b", "h") }
        Thread.sleep(SETTLE_MS)
        // Answering the first makes the second next while the first show still runs.
        val answered = later { firstHandle.answer("1".toCharArray()) }
        Thread.sleep(SETTLE_MS)
        val withdrawn = later { broker.withdraw() }
        assertNull(second.get(WAIT_S, TimeUnit.SECONDS))
        release.countDown()
        withdrawn.get(WAIT_S, TimeUnit.SECONDS)
        answered.get(WAIT_S, TimeUnit.SECONDS)
        first.get(WAIT_S, TimeUnit.SECONDS)
        Thread.sleep(SETTLE_MS)
        val a = SshQuestion.Password("a", "h")
        assertEquals(listOf("show $a", "hide $a"), screen.events.toList())
        assertTrue(screen.started.isEmpty())
        open.countDown()
    }

    @Test
    fun anAttemptThatThrowsStillCountsDownOnce() {
        val generation = broker.currentGeneration
        try {
            broker.attempt { throw IllegalStateException("cancelled open") }
        } catch (_: IllegalStateException) {
        }
        assertEquals(0, broker.runningAttempts)
        assertEquals(generation + 1, broker.currentGeneration)
        // A cancelled open that returns late: its result is thrown away, the count still goes down.
        broker.attempt { "late channel" }
        assertEquals(0, broker.runningAttempts)
        assertEquals(generation + 2, broker.currentGeneration)
    }

    @Test
    fun withdrawTakesQuestionsBackBeforeTheOpenReturns() {
        val screen = Screen()
        broker.attach(screen)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val answer = later { broker.confirmHostKey(HostKeyQuestionRecord("h", "t", "f")) }
        val shown = screen.nextShown()
        broker.withdraw()
        assertFalse(answer.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(shown, screen.nextHidden())
        assertEquals(1, broker.runningAttempts)
        release.countDown()
    }

    @Test
    fun detachingTakesQuestionsBackAndANewScreenDoesNotGetThem() {
        val screen = Screen()
        broker.attach(screen)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val answer = later { broker.password("me", "edge") }
        val shown = screen.nextShown()
        broker.detach(screen)
        assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(shown, screen.nextHidden())

        val next = Screen()
        broker.attach(next)
        Thread.sleep(SETTLE_MS)
        assertTrue(next.shown.isEmpty())
        // A new question of the running attempt goes to the new screen.
        val again = later { broker.password("me", "edge") }
        next.nextShown().answer("x".toCharArray())
        assertEquals("x", again.get(WAIT_S, TimeUnit.SECONDS))
        release.countDown()
    }

    @Test
    fun theBackgroundAnswersAtOnceUntilTheForeground() {
        val screen = Screen()
        broker.attach(screen)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val answer = later { broker.confirmHostKey(HostKeyQuestionRecord("h", "t", "f")) }
        screen.nextShown()
        broker.follow(AppEvent.Background(1))
        assertFalse(answer.get(WAIT_S, TimeUnit.SECONDS))
        assertNull(broker.password("me", "edge"))
        broker.follow(AppEvent.Foreground(2))
        val again = later { broker.password("me", "edge") }
        screen.nextShown().answer("y".toCharArray())
        assertEquals("y", again.get(WAIT_S, TimeUnit.SECONDS))
        release.countDown()
    }

    @Test
    fun questionsAreShownOneAtATimeInOrder() {
        val screen = Screen()
        broker.attach(screen)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val first = later { broker.password("a", "h") }
        val firstShown = screen.nextShown()
        val second = later { broker.password("b", "h") }
        Thread.sleep(SETTLE_MS)
        assertTrue(screen.shown.isEmpty())
        firstShown.answer("1".toCharArray())
        assertEquals("1", first.get(WAIT_S, TimeUnit.SECONDS))
        val secondShown = screen.nextShown()
        assertEquals(SshQuestion.Password("b", "h"), secondShown.question)
        secondShown.answer("2".toCharArray())
        assertEquals("2", second.get(WAIT_S, TimeUnit.SECONDS))
        release.countDown()
    }

    @Test
    fun aScreenThatFailsToShowEndsTheQuestionAtOnceAndThrowsNothing() {
        val hidden = LinkedBlockingQueue<SshQuestionHandle>()
        broker.attach(
            object : SshQuestionScreen {
                override fun show(question: SshQuestionHandle): Unit = throw IllegalStateException("screen gone")

                override fun hide(question: SshQuestionHandle) {
                    hidden.add(question)
                }
            },
        )
        val release = CountDownLatch(1)
        holdAttempt(release)
        // The clock does not move: the questions end before their five minutes, one after another.
        val first = later { broker.password("me", "edge") }
        val second = later { broker.confirmHostKey(HostKeyQuestionRecord("h", "t", "f")) }
        assertNull(first.get(WAIT_S, TimeUnit.SECONDS))
        assertFalse(second.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(0L, now.get())
        // The show of each was called, so each gets its hide.
        assertEquals(2, hidden.size)
        release.countDown()
    }

    /** A screen whose first show does [first] and then throws [thrown]; later shows record. */
    private class BreakingScreen(
        val thrown: Throwable,
        val first: (SshQuestionHandle) -> Unit,
    ) : SshQuestionScreen {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val shown = LinkedBlockingQueue<SshQuestionHandle>()

        override fun show(question: SshQuestionHandle) {
            events += "show ${question.question}"
            if (events.size == 1) {
                first(question)
                throw thrown
            }
            shown.add(question)
        }

        override fun hide(question: SshQuestionHandle) {
            events += "hide ${question.question}"
        }
    }

    @Test
    fun aShowThatThrowsAfterItStartedStillGetsItsHide() {
        val screen = BreakingScreen(IllegalStateException("posted, then failed")) {}
        broker.attach(screen)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val answer = later { broker.password("me", "edge") }
        assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(1, broker.runningAttempts)
        val question = SshQuestion.Password("me", "edge")
        assertEquals(listOf("show $question", "hide $question"), screen.events.toList())
        release.countDown()
    }

    @Test
    fun anAnswerGivenInsideAShowThatThrowsIsNoAnswer() {
        // Not an Exception: the question still ends and its place is free for the next one.
        val screen = BreakingScreen(AssertionError("answered, then failed")) { it.confirm(true) }
        broker.attach(screen)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val key = HostKeyQuestionRecord("h", "t", "f")
        assertFalse(later { broker.confirmHostKey(key) }.get(WAIT_S, TimeUnit.SECONDS))
        val next = later { broker.password("me", "edge") }
        screen.shown.poll(WAIT_S, TimeUnit.SECONDS)!!.answer("x".toCharArray())
        assertEquals("x", next.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(1, broker.runningAttempts)
        val hostKey = SshQuestion.HostKey("h", "t", "f")
        val password = SshQuestion.Password("me", "edge")
        assertEquals(
            listOf("show $hostKey", "hide $hostKey", "show $password", "hide $password"),
            screen.events.toList(),
        )
        release.countDown()
    }

    @Test
    fun theQuestionModelHasOnlyWhatTheCallbackGaveAndNoAnswer() {
        val screen = Screen()
        broker.attach(screen)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val answer = later { broker.password("me", "edge") }
        val question = screen.nextShown()
        val fields =
            SshQuestion.Password::class.java.declaredFields
                .filterNot { Modifier.isStatic(it.modifiers) }
                .map { it.name }
                .sorted()
        assertEquals(listOf("host", "user"), fields)
        question.answer("hunter2-secret".toCharArray())
        answer.get(WAIT_S, TimeUnit.SECONDS)
        for (text in listOf(question.toString(), question.question.toString(), broker.toString())) {
            assertFalse(text, text.contains("hunter2-secret"))
        }
        // The check finds the answer where it is put on purpose.
        assertTrue("x hunter2-secret".contains("hunter2-secret"))
        release.countDown()
    }

    @Test
    fun theTimeoutComesFromTheLibrarySettings() {
        broker.useSettings(listOf(SettingEntry("embedded.prompt_timeout", "90 s", "configured")))
        assertEquals(Duration.ofSeconds(90), broker.timeout)
        broker.useSettings(listOf(SettingEntry("embedded.prompt_timeout", "5 min", "default")))
        assertEquals(Duration.ofMinutes(5), broker.timeout)
        // An unreadable value keeps the one before.
        broker.useSettings(listOf(SettingEntry("embedded.prompt_timeout", "soon", "default")))
        assertEquals(Duration.ofMinutes(5), broker.timeout)
        assertEquals(Duration.ofMillis(1500), SshPromptBroker.parseDuration("1500 ms"))
        assertNull(SshPromptBroker.parseDuration("1.5 s"))
    }

    private companion object {
        const val WAIT_S = 10L
        const val SETTLE_MS = 100L
        const val POLL_MS = 5L
    }
}
