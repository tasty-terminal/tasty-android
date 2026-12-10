package dev.tasty.android.ui.parts

import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.theme.TastyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import dev.tasty.android.ui.TastyTokens as T

/**
 * Draws each shared part of the remote pages in the frames the design gallery shows it in, and
 * saves a picture of each under the app's external files (`part-shots`), to compare with the
 * gallery. A frame is 360 dp wide whatever the device, so a length in a picture is the gallery's
 * length times one scale. Every value shown is made up here.
 */
@RunWith(AndroidJUnit4::class)
class PartShotsTest {
    @get:Rule
    val rule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val dir = File(checkNotNull(instrumentation.targetContext.getExternalFilesDir(null)), "part-shots")
    private var frame by mutableStateOf<Frame?>(null)

    private class Frame(
        val name: String,
        val height: Dp?,
        val fontScale: Float = 1f,
        val content: @Composable () -> Unit,
    )

    private fun stage() {
        rule.setContent {
            // The frame width in dp is fixed; the scale follows from the window's width in pixels.
            val scale = LocalWindowInfo.current.containerSize.width / FRAME_WIDTH
            val fontScale = frame?.fontScale ?: 1f
            CompositionLocalProvider(LocalDensity provides Density(scale, fontScale)) {
                TastyTheme(darkTheme = true) {
                    Box(Modifier.fillMaxSize().background(T.bgPanel)) {
                        val shown = frame ?: return@Box
                        key(shown.name) {
                            val tall = shown.height?.let { Modifier.height(it) } ?: Modifier
                            val sized = Modifier.width(FRAME_WIDTH.dp).then(tall)
                            Box(sized.background(T.bgApp).testTag(FRAME)) { shown.content() }
                        }
                    }
                }
            }
        }
    }

