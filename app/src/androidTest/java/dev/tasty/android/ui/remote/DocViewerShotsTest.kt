package dev.tasty.android.ui.remote

import android.content.res.Resources
import android.os.SystemClock
import android.util.DisplayMetrics
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.net.OpenFailure
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.RemoteEntry
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.ViewerFailure
import dev.tasty.android.remote.viewer.AppDocRenderer
import dev.tasty.android.remote.viewer.BlockedKind
import dev.tasty.android.remote.viewer.DocDrawn
import dev.tasty.android.remote.viewer.DocLink
import dev.tasty.android.remote.viewer.DocListener
import dev.tasty.android.remote.viewer.DocPlaceholder
import dev.tasty.android.remote.viewer.DocRendering
import dev.tasty.android.remote.viewer.DocReply
import dev.tasty.android.remote.viewer.DocResource
import dev.tasty.android.remote.viewer.ResourceKind
import dev.tasty.android.remote.viewer.WebViewFailure
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.LanguageDevice
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.theme.TastyTheme
import dev.tasty.android.workspace.WorkspaceScreen
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord
import java.io.ByteArrayInputStream
import java.time.Instant

/**
 * Screenshots of the document viewer at 320 dp in each language of the app, for the review against
 * the design: both bands over a Markdown document whose images did not load, receiving with and
 * without a size, past the limit, a document that cannot be shown, a renderer that ended, a
 * document left after its connection with the images it still had to load, the lists and bands of
 * links, a document in focus and out of it, and Explorer's size question and over-the-limit band for
 * a document. The documents are rendered by the app's
 * renderer and shown in its frame; their images are answered as a read that failed, so no
 * connection is opened.
 */
