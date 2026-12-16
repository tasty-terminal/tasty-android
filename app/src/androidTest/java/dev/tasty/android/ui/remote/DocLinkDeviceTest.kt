package dev.tasty.android.ui.remote

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.AttemptStatus
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.SftpResult
import dev.tasty.android.net.SshOwner
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.FileReader
import dev.tasty.android.remote.files.FileSource
import dev.tasty.android.remote.files.RemoteFiles
import dev.tasty.android.remote.viewer.AppDocRenderer
import dev.tasty.android.remote.viewer.DocLink
import dev.tasty.android.ui.TastyTokens
import dev.tasty.android.ui.theme.TastyTheme
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.SftpEntryRecord
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord
import uniffi.tasty_net.SftpMetadataRecord
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Links of a document tapped in its frame on a device, on the viewer's surface with a session over
 * one document held here: the list each opens and what its rows do. No server is needed.
 */
@RunWith(AndroidJUnit4::class)
class DocLinkDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** A session over [TEXT], a folder and a file; any other path is not there. */
    private class Source(
        private val gone: AtomicBoolean,
    ) : FileSource {
        override fun canonicalize(path: String): SftpResult<String> = SftpResult.Ok(path)

        override fun list(path: String): SftpResult<List<SftpEntryRecord>> = SftpResult.Failed(SftpFailure.NotFound())

        override fun stat(path: String): SftpResult<SftpMetadataRecord> =
            if (gone.get()) SftpResult.Failed(SftpFailure.SessionLost()) else there(path)

        private fun there(path: String): SftpResult<SftpMetadataRecord> =
            when (path) {
                "$FOLDER/docs" -> SftpResult.Ok(SftpMetadataRecord(SftpFileKindRecord.DIR, null, null, null))
                "$FOLDER/docs/setup.md" -> SftpResult.Ok(SftpMetadataRecord(SftpFileKindRecord.FILE, 10u, null, null))
                else -> SftpResult.Failed(SftpFailure.NotFound())
            }

        override fun lstat(path: String) = stat(path)

        override fun readLink(path: String): SftpResult<String> = SftpResult.Failed(SftpFailure.NotFound())

        override fun readAll(
            path: String,
            limit: ULong,
        ): SftpResult<ByteArray> = SftpResult.Failed(SftpFailure.NotFound())

        override fun openRead(path: String): SftpResult<FileReader> = SftpResult.Ok(Reader())
    }

    private class Reader : FileReader {
        private var given = false

        override fun read(maxLen: ULong): SftpResult<ByteArray> {
            val bytes = if (given) ByteArray(0) else TEXT.toByteArray()
            given = true
            return SftpResult.Ok(bytes)
        }

        override fun readAt(
            offset: ULong,
            len: ULong,
        ): SftpResult<ByteArray> = SftpResult.Failed(SftpFailure.NotFound())

        override fun close() = Unit
    }

    private class Session(
        gone: AtomicBoolean,
    ) : FilesSession {
        override val files = RemoteFiles(Source(gone))

        override fun close() = Unit
    }

    /** Opens at once, or once [hold] is let go; [gone] ends the sessions opened until then. */
    private class Line : FilesLine {
        @Volatile private var gone = AtomicBoolean()

        @Volatile var hold = CountDownLatch(0)

        fun lose() {
            gone.set(true)
            gone = AtomicBoolean()
        }

        override fun start(owner: SshOwner): FilesAttempt =
            object : FilesAttempt {
                override val status = MutableStateFlow<AttemptStatus>(AttemptStatus.Running)

                override fun cancel() = Unit

                override fun cancelAhead(ahead: AttemptInfo) = Unit

                override fun await(): OpenResult<FilesSession> {
                    hold.await(WAIT_MS, TimeUnit.MILLISECONDS)
                    return OpenResult.Opened(Session(gone))
                }
            }

        override fun release(owner: SshOwner) = Unit

        override fun foreground() = true
    }

    /** The viewer of the document on the screen, and what it asked to open. */
    private inner class Bench(
        target: String? = null,
    ) : AutoCloseable {
        val opened = CopyOnWriteArrayList<ViewerFile>()
        val folders = CopyOnWriteArrayList<String>()
        val line = Line()
        private val file = ViewerFile("$FOLDER/README.md", "README.md", null, target)
        val model =
            DocViewerModel(
                file,
                FileFormat.Markdown,
                line,
                AppDocRenderer("Image did not load") { error("no diagrams here") },
                "Image did not load",
                onOpen = { opened += it },
            )
        private lateinit var surface: ViewerSurface
        val focused = mutableStateOf(true)
        val scenario: ActivityScenario<ComponentActivity> = ActivityScenario.launch(ComponentActivity::class.java)

        init {
            scenario.onActivity { activity ->
                surface = ViewerSurface(activity.applicationContext, "no-such-profile", file, model)
                activity.setContent {
                    TastyTheme(darkTheme = true) {
                        RemoteSurfaceView(surface, false, {}, {}, {}, { folders += it }, focused.value)
                    }
                }
                surface.start()
            }
            waitFor("the document") { model.state.value.body is DocBody.Shown }
        }

        private val drawn get() = (model.state.value.body as DocBody.Shown).drawn

        /** The view of the document, on the main thread. */
        fun frame(): WebView = surface.frameOf(drawn).view

        fun scrollY(): Int {
            var y = 0
            scenario.onActivity { y = frame().scrollY }
            return y
        }

        /** Where the link [text] of the document is on the screen, or null while the page does not show it. */
        fun linkPlace(text: String): Rect? {
            val latch = CountDownLatch(1)
            val place = Rect()
            scenario.onActivity {
                val view = surface.frameOf(drawn).view
                // The page runs no script of its own; the test's reads where the link is and goes.
                view.settings.javaScriptEnabled = true
                view.evaluateJavascript(LINK_PLACE.replace("TEXT", text)) { json ->
                    view.settings.javaScriptEnabled = false
                    val parts = json.trim('"').split(' ').mapNotNull(String::toDoubleOrNull)
                    if (parts.size == PLACE_PARTS) {
                        val origin = IntArray(2)
                        view.getLocationOnScreen(origin)
                        place.set(
                            origin[0] + (parts[0] * view.width).toInt(),
                            origin[1] + (parts[1] * view.width).toInt(),
                            origin[0] + (parts[2] * view.width).toInt(),
                            origin[1] + (parts[3] * view.width).toInt(),
                        )
                    }
                    latch.countDown()
                }
            }
            check(latch.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the page did not answer" }
            return place.takeUnless { it.isEmpty }
        }

        fun toTop() {
            scenario.onActivity { surface.goTo(null) }
            waitFor("the top") { scrollY() == 0 }
        }

        /**
         * The words of [id]. Not through [scenario], which first waits for the main thread to be
         * idle: while a band's bar runs, that can take until the bar stops.
         */
        fun text(id: Int): String = instrumentation.targetContext.getString(id)

        override fun close() {
            scenario.onActivity { surface.end() }
            scenario.close()
        }
    }

    private fun waitFor(
        what: String,
        until: () -> Boolean,
    ) {
        val end = SystemClock.uptimeMillis() + WAIT_MS
        while (!until()) {
            check(SystemClock.uptimeMillis() < end) { "timed out: $what" }
            Thread.sleep(STEP_MS)
        }
    }

    /**
     * Where the app says [text] on the screen, in the window on top, or null. Read from Compose
     * itself: the accessibility tree has the whole page of the WebView in it.
     */
    private fun find(text: String): Rect? {
        var place: Rect? = null
        instrumentation.runOnMainSync {
            // Only the window on top: a tap on what is under a list that is still closing goes to the list.
            val roots = WindowInspector.getGlobalWindowViews().map(::composeRoots).lastOrNull { it.isNotEmpty() }
            place =
                roots
                    .orEmpty()
                    .flatMap { root ->
                        root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true).map { root to it }
                    }.lastOrNull { (_, node) -> node.says(text) }
                    ?.let { (root, node) -> node.onScreen(root.view) }
        }
        return place
    }

    private fun composeRoots(view: View): List<ViewRootForTest> =
        when (view) {
            is ViewRootForTest -> listOf(view)
            is ViewGroup -> view.children.flatMap(::composeRoots).toList()
            else -> emptyList()
        }

    private fun SemanticsNode.says(text: String): Boolean =
        config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } ||
            text in config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun SemanticsNode.onScreen(view: View): Rect {
        val window = IntArray(2)
        view.rootView.getLocationOnScreen(window)
        return boundsInWindow.run {
            Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt()).apply { offset(window[0], window[1]) }
        }
    }

    /** Taps the middle of the place [find] gives for [what], with injected touch events, once it has settled. */
    private fun tapAt(
        what: String,
        find: () -> Rect?,
    ) {
        var place: Rect? = null
        waitFor(what) {
            val before = find()
            Thread.sleep(SETTLE_MS)
            place = find()
            place != null && place == before
        }
        val (x, y) = checkNotNull(place).run { exactCenterX() to exactCenterY() }
        val down = SystemClock.uptimeMillis()
        instrumentation.sendPointerSync(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0))
        instrumentation.sendPointerSync(MotionEvent.obtain(down, down + TAP_MS, MotionEvent.ACTION_UP, x, y, 0))
    }

    /** Taps what the app says [text] on. */
    private fun tap(text: String) = tapAt(text) { find(text)?.takeUnless { it.isEmpty } }

    /**
     * Taps the link [text] of the document. The page itself tells where it is: the accessibility
     * tree of a WebView can lack some of its text for as long as the page shows.
     */
    private fun Bench.tapLink(text: String) = tapAt(text) { linkPlace(text) }

    /** Taps the link [link] and then the row [row] of its list, which closes. */
    private fun Bench.follow(
        link: String,
        row: LinkRow,
    ) {
        tapLink(link)
        waitFor("the list of $link") { model.state.value.link != null }
        tap(text(row.label))
        waitFor("the list to close") { model.state.value.link == null }
    }

    @Test
    fun aTappedLinkOpensItsListAndItsRowsRun() =
        Bench().use { bench ->
            val body = bench.model.state.value.body

            bench.follow("to-place", LinkRow.GoToTarget)
            waitFor("the place") { bench.scrollY() > 0 }
            bench.toTop()

            bench.follow("to-file", LinkRow.Open)
            waitFor("the file") { bench.opened.isNotEmpty() }
            assertEquals(ViewerFile("$FOLDER/docs/setup.md", "setup.md", 10u, "steps"), bench.opened.single())

            bench.follow("to-file", LinkRow.ShowInExplorer)
            bench.follow("to-folder", LinkRow.OpenInExplorer)
            waitFor("the folders") { bench.folders.size == 2 }
            assertEquals(listOf("$FOLDER/docs", "$FOLDER/docs"), bench.folders.toList())

            bench.follow("to-gone", LinkRow.CopyPath)
            assertSame(LinkResult.PathCopied, bench.model.state.value.linkResult)
            waitFor("the band") { find(bench.text(R.string.doc_path_copied)) != null }

            // The document stayed all along.
            assertSame(body, bench.model.state.value.body)
        }

    @Test
    fun aWebLinkGoesToTheBrowserAndLeavesTheDocument() =
        Bench().use { bench ->
            val body = bench.model.state.value.body
            val intent = checkNotNull(linkIntent(DocLink.of(WEB, "$FOLDER/README.md")))
            assertTrue("a browser", intent.resolveActivity(instrumentation.targetContext.packageManager) != null)
            val filter = IntentFilter(Intent.ACTION_VIEW)
            filter.addDataScheme("https")
            filter.addCategory(Intent.CATEGORY_BROWSABLE)
            val result = Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            val monitor = instrumentation.addMonitor(filter, result, true)
            try {
                bench.follow("to-web", LinkRow.OpenInBrowser)
                waitFor("the browser") { monitor.hits == 1 }
            } finally {
                instrumentation.removeMonitor(monitor)
            }
            assertSame(body, bench.model.state.value.body)
        }

    @Test
    fun reconnectLeavesTheDocumentWhereItIs() =
        Bench().use { bench ->
            val body = bench.model.state.value.body
            bench.scenario.onActivity { bench.frame().scrollTo(0, SCROLLED) }
            waitFor("the place") { bench.scrollY() == SCROLLED }
            bench.line.lose()
            bench.line.hold = CountDownLatch(1)
            bench.scenario.onActivity { bench.model.tapLink(FILE_LINK) }
            // On the screen, not only in the state: until then going back would leave the activity.
            waitFor("the list") { find(bench.text(LinkRow.CopyPath.label)) != null }
            bench.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            tap(bench.text(R.string.btn_reconnect))
            waitFor("the opening") { find(bench.text(R.string.btn_cancel)) != null }
            assertEquals(DocConnection.Opening, bench.model.state.value.connection)
            assertEquals("a close while it opens", null, find(bench.text(R.string.btn_dismiss)))
            tap(bench.text(R.string.btn_cancel))
            tap(bench.text(R.string.btn_reconnect))
            waitFor("the opening again") { find(bench.text(R.string.btn_cancel)) != null }
            bench.line.hold.countDown()
            waitFor("the connection") { find(bench.text(R.string.doc_link_reconnected)) != null }
            // Not received again, and still at the same place.
            assertSame(body, bench.model.state.value.body)
            assertEquals(SCROLLED, bench.scrollY())

            bench.scenario.onActivity { bench.model.tapLink(FILE_LINK) }
            tap(bench.text(LinkRow.Open.label))
            waitFor("the file") { bench.opened.isNotEmpty() }
            assertEquals("setup.md", bench.opened.single().name)
            assertEquals(null, bench.model.state.value.connection)
        }

    @Test
    fun goingBackClosesTheListOnly() =
        Bench().use { bench ->
            bench.tapLink("to-web")
            waitFor("the list") { find(bench.text(R.string.doc_link_copy)) != null }
            bench.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitFor("the list to close") { bench.model.state.value.link == null }
            bench.scenario.onActivity { assertFalse(it.isFinishing) }
            assertTrue(bench.model.state.value.body is DocBody.Shown)
        }

    /** The color at the right edge of the document, where its text does not reach; null before it is laid out. */
    private fun Bench.ground(): Int? {
        var x = 0
        var y = 0
        var laidOut = false
        scenario.onActivity {
            laidOut = frame().isLaidOut && frame().width > 0
            val place = IntArray(2)
            frame().getLocationOnScreen(place)
            x = place[0] + frame().width - EDGE_PX
            y = place[1] + frame().height / 2
        }
        if (!laidOut) return null
        val shot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        return shot.copy(Bitmap.Config.ARGB_8888, false).getPixel(x, y)
    }

    @Test
    fun theGroundFollowsTheFocusWhileTheDocumentShows() =
        Bench().use { bench ->
            for (focused in listOf(true, false, true)) {
                bench.scenario.onActivity { bench.focused.value = focused }
                val bed = if (focused) TastyTokens.surfaceBedFocused else TastyTokens.surfaceBedUnfocused
                waitFor("the ground, focused $focused") { bench.ground() == bed.toArgb() }
                // A document at rest keeps it, too.
                Thread.sleep(REST_MS)
                assertEquals(bed.toArgb(), bench.ground())
            }
        }

    @Test
    fun aDocumentOpenedAtAPlaceGoesThere() =
        Bench(target = "far").use { bench ->
            waitFor("the place") { bench.scrollY() > 0 }
        }

    private companion object {
        const val FOLDER = "/home/dev/work"
        const val WEB = "https://example.com/a"
        const val WAIT_MS = 20_000L
        const val STEP_MS = 50L
        const val SETTLE_MS = 400L
        const val TAP_MS = 50L
        const val SCROLLED = 700
        const val REST_MS = 2_000L
        const val EDGE_PX = 8

        /** The number of the link to a file in [TEXT]. */
        const val FILE_LINK = 2

        /** The edges of the link that says `TEXT`, in widths of the page's view: left, top, right, bottom. */
        const val LINK_PLACE =
            "(function(){for(const a of document.querySelectorAll('a')){if(a.textContent.trim()!=='TEXT')continue;" +
                "const r=a.getBoundingClientRect(),w=window.innerWidth;" +
                "return [r.left/w,r.top/w,r.right/w,r.bottom/w].join(' ')}return ''})()"
        const val PLACE_PARTS = 4
        val TEXT =
            listOf(
                "[to-place](#far)",
                "[to-web]($WEB)",
                "[to-file](docs/setup.md#steps)",
                "[to-folder](docs/)",
                "[to-gone](gone.md)",
            ).plus((1..120).map { "line $it" })
                .plus("## Far")
                .plus((1..120).map { "line $it" })
                .joinToString("\n\n")
    }
}
