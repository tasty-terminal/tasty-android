package dev.tasty.android.net

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.AppNet
import dev.tasty.android.MainActivity
import dev.tasty.android.ui.remote.KeyPassphraseHost
import dev.tasty.android.ui.remote.SshQuestionHost
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** The activity as the question screen of the app's broker, on a device. */
@RunWith(AndroidJUnit4::class)
class QuestionScreenTest {
    private val prompts = AppNet.of(InstrumentationRegistry.getInstrumentation().targetContext).prompts

    private fun questionsOf(scenario: ActivityScenario<MainActivity>): SshQuestionHost {
        var host: SshQuestionHost? = null
        scenario.onActivity { host = it.questions }
        return checkNotNull(host)
    }

    @Test
    fun theQuestionScreenAttachesWhileStarted() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val host = questionsOf(scenario)
            assertSame(host, prompts.attachedScreen)
            scenario.moveToState(Lifecycle.State.CREATED)
            assertNull(prompts.attachedScreen)
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertSame(host, prompts.attachedScreen)
        }
        assertNull(prompts.attachedScreen)
    }

    @Test
    fun aWithdrawnQuestionLeavesTheScreen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val host = questionsOf(scenario)
            val asking = askUntilShown(prompts, host) { prompts.password("me", "example.org") }
            try {
                val handle = checkNotNull(asking.shown)
                assertTrue(handle.question is SshQuestion.Password)
                asking.stop()
                prompts.withdraw()
                assertTrue(waitFor { host.question.value == null })
                assertTrue(handle.closed.value)
            } finally {
                asking.stop()
                prompts.withdraw()
                asking.join()
            }
        }
    }

    @Test
    fun aQuestionOnScreenWhenTheActivityIsMadeAgainIsShownOnTheNewOne() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val host = questionsOf(scenario)
            val asking = askUntilShown(prompts, host) { prompts.password("me", "example.org") }
            try {
                val handle = checkNotNull(asking.shown)
                scenario.recreate()
                val next = questionsOf(scenario)
                assertNotSame(host, next)
                assertSame(next, prompts.attachedScreen)
                assertTrue(waitFor { next.question.value === handle })
                assertNull(host.question.value)
                assertFalse(handle.closed.value)
                asking.stop()
                handle.answer("x".toCharArray())
                assertTrue(waitFor { next.question.value == null })
            } finally {
                asking.stop()
                prompts.withdraw()
                asking.join()
            }
        }
    }

    @Test
    fun aPassphraseOnScreenWhenTheActivityIsMadeAgainIsShownOnTheNewOne() {
        val net = AppNet.of(InstrumentationRegistry.getInstrumentation().targetContext)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val request = PassphraseRequest("deploy", net.connections)
            var host: KeyPassphraseHost? = null
            scenario.onActivity { host = it.passphrases }
            val first = checkNotNull(host)
            net.passphrases.show(request)
            try {
                assertSame(request, first.request.value)
                scenario.recreate()
                var next: KeyPassphraseHost? = null
                scenario.onActivity { next = it.passphrases }
                assertNotSame(first, next)
                assertTrue(waitFor { checkNotNull(next).request.value === request })
                assertNull(first.request.value)
                assertSame(request, net.passphrases.request)
            } finally {
                net.passphrases.hide(request)
            }
            assertNull(net.passphrases.request)
        }
    }

    /** An attempt that asks [ask] until the screen shows its question, then waits for [stop]. */
    class Asking(
        private val running: AtomicBoolean,
        private val worker: Thread,
        val shown: SshQuestionHandle?,
    ) {
        fun stop() = running.set(false)

        fun join() = worker.join(TIMEOUT_MS)
    }

    companion object {
        const val TIMEOUT_MS = 10_000L

        fun waitFor(condition: () -> Boolean): Boolean {
            val end = System.currentTimeMillis() + TIMEOUT_MS
            while (System.currentTimeMillis() < end) {
                if (condition()) return true
                Thread.sleep(20)
            }
            return condition()
        }

        /**
         * Asks [ask] in one attempt again and again (the broker answers none at once while the
         * app is not yet in the foreground) until [host] shows a question or the time runs out.
         */
        fun askUntilShown(
            prompts: SshPromptBroker,
            host: SshQuestionHost,
            ask: () -> Unit,
        ): Asking {
            val running = AtomicBoolean(true)
            val worker =
                thread(name = "question-test") {
                    prompts.attempt {
                        while (running.get()) {
                            ask()
                            Thread.sleep(20)
                        }
                    }
                }
            waitFor { host.question.value != null }
            return Asking(running, worker, host.question.value)
        }
    }
}
