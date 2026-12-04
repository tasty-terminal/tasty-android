package dev.tasty.android.net

import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.tasty_net.HostKeyQuestionRecord
import uniffi.tasty_net.KeyboardInteractiveRecord
import uniffi.tasty_net.SettingEntry
import uniffi.tasty_net.SshPrompt
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A question of an SSH connection, with only what the library gave for it. */
sealed interface SshQuestion {
    /**
     * The passphrase of the key file [keyFile], the path the library gives: one the configuration
     * names, or a default key file the library tries when the configuration names none.
     */
    data class Passphrase(
        val keyFile: String,
    ) : SshQuestion

    /** The password of [user] on [host]. */
    data class Password(
        val user: String,
        val host: String,
    ) : SshQuestion

    /**
     * One keyboard-interactive round. [name], [instructions] and the prompt texts are the server's
     * own words; the answer has one entry for each prompt.
     */
    data class KeyboardInteractive(
        val name: String,
        val instructions: String,
        val prompts: List<Line>,
    ) : SshQuestion {
        /** One prompt; [echo] says whether the answer may be shown while typed. */
        data class Line(
            val text: String,
            val echo: Boolean,
        )
    }

    /** A host key the user's known hosts list does not have. */
    data class HostKey(
        val host: String,
        val keyType: String,
        val fingerprint: String,
    ) : SshQuestion
}

/**
 * The screen that shows SSH questions. [show] and [hide] are called only on the broker's screen
 * thread, never under the broker's lock, one at a time and in the order the questions changed: a
 * question is shown only when it still waits at the check the screen thread makes just before
 * the [show] (see below), and [hide] comes only for a question whose [show] was called, after it
 * returned. After [hide] the question's answer calls do nothing.
 *
 * The broker checks just before each [show] that the question still waits on this screen. A
 * [SshPromptBroker.detach] or a withdrawal that comes after that check returns without waiting
 * for the screen thread, so a detached screen can still get that one [show], and then its [hide].
 * A screen may ignore the calls it gets after it was detached.
 *
 * An answer given while the question's [show] runs, also one given inside it, is held until the
 * [show] returns: only then does it reach the library, and not at all when the [show] throws.
 *
 * What the screen must do (the broker does not check it): [show] and [hide] return soon and do
 * not wait for another thread, since the later screen calls wait for them. They hand the question
 * to the UI thread, which answers later.
 *
 * A [hide] can come late: when the screen thread refuses a call, the broker hands the hide over
 * again before its next screen call or at the next [SshPromptBroker.attach]. So the screen also
 * watches [SshQuestionHandle.closed] while it shows a question and closes it when that turns
 * true, which happens in the broker's lock as the question ends, without the screen thread.
 */
interface SshQuestionScreen {
    fun show(question: SshQuestionHandle)

    fun hide(question: SshQuestionHandle)
}

/**
 * One question on the screen. Answer it once; later calls, and calls after it was withdrawn, do
 * nothing. The typed arrays are cleared once they are handed on. Its [toString] shows the question
 * only.
 */
class SshQuestionHandle internal constructor(
    val question: SshQuestion,
    private val entry: SshPromptBroker.Entry,
    private val broker: SshPromptBroker,
) {
    /**
     * True once the question has ended: answered, withdrawn or past its time. It turns true in the
     * broker's lock as the question ends, not on the screen thread, so a screen that shows the
     * question closes it on this even when its [SshQuestionScreen.hide] comes late.
     */
    val closed: StateFlow<Boolean> get() = entry.closed.asStateFlow()

    /** Answers a [SshQuestion.Passphrase] or a [SshQuestion.Password] with [text], then clears it. */
    fun answer(text: CharArray) {
        val ok = question is SshQuestion.Passphrase || question is SshQuestion.Password
        try {
            broker.answerFromScreen(
                entry,
                if (ok) SshPromptBroker.Answer.Text(String(text)) else SshPromptBroker.Answer.None,
            )
        } finally {
            text.fill('\u0000')
        }
    }

    /**
     * Answers a [SshQuestion.KeyboardInteractive] with one entry for each prompt, then clears them.
     * Another count is no answer.
     */
    fun answer(lines: List<CharArray>) {
        val round = question as? SshQuestion.KeyboardInteractive
        try {
            val answer =
                if (round != null && round.prompts.size == lines.size) {
                    SshPromptBroker.Answer.Lines(lines.map { String(it) })
                } else {
                    SshPromptBroker.Answer.None
                }
            broker.answerFromScreen(entry, answer)
        } finally {
            lines.forEach { it.fill('\u0000') }
        }
    }

    /** Accepts or refuses a [SshQuestion.HostKey]. */
    fun confirm(accept: Boolean) {
        val ok = question is SshQuestion.HostKey && accept
        broker.answerFromScreen(entry, if (ok) SshPromptBroker.Answer.Accept else SshPromptBroker.Answer.None)
    }

    /** Gives no answer. */
    fun dismiss() = broker.answerFromScreen(entry, SshPromptBroker.Answer.None)

    override fun toString(): String = "SshQuestionHandle($question)"
}

