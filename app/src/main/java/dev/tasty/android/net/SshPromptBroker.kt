package dev.tasty.android.net

import android.os.Looper
import uniffi.tasty_net.HostKeyQuestionRecord
import uniffi.tasty_net.KeyboardInteractiveRecord
import uniffi.tasty_net.SettingEntry
import uniffi.tasty_net.SshPrompt
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A question of an SSH connection, with only what the library gave for it. */
sealed interface SshQuestion {
    /** The passphrase of the key file [keyFile] (a path the configuration names). */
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
 * The screen that shows SSH questions. [show] and [hide] are called on the library thread that
 * asks, or on the thread that answered or withdrew another question, never under the broker's lock.
 * They are called one at a time and in the order the questions changed: a question is shown only
 * while it still waits, and [hide] comes only for a question whose [show] was called, after it
 * returned. After [hide] the question's answer calls do nothing.
 *
 * What the screen must do (the broker does not check it): [show] and [hide] return soon and do
 * not wait for another thread, since the other screen calls wait for them; and they do not call
 * the broker or the question (an answer, [SshPromptBroker.withdraw], [SshPromptBroker.detach] and
 * the like) on the same thread. They hand the question to the UI thread, which answers later.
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
    /** Answers a [SshQuestion.Passphrase] or a [SshQuestion.Password] with [text], then clears it. */
    fun answer(text: CharArray) {
        val ok = question is SshQuestion.Passphrase || question is SshQuestion.Password
        try {
            broker.finish(entry, if (ok) SshPromptBroker.Answer.Text(String(text)) else SshPromptBroker.Answer.None)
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
            broker.finish(entry, answer)
        } finally {
            lines.forEach { it.fill('\u0000') }
        }
    }

    /** Accepts or refuses a [SshQuestion.HostKey]. */
    fun confirm(accept: Boolean) {
        val ok = question is SshQuestion.HostKey && accept
        broker.finish(entry, if (ok) SshPromptBroker.Answer.Accept else SshPromptBroker.Answer.None)
    }

