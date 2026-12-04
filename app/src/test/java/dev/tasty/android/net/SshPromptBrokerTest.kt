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
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The contract of [SshPromptBroker], with a clock the test moves and a screen that records. */
class SshPromptBrokerTest {
    private val now = AtomicLong(0)

    /** Time added to the clock for the calling thread only, so a waiting thread does not see it. */
    private val ahead = ThreadLocal.withInitial { 0L }
    private val broker = SshPromptBroker(clock = { now.get() + ahead.get() }, isMainThread = { false })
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

    /** Runs an attempt of [on] on another thread until [release] counts down. */
    private fun holdAttempt(
        release: CountDownLatch,
        on: SshPromptBroker = broker,
    ): Future<*> {
        val entered = CountDownLatch(1)
        val future =
            pool.submit {
                on.attempt {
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

    /**
     * A screen whose [show] waits for [release] before it records and then does [afterRelease];
     * every call is in [events], and the thread it ran on in [threads].
     */
    private class SlowScreen(
        val release: CountDownLatch,
        val afterRelease: () -> Unit = {},
    ) : SshQuestionScreen {
        val started = LinkedBlockingQueue<SshQuestionHandle>()
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val threads: MutableList<Thread> = Collections.synchronizedList(mutableListOf())

        override fun show(question: SshQuestionHandle) {
            threads += Thread.currentThread()
            started.add(question)
            release.await(WAIT_S, TimeUnit.SECONDS)
            events += "show ${question.question}"
            afterRelease()
        }

        override fun hide(question: SshQuestionHandle) {
            threads += Thread.currentThread()
            events += "hide ${question.question}"
        }

        fun nextStarted(): SshQuestionHandle = started.poll(WAIT_S, TimeUnit.SECONDS) ?: error("no show started")
    }

    /** A screen runner that holds the calls until the test runs them, on the test's own thread. */
    private class HeldRunner : Executor {
        private val calls = LinkedBlockingQueue<Runnable>()

        /** The number of calls handed over and not run yet. */
        val waiting: Int get() = calls.size

        override fun execute(command: Runnable) {
            calls.add(command)
        }

        /** Runs the calls handed over so far, and the ones they hand over, in order. */
        fun runAll() {
            while (true) (calls.poll() ?: return).run()
        }
    }

    /** A broker whose screen calls wait in [runner] until the test runs them. */
    private fun heldBroker(runner: HeldRunner) = SshPromptBroker({ now.get() + ahead.get() }, { false }, runner)

    /** A screen runner like [HeldRunner] that refuses every call handed to it while [refusing]. */
    private class RefusingRunner : Executor {
        private val calls = LinkedBlockingQueue<Runnable>()

        @Volatile var refusing = false

        override fun execute(command: Runnable) {
            if (refusing) throw RejectedExecutionException("refused for the test")
            calls.add(command)
        }

        fun runAll() {
            while (true) (calls.poll() ?: return).run()
        }
    }

    @Test
    fun aRejectedShowEndsItsQuestionAndLeavesNothingShown() {
        val runner = RefusingRunner()
        val broker = SshPromptBroker({ now.get() + ahead.get() }, { false }, runner)
        val screen = SlowScreen(CountDownLatch(0))
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open, broker)
        runner.refusing = true
        assertNull(later { broker.password("a", "h") }.get(WAIT_S, TimeUnit.SECONDS))
        // The refused show leaves nothing in place that keeps the next question from the screen.
        assertNull(broker.shownQuestion)
        runner.refusing = false
        val b = SshQuestion.Password("b", "h")
        val second = later { broker.password("b", "h") }
        awaitState { broker.shownQuestion == b }
        runner.runAll()
        screen.nextStarted().answer("2".toCharArray())
        assertEquals("2", second.get(WAIT_S, TimeUnit.SECONDS))
        runner.runAll()
        assertEquals(listOf("show $b", "hide $b"), screen.events.toList())
        open.countDown()
    }

    @Test
    fun aRejectedHideIsSentAtTheNextCall() {
        val runner = RefusingRunner()
        val broker = SshPromptBroker({ now.get() + ahead.get() }, { false }, runner)
        val screen = SlowScreen(CountDownLatch(0))
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open, broker)
        val a = SshQuestion.Password("a", "h")
        val first = later { broker.password("a", "h") }
        awaitState { broker.shownQuestion == a }
        runner.runAll()
        screen.nextStarted()
        runner.refusing = true
        broker.withdraw()
        assertNull(first.get(WAIT_S, TimeUnit.SECONDS))
        runner.refusing = false
        val b = SshQuestion.Password("b", "h")
        val second = later { broker.password("b", "h") }
        awaitState { broker.shownQuestion == b }
        runner.runAll()
        assertEquals(listOf("show $a", "hide $a", "show $b"), screen.events.toList())
        screen.nextStarted().answer("2".toCharArray())
        assertEquals("2", second.get(WAIT_S, TimeUnit.SECONDS))
        open.countDown()
    }

    @Test
    fun aRefusedHideReachesItsScreenAtTheNextAttach() {
        val runner = RefusingRunner()
        val broker = SshPromptBroker({ now.get() + ahead.get() }, { false }, runner)
        val screen = SlowScreen(CountDownLatch(0))
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open, broker)
        val a = SshQuestion.Password("a", "h")
        val first = later { broker.password("a", "h") }
        awaitState { broker.shownQuestion == a }
        runner.runAll()
        screen.nextStarted()
        runner.refusing = true
        broker.detach(screen)
        assertNull(first.get(WAIT_S, TimeUnit.SECONDS))
        runner.refusing = false
        val next = SlowScreen(CountDownLatch(0))
        broker.attach(next)
        runner.runAll()
        assertEquals(listOf("show $a", "hide $a"), screen.events.toList())
        assertEquals(emptyList<String>(), next.events.toList())
        open.countDown()
    }