/**
 * Answers the questions of SSH connections by handing them to the screen that is attached. The
 * library calls it on a thread of its own and does not say which connection attempt a question
 * belongs to, so it does not assume the thread. With no screen attached, on the main thread, or
 * when no connection the app opened is still running, it answers at once with no answer; when the
 * last running attempt ends or the screen goes away, it takes back the questions it holds. A
 * question that comes in late from an earlier attempt while a newer one runs can still be shown.
 *
 * How the app uses it ([SshConnections] runs every open in an attempt, the activity attaches its
 * question screen while it is started, and [AppSignalHub] hands on the app events):
 * - Every call that opens an SSH connection is to run inside [attempt]. The number of running
 *   attempts goes down once when the call returns or throws, also when its result is thrown away
 *   after a cancel. Each time it reaches zero the generation goes up and every question is taken
 *   back. A question is shown only in the generation it came in, while an attempt runs.
 * - The screen is to [attach] itself and [detach] when it goes; detaching takes back its questions.
 *   A screen that is made again at once (the activity turned, or took another language) hands its
 *   questions on instead ([handOver]): they wait for the next screen, each with its own time.
 * - On [AppEvent.Background] ([follow]) every question is answered at once (no answer, a host key
 *   refused) until [AppEvent.Foreground]. The opener is to cancel its own `CancelHandle` too.
 * - When the opener cancels an attempt for any reason, it is to call [withdraw] too: taking the
 *   questions back does not wait for the opening call to return. A callback the library already
 *   made stays until it returns, and the library drops a late answer.
 * - One question is shown at a time, in the order they came in. Each one waits up to [timeout]
 *   (the library's `embedded.prompt_timeout`, [useSettings]), also while in line; an answer that
 *   comes after that is no answer, and a question past it is not shown. The library's own wait
 *   for it is separate, and either may end first. How the connection ended is read from the error
 *   the opening call returns, not from the questions.
 *
 * Answers are not kept: the broker hands them to the library and keeps no reference once the
 * callback returns, and no answer is in a log, a [toString] or a state object. Passwords,
 * keyboard-interactive answers and passphrases pass to the library as Kotlin strings, which the
 * Java heap keeps until they are collected and which cannot be wiped; the typed arrays are cleared.
 *
 * The screen calls run on one thread of the broker's own, a daemon thread made on first use. The
 * threads that ask, answer, withdraw, attach, detach, follow or end an attempt hand the calls to it
 * in the order the state changed and neither run them nor wait for them; a question's own thread
 * waits only for its answer, its withdrawal or its time.
 *
 * The callbacks catch every exception of their own and give no answer. They do not call the
 * library back. The broker lives as long as the process, like [NetworkEntry], and so does its
 * screen thread.
 */
