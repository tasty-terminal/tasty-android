package dev.tasty.android.hub

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.ui.KeyboardSetting.Companion.shell
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/**
 * The address that ends a sign-in, opened as a browser does it, and the window that comes to the front.
 * The windows are opened from outside the app too, so that no activity of a test library is among them.
 */
@RunWith(AndroidJUnit4::class)
class HubReturnTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val hub = FakeHub()
    private val device = SignInDevice(hub, app)
    private val returned = AtomicInteger()

    /** The window in front, and every window there is. Only on the main thread. */
    private var front: MainActivity? = null
    private val windows = LinkedHashSet<MainActivity>()
    private var aloneBefore = false

    private val watch =
        object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(
                activity: Activity,
                savedInstanceState: Bundle?,
            ) {
                if (activity is MainActivity) windows += activity
            }

            override fun onActivityStarted(activity: Activity) = Unit

            override fun onActivityResumed(activity: Activity) {
                if (activity is MainActivity) front = activity
            }

            override fun onActivityPaused(activity: Activity) {
                if (front === activity) front = null
            }

            override fun onActivityStopped(activity: Activity) = Unit

            override fun onActivitySaveInstanceState(
                activity: Activity,
                outState: Bundle,
            ) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                windows.removeAll { it === activity }
                if (activity is HubReturnActivity) returned.incrementAndGet()
            }
        }

    @Before
    fun begin() {
        closeWindows()
        app.registerActivityLifecycleCallbacks(watch)
        device.onMain { aloneBefore = HubProcess.alone }
        HubAccount.replace(device.account)
    }

    @After
    fun close() {
        closeWindows()
        app.unregisterActivityLifecycleCallbacks(watch)
        HubAccount.replace(null)
        device.onMain { HubProcess.alone = aloneBefore }
        device.close()
        hub.close()
    }

    private fun tasks() = (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).appTasks

    private fun taskIds() = tasks().mapNotNull { it.taskInfo?.taskId }

    private fun closeWindows() {
        tasks().forEach { it.finishAndRemoveTask() }
        device.waitUntil("every window is closed") { tasks().isEmpty() }
    }

    private fun frontTask(): Int? = device.onMain { front?.taskId }

    /** Opens another window and gives its task. */
    private fun openWindow(): Int {
        val before = taskIds()
        // A new task, also when there is one already.
        shell("am start -f 0x18000000 -n ${app.packageName}/${MainActivity::class.java.name}")
        device.waitUntil("a new window is in front") { frontTask().let { it != null && it !in before } }
        return checkNotNull(frontTask())
    }

    /** As the browser would be in front. */
    private fun leaveApp() {
        shell("input keyevent KEYCODE_HOME")
        device.waitUntil("the app is behind") { frontTask() == null }
    }

    /** Opens [address] from outside the app, and waits until the activity that took it is gone. */
    private fun open(address: String) {
        val before = returned.get()
        shell(
            "am start -f 0x10000000 -a android.intent.action.VIEW -c android.intent.category.BROWSABLE " +
                "-d $address -p ${app.packageName}",
        )
        device.waitUntil("the address was taken") { returned.get() > before }
    }

    /** The system takes a task off the list a little after its activity is gone. */
    private fun waitForTasks(vararg windows: Int) =
        device.waitUntil("only the windows are left") { taskIds().toSet() == windows.toSet() }

    private fun assertStaysBehind() {
        Thread.sleep(1500)
        assertEquals(null, frontTask())
    }

    @Test
    fun theOnlyWindowComesBack() {
        val window = openWindow()
        val address = device.approved(window)
        leaveApp()
        open(address)
        device.waitUntil("the window is back") { frontTask() == window }
        device.waitUntil("signed in") { device.account.state.value is HubState.SignedIn }
        assertEquals(listOf(Route.Token), hub.routes())
        // The activity that took the address leaves no task behind.
        waitForTasks(window)
    }

    @Test
    fun ofTwoWindowsTheOneTheSignInStartedInComesBack() {
        val first = openWindow()
        val second = openWindow()
        assertNotEquals(first, second)
        for (window in listOf(first, second, first)) {
            val address = device.approved(window)
            leaveApp()
            // Declined, so that the next round can sign in again.
            open(address.replace(Regex("code=[^&]*"), "error=access_denied"))
            device.waitUntil("the window $window is back") { frontTask() == window }
            waitForTasks(first, second)
        }
    }

    @Test
    fun anAddressNobodyWaitsForLeavesTheAppBehind() {
        val window = openWindow()
        leaveApp()
        open("${SignInDevice.RETURN}?code=1&state=1")
        assertStaysBehind()
        // One for another attempt, too.
        val address = device.approved(window)
        open("${address}x")
        assertStaysBehind()
        assertEquals(emptyList<Route>(), hub.routes())
        // The control.
        open(address)
        device.waitUntil("the window is back") { frontTask() == window }
    }

    /** The process ended while the browser was open, so nobody knows the attempt any more. */
    @Test
    fun anAddressThatStartedTheProcessOpensTheApp() {
        val first = openWindow()
        leaveApp()
        device.onMain { HubProcess.alone = true }
        open("${SignInDevice.RETURN}?code=1&state=1")
        device.waitUntil("the window is back") { frontTask() == first }

        val second = openWindow()
        leaveApp()
        device.onMain { HubProcess.alone = true }
        open("${SignInDevice.RETURN}?code=1&state=1")
        device.waitUntil("one of the windows is back") { frontTask() in listOf(first, second) }
        waitForTasks(first, second)

        closeWindows()
        device.onMain { HubProcess.alone = true }
        open("${SignInDevice.RETURN}?code=1&state=1")
        device.waitUntil("a new window is in front") { frontTask().let { it != null && it !in listOf(first, second) } }
        waitForTasks(checkNotNull(frontTask()))
        assertEquals(emptyList<Route>(), hub.routes())
        // A window was made, so the next one is not the first.
        assertEquals(false, device.onMain { HubProcess.alone })
    }

    @Test
    fun anAddressThatComesWhileTheWindowIsMadeAgainCounts() {
        val window = openWindow()
        val address = device.approved(window)
        val old = device.onMain { checkNotNull(front).also { it.recreate() } }
        open(address)
        device.waitUntil("the window was made again") { device.onMain { old !in windows && front != null } }
        device.waitUntil("signed in") { device.account.state.value is HubState.SignedIn }
        assertEquals(listOf(Route.Token), hub.routes())
        device.waitUntil("the window is in front") { frontTask() == window }
    }
}
