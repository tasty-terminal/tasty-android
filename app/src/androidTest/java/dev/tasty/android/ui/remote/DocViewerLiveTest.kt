package dev.tasty.android.ui.remote

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.AppEvent
import dev.tasty.android.net.ExecRead
import dev.tasty.android.net.KeyVault
import dev.tasty.android.net.LocalNetworkGate
import dev.tasty.android.net.NetworkEntry
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshHandle
import dev.tasty.android.net.SshKeyFixtures
import dev.tasty.android.net.SshKeys
import dev.tasty.android.net.SshOpenBackendNet
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.SshProfiles
import dev.tasty.android.net.SshPromptBroker
import dev.tasty.android.remote.files.SftpPath
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.Viewer
import dev.tasty.android.remote.files.ViewerDispatch
import dev.tasty.android.remote.viewer.AppDiagramDrawer
import dev.tasty.android.remote.viewer.AppDocRenderer
import dev.tasty.android.remote.viewer.BlockedKind
import dev.tasty.android.remote.viewer.DocEvent
import dev.tasty.android.remote.viewer.DocListener
import dev.tasty.android.remote.viewer.DocPlaceholder
import dev.tasty.android.remote.viewer.DocReply
import dev.tasty.android.remote.viewer.DocResource
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.theme.TastyTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Explorer and the document viewer on a real SSH server. The server is given as Explorer's live
 * test gives it (`explorerHost`, `explorerPort`, `explorerUser`, `explorerKnownHostsHex`, the
 * command that ends the server's connections `explorerDrop`), with the folder of the documents
 * `docRoot`. Without them every test is skipped.
 *
 * The folder holds `README.md` (a paragraph and a link with the marker text, the images
 * `shots/a.png` that is there, `shots/missing.png` that is not, `../outside.png` outside the
 * folder and one on the web), `site.html` (a style sheet `site.css` and an image `img/banner.png`
 * that are there), `logo.svg`, `lost.md` (the images `shots/l1.png` and `shots/l2.png`, there, and
 * one link, to `README.md`), `big.md` (1 MiB + 1 bytes) and `huge.md` (8 MiB + 1 bytes); `outside.png` is in the folder
 * above. The logs carry counts and kinds only.
 */
@RunWith(AndroidJUnit4::class)
class DocViewerLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val host = args.getString("explorerHost")
    private val port = args.getString("explorerPort")
    private val user = args.getString("explorerUser")
    private val knownHosts = args.getString("explorerKnownHostsHex")?.let(::fromHex)
    private val drop = args.getString("explorerDrop")
    private val root = args.getString("docRoot")

    private lateinit var dir: File
    private lateinit var vaultAlias: String
    private lateinit var entry: NetworkEntry
    private lateinit var backend: SshOpenBackendNet
    private lateinit var connections: SshConnections
    private lateinit var profileId: String
    private lateinit var line: AppFilesLine
    private val ended = mutableListOf<() -> Unit>()

    @Before
    fun setUp() {
        assumeTrue(
            "no SFTP server given",
            host != null && port != null && user != null && knownHosts != null && root != null,
        )
        val permission = AndroidLocalNetworkPermission(context)
        if (permission.required() && !permission.granted()) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                AndroidLocalNetworkPermission.NAME,
            )
        }
        dir = File(context.cacheDir, "doc-live-${System.nanoTime()}")
        vaultAlias = "tasty-key-vault-doc-live-${System.nanoTime()}"
        val prompts = SshPromptBroker()
        val gate = LocalNetworkGate(permission, ContextCompat.getMainExecutor(context))
        entry = NetworkEntry.open(File(dir, "keys"), prompts, gate, prompts)
        val vault = KeyVault(File(dir, "vault"), vaultAlias)
        val profiles = SshProfiles(File(dir, "profiles"))
        val folder = entry.sshFolder
        folder.prepare()
        folder.writeConfig("Host $ALIAS\n  HostName $host\n  Port $port\n  User $user\n".toByteArray())
        folder.knownHostsFile.writeText(knownHosts + "\n")
        SshKeys(vault, folder, profiles).importKey(KEY_NAME, SshKeyFixtures.OPENSSH_PLAIN.toByteArray())
        profileId = profiles.add(ALIAS, listOf(KEY_NAME)).id
        backend = SshOpenBackendNet({ entry }, vault, profiles)
        connections = SshConnections(backend, prompts, gate)
        gate.follow(AppEvent.Foreground(1))
        connections.admit()
        line = AppFilesLine(connections, profileId)
    }

    @After
    fun tearDown() {
        if (!::dir.isInitialized) return
        endViewers()
        for (end in ended.asReversed()) end()
        if (::connections.isInitialized) assertEquals(emptyList<SshHandle>(), connections.openHandles)
        if (::backend.isInitialized) backend.close()
        if (::entry.isInitialized) entry.close()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(vaultAlias)
        dir.deleteRecursively()
        assertFalse(dir.exists())
    }

    private fun say(
        label: String,
        vararg fields: Pair<String, Any?>,
    ) {
        Log.i(TAG, (listOf(label) + fields.map { "${it.first}=${it.second}" }).joinToString(" "))
    }

    private fun kind(value: Any?): String = value?.javaClass?.simpleName ?: "null"

    private fun path(name: String) = SftpPath.join(checkNotNull(root), name)

    private fun waitFor(
        what: String,
        until: () -> Boolean,
    ) {
        val end = System.nanoTime() + WAIT.toNanos()
        while (!until()) {
            check(System.nanoTime() < end) { "timed out: $what" }
            Thread.sleep(20)
        }
    }

    // The viewers of the files Explorer gave to open, the last one last.
    private val viewers = CopyOnWriteArrayList<DocViewerModel>()

    /** The document viewer of [file], as the app makes it. */
    private fun docViewer(file: ViewerFile): DocViewerModel {
        val format = (ViewerDispatch.viewerOf(file.name) as Viewer.Document).format
        val drawer = AppDiagramDrawer(context)
        return DocViewerModel(file, format, line, AppDocRenderer(WORDS, drawer), WORDS, onEnd = drawer::close)
    }

    /** Ends the viewers open, as closing their tabs does. */
    private fun endViewers() {
        viewers.forEach(DocViewerModel::end)
        viewers.clear()
    }

    /** Explorer at the documents' folder, its listing shown. */
    private fun explorer(): ExplorerModel {
        val model =
            ExplorerModel(
                line,
                folder = checkNotNull(root),
                onOpen = { file -> docViewer(file).let { viewer -> viewers.add(viewer).also { viewer.start() } } },
            )
        ended += model::end
        model.start()
        waitFor("listing") {
            val body = model.state.value.body
            check(body !is ExplorerBody.Failed) { "failed: ${kind((body as ExplorerBody.Failed).fault)}" }
            body is ExplorerBody.Listing && !body.rereading
        }
        return model
    }

    private fun ExplorerModel.row(name: String): ShownEntry =
        (state.value.body as ExplorerBody.Listing).entries.first { it.entry.name == name }

    /** Taps [name] and waits until its viewer shows the document. */
    private fun ExplorerModel.open(name: String): DocViewerModel {
        assertTrue(name, row(name).opensViewer)
        tap(row(name))
        waitFor("viewer $name") { viewers.isNotEmpty() }
        val viewer = viewers.last()
        waitFor("document $name") {
            val body = viewer.state.value.body
            check(body !is DocBody.Failed) { "failed: ${kind((body as DocBody.Failed).fault)}" }
            body is DocBody.Shown
        }
        return viewer
    }

    /** What the frame got for each resource: the path's name, and whether it was the remote's bytes. */
    private class Answers(
        private val model: DocViewerModel,
    ) : DocListener {
        val given = ConcurrentHashMap<String, String>()

        override fun resource(resource: DocResource): DocReply {
            val reply = model.resource(resource)
            given[resource.path.substringAfterLast('/')] =
                when (reply) {
                    is DocReply.Body -> if (reply.mime == DocPlaceholder.MIME) "placeholder" else "bytes"
                    DocReply.Failed -> "failed"
                }
            return reply
        }

        override fun linkTapped(url: String) {}

        override fun observed(event: DocEvent) = model.observed(event)
    }

    /** Shows the document of [model] in a frame on the screen until [answered] of its resources came. */
    private fun shown(
        model: DocViewerModel,
        answered: Int,
        shot: String? = null,
    ): Answers {
        val drawn = (model.state.value.body as DocBody.Shown).drawn
        val answers = Answers(model)
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        try {
            scenario.onActivity { activity ->
                activity.setContent { TastyTheme(darkTheme = true) { DocFrameView(drawn, answers) } }
            }
            waitFor("resources") { answers.given.size >= answered }
            Thread.sleep(SETTLE_MS)
            shot?.let(::shot)
        } finally {
            scenario.close()
        }
        return answers
    }

    @Test
    fun markdownHtmlAndSvgOpenFromExplorerWithTheirResources() {
        val explorer = explorer()

        val readme = explorer.open("README.md")
        val readmeAnswers = shown(readme, answered = 2, shot = "doc-live-readme")
        say("readme", "answers" to readmeAnswers.given.toSortedMap())
        assertEquals("bytes", readmeAnswers.given["a.png"])
        assertEquals("placeholder", readmeAnswers.given["missing.png"])
        assertEquals(
            listOf(BlockedKind.Web, BlockedKind.Outside, BlockedKind.Read),
            readme.state.value.bands.blockedShown,
        )
        assertFalse(readmeAnswers.given.containsKey("outside.png"))
        // No remote text in what the values say of themselves.
        val said = listOf(readme.state.value.toString(), (readme.state.value.body as DocBody.Shown).drawn.toString())
        for (text in said) assertFalse(text, text.contains(MARKER))
        endViewers()

        val site = explorer.open("site.html")
        val siteAnswers = shown(site, answered = 2, shot = "doc-live-site")
        say("site", "answers" to siteAnswers.given.toSortedMap())
        assertEquals("bytes", siteAnswers.given["banner.png"])
        assertEquals("bytes", siteAnswers.given["site.css"])
        assertEquals(emptyList<BlockedKind>(), site.state.value.bands.blockedShown)
        endViewers()

        val logo = explorer.open("logo.svg")
        assertEquals(DocBody.Shown::class, logo.state.value.body::class)
        endViewers()
        waitFor("viewers ended") { connections.openHandles.size == 1 }

        // Nothing of the documents reached the app's log.
        val log = appLog()
        say("log", "lines" to log.lines().size)
        assertTrue("the log was read", log.lines().size > 1)
        assertFalse("the marker is in the log", log.contains(MARKER))
    }

    @Test
    fun aDocumentAsksOver1MibAndDoesNotOpenOver8Mib() {
        val explorer = explorer()
        explorer.tap(explorer.row("huge.md"))
        waitFor("band") { explorer.state.value.band != null }
        val band = explorer.state.value.band as ExplorerBand.TooLarge
        assertEquals(SizeLimit.DOCUMENT, band.limit)
        assertEquals(EIGHT_PLUS_ONE.toULong(), band.size)
        explorer.closeBand()

        explorer.tap(explorer.row("big.md"))
        waitFor("question") { explorer.state.value.ask != null }
        val ask = checkNotNull(explorer.state.value.ask)
        assertEquals(SizeLimit.DOCUMENT, ask.limit)
        assertEquals(ONE_PLUS_ONE.toULong(), ask.size)
        explorer.answer(open = true)
        val viewer = viewers.single()
        waitFor("document") { viewer.state.value.body is DocBody.Shown }
    }

    @Test
    fun aDocumentStaysAfterItsConnectionIsLostWithItsImagesInTheirPlaces() {
        assumeTrue("no command to end the connections", drop != null)
        val explorer = explorer()
        val lost = explorer.open("lost.md")
        endConnections()
        val answers = shown(lost, answered = 2, shot = "doc-live-shown-lost")
        say("lost", "answers" to answers.given.toSortedMap(), "body" to kind(lost.state.value.body))
        assertEquals(mapOf("l1.png" to "placeholder", "l2.png" to "placeholder"), answers.given.toMap())
        assertTrue(lost.state.value.body is DocBody.Shown)
        assertEquals(DocBands(), lost.state.value.bands)
    }

    @Test
    fun reconnectGivesTheShownDocumentANewConnection() {
        assumeTrue("no command to end the connections", drop != null)
        val explorer = explorer()
        val lost = explorer.open("lost.md")
        val body = lost.state.value.body
        endConnections()
        lost.tapLink(0)
        waitFor("the band") { lost.state.value.connection is DocConnection.Gone }
        assertFalse(lost.state.value.connected)
        lost.closeLink()

        lost.reconnect()
        waitFor("the connection") {
            val now = lost.state.value.connection
            check(now !is DocConnection.Failed) { "failed: ${kind((now as DocConnection.Failed).fault)}" }
            now == DocConnection.Opened
        }
        assertSame(body, lost.state.value.body)
        // The link and what the document still loads are read through the new connection.
        lost.tapLink(0)
        waitFor("the list") { lost.state.value.link != null }
        val linked =
            lost.state.value.link
                ?.linked
        assertTrue(kind(linked), linked is LinkedPath.File)
        val answers = shown(lost, answered = 2)
        say("reconnected", "answers" to answers.given.toSortedMap())
        assertEquals(mapOf("l1.png" to "bytes", "l2.png" to "bytes"), answers.given.toMap())
    }

    /** The app's own lines in the device's log. */
    private fun appLog(): String {
        val command = "logcat -d -v brief --pid=${Process.myPid()}"
        val stream = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor
            .AutoCloseInputStream(stream)
            .bufferedReader()
            .use { it.readText() }
    }

    /** Runs [drop] on the server; it ends this connection too, so its own result is not looked at. */
    private fun endConnections() {
        val owner = SshOwner { }
        val opened = connections.openExec(owner, profileId, checkNotNull(drop), Duration.ofSeconds(20)).await()
        val handle = (opened as? OpenResult.Opened)?.value ?: throw AssertionError("exec: ${kind(opened)}")
        try {
            var reads = 0
            while (reads++ < 10) {
                val read = handle.next(Duration.ofSeconds(2))
                if (read !is ExecRead.Event && read !is ExecRead.Waiting) break
            }
            say("drop ran", "reads" to reads)
        } finally {
            connections.release(owner)
        }
    }

    private companion object {
        const val TAG = "DocViewerLive"
        const val KEY_NAME = "doc-live-test"
        const val ALIAS = "doc-live"
        const val WORDS = "Image did not load"

        // The text the README's paragraph and link carry; it must not show in the log.
        const val MARKER = "tasty-doc-marker"
        const val ONE_PLUS_ONE = 1L * 1024 * 1024 + 1
        const val EIGHT_PLUS_ONE = 8L * 1024 * 1024 + 1
        const val SETTLE_MS = 1_500L
        val WAIT: Duration = Duration.ofSeconds(30)

        fun fromHex(hex: String): String =
            hex
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
    }
}