    /**
     * Draws [content] as the frame [name] and saves it. [act] runs between drawing and saving.
     * [fontScale] is the system's font size setting the frame is drawn at.
     */
    private fun shot(
        name: String,
        height: Dp? = null,
        fontScale: Float = 1f,
        act: () -> Unit = {},
        content: @Composable () -> Unit,
    ) {
        frame = Frame(name, height, fontScale, content = content)
        rule.waitForIdle()
        act()
        rule.mainClock.advanceTimeBy(SETTLE_MS)
        rule.waitForIdle()
        val bitmap = rule.onNodeWithTag(FRAME).captureToImage().asAndroidBitmap()
        dir.mkdirs()
        val file = File(dir, "api${Build.VERSION.SDK_INT}-$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        Log.i(TAG, "shot ${file.name} ${bitmap.width}x${bitmap.height}")
        assertTrue(file.length() > 0)
    }

    /** How the one text node reading [text] was laid out. */
    private fun layoutOf(text: String): TextLayoutResult {
        val node = rule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.single()
    }

    private fun pressText(text: String) = rule.onNodeWithText(text).performTouchInput { down(center) }

    private fun releaseText(text: String) = rule.onNodeWithText(text).performTouchInput { up() }

    private fun pressLabel(label: String) = rule.onNodeWithContentDescription(label).performTouchInput { down(center) }

    private fun releaseLabel(label: String) = rule.onNodeWithContentDescription(label).performTouchInput { up() }

    @Test
    fun pageFrame() {
        stage()
        val reload = TitleAction(TastyIcons.refresh, "Reload") {}
        val saveOff = TitleAction(TastyIcons.check, "Save", enabled = false) {}
        shot("page-frame-rows") {
            Column(Modifier.background(T.bgPanel), verticalArrangement = Arrangement.spacedBy(T.spaceSm)) {
                TitleRow("Remote", onBack = {})
                TitleRow("Settings check", sub = "build-box", onBack = {}, actions = listOf(reload), onMore = {})
                TitleRow(
                    "Explorer",
                    sub = "/home/dev/projects/website/src/components/navigation/header",
                    subIsPath = true,
                    onBack = {},
                    actions = listOf(reload),
                    onMore = {},
                )
                TitleRow("lab-gateway.internal.example.com", onBack = {}, onMore = {})
                TitleRow("SSH config", onBack = {}, actions = listOf(saveOff), busy = true)
                TitleRow("No back button")
            }
        }
        shot("page-frame-back-pressed", act = { pressLabel("Back") }) {
            TitleRow("SSH config", onBack = {}, actions = listOf(saveOff))
        }
        releaseLabel("Back")
    }

    @Test
    fun listRows() {
        stage()
        shot("list-rows") {
            Column {
                GroupHeading("Hosts")
                ListRow("build-box", icon = TastyIcons.remote, detail = "posix · 1 open", chevron = true, onClick = {})
                ListRow("nas", icon = TastyIcons.remote, detail = "No sessions", chevron = true, onClick = {})
                ListRow(
                    "lab-gateway.internal.example.com",
                    icon = TastyIcons.remote,
                    detail = "No sessions",
                    end = { Mark("2 problems", tone = MarkTone.Warning) },
                    chevron = true,
                    onClick = {},
                )
                GroupHeading("Host", rule = true)
                ListRow(
                    "Shell",
                    icon = TastyIcons.terminal,
                    detail = "Detected on connect",
                    end = { RowValue("auto", mono = true) },
                    onClick = {},
                )
                ListRow(
                    "id_ed25519",
                    icon = TastyIcons.lock,
                    nameKind = LineKind.Mono,
                    button = { RowButton(TastyIcons.close, "Remove id_ed25519 from this host", onClick = {}) },
                )
                ListRow("Add key", icon = TastyIcons.plus, enabled = false, reason = "This host already uses 100 keys")
                ListRow("nas", lead = { RowCheck(on = true) }, onClick = {})
                ListRow("win-dev", lead = { RowCheck(on = false) }, onClick = {})
                ListRow(
                    "build-box",
                    lead = { RowCheck(on = false, enabled = false) },
                    enabled = false,
                    reason = "Already in Tasty",
                )
                ListRow(
                    "/home/dev/.ssh/config.d/work-hosts.conf",
                    icon = TastyIcons.file,
                    nameKind = LineKind.Path,
                    detail = "Read",
                )
            }
        }
        shot("list-row-pressed", act = { pressText("nas") }) {
            Column {
                ListRow("nas", icon = TastyIcons.remote, detail = "No sessions", chevron = true, onClick = {})
                ListRow(
                    "win-dev",
                    icon = TastyIcons.remote,
                    nameEnd = { Mark("Missing key", tone = MarkTone.Warning) },
                    detail = "powershell · 2 closed",
                    chevron = true,
                    onClick = {},
                )
            }
        }
        releaseText("nas")
    }

    @Test
    fun viewSwitchAndDiffLines() {
        stage()
        val views =
            listOf(
                SwitchView("status", "Status"),
                SwitchView("log", "Log"),
                SwitchView("worktrees", "Worktrees"),
            )
        shot("view-switch") {
            Column {
                ViewSwitch(views, "status", onSelect = {})
                ViewSwitch(
                    views.map { if (it.key == "log") it else it.copy(enabled = false) },
                    "log",
                    onSelect = {},
                    reasons =
                        listOf(
                            "Status is off: this repository has no working tree",
                            "Worktrees is off: this Git can't list worktrees",
                        ),
                )
            }
        }
        shot("view-switch-pressed", act = { pressText("Log") }) {
            ViewSwitch(views, "status", onSelect = {})
        }
        releaseText("Log")
        val rows =
            listOf(
                DiffRow(DiffRowKind.Hunk, "@@ -88,5 +88,7 @@ impl SftpReader {"),
                DiffRow(
                    DiffRowKind.Context,
                    "    pub fn read_dir(&mut self, path: &str) -> Result<Vec<Entry>> {",
                    88,
                    88,
                ),
                DiffRow(DiffRowKind.Removed, "        let entries = handle.read_all()?;", 90, null),
                DiffRow(DiffRowKind.Added, "        let mut entries = handle.read_all()?;", null, 90),
                DiffRow(
                    DiffRowKind.Added,
                    "        entries.sort_by(|a, b| b.is_dir().cmp(&a.is_dir()).then_with(|| a.name.cmp(&b.name)));",
                    null,
                    91,
                ),
                DiffRow(DiffRowKind.Context, "", 91, 92),
                DiffRow(DiffRowKind.Hunk, "@@ -9998,2 +9999,2 @@"),
                DiffRow(DiffRowKind.Context, "Host backup", 9998, 9999),
                DiffRow(DiffRowKind.Added, "    User backup", null, 10000),
            )
        shot("diff-lines") {
            Column {
                val digits = diffDigits(rows)
                rows.forEach { DiffLineRow(it, digits) }
            }
        }
        shot("list-row-path-with-marks") {
            ListRow(
                "/home/dev/work/tasty-old-ui",
                nameKind = LineKind.Path,
                nameEnd = {
                    Mark("Locked", tone = MarkTone.Warning, glyph = false)
                    Mark("Missing", tone = MarkTone.Warning)
                },
                detail = "feature/old-ui · Lock reason: on a USB drive",
            )
        }
    }

    @Test
    fun aLongListShowsTheLane() {
        stage()
        shot("list-scrolling", height = 300.dp) {
            RowList {
                item { GroupHeading("Hosts") }
                items(30) { ListRow("host-$it", icon = TastyIcons.remote, chevron = true, onClick = {}) }
            }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Test
    fun marks() {
        stage()
        shot("marks-at-rest") {
            FlowRow(
                Modifier.padding(T.androidPopupPaddingX),
                horizontalArrangement = Arrangement.spacedBy(T.spaceSm),
                verticalArrangement = Arrangement.spacedBy(T.spaceSm),
            ) {
                Mark("posix")
                Mark("powershell")
                Mark("Deleting")
                Mark("Can retry", tone = MarkTone.Info)
                Mark("Added", tone = MarkTone.Success)
                Mark("Missing key", tone = MarkTone.Warning)
                Mark("Not added", tone = MarkTone.Danger)
                Mark("3 problems", tone = MarkTone.Warning)
                Mark("No public key")
            }
        }
        val rows: @Composable () -> Unit = {
            Column {
                ListRow(
                    "win-dev",
                    icon = TastyIcons.remote,
                    detail = "powershell · 2 closed",
                    end = { Mark("Missing key", tone = MarkTone.Warning) },
                    chevron = true,
                    onClick = {},
                )
                ListRow(
                    "old-laptop",
                    icon = TastyIcons.lock,
                    nameKind = LineKind.Mono,
                    detail = "Delete the stored key",
                    end = { Mark("Deleting") },
                    chevron = true,
                    onClick = {},
                )
                ListRow(
                    "staging-db",
                    icon = TastyIcons.remote,
                    end = {
                        Mark("Not added", tone = MarkTone.Danger)
                        Mark("Added", tone = MarkTone.Success)
                    },
                    onClick = {},
                )
                ListRow(
                    "retry-box",
                    icon = TastyIcons.remote,
                    end = { Mark("Can retry", tone = MarkTone.Info) },
                    onClick = {},
                )
            }
        }
        for (name in listOf("win-dev", "old-laptop", "staging-db", "retry-box")) {
            shot("marks-pressed-$name", act = { pressText(name) }, content = rows)
            releaseText(name)
        }
    }

    /** At a large font size the two marks are still whole, and it is the name that is cut. */
    @Test
    fun marksKeepTheirWidthAtALargeFontSize() {
        stage()
        val name = "staging-db.internal.example.com"
        shot("marks-large-type", fontScale = 1.3f) {
            ListRow(
                name,
                icon = TastyIcons.remote,
                end = {
                    Mark("Not added", tone = MarkTone.Danger)
                    Mark("Added", tone = MarkTone.Success)
                },
                onClick = {},
            )
        }
        for (mark in listOf("Not added", "Added")) {
            // The whole word is on its line, and the line ends inside the width the word was given.
            val drawn = layoutOf(mark)
            assertEquals(mark.length, drawn.getLineEnd(0, visibleEnd = true))
            val end = drawn.getLineRight(0)
            assertTrue("$mark ends at $end px in ${drawn.size.width} px", end <= drawn.size.width)
        }
        assertTrue(layoutOf(name).isLineEllipsized(0))
    }

    @Test
    fun contentTallerThanItsAreaShowsTheLane() {
        stage()
        shot("form-scrolling", height = 300.dp) {
            PageFrame(
                "Add host",
                onBack = {},
                bar = { FormBar { FrameButton("Add", onClick = {}, primary = true, enabled = false) } },
            ) {
                Form {
                    FormField("Alias", "my host", {}, invalid = true, reason = ALIAS_RULES)
                    FormField("HostName", "build.example.com", {}, mono = true)
                    FormField("User", "", {}, placeholder = "git")
                    FormField("Port", "70000", {}, invalid = true, reason = "Use a number from 1 to 65535", mono = true)
                }
            }
        }
        shot("feedback-replace-scrolling", height = 240.dp) {
            PageFrame("Explorer", onBack = {}, sub = "/home/dev", subIsPath = true) {
                Replace(
                    "SSH ended before SFTP started",
                    body = "Exit status: 255",
                    detail = { RemoteText("Sent by the remote", STDERR) },
                    actions = { FrameButton("Reconnect", onClick = {}, primary = true, block = true) },
                )
            }
        }
        shot("progress-block-scrolling", height = 160.dp) {
            ProgressBlock(
                "Connecting to build-box",
                body = "Waiting for the host to answer.",
                actions = { FrameButton("Cancel", onClick = {}, block = true) },
            )
        }
        val long = (1..40).joinToString("\n") { if (it % 4 == 1) "Host runner-$it" else "    User ci-$it" }
        shot("editor-scrolling", height = 300.dp) {
            var value by remember { mutableStateOf(TextFieldValue(long)) }
            PageFrame("SSH config", onBack = {}, actions = listOf(TitleAction(TastyIcons.check, "Save") {})) {
                Editor(value, { value = it })
            }
        }
    }

    /** In a place without a height of its own, such as a list that scrolls, these parts do not scroll. */
    @Test
    fun partsThatScrollCanStandInsideAListThatScrolls() {
        stage()
        shot("blocks-inside-a-list", height = 300.dp) {
            RowList {
                item { Replace("No hosts", tone = FeedbackTone.Empty, glyph = TastyIcons.remote) }
                item { Form { FormField("User", "", {}, placeholder = "git") } }
                item {
                    var value by remember { mutableStateOf(TextFieldValue("Host nas\n    User admin")) }
                    Editor(value, { value = it })
                }
            }
        }
        rule.onNodeWithText("No hosts").assertExists()
    }

    @Test
    fun feedback() {
        stage()
        val add = TitleAction(TastyIcons.plus, "Add host") {}
        shot("feedback-replace-empty", height = 420.dp) {
            PageFrame("Remote", onBack = {}, actions = listOf(add), onMore = {}) {
                Replace(
                    "No hosts",
                    tone = FeedbackTone.Empty,
                    glyph = TastyIcons.remote,
                    body = "Add a host, or paste an SSH config to add several at once.",
                    actions = {
                        FrameButton("Add host", onClick = {}, primary = true, block = true)
                        FrameButton("Edit SSH config", onClick = {}, block = true)
                    },
                )
            }
        }
        shot("feedback-replace-error", height = 420.dp) {
            PageFrame("Explorer", onBack = {}, sub = "/home/dev", subIsPath = true) {
                Replace(
                    "SSH ended before SFTP started",
                    body = "Exit status: 255",
                    detail = { RemoteText("Sent by the remote", STDERR) },
                    actions = { FrameButton("Reconnect", onClick = {}, primary = true, block = true) },
                )
            }
        }
        shot("feedback-bands") {
            Column {
                Band(tone = FeedbackTone.Success, text = "Saved", onClose = {})
                Band(
                    text = "Renamed in Tasty only. The Host line in SSH config still reads build-old.",
                    actions = { FrameButton("Edit SSH config", onClick = {}) },
                )
                Band(
                    tone = FeedbackTone.Warning,
                    text = "Another connection to this host was lost. This one may be lost too.",
                )
                Band(
                    tone = FeedbackTone.Warning,
                    text = "Saved, but syncing to disk failed.",
                    detail = { RemoteText("Details", "fsync failed: I/O error (os error 5)") },
                    onClose = {},
                )
                Band(
                    tone = FeedbackTone.Error,
                    text = "Not saved. SSH config changed after this screen read it.",
                    actions = { FrameButton("Reload", onClick = {}) },
                )
                Band(tone = FeedbackTone.Error, title = "Add the profile", text = "Saved, but syncing to disk failed.")
                ListRow("src", icon = TastyIcons.folder, chevron = true, onClick = {})
            }
        }
        shot("feedback-reasons") {
            Column {
                ListRow("Add key", icon = TastyIcons.plus, enabled = false, reason = "This host already uses 100 keys")
                Column(Modifier.padding(T.androidPopupPaddingX)) {
                    FormField("Alias", "my host", {}, invalid = true, reason = ALIAS_RULES)
                }
                Reason(
                    "Over 100 keys",
                    Modifier.padding(horizontal = T.androidPopupPaddingX).padding(bottom = T.androidPopupPaddingX),
                    ReasonTone.Warning,
                )
            }
        }
        val buttons: @Composable () -> Unit = {
            Column(Modifier.padding(T.androidPopupPaddingX), verticalArrangement = Arrangement.spacedBy(T.spaceSm)) {
                FrameButton("Try again", onClick = {}, primary = true, block = true)
                FrameButton("Cancel", onClick = {}, block = true)
                FrameButton("Reconnect", onClick = {}, primary = true, enabled = false, block = true)
                FrameButton("Cancel other", onClick = {}, enabled = false, block = true)
            }
        }
        shot("feedback-buttons-pressed", act = { pressText("Try again") }, content = buttons)
        releaseText("Try again")
        instrumentation.setInTouchMode(false)
        shot("feedback-buttons-focused", act = { rule.onNodeWithText("Cancel").requestFocus() }, content = buttons)
        instrumentation.setInTouchMode(true)
        shot("feedback-band-close-pressed", act = { pressLabel("Dismiss") }) {
            Band(tone = FeedbackTone.Success, text = "Public key copied", onClose = {})
        }
        releaseLabel("Dismiss")
    }

    @Test
    fun remoteText() {
        stage()
        val inset = Modifier.padding(T.androidPopupPaddingX)
        shot("text-short") { RemoteText("Sent by the remote", STDERR, inset) }
        rule.onAllNodes(hasText("Show", substring = true)).assertCountEquals(0)
        shot("text-long-folded") { RemoteText("Sent by the remote", LONG_STDERR, inset) }
        shot("text-long-open", act = { rule.onNode(hasText("Show all", substring = true)).performClick() }) {
            RemoteText("Sent by the remote", LONG_STDERR, inset)
        }
        rule.onNodeWithText("Show less").assertExists()
        shot("text-one-long-line") { RemoteText("Sent by the remote", LONG_LINE, inset) }
        rule.onAllNodes(hasText("Show all", substring = true)).assertCountEquals(1)
        shot("text-config-and-details") {
            Column(inset, verticalArrangement = Arrangement.spacedBy(T.spaceMd)) {
                RemoteText("From SSH config", "/data/ssh/config line 14: Bad configuration option: identitesonly")
                RemoteText("Details", "profiles.toml: expected a table at line 3, column 1")
            }
        }
    }

    private fun textHeight(): Int {
        val node = rule.onNodeWithTag("text").fetchSemanticsNode()
        return node.size.height
    }

    /** A folded text is exactly its first eight rows tall, and opening it shows every row. */
    @Test
    fun aFoldedTextEndsOnARowEdge() {
        stage()
        val lines = (1..20).joinToString("\n") { "line $it" }
        frame = Frame("fold-measure", null) { RemoteText("Details", lines, Modifier.testTag("text")) }
        rule.waitForIdle()
        val folded = textHeight()
        rule.onNodeWithText("Show all 20 lines").performClick()
        rule.waitForIdle()
        val open = textHeight()
        frame = Frame("fold-row", null) { RemoteText("Details", "line 1\nline 2", Modifier.testTag("text")) }
        rule.waitForIdle()
        val two = textHeight()
        frame = Frame("fold-row-one", null) { RemoteText("Details", "line 1", Modifier.testTag("text")) }
        rule.waitForIdle()
        val one = textHeight()
        val row = two - one
        assertTrue("a row has a height", row > 0)
        // Both heights hold the same label, block edges and fold row; they differ by twelve rows.
        assertEquals((20 - RemoteTextFold.ROWS) * row, open - folded)
    }

    @Test
    fun form() {
        stage()
        val fields: @Composable () -> Unit = {
            PageFrame(
                "Add host",
                onBack = {},
                bar = { FormBar { FrameButton("Add", onClick = {}, primary = true, enabled = false) } },
            ) {
                Form {
                    FormField("Alias", "my host", {}, invalid = true, reason = ALIAS_RULES)
                    FormField("HostName", "build.example.com", {}, mono = true)
                    FormField("User", "", {}, placeholder = "git")
                    FormField("Port", "70000", {}, invalid = true, reason = "Use a number from 1 to 65535", mono = true)
                }
            }
        }
        shot("form-fields", height = 520.dp, content = fields)
        shot("form-bar-wraps") {
            FormBar {
                FrameButton("Go to Remote", onClick = {})
                FrameButton("Try again with a long label", onClick = {})
                FrameButton("Add 12 hosts", onClick = {}, primary = true)
            }
        }
    }

    /** Kept apart from [form]: giving a field focus may bring the system's keyboard up. */
    @Test
    fun aFocusedField() {
        stage()
        shot("form-field-focused", act = { rule.onNodeWithText("build.example.com").performClick() }) {
            Column(Modifier.padding(T.androidPopupPaddingX), verticalArrangement = Arrangement.spacedBy(T.spaceMd)) {
                FormField("HostName", "build.example.com", {}, mono = true)
                FormField("User", "", {}, placeholder = "git")
            }
        }
    }

    @Test
    fun editor() {
        stage()
        val config = (CONFIG.take(5) + LONG_CONFIG_LINE + CONFIG.drop(5)).joinToString("\n")
        shot("editor-long-line", height = 480.dp) {
            var value by remember { mutableStateOf(TextFieldValue(config)) }
            PageFrame("SSH config", onBack = {}, actions = listOf(TitleAction(TastyIcons.check, "Save") {})) {
                Editor(value, { value = it })
            }
        }
        val long = (1..1001).joinToString("\n") { if (it % 4 == 1) "Host runner-$it" else "    User ci-$it" }
        shot("editor-four-digit-gutter", height = 300.dp) {
            var value by remember { mutableStateOf(TextFieldValue(long)) }
            PageFrame("SSH config", onBack = {}, actions = listOf(TitleAction(TastyIcons.check, "Save") {})) {
                Editor(value, { value = it })
            }
        }
        shot("editor-empty", height = 300.dp) {
            var value by remember { mutableStateOf(TextFieldValue("")) }
            PageFrame(
                "SSH config",
                onBack = {},
                actions = listOf(TitleAction(TastyIcons.check, "Save", enabled = false) {}),
            ) {
                Editor(value, { value = it }, placeholder = "Type or paste an SSH config")
            }
        }
    }

    @Test
    fun progress() {
        stage()
        shot("progress-bars") {
            val gap = Arrangement.spacedBy(T.androidPopupPaddingX)
            Column(Modifier.padding(T.androidPopupPaddingX), verticalArrangement = gap) {
                ProgressBar()
                ProgressBar(value = 0.4f)
            }
        }
        shot("progress-row") {
            Column {
                val cancel: @Composable () -> Unit = { FrameButton("Cancel", onClick = {}) }
                ProgressRow("Connecting to build-box", cancel = cancel)
                ProgressRow("Connecting to lab-gateway.internal.example.com", cancel = cancel)
                ProgressRow("Save the Host block")
            }
        }
        shot("progress-opening", height = 400.dp) {
            PageFrame("Explorer", onBack = {}, sub = "build-box") {
                ProgressBlock(
                    "Connecting to build-box",
                    actions = { FrameButton("Cancel", onClick = {}, block = true) },
                )
            }
        }
        shot("progress-waiting", height = 460.dp) {
            PageFrame("Explorer", onBack = {}, sub = "build-box") {
                ProgressBlock(
                    "Waiting for another connection",
                    body = "Git is connecting to nas. Tasty opens one SSH connection at a time.",
                    actions = {
                        FrameButton("Cancel", onClick = {}, block = true)
                        FrameButton("Cancel other", onClick = {}, block = true)
                    },
                )
            }
        }
        shot("progress-loading", height = 300.dp) {
            PageFrame("Remote", onBack = {}) { ProgressBlock("Loading") }
        }
    }

    private companion object {
        const val TAG = "PartShots"
        const val FRAME = "frame"
        const val FRAME_WIDTH = 360f
        const val SETTLE_MS = 300L
        const val ALIAS_RULES = "No spaces, control characters or * ? ! , \""
        const val STDERR =
            "kex_exchange_identification: read: Connection reset by peer\nConnection reset by 203.0.113.7 port 22"
        const val LONG_CONFIG_LINE =
            "    LocalForward 127.0.0.1:15432 db.internal.example.com:5432 " +
                "# the reporting database for the nightly jobs"
        val LONG_STDERR =
            listOf(
                "debug1: Reading configuration data /data/user/0/io.github.tasty_terminal.tasty/files/ssh/config",
                "debug1: /data/user/0/io.github.tasty_terminal.tasty/files/ssh/config line 7: Applying options for nas",
                "debug1: Connecting to 10.0.0.20 [10.0.0.20] port 22.",
                "debug1: Connection established.",
                "debug1: Remote protocol version 2.0, remote software version OpenSSH_9.6",
                "debug1: Authenticating to 10.0.0.20:22 as 'admin'",
                "debug1: Server host key: ssh-ed25519 SHA256:3q2+7w1Jm0eXJ6Wj1mF0b8yQe1C4m9lS2nT7uV0wX4Y",
                "debug1: Authentications that can continue: publickey",
                "debug1: Offering public key: id_ed25519 ED25519 SHA256:hY5jw2R8mVq0bJt7Lk3sFq1nZ0aX9cWp4eUy6iO2dTg",
                "debug1: Authentications that can continue: publickey",
                "debug1: No more authentication methods to try.",
                "admin@10.0.0.20: Permission denied (publickey).",
            ).joinToString("\n")
        val LONG_LINE =
            "Permission denied (publickey). Offered: " +
                (0 until 12).joinToString(", ") { "ED25519 SHA256:hY5jw2R8mVq0bJt7Lk3sFq1nZ0aX9cWp4eUy6iO2d$it" }
        val CONFIG =
            listOf(
                "# Copied from the desktop",
                "Host build-box",
                "    HostName build.example.com",
                "    User dev",
                "    IdentityFile ~/.ssh/id_ed25519",
                "",
                "Host nas",
                "    HostName 10.0.0.20",
                "    User admin",
            )
    }
}