    @Test
    fun theEndOfAnAttemptWhoseHideIsRefusedStillReturnsItsResult() {
        val runner = RefusingRunner()
        val broker = SshPromptBroker({ now.get() + ahead.get() }, { false }, runner)
        val screen = SlowScreen(CountDownLatch(0))
        broker.attach(screen)
        val asked = CountDownLatch(1)
        val result =
            later {
                broker.attempt {
                    val answer = later { broker.password("a", "h") }
                    awaitState { broker.shownQuestion != null }
                    runner.runAll()
                    asked.countDown()
                    runner.refusing = true
                    answer
                }
            }
        assertTrue(asked.await(WAIT_S, TimeUnit.SECONDS))
        // The attempt's end takes the question back with a refused hide; the attempt returns all the same.
        val answer = result.get(WAIT_S, TimeUnit.SECONDS)
        assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(0, broker.runningAttempts)
    }

    @Test
    fun eachShowThatRunsIsFollowedByItsOwnHideWhenTheCallsRunLate() {
        val runner = HeldRunner()
        val broker = heldBroker(runner)
        val screen = SlowScreen(CountDownLatch(0))
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open, broker)
        repeat(ROUNDS) { round ->
            val question = SshQuestion.Password("u$round", "h")
            val asked = later { broker.password("u$round", "h") }
            awaitState { broker.shownQuestion == question }
            // Half the rounds run the show before the withdrawal; the others run their calls only
            // after the next question handed its own over.
            if (round % 2 == 0) runner.runAll()
            later { broker.withdraw() }.get(WAIT_S, TimeUnit.SECONDS)
            assertNull(asked.get(WAIT_S, TimeUnit.SECONDS))
        }
        runner.runAll()
        // Only the shows that ran before their withdrawal were shown, each followed by its own hide
        // before any other call.
        val expected =
            (0 until ROUNDS).filter { it % 2 == 0 }.flatMap { round ->
                val question = SshQuestion.Password("u$round", "h")
                listOf("show $question", "hide $question")
            }
        assertEquals(expected, screen.events.toList())
        open.countDown()
    }

    @Test
    fun theHandleClosedStateTurnsTrueInTheLock() {
        val runner = RefusingRunner()
        val broker = SshPromptBroker({ now.get() + ahead.get() }, { false }, runner)
        val screen = SlowScreen(CountDownLatch(0))
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open, broker)
        broker.timeout = Duration.ofSeconds(10)
        // Answered: closed before the hide is run.
        val first = later { broker.password("a", "h") }
        awaitState { broker.shownQuestion != null }
        runner.runAll()
        val a = screen.nextStarted()
        assertFalse(a.closed.value)
        a.answer("1".toCharArray())
        assertTrue(a.closed.value)
        assertEquals("1", first.get(WAIT_S, TimeUnit.SECONDS))
        // Withdrawn while the screen thread refuses the hide: closed all the same.
        val second = later { broker.password("b", "h") }
        awaitState { broker.shownQuestion == SshQuestion.Password("b", "h") }
        runner.runAll()
        val b = screen.nextStarted()
        runner.refusing = true
        broker.withdraw()
        assertTrue(b.closed.value)
        assertNull(second.get(WAIT_S, TimeUnit.SECONDS))
        runner.refusing = false
        // Past its time.
        val third = later { broker.password("c", "h") }
        awaitState { broker.shownQuestion == SshQuestion.Password("c", "h") }
        runner.runAll()
        val c = screen.nextStarted()
        now.addAndGet(Duration.ofSeconds(11).toNanos())
        assertNull(third.get(WAIT_S, TimeUnit.SECONDS))
        assertTrue(c.closed.value)
        open.countDown()
    }

    @Test
    fun aHeldAnswerIsDroppedWhenItsQuestionIsWithdrawnOrItsTimeRunsOut() {
        val release = CountDownLatch(1)
        val screen = SlowScreen(release)
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open)
        val key = later { broker.confirmHostKey(HostKeyQuestionRecord("h", "t", "f")) }
        screen.nextStarted().confirm(true)
        broker.withdraw()
        assertFalse(key.get(WAIT_S, TimeUnit.SECONDS))
        release.countDown()
        awaitState { screen.events.size == 2 }

        val showing = CountDownLatch(1)
        val slow = SlowScreen(showing)
        broker.attach(slow)
        broker.timeout = Duration.ofSeconds(10)
        val password = later { broker.password("me", "edge") }
        slow.nextStarted().answer("x".toCharArray())
        now.addAndGet(Duration.ofSeconds(11).toNanos())
        showing.countDown()
        assertNull(password.get(WAIT_S, TimeUnit.SECONDS))
        open.countDown()
    }

    @Test
    fun theScreenThreadStaysTheSameAfterAShowOrAHideThrows() {
        val threads: MutableList<Thread> = Collections.synchronizedList(mutableListOf())
        val shown = LinkedBlockingQueue<SshQuestionHandle>()
        val a = SshQuestion.Password("a", "h")
        val b = SshQuestion.Password("b", "h")
        broker.attach(
            object : SshQuestionScreen {
                override fun show(question: SshQuestionHandle) {
                    threads += Thread.currentThread()
                    if (question.question == a) throw IllegalStateException("show broke")
                    shown.add(question)
                }

                override fun hide(question: SshQuestionHandle) {
                    threads += Thread.currentThread()
                    if (question.question == b) throw IllegalStateException("hide broke")
                }
            },
        )
        val release = CountDownLatch(1)
        holdAttempt(release)
        assertNull(later { broker.password("a", "h") }.get(WAIT_S, TimeUnit.SECONDS))
        val second = later { broker.password("b", "h") }
        shown.poll(WAIT_S, TimeUnit.SECONDS)!!.answer("2".toCharArray())
        assertEquals("2", second.get(WAIT_S, TimeUnit.SECONDS))
        val third = later { broker.password("c", "h") }
        shown.poll(WAIT_S, TimeUnit.SECONDS)!!.answer("3".toCharArray())
        assertEquals("3", third.get(WAIT_S, TimeUnit.SECONDS))
        awaitState { threads.size == 6 }
        assertEquals(1, threads.toSet().size)
        release.countDown()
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
        // The clock is past the question's time only for the answering thread: the waiting thread
        // cannot end the question first.
        ahead.set(Duration.ofSeconds(31).toNanos())
        question.answer("late".toCharArray())
        ahead.remove()
        assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(question, screen.nextHidden())
        release.countDown()
    }

    @Test
    fun aQuestionWhoseTimeRanOutInLineIsNotShown() {
        val runner = HeldRunner()
        val broker = heldBroker(runner)
        val screen = Screen()
        broker.attach(screen)
        broker.timeout = Duration.ofSeconds(30)
        val release = CountDownLatch(1)
        holdAttempt(release, broker)
        val first = later { broker.password("a", "h") }
        awaitState { broker.shownQuestion == SshQuestion.Password("a", "h") }
        // The first show has returned when the first is answered, so the answer is not held.
        runner.runAll()
        val firstShown = screen.nextShown()
        broker.timeout = Duration.ofSeconds(10)
        val second = later { broker.password("b", "h") }
        awaitState { broker.questionsInLine == 1 }
        // Past the second's time and not the first's, for the answering thread only: the answer to
        // the first makes the second next while the second's own wait has not seen its time run out.
        ahead.set(Duration.ofSeconds(11).toNanos())
        firstShown.answer("1".toCharArray())
        ahead.remove()
        assertEquals("1", first.get(WAIT_S, TimeUnit.SECONDS))
        assertNull(second.get(WAIT_S, TimeUnit.SECONDS))
        runner.runAll()
        assertEquals(firstShown, screen.nextHidden())
        assertNull(broker.shownQuestion)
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
        awaitState { broker.questionsInLine == 1 }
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
        assertEquals(SshQuestion.Password("me", "edge"), broker.shownQuestion)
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
        // The withdrawal returns without waiting for the running show; its hide runs after the show.
        broker.withdraw()
        assertEquals(emptyList<String>(), screen.events.toList())
        release.countDown()
        assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
        val question = SshQuestion.Password("me", "edge")
        // The hide comes on the screen thread after the show returns, maybe after the answer.
        awaitState { screen.events.size == 2 }
        assertEquals(listOf("show $question", "hide $question"), screen.events.toList())
        open.countDown()
    }

    @Test
    fun theScreenCallsRunInTheOrderTheStateChanged() {
        val runner = HeldRunner()
        val broker = heldBroker(runner)
        val screen = SlowScreen(CountDownLatch(0))
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open, broker)
        val a = SshQuestion.Password("a", "h")
        val b = SshQuestion.Password("b", "h")
        val first = later { broker.password("a", "h") }
        awaitState { broker.shownQuestion == a }
        runner.runAll()
        // The first is answered: its hide is handed over and held, and its thread returns all the same.
        screen.nextStarted().answer("1".toCharArray())
        assertEquals("1", first.get(WAIT_S, TimeUnit.SECONDS))
        // The second comes in and is picked; its thread hands its show over behind the first's hide
        // and does not call the screen itself.
        val second = later { broker.password("b", "h") }
        awaitState { broker.shownQuestion == b }
        assertEquals(listOf("show $a"), screen.events.toList())
        assertEquals(2, runner.waiting)
        runner.runAll()
        assertEquals(listOf("show $a", "hide $a", "show $b"), screen.events.toList())
        screen.nextStarted().answer("2".toCharArray())
        assertEquals("2", second.get(WAIT_S, TimeUnit.SECONDS))
        runner.runAll()
        assertEquals(listOf("show $a", "hide $a", "show $b", "hide $b"), screen.events.toList())
        // Every screen call ran where the runner runs them, here on the test's thread.
        assertEquals(setOf(Thread.currentThread()), screen.threads.toSet())
        open.countDown()
    }

    @Test
    fun aQuestionWhoseTimeRanOutBeforeItsShowRunsIsNotShown() {
        val runner = HeldRunner()
        val broker = heldBroker(runner)
        val screen = SlowScreen(CountDownLatch(0))
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open, broker)
        broker.timeout = Duration.ofSeconds(30)
        val a = SshQuestion.Password("a", "h")
        val first = later { broker.password("a", "h") }
        awaitState { broker.shownQuestion == a }
        runner.runAll()
        screen.nextStarted().answer("1".toCharArray())
        assertEquals("1", first.get(WAIT_S, TimeUnit.SECONDS))
        broker.timeout = Duration.ofSeconds(10)
        val second = later { broker.password("b", "h") }
        awaitState { broker.shownQuestion == SshQuestion.Password("b", "h") }
        // The second is picked and its show waits behind the first's hide. The calls run on the
        // test's thread, which sees the clock past the second's time; the second's own thread does
        // not, so it cannot end the second first.
        ahead.set(Duration.ofSeconds(11).toNanos())
        runner.runAll()
        ahead.remove()
        assertNull(second.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(listOf("show $a", "hide $a"), screen.events.toList())
        assertTrue(screen.started.isEmpty())
        open.countDown()
    }

    @Test
    fun aQuestionWithdrawnBeforeItsShowRunsIsNeverShown() {
        val runner = HeldRunner()
        val broker = heldBroker(runner)
        val screen = SlowScreen(CountDownLatch(0))
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open, broker)
        val a = SshQuestion.Password("a", "h")
        val first = later { broker.password("a", "h") }
        awaitState { broker.shownQuestion == a }
        runner.runAll()
        screen.nextStarted().answer("1".toCharArray())
        assertEquals("1", first.get(WAIT_S, TimeUnit.SECONDS))
        val second = later { broker.password("b", "h") }
        awaitState { broker.shownQuestion == SshQuestion.Password("b", "h") }
        // The second's show is handed over and not run yet when the questions are withdrawn.
        broker.withdraw()
        assertNull(second.get(WAIT_S, TimeUnit.SECONDS))
        // The withdrawal ended it, not the end of the attempt.
        assertEquals(1, broker.runningAttempts)
        runner.runAll()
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
        assertNull(broker.shownQuestion)
        assertEquals(0, broker.questionsInLine)
        assertTrue(next.shown.isEmpty())
        // A new question of the running attempt goes to the new screen.
        val again = later { broker.password("me", "edge") }
        next.nextShown().answer("x".toCharArray())
        assertEquals("x", again.get(WAIT_S, TimeUnit.SECONDS))
        release.countDown()
    }

    @Test
    fun aScreenMadeAgainGetsTheQuestionsHandedOnFirstInLineFirst() {
        val screen = Screen()
        broker.attach(screen)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val first = later { broker.password("a", "h") }
        val firstShown = screen.nextShown()
        val second = later { broker.password("b", "h") }
        awaitState { broker.questionsInLine == 1 }
        broker.handOver(screen)
        assertEquals(firstShown, screen.nextHidden())
        assertNull(broker.attachedScreen)
        assertEquals(2, broker.questionsInLine)
        // A question that comes while no screen is attached waits too.
        val third = later { broker.password("c", "h") }
        awaitState { broker.questionsInLine == 3 }
        assertFalse(first.isDone)

        val next = Screen()
        broker.attach(next)
        val again = next.nextShown()
        assertEquals(SshQuestion.Password("a", "h"), again.question)
        assertTrue(screen.shown.isEmpty())
        again.answer("1".toCharArray())
        assertEquals("1", first.get(WAIT_S, TimeUnit.SECONDS))
        next.nextShown().answer("2".toCharArray())
        assertEquals("2", second.get(WAIT_S, TimeUnit.SECONDS))
        next.nextShown().answer("3".toCharArray())
        assertEquals("3", third.get(WAIT_S, TimeUnit.SECONDS))
        release.countDown()
    }

    @Test
    fun aQuestionHandedOnKeepsTheTimeItWasGiven() {
        val screen = Screen()
        broker.attach(screen)
        broker.timeout = Duration.ofSeconds(30)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val answer = later { broker.password("me", "edge") }
        screen.nextShown()
        now.addAndGet(Duration.ofSeconds(20).toNanos())
        broker.handOver(screen)
        val next = Screen()
        broker.attach(next)
        next.nextShown()
        // The time goes on from when it came, not from the new screen.
        now.addAndGet(Duration.ofSeconds(11).toNanos())
        assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
        release.countDown()
    }

    @Test
    fun aQuestionWhoseTimeRunsOutWhileHandedOnIsNotShown() {
        val screen = Screen()
        broker.attach(screen)
        broker.timeout = Duration.ofSeconds(30)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val answer = later { broker.password("me", "edge") }
        screen.nextShown()
        broker.handOver(screen)
        now.addAndGet(Duration.ofSeconds(31).toNanos())
        assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
        val next = Screen()
        broker.attach(next)
        assertNull(broker.shownQuestion)
        assertTrue(next.shown.isEmpty())
        release.countDown()
    }

    @Test
    fun questionsHandedOnAreTakenBackLikeAnyOther() {
        val takers: List<(SshPromptBroker) -> Unit> =
            listOf(
                { it.withdraw() },
                { it.follow(AppEvent.Background(1)) },
            )
        for (take in takers) {
            val broker = SshPromptBroker(clock = { now.get() }, isMainThread = { false })
            val screen = Screen()
            broker.attach(screen)
            val release = CountDownLatch(1)
            holdAttempt(release, broker)
            val answer = later { broker.password("me", "edge") }
            screen.nextShown()
            broker.handOver(screen)
            take(broker)
            assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
            broker.follow(AppEvent.Foreground(2))
            val next = Screen()
            broker.attach(next)
            assertNull(broker.shownQuestion)
            assertTrue(next.shown.isEmpty())
            release.countDown()
        }
    }

    @Test
    fun theEndOfTheLastAttemptTakesBackQuestionsHandedOn() {
        val screen = Screen()
        broker.attach(screen)
        val release = CountDownLatch(1)
        val attempt = holdAttempt(release)
        val answer = later { broker.password("me", "edge") }
        screen.nextShown()
        broker.handOver(screen)
        release.countDown()
        attempt.get(WAIT_S, TimeUnit.SECONDS)
        assertNull(answer.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(0, broker.questionsInLine)
        // With no attempt running, a question answers at once even while handing over.
        assertNull(broker.password("me", "edge"))
    }

    @Test
    fun onlyTheAttachedScreenHandsOn() {
        val screen = Screen()
        broker.attach(screen)
        val release = CountDownLatch(1)
        holdAttempt(release)
        val answer = later { broker.password("me", "edge") }
        val shown = screen.nextShown()
        broker.handOver(Screen())
        assertEquals(screen, broker.attachedScreen)
        shown.answer("x".toCharArray())
        assertEquals("x", answer.get(WAIT_S, TimeUnit.SECONDS))
        // A plain attach after a plain detach still takes the questions back.
        val again = later { broker.password("me", "edge") }
        screen.nextShown()
        broker.detach(screen)
        assertNull(again.get(WAIT_S, TimeUnit.SECONDS))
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
        awaitState { broker.questionsInLine == 1 }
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
        // The answers came while the attempt still ran, not because it ended by itself.
        assertEquals(1, broker.runningAttempts)
        // The show of each was called, so each gets its hide, once.
        awaitState { hidden.size == 2 }
        assertEquals(
            listOf(SshQuestion.Password("me", "edge"), SshQuestion.HostKey("h", "t", "f")).sortedBy { it.toString() },
            hidden.map { it.question }.sortedBy { it.toString() },
        )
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
        awaitState { screen.events.size == 2 }
        assertEquals(listOf("show $question", "hide $question"), screen.events.toList())
        release.countDown()
    }

    @Test
    fun anAnswerGivenInsideAShowThatThrowsIsNoAnswer() {
        val screen = BreakingScreen(IllegalStateException("answered, then failed")) { it.confirm(true) }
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
        awaitState { screen.events.size == 4 }
        assertEquals(
            listOf("show $hostKey", "hide $hostKey", "show $password", "hide $password"),
            screen.events.toList(),
        )
        release.countDown()
    }

    @Test
    fun anErrorFromAShowEndsTheQuestionAndTheScreenThreadGoesOn() {
        // The second show throws an error, not an Exception, which must neither keep the second in
        // place nor stop the screen thread: the third is still shown.
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val threads: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val shown = LinkedBlockingQueue<SshQuestionHandle>()
        broker.attach(
            object : SshQuestionScreen {
                override fun show(question: SshQuestionHandle) {
                    threads += Thread.currentThread().name
                    events += "show ${question.question}"
                    if (question.question == SshQuestion.Password("b", "h")) throw AssertionError("screen broke")
                    shown.add(question)
                }

                override fun hide(question: SshQuestionHandle) {
                    threads += Thread.currentThread().name
                    events += "hide ${question.question}"
                }
            },
        )
        val release = CountDownLatch(1)
        holdAttempt(release)
        val first = later { broker.password("a", "h") }
        val firstShown = shown.poll(WAIT_S, TimeUnit.SECONDS)!!
        val second = later { broker.password("b", "h") }
        awaitState { broker.questionsInLine == 1 }
        firstShown.answer("1".toCharArray())
        assertEquals("1", first.get(WAIT_S, TimeUnit.SECONDS))
        assertNull(second.get(WAIT_S, TimeUnit.SECONDS))
        val third = later { broker.password("c", "h") }
        shown.poll(WAIT_S, TimeUnit.SECONDS)!!.answer("3".toCharArray())
        assertEquals("3", third.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(1, broker.runningAttempts)
        val (a, b, c) = listOf("a", "b", "c").map { SshQuestion.Password(it, "h") }
        awaitState { events.size == 6 }
        assertEquals(
            listOf("show $a", "hide $a", "show $b", "hide $b", "show $c", "hide $c"),
            events.toList(),
        )
        // Only the broker's screen thread called the screen.
        assertEquals(setOf(SshPromptBroker.SCREEN_THREAD_NAME), threads.toSet())
        release.countDown()
    }

    @Test
    fun anAnswerGivenWhileTheShowRunsReachesTheLibraryOnlyOnceTheShowReturns() {
        val release = CountDownLatch(1)
        val screen = SlowScreen(release)
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open)
        val key = later { broker.confirmHostKey(HostKeyQuestionRecord("h", "t", "f")) }
        val hostKey = SshQuestion.HostKey("h", "t", "f")
        // Answered from the test's thread while the show runs on the screen thread: the answer is
        // held, and the question stays on the screen.
        screen.nextStarted().confirm(true)
        assertEquals(hostKey, broker.shownQuestion)
        assertFalse(key.isDone)
        release.countDown()
        assertTrue(key.get(WAIT_S, TimeUnit.SECONDS))
        awaitState { screen.events.size == 2 }
        assertEquals(listOf("show $hostKey", "hide $hostKey"), screen.events.toList())
        open.countDown()
    }

    @Test
    fun anAnswerGivenWhileTheShowRunsIsDroppedWhenTheShowThrows() {
        val release = CountDownLatch(1)
        val screen = SlowScreen(release) { throw IllegalStateException("posted, then failed") }
        broker.attach(screen)
        val open = CountDownLatch(1)
        holdAttempt(open)
        val key = later { broker.confirmHostKey(HostKeyQuestionRecord("h", "t", "f")) }
        // The screen posted the question and the UI accepts it before the show throws.
        screen.nextStarted().confirm(true)
        release.countDown()
        assertFalse(key.get(WAIT_S, TimeUnit.SECONDS))
        assertEquals(1, broker.runningAttempts)
        val hostKey = SshQuestion.HostKey("h", "t", "f")
        awaitState { screen.events.size == 2 }
        assertEquals(listOf("show $hostKey", "hide $hostKey"), screen.events.toList())
        open.countDown()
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
        const val POLL_MS = 5L
        const val ROUNDS = 20
    }
}