    /** Gives no answer. */
    fun dismiss() = broker.finish(entry, SshPromptBroker.Answer.None)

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
 * How the app is to use it (no app code opens an SSH connection, attaches a screen or follows the
 * app events yet):
 * - Every call that opens an SSH connection is to run inside [attempt]. The number of running
 *   attempts goes down once when the call returns or throws, also when its result is thrown away
 *   after a cancel. Each time it reaches zero the generation goes up and every question is taken
 *   back. A question is shown only in the generation it came in, while an attempt runs.
 * - The screen is to [attach] itself and [detach] when it goes; detaching takes back its questions.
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
 * The callbacks catch every exception of their own and give no answer. They do not call the
 * library back. The broker lives as long as the process, like [NetworkEntry].
 */
class SshPromptBroker(
    private val clock: Clock = Clock.SYSTEM,
    private val isMainThread: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() },
) : SshPrompt {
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
    }

    private val lock = ReentrantLock()

    /**
     * Held by the thread that runs the screen calls, taken before [lock] and never under it, and
     * only tried: no thread waits for it. The calls are put in [calls] in [lock], in the order the
     * state changed, and run from the front one at a time; each checks in [lock] that it still
     * applies.
     */
    private val screenLock = ReentrantLock()

    /** The screen calls not run yet, in the order the state changed; in [lock]. */
    private val calls = ArrayDeque<() -> Unit>()
    private val changed = lock.newCondition()
    private val queue = ArrayDeque<Entry>()
    private var shown: Entry? = null
    private var screen: SshQuestionScreen? = null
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
            runCalls()
        }
    }

    /** Takes back every question on the screen and in line: no answer, a host key refused. */
    fun withdraw() {
        lock.withLock { withdrawAllLocked() }
        runCalls()
    }

    /** Shows the next questions on [screen], in place of the screen attached before. */
    fun attach(screen: SshQuestionScreen) {
        lock.withLock {
            withdrawAllLocked()
            this.screen = screen
        }
        runCalls()
    }

    /** Detaches [screen] when it is the one attached and takes back its questions. */
    fun detach(screen: SshQuestionScreen) {
        lock.withLock {
            if (this.screen !== screen) return
            withdrawAllLocked()
            this.screen = null
        }
        runCalls()
    }

    /** Follows the app's foreground and background. */
    fun follow(event: AppEvent) {
        when (event) {
            is AppEvent.Background -> {
                lock.withLock {
                    background = true
                    withdrawAllLocked()
                }
                runCalls()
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
                if (screen == null || background || running == 0) {
                    null
                } else {
                    val added = Entry(generation, clock.nanoTime() + timeout.toNanos())
                    added.handle = SshQuestionHandle(question, added, this)
                    queue.addLast(added)
                    showNextLocked()
                    added
                }
            } ?: return Answer.None
        runCalls()
        var timedOut = false
        lock.withLock {
            try {
                while (entry.answer == null) {
                    val left = entry.deadline - clock.nanoTime()
                    if (left <= 0) {
                        timedOut = true
                        break
                    }
                    changed.awaitNanos(minOf(left, MAX_WAIT_SLICE))
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                timedOut = true
            }
        }
        if (timedOut) finish(entry, Answer.None)
        return lock.withLock {
            val answer = entry.answer ?: Answer.None
            entry.answer = Answer.None
            answer
        }
    }

    /** Ends [entry] with [answer] unless it has one, and shows the next question. */
    internal fun finish(
        entry: Entry,
        answer: Answer,
    ) {
        lock.withLock { finishLocked(entry, answer) }
        runCalls()
    }

    private fun finishLocked(
        entry: Entry,
        answer: Answer,
    ) {
        if (entry.answer != null) return
        // An answer that comes once the question's time is up is no answer.
        entry.answer = if (isPastDeadline(entry)) Answer.None else answer
        changed.signalAll()
        queue.remove(entry)
        if (shown === entry) {
            shown = null
            hideLocked(entry)
            showNextLocked()
        }
    }

    /** Shows the first question in line that may be shown; the others before it get no answer. */
    private fun showNextLocked() {
        if (shown != null) return
        while (true) {
            val next = queue.removeFirstOrNull() ?: return
            val target = screen
            val stale = next.generation != generation || isPastDeadline(next)
            if (target == null || background || running == 0 || stale) {
                next.answer = Answer.None
                changed.signalAll()
                continue
            }
            shown = next
            val handle = next.handle ?: return
            calls.addLast { showIfWaiting(target, next, handle) }
            return
        }
    }

    /**
     * Shows [entry] on [target] unless it got its answer, its time is up or the screen changed
     * since it was put in line. A question whose time ran out meanwhile ends with no answer. A
     * show that throws, with any throwable, ends the question with no answer, also one given
     * inside the show, and its hide still comes, since the screen may have shown it in part.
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
                        true
                    }
                }
            }
        if (!waiting) return
        try {
            target.show(handle)
        } catch (_: Throwable) {
            lock.withLock {
                if (entry.answer == null) finishLocked(entry, Answer.None) else entry.answer = Answer.None
                changed.signalAll()
            }
        }
    }

    private fun isPastDeadline(entry: Entry) = entry.deadline - clock.nanoTime() <= 0

    private fun withdrawAllLocked() {
        for (entry in queue) entry.answer = Answer.None
        queue.clear()
        shown?.let { entry ->
            entry.answer = Answer.None
            shown = null
            hideLocked(entry)
        }
        changed.signalAll()
    }

    /** Puts the hide of [entry] in line; it runs only when the show of [entry] was called. */
    private fun hideLocked(entry: Entry) {
        val target = screen ?: return
        val handle = entry.handle ?: return
        calls.addLast {
            val wasShown =
                lock.withLock {
                    entry.onScreen.also { entry.onScreen = false }
                }
            if (wasShown) target.hide(handle)
        }
    }

    /**
     * Runs the screen calls in line, from the front, one at a time. It does not wait for another
     * thread's screen call: when another thread holds the screen lock, that thread runs the calls,
     * and it looks at the line again after it lets the lock go. A call made from inside a screen
     * call on the same thread only puts its calls in line; the loop runs them after the current
     * one returns.
     */
    private fun runCalls() {
        if (screenLock.isHeldByCurrentThread) return
        while (lock.withLock { calls.isNotEmpty() }) {
            if (!screenLock.tryLock()) return
            try {
                while (true) {
                    val call = lock.withLock { calls.removeFirstOrNull() } ?: break
                    try {
                        call()
                    } catch (_: Throwable) {
                        // A failing hide does not stop the others; a failing show ended its question.
                    }
                }
            } finally {
                screenLock.unlock()
            }
        }
    }

    override fun toString(): String = "SshPromptBroker"

    companion object {
        /** The library's default of `embedded.prompt_timeout`, used until [useSettings]. */
        val DEFAULT_TIMEOUT: Duration = Duration.ofMinutes(5)

        /** The library's setting of the question wait. */
        const val PROMPT_TIMEOUT_KEY = "embedded.prompt_timeout"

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