class SshPromptBroker internal constructor(
    private val clock: Clock,
    private val isMainThread: () -> Boolean,
    runner: Executor?,
) : SshPrompt {
    constructor(
        clock: Clock = Clock.SYSTEM,
        isMainThread: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() },
    ) : this(clock, isMainThread, null)

    /** A monotonic clock; tests put in their own. */
    fun interface Clock {
        fun nanoTime(): Long

        companion object {
            val SYSTEM = Clock { System.nanoTime() }
        }
    }

    internal sealed interface Answer {
        data object None : Answer

        data object Accept : Answer

        class Text(
            val value: String,
        ) : Answer {
            override fun toString() = "Text"
        }

        class Lines(
            val values: List<String>,
        ) : Answer {
            override fun toString() = "Lines"
        }
    }

    internal class Entry(
        val generation: Long,
        val deadline: Long,
    ) {
        var answer: Answer? = null
        var handle: SshQuestionHandle? = null

        /** Whether [SshQuestionScreen.show] was called for it and no hide yet; in [lock]. */
        var onScreen = false

        /** Whether its [SshQuestionScreen.show] runs now; in [lock]. */
        var inShow = false

        /** The screen's answer that came while its show ran, handed on once the show returns. */
        var held: Answer? = null

        /** True once [answer] is set; set in [lock]. */
        val closed = MutableStateFlow(false)

        /** Ends it with [value] in [lock]; the caller signals the waiting thread. */
        fun end(value: Answer) {
            answer = value
            closed.value = true
        }
    }

    private val lock = ReentrantLock()

    /**
     * Runs the screen calls one at a time in the order they are handed to it, which is the order
     * the state changed: they are handed to it in [lock]. Each call checks in [lock] that it still
     * applies. Tests put in their own.
     */
    private val screenRunner: Executor by lazy {
        runner ?: Executors.newSingleThreadExecutor { task ->
            Thread(task, SCREEN_THREAD_NAME).apply { isDaemon = true }
        }
    }
    private val changed = lock.newCondition()
    private val queue = ArrayDeque<Entry>()

    /** Hides the screen thread refused, handed over again before the next screen call; in [lock]. */
    private val undeliveredHides = ArrayDeque<() -> Unit>()
    private var shown: Entry? = null
    private var screen: SshQuestionScreen? = null

    /** A screen handed its questions on ([handOver]) and the next one has not attached yet. */
    private var handingOver = false
    private var running = 0
    private var generation = 0L
    private var background = false

    /** How long one question waits for its answer. */
    @Volatile var timeout: Duration = DEFAULT_TIMEOUT

    /** Takes [timeout] from the library's `embedded.prompt_timeout` row; keeps it when unreadable. */
    fun useSettings(settings: List<SettingEntry>) {
        settings
            .firstOrNull { it.key == PROMPT_TIMEOUT_KEY }
            ?.let { parseDuration(it.value) }
            ?.let { timeout = it }
    }

    /** The number of opening calls running inside [attempt]. */
    val runningAttempts: Int get() = lock.withLock { running }

    /** The generation of questions; it goes up each time no attempt runs any more. */
    val currentGeneration: Long get() = lock.withLock { generation }

    /** The question the screen shows or is about to show; for tests. */
    internal val shownQuestion: SshQuestion? get() = lock.withLock { shown?.handle?.question }

    /** The attached screen, or null; for tests. */
    internal val attachedScreen: SshQuestionScreen? get() = lock.withLock { screen }

    /** The number of questions waiting in line behind the shown one; for tests. */
    internal val questionsInLine: Int get() = lock.withLock { queue.size }

    /** Runs the opening call [open] as one attempt. */
    fun <T> attempt(open: () -> T): T {
        lock.withLock { running++ }
        try {
            return open()
        } finally {
            lock.withLock {
                running--
                if (running == 0) {
                    generation++
                    withdrawAllLocked()
                }
            }
        }
    }

    /** Takes back every question on the screen and in line: no answer, a host key refused. */
    fun withdraw() {
        lock.withLock { withdrawAllLocked() }
    }

    /**
     * Shows the next questions on [screen], in place of the screen attached before. The questions
     * of that screen are taken back, unless it handed them on ([handOver]): then [screen] shows
     * them, the first in line first.
     */
    fun attach(screen: SshQuestionScreen) {
        lock.withLock {
            val handedOn = handingOver
            handingOver = false
            if (!handedOn) withdrawAllLocked()
            deliverHidesLocked()
            this.screen = screen
            if (handedOn) showNextLocked()
        }
    }

    /** Detaches [screen] when it is the one attached and takes back its questions. */
    fun detach(screen: SshQuestionScreen) {
        lock.withLock {
            if (this.screen !== screen) return
            withdrawAllLocked()
            this.screen = null
        }
    }

    /**
     * Detaches [screen] when it is the one attached and keeps its questions for the screen that
     * attaches next, for a screen that is made again at once (an activity turned, or made again
     * in another language). The shown question is hidden here and goes back to the front of the
     * line; the questions keep waiting, and so do those that come meanwhile. Each keeps the time
     * it was given when it came, which goes on counting: the asker's time is the one that holds.
     * The background, the end of the last attempt and [withdraw] take them back as ever.
     */
    fun handOver(screen: SshQuestionScreen) {
        lock.withLock {
            if (this.screen !== screen) return
            shown?.let { entry ->
                shown = null
                hideLocked(entry)
                queue.addFirst(entry)
            }
            this.screen = null
            handingOver = true
        }
    }

    /** Follows the app's foreground and background. */
    fun follow(event: AppEvent) {
        when (event) {
            is AppEvent.Background -> {
                lock.withLock {
                    background = true
                    handingOver = false
                    withdrawAllLocked()
                }
            }

            is AppEvent.Foreground -> {
                lock.withLock { background = false }
            }

            is AppEvent.NetworkChanged, AppEvent.NetworkLost -> {}
        }
    }

    override fun passphrase(keyFile: String): String? = (ask(SshQuestion.Passphrase(keyFile)) as? Answer.Text)?.value

    override fun password(
        user: String,
        host: String,
    ): String? = (ask(SshQuestion.Password(user, host)) as? Answer.Text)?.value

    override fun keyboardInteractive(request: KeyboardInteractiveRecord): List<String>? =
        (
            ask(
                SshQuestion.KeyboardInteractive(
                    request.name,
                    request.instructions,
                    request.prompts.map { SshQuestion.KeyboardInteractive.Line(it.text, it.echo) },
                ),
            ) as? Answer.Lines
        )?.values

    override fun confirmHostKey(question: HostKeyQuestionRecord): Boolean =
        ask(SshQuestion.HostKey(question.host, question.keyType, question.fingerprint)) == Answer.Accept

    /** Asks [question] and waits for its answer; [Answer.None] for every way it gets none. */
    private fun ask(question: SshQuestion): Answer =
        try {
            askOrThrow(question)
        } catch (_: Throwable) {
            Answer.None
        }

    private fun askOrThrow(question: SshQuestion): Answer {
        if (isMainThread()) return Answer.None
        val entry =
            lock.withLock {
                if ((screen == null && !handingOver) || background || running == 0) {
                    null
                } else {
                    val added = Entry(generation, clock.nanoTime() + timeout.toNanos())
                    added.handle = SshQuestionHandle(question, added, this)
                    queue.addLast(added)
                    showNextLocked()
                    added
                }
            } ?: return Answer.None
        lock.withLock {
            try {
                while (entry.answer == null) {
                    val left = entry.deadline - clock.nanoTime()
                    if (left <= 0) break
                    changed.awaitNanos(minOf(left, MAX_WAIT_SLICE))
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            // Ends it with no answer when its time ran out or the wait was interrupted.
            finishLocked(entry, Answer.None)
            val answer = entry.answer ?: Answer.None
            entry.end(Answer.None)
            return answer
        }
    }

    /**
     * An answer from the screen. While the question's show runs it is held, and the show's end
     * hands it on or drops it; otherwise it ends the question and shows the next one. Only the
     * first answer counts.
     */
    internal fun answerFromScreen(
        entry: Entry,
        answer: Answer,
    ) = lock.withLock {
        when {
            entry.answer != null || entry.held != null -> {}

            // An answer that comes once the question's time is up is no answer.
            entry.inShow -> {
                entry.held = if (isPastDeadline(entry)) Answer.None else answer
            }

            else -> {
                finishLocked(entry, answer)
            }
        }
    }

    /** Ends [entry] with [answer] unless it has one, and shows the next question; in [lock]. */
    private fun finishLocked(
        entry: Entry,
        answer: Answer,
    ) {
        if (entry.answer != null) return
        // An answer that comes once the question's time is up is no answer.
        entry.end(if (isPastDeadline(entry)) Answer.None else answer)
        entry.held = null
        changed.signalAll()
        queue.remove(entry)
        if (shown === entry) {
            shown = null
            hideLocked(entry)
            showNextLocked()
        }
    }

    /**
     * Shows the first question in line that may be shown; the others before it get no answer.
     * While a screen hands its questions on they stay in line for the next one.
     */
    private fun showNextLocked() {
        if (shown != null) return
        if (screen == null && handingOver) return
        while (true) {
            val next = queue.removeFirstOrNull() ?: return
            val target = screen
            val stale = next.generation != generation || isPastDeadline(next)
            if (target == null || background || running == 0 || stale) {
                next.end(Answer.None)
                changed.signalAll()
                continue
            }
            val handle = next.handle ?: return
            shown = next
            if (screenCallLocked { showIfWaiting(target, next, handle) }) return
            // The screen thread refused the show: the question ends with no answer, and so do the
            // next ones while it refuses.
            shown = null
            next.end(Answer.None)
            changed.signalAll()
        }
    }

    /**
     * Shows [entry] on [target] unless it got its answer, its time is up or the screen changed
     * since it was put in line; on the screen thread. A question whose time ran out meanwhile ends
     * with no answer. The answer the screen gave while the show ran is handed on when the show
     * returns. A show that throws, with any throwable, ends the question with no answer and drops
     * that answer, and its hide still comes, since the screen may have shown it in part.
     */
    private fun showIfWaiting(
        target: SshQuestionScreen,
        entry: Entry,
        handle: SshQuestionHandle,
    ) {
        val waiting =
            lock.withLock {
                when {
                    shown !== entry || entry.answer != null || screen !== target -> {
                        false
                    }

                    isPastDeadline(entry) -> {
                        finishLocked(entry, Answer.None)
                        false
                    }

                    else -> {
                        entry.onScreen = true
                        entry.inShow = true
                        true
                    }
                }
            }
        if (!waiting) return
        val returned =
            try {
                target.show(handle)
                true
            } catch (_: Throwable) {
                false
            }
        lock.withLock {
            entry.inShow = false
            val held = entry.held
            entry.held = null
            when {
                !returned -> finishLocked(entry, Answer.None)
                held != null -> finishLocked(entry, held)
            }
        }
    }

    private fun isPastDeadline(entry: Entry) = entry.deadline - clock.nanoTime() <= 0

    private fun withdrawAllLocked() {
        for (entry in queue) entry.end(Answer.None)
        queue.clear()
        shown?.let { entry ->
            entry.end(Answer.None)
            entry.held = null
            shown = null
            hideLocked(entry)
        }
        changed.signalAll()
    }

    /**
     * Hands the hide of [entry] to the screen thread; it runs only when the show of [entry] was
     * called. When the screen thread refuses it, it is kept and handed over again before the next
     * screen call or at the next [attach].
     */
    private fun hideLocked(entry: Entry) {
        val target = screen ?: return
        val handle = entry.handle ?: return
        val hide = {
            val wasShown =
                lock.withLock {
                    entry.onScreen.also { entry.onScreen = false }
                }
            if (wasShown) target.hide(handle)
        }
        if (!screenCallLocked(hide)) undeliveredHides.addLast(hide)
    }

    /**
     * Hands [call] to the screen thread, in [lock] so the calls keep the order of the changes, after
     * the hides it refused before. False when the screen thread refused [call] or a hide before it;
     * a refusal throws nothing here.
     */
    private fun screenCallLocked(call: () -> Unit): Boolean = deliverHidesLocked() && submitLocked(call)

    /** Hands the refused hides over again, in order; false when one is refused again. */
    private fun deliverHidesLocked(): Boolean {
        while (undeliveredHides.isNotEmpty()) {
            if (!submitLocked(undeliveredHides.first())) return false
            undeliveredHides.removeFirst()
        }
        return true
    }

    /** Hands [call] to the screen thread; false when it is refused. */
    private fun submitLocked(call: () -> Unit): Boolean =
        try {
            screenRunner.execute {
                try {
                    call()
                } catch (_: Throwable) {
                    // A failing hide does not stop the others; a failing show ended its question.
                }
            }
            true
        } catch (_: Throwable) {
            false
        }

    override fun toString(): String = "SshPromptBroker"

    companion object {
        /** The library's default of `embedded.prompt_timeout`, used until [useSettings]. */
        val DEFAULT_TIMEOUT: Duration = Duration.ofMinutes(5)

        /** The library's setting of the question wait. */
        const val PROMPT_TIMEOUT_KEY = "embedded.prompt_timeout"

        /** The name of the broker's screen thread. */
        const val SCREEN_THREAD_NAME = "tasty-ssh-question-screen"

        /** The waiting thread looks at the clock at least this often. */
        private val MAX_WAIT_SLICE = TimeUnit.MILLISECONDS.toNanos(50)

        /**
         * A duration as the library's settings show it: a whole number and a unit (`ns`, `µs`,
         * `ms`, `s`, `min`, `h`), or null for any other text.
         */
        internal fun parseDuration(text: String): Duration? {
            val match = Regex("""^\s*(\d+)\s*(ns|µs|us|ms|s|min|h)\s*$""").matchEntire(text) ?: return null
            val value = match.groupValues[1].toLongOrNull() ?: return null
            return when (match.groupValues[2]) {
                "ns" -> Duration.ofNanos(value)
                "µs", "us" -> Duration.ofNanos(value * 1000)
                "ms" -> Duration.ofMillis(value)
                "s" -> Duration.ofSeconds(value)
                "min" -> Duration.ofMinutes(value)
                else -> Duration.ofHours(value)
            }
        }
    }
}
