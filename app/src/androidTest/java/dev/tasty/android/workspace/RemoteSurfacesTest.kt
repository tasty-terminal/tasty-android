package dev.tasty.android.workspace

import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.MainActivity
import dev.tasty.android.core.SplitOrientation
import dev.tasty.android.core.SurfaceKind
import dev.tasty.android.core.SurfaceNode
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.remote.ExplorerSurface
import dev.tasty.android.ui.remote.RemoteSurface
import dev.tasty.android.ui.remote.ViewerFile
import dev.tasty.android.ui.remote.ViewerSurface
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Explorer and the viewers as surfaces of the workspace, of a host that is not there: they need no
 * server to open in a tab, to stay across a recreation, to split and to close.
 */
@RunWith(AndroidJUnit4::class)
class RemoteSurfacesTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun <T> ActivityScenario<MainActivity>.model(use: (WorkspaceViewModel) -> T): T {
        var result: Result<T>? = null
        onActivity { result = runCatching { use(ViewModelProvider(it)[WorkspaceViewModel::class.java]) } }
        return checkNotNull(result).getOrThrow()
    }

    private fun ActivityScenario<MainActivity>.text(id: Int): String {
        var text = ""
        onActivity { text = it.getString(id) }
        return text
    }

    private fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> =
        sequence {
            yield(root)
            for (i in 0 until root.childCount) root.getChild(i)?.let { yieldAll(nodes(it)) }
        }

    private fun waitForText(text: String) {
        val end = System.nanoTime() + WAIT_NANOS
        while (true) {
            instrumentation.waitForIdleSync()
            val root = instrumentation.uiAutomation.rootInActiveWindow
            if (root != null && nodes(root).any { it.text?.toString() == text }) return
            check(System.nanoTime() < end) { "not on screen: $text" }
            Thread.sleep(STEP_MS)
        }
    }

    private fun surfaceInFocus(model: WorkspaceViewModel): SurfaceNode.Surface {
        val pane = checkNotNull(model.snapshot.value.focusedPane())
        val tab = pane.tabs.first { it.id == pane.activeTab }
        return tab.nodes.filterIsInstance<SurfaceNode.Surface>().first { it.id == tab.focusedSurface }
    }

    @Test
    fun explorerOpensInATabAndStaysAcrossARecreation() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.model { it.openExplorer(NO_PROFILE, null) }
            val (id, before) =
                scenario.model { model ->
                    val node = surfaceInFocus(model)
                    assertEquals(SurfaceKind.EXPLORER, node.kind)
                    node.id.toLong() to checkNotNull(model.remote(node.id.toLong()))
                }
            assertTrue(before is ExplorerSurface)
            waitForText(scenario.text(R.string.conn_profile_gone_title))
            shot("surface-explorer")
            // The head still names a host whose profile is gone.
            scenario.model { before.alias = "build-box" }
            scenario.recreate()
            waitForText(scenario.text(R.string.conn_profile_gone_title))
            waitForText("build-box")
            assertSame(before, scenario.model { it.remote(id) })
        }
    }

    @Test
    fun aViewerOpensInItsOwnTabAndSplitsWithATerminal() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.model { it.openExplorer(NO_PROFILE, null) }
            scenario.model { it.openViewer(NO_PROFILE, ViewerFile("/srv/README.md", "README.md", null)) }
            scenario.model { model ->
                val pane = checkNotNull(model.snapshot.value.focusedPane())
                assertEquals(3, pane.tabs.size)
                assertEquals("README.md", pane.tabs.last().title)
                val node = surfaceInFocus(model)
                assertEquals(SurfaceKind.VIEWER, node.kind)
                assertTrue(model.remote(node.id.toLong()) is ViewerSurface)
                model.splitSurface(node.id.toLong(), SplitOrientation.STACKED)
                assertEquals(SurfaceKind.TERMINAL, surfaceInFocus(model).kind)
            }
            waitForText("/srv/README.md")
            shot("surface-viewer-split")
        }
    }

    @Test
    fun closingTheTabEndsWhatItHeld() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.model { it.openExplorer(NO_PROFILE, null) }
            val id = scenario.model { surfaceInFocus(it).id.toLong() }
            val held: RemoteSurface? = scenario.model { it.remote(id) }
            assertNotNull(held)
            scenario.model { it.closeSurface(id) }
            assertNull(scenario.model { it.remote(id) })
            assertEquals(SurfaceKind.TERMINAL, scenario.model { surfaceInFocus(it).kind })
        }
    }

    private companion object {
        const val NO_PROFILE = "no-such-profile"
        const val WAIT_NANOS = 15_000_000_000L
        const val STEP_MS = 100L
    }
}