@RunWith(AndroidJUnit4::class)
class DocViewerShotsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val place = FeedbackPlace(ALIAS, 10) { FeedbackAction.TryAgain }

    @After
    fun putBack() {
        shell("wm density reset")
        LanguageDevice.reset()
    }

    private fun drawn(
        name: String,
        settle: Long = 0L,
        page: @Composable () -> Unit,
    ) {
        val activity = LanguageDevice.activity()
        instrumentation.runOnMainSync {
            activity.setContent { TastyTheme(darkTheme = true) { WorkspaceScreen { page() } } }
        }
        // A frame's page loads after the screen is idle.
        if (settle > 0) SystemClock.sleep(settle)
        shot(name)
    }

    /** Answers each image as a read that failed: the failed image box in Markdown, the placeholder in HTML and SVG. */
    private fun failing(
        words: String,
        markdown: Boolean,
    ) = object : DocListener {
        override fun resource(resource: DocResource): DocReply {
            if (resource.type.kind != ResourceKind.Image) return DocReply.Failed
            val image =
                if (markdown) {
                    DocPlaceholder.failedImage(words, resource.address ?: resource.path.substringAfterLast('/'))
                } else {
                    DocPlaceholder.lostImage
                }
            return DocReply.Body(ByteArrayInputStream(image), DocPlaceholder.MIME)
        }

        override fun linkTapped(url: String) {}
    }

    private fun rendered(
        words: String,
        format: FileFormat,
        name: String,
        text: String,
    ): DocDrawn {
        val renderer = AppDocRenderer(words) { sources -> error("no diagrams here: ${sources.size}") }
        val rendering = renderer.render(format, "$FOLDER/$name", text.toByteArray())
        return (rendering as DocRendering.Drawn).drawn
    }

    private fun viewer(
        name: String,
        file: ViewerFile,
        state: DocViewerState,
        listener: DocListener? = null,
        focused: Boolean = true,
    ) = drawn(name, settle = if (listener != null) DOC_SETTLE_MS else 0L) {
        DocViewerContent(file, state, place, false, {}, {}, {}, focused = focused) { drawn ->
            listener?.let { DocFrameView(drawn, it, focused = focused) }
        }
    }

    /** The lists of links over the document [shown]: one of each kind of rows. */
    private fun links(
        tag: String,
        shown: DocViewerState,
        listener: DocListener,
    ) {
        val file = LinkedPath.File(regular = true, size = 10u)
        val lists =
            listOf(
                Triple("web", "https://example.com/tasty/docs/build/android/release-notes", null),
                Triple("app", "mailto:dev@example.com", null),
                Triple("self", "README.md#settings", null),
                Triple("missing", "#no-such-place", null),
                Triple("top", "#", null),
                Triple("other", "ssh://dev@build.example.com", null),
                Triple("file", "docs/remote-setup.md", file),
                Triple("no-viewer", "dist/tasty.tar.gz", file),
                Triple("folder", "docs/", LinkedPath.Folder),
                Triple("not-found", "docs/gone.md", LinkedPath.Unknown),
            )
        for ((name, text, linked) in lists) {
            val link = DocLink.of(text, README.path)
            val path = (link as? DocLink.Remote)?.path ?: README.path.takeIf { link is DocLink.Self }
            val tapped = TappedLink(text, link, path, linked)
            val failed = LinkResult.Failed(text, SftpFailure.NotFound()).takeIf { linked == LinkedPath.Unknown }
            drawn("doc-$tag-link-$name", settle = DOC_SETTLE_MS) {
                Box {
                    DocViewerContent(README, shown.copy(linkResult = failed), place, false, {}, {}, {}) { drawn ->
                        DocFrameView(drawn, listener)
                    }
                    LinkList(tapped, ALIAS, linkChoices(tapped, listOf("settings"), true), {}, {})
                }
            }
        }
    }

    /** Each state of the band of the connection over the document [shown], and the list of a link meanwhile. */
    private fun reconnects(
        tag: String,
        shown: DocViewerState,
        listener: DocListener,
    ) {
        val gone = DocConnection.Gone("docs/remote-setup.md#steps")
        val states =
            listOf(
                Triple("gone", gone, false),
                Triple("gone-no-network", gone, true),
                Triple("opening", DocConnection.Opening, false),
                Triple("queued", DocConnection.Queued(null), false),
                Triple("no-network-wait", DocConnection.Opening, true),
                Triple("done", DocConnection.Opened, false),
                Triple("failed", DocConnection.Failed(DocFault.Open(ENDED)), false),
                Triple("no-button", DocConnection.Failed(DocFault.Open(NO_SFTP)), false),
                Triple("no-network", DocConnection.Failed(DocFault.NoNetwork(back = false)), true),
                Triple("network-back", DocConnection.Failed(DocFault.NoNetwork(back = true)), false),
                Triple("network-changed", DocConnection.Failed(DocFault.NetworkChanged), false),
            )
        for ((name, connection, noNetwork) in states) {
            val state = shown.copy(connection = connection, noNetwork = noNetwork, connected = false)
            viewer("doc-$tag-reconnect-$name", README, state, listener)
        }
        // In line behind a connection that can be named: its words, and the button that cancels it.
        val ahead = words(R.string.conn_queued_body, words(OwnerKind.Explorer.label), "staging-db")
        val queued = checkNotNull(connectionBandFeedback(DocConnection.Queued(null), false, ahead, README.name, place))
        drawn("doc-$tag-reconnect-queued-ahead") { FeedbackBand(queued, {}, busy = true) }
        // Every band at once: they take half of the height and scroll there.
        val bands = DocBands(blocked = BlockedKind.entries.toSet(), emptied = true)
        val opening = shown.copy(connection = DocConnection.Opening, connected = false)
        val all = opening.copy(bands = bands, linkResult = LinkResult.LinkCopied)
        viewer("doc-$tag-reconnect-all-bands", README, all, listener)
        viewer("doc-$tag-reconnect-copied", README, opening.copy(linkResult = LinkResult.LinkCopied), listener)
        val link = DocLink.of(gone.text, README.path)
        for (wait in LinkWait.entries) {
            val path = (link as DocLink.Remote).path
            val tapped = TappedLink(gone.text, link, path, LinkedPath.Unknown, connected = false, wait = wait)
            drawn("doc-$tag-reconnect-link-${wait.name.lowercase()}") {
                Box {
                    DocViewerContent(README, opening, place, false, {}, {}, {}) {}
                    LinkList(tapped, ALIAS, linkChoices(tapped, emptyList(), true), {}, {})
                }
            }
        }
    }

    private fun entry(
        name: String,
        size: ULong,
    ) = ShownEntry(RemoteEntry(name, "$FOLDER/$name", SftpFileKindRecord.FILE, size, TIME, 0x1A4u, null))

    private fun shots() {
        for (language in AppLanguage.Listed.entries) {
            LanguageDevice.launch()
            LanguageDevice.choose(language)
            LanguageDevice.awaitScreen(language.tag)
            val tag = language.tag
            val words = LanguageDevice.activity().getString(R.string.doc_image_failed)
            val readme = rendered(words, FileFormat.Markdown, README.name, README_TEXT)
            val failing = failing(words, markdown = true)
            val allBands = DocBands(blocked = BlockedKind.entries.toSet(), emptied = true)
            viewer("doc-$tag-bands", README, DocViewerState(DocBody.Shown(readme), allBands), failing)
            viewer("doc-$tag-shown-lost", README, DocViewerState(DocBody.Shown(readme)), failing)
            val site = rendered(words, FileFormat.Html, SITE.name, SITE_TEXT)
            viewer("doc-$tag-html-unfocused", SITE, DocViewerState(DocBody.Shown(site)), failing(words, false), false)
            viewer("doc-$tag-shown-lost-html", SITE, DocViewerState(DocBody.Shown(site)), failing(words, false))

            val shown = DocViewerState(DocBody.Shown(readme))
            val copied = listOf("link" to LinkResult.LinkCopied, "path" to LinkResult.PathCopied)
            for ((what, result) in copied) {
                viewer("doc-$tag-$what-copied", README, shown.copy(linkResult = result), failing)
            }
            viewer("doc-$tag-focused", README, shown, failing)
            viewer("doc-$tag-unfocused", README, shown, failing, focused = false)
            reconnects(tag, shown, failing)
            links(tag, shown, failing)

            viewer("doc-$tag-receiving", LARGE, DocViewerState(DocBody.Receiving(1_153_434, LARGE.size)))
            viewer("doc-$tag-receiving-unknown", TRACE, DocViewerState(DocBody.Receiving(2_726_298, null)))
            val grew = ViewerFailure.GrewTooLarge(SizeLimit.DOCUMENT.hard + 1, SizeLimit.DOCUMENT)
            viewer("doc-$tag-over-limit", TRACE, DocViewerState(DocBody.Failed(DocFault.File(grew))))
            val notSvg = DocFault.Doc(WebViewFailure.DocFailed(FileFormat.Svg))
            viewer("doc-$tag-failed", DIAGRAM, DocViewerState(DocBody.Failed(notSvg)))
            val gone = DocFault.Doc(WebViewFailure.RendererGone(crashed = true))
            viewer("doc-$tag-renderer-gone", README, DocViewerState(DocBody.Failed(gone)))

            val listing =
                ExplorerState(
                    folder = FOLDER,
                    opens = 1,
                    body = ExplorerBody.Listing(listOf(entry(LARGE.name, 3_355_443u), entry("trace.html", 9_437_184u))),
                )
            val tooLarge = ExplorerBand.TooLarge("trace.html", 9_437_184u, SizeLimit.DOCUMENT)
            drawn("explorer-$tag-over-limit-doc") {
                ExplorerContent(ALIAS, listing.copy(band = tooLarge), place, false, {}, {}, {}, {}, {})
            }
            val ask = SizeAsk(LARGE.copy(size = 3_355_443u), 3_355_443u, SizeLimit.DOCUMENT)
            drawn("explorer-$tag-size-confirm-doc") {
                Box {
                    ExplorerContent(ALIAS, listing, place, false, {}, {}, {}, {}, {})
                    SizeQuestion(ask) {}
                }
            }
        }
    }

    @Test
    fun theDocumentViewerInEachLanguageAt320Dp() {
        val width = Resources.getSystem().displayMetrics.widthPixels
        shell("wm density ${width * DisplayMetrics.DENSITY_DEFAULT / PHONE_DP}")
        shots()
    }

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).close()
        SystemClock.sleep(SHELL_SETTLE_MS)
    }

    private companion object {
        const val PHONE_DP = 320
        const val SHELL_SETTLE_MS = 1_500L
        const val DOC_SETTLE_MS = 2_000L
        const val ALIAS = "build-box"
        const val FOLDER = "/home/dev/work"
        val LONG_TEXT = (1..12).joinToString("\n") { "line $it of what the remote sent before it ended" }
        val ENDED = OpenFailure.Sftp(SftpFailure.EndedBeforeSftp(null, LONG_TEXT))
        val NO_SFTP = OpenFailure.Sftp(SftpFailure.SubsystemUnavailable())
        val TIME: Instant = Instant.parse("2026-11-30T05:02:17Z")
        val README = ViewerFile("$FOLDER/README.md", "README.md", 4_096u)
        val SITE = ViewerFile("$FOLDER/site.html", "site.html", 6_144u)
        val LARGE = ViewerFile("$FOLDER/api-reference.md", "api-reference.md", 3_355_443u)
        val TRACE = ViewerFile("$FOLDER/trace.md", "trace.md", null)
        val DIAGRAM = ViewerFile("$FOLDER/diagram.svg", "diagram.svg", 18_204u)

        // The design's README sample, with the images it asks for: one on the web, one outside the
        // document's folder, one that could not be read and two past the limit.
        val README_TEXT =
            """
            |# Tasty
            |
            |A terminal for working on remote hosts. Build it with `cargo build --release`, then read the
            |[build notes](https://example.com/tasty/docs/build) for each platform.
            |
            |![build](https://img.example.com/badge/build-passing.svg)
            |![logo](../../shared/logo.png)
            |![split view](shots/split-view.png)
            |![step 65](shots/step-65.png)
            |![step 66](shots/step-66.png)
            |
            |## Build
            |
            |1. Install the Rust toolchain.
            |2. Clone the repository and run the build from its folder.
            |
            |```
            |cargo build --release
            |./target/release/tasty
            |```
            |
            |### Settings
            |
            || Key | Default |
            ||---|---|
            || font.size | 13 |
            || theme | mocha |
            || shell | auto |
            |
            |> Settings change when the file is saved.
            |
            |- Remote hosts are read from SSH config.
            |- See [docs/remote-setup.md](docs/remote-setup.md) for the steps.
            """.trimMargin()

        // An HTML page whose banner image and a card's CSS background did not arrive.
        val SITE_TEXT =
            """
            |<!doctype html>
            |<html><head><style>
            |body { font-family: sans-serif; margin: 8px; }
            |.banner { width: 100%; height: 96px; object-fit: cover; display: block; }
            |.card { position: relative; width: 50%; height: 96px; margin-top: 8px;
            |  background: url(img/card.png) center / cover; }
            |.card span { position: absolute; left: 8px; bottom: 8px; background: #fff; }
            |</style></head><body>
            |<img class="banner" src="img/banner.png" alt="">
            |<div class="card"><span>Remote hosts</span></div>
            |</body></html>
            """.trimMargin()
    }
}
