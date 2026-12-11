package dev.tasty.android.ui.remote

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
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
import dev.tasty.android.remote.files.DecodeExcess
import dev.tasty.android.remote.files.LinkTarget
import dev.tasty.android.remote.files.SftpPath
import dev.tasty.android.remote.files.SftpSessionState
import dev.tasty.android.remote.files.TextureLimit
import dev.tasty.android.remote.files.ViewerFailure
import io.github.tasty_terminal.tasty.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.SftpFailure
import java.io.File
import java.security.KeyStore
import java.time.Duration

/**
 * Explorer and the image viewer against a real SSH server over SFTP, through their models, with
 * no screen. The run names the server with the instrumentation arguments `explorerHost`,
 * `explorerPort`, `explorerUser`, `explorerKnownHostsHex` (its known hosts line, as hex) and
 * `explorerRoot` (the test folder on the server); `explorerDrop` is a command run on the server
 * that ends every connection of that server, for a lost session. The server is to accept the test
 * key [SshKeyFixtures.OPENSSH_PLAIN]. Without them every test is skipped.
 *
 * The test folder holds: the folders `sub` (holding `inner.txt`) and `locked` (no permissions);
 * the images `small.png` (40 × 30), `wide.png` (8193 × 8), `many.png` (8000 × 6000: each side
 * within the limit, more pixels than it), `bad.png` (not an image),
 * `secret.png` (no permissions), `confirm.png` (10 MiB + 1 bytes) and `huge.png` (50 MiB + 1
 * bytes); `notes.md` (a document); a file whose name is "caf" and the byte E9 then ".txt"; and the links
 * `to-dir` (to `sub`), `to-file` (to `small.png`), `photo-link.png` (to `small.png`), `broken`
 * (to `nowhere`) and `to-denied` (to `locked/inner`). A link opens by its own name, so `to-file` has
 * no viewer and `photo-link.png` has the image viewer.
 *
 * Each test has its own entry, SSH folder, key vault, profiles and connections over a folder and a
 * Keystore key of its own, all ended after it. The logs carry counts and kinds only.
 */
@RunWith(AndroidJUnit4::class)
class ExplorerLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val host = args.getString("explorerHost")
    private val port = args.getString("explorerPort")
    private val user = args.getString("explorerUser")
    private val knownHosts = args.getString("explorerKnownHostsHex")?.let(::fromHex)
    private val root = args.getString("explorerRoot")
    private val drop = args.getString("explorerDrop")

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
        dir = File(context.cacheDir, "explorer-live-${System.nanoTime()}")
        vaultAlias = "tasty-key-vault-explorer-live-${System.nanoTime()}"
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
        for (end in ended) end()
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

    /** Explorer at the test folder, its listing shown and its links read. */
    private fun explorer(): ExplorerModel {
        val model = ExplorerModel(line, history = listOf(checkNotNull(root)))
        ended += model::end
        model.start()
        waitListed(model)
        return model
    }

    private fun waitListed(model: ExplorerModel) {
        waitFor("listing") {
            val body = model.state.value.body
            check(body !is ExplorerBody.Failed) { "failed: ${describe(body)}" }
            body is ExplorerBody.Listing &&
                !body.rereading &&
                body.entries.none { it.entry.isLink && it.link == null }
        }
    }

    private fun describe(body: ExplorerBody): String =
        when (body) {
            is ExplorerBody.Failed -> {
                when (val fault = body.fault) {
                    is ExplorerFault.Folder -> "Folder(${kind(fault.failure)}, ${fault.session})"
                    is ExplorerFault.Open -> "Open(${kind(fault.failure)})"
                    else -> kind(fault)
                }
            }

            else -> {
                kind(body)
            }
        }

    private fun ExplorerModel.row(name: String): ShownEntry =
        (state.value.body as ExplorerBody.Listing).entries.first { it.entry.name == name }

    private fun ExplorerModel.names(): List<String> =
        (state.value.body as ExplorerBody.Listing).entries.map { it.entry.name }

    @Test
    fun aFolderShowsItsLinksAndTheRowsThatCannotOpen() {
        val model = explorer()
        val names = model.names()
        say("listed", "count" to names.size)
        assertEquals(listOf("locked", "sub"), names.take(2))
        assertTrue(model.row("to-dir").isFolder)
        assertTrue(model.row("to-file").link is LinkTarget.File)
        assertFalse(model.row("to-file").opensViewer)
        assertTrue(model.row("photo-link.png").opensViewer)
        assertTrue(model.row("broken").link is LinkTarget.Broken)
        assertTrue(model.row("broken").closed)
        assertTrue(model.row("to-denied").closed)
        val replaced = (model.state.value.body as ExplorerBody.Listing).entries.single { it.entry.nameReplaced }
        assertTrue(replaced.closed)
        assertNotNull(closedRowReason(replaced, PLACE))
        assertTrue(model.row("small.png").opensViewer)
        assertTrue(model.row("notes.md").opensViewer)
    }

    @Test
    fun foldersOpenAndBackGoesBackThenCloses() {
        val model = explorer()
        model.tap(model.row("sub"))
        waitListed(model)
        assertEquals(listOf("inner.txt"), model.names())
        model.back()
        waitListed(model)
        model.tap(model.row("to-dir"))
        waitListed(model)
        assertEquals(path("to-dir"), model.state.value.folder)
        assertEquals(listOf("inner.txt"), model.names())
        model.up()
        waitListed(model)
        assertEquals(listOf(root, path("to-dir"), root), model.state.value.history)
        model.back()
        waitListed(model)
        model.back()
        waitListed(model)
        assertFalse(model.closed.value)
        model.back()
        assertTrue(model.closed.value)
    }

    @Test
    fun aFolderThatCannotBeReadKeepsTheSession() {
        val model = explorer()
        model.tap(model.row("locked"))
        waitFor("failure") { model.state.value.body is ExplorerBody.Failed }
        val fault = (model.state.value.body as ExplorerBody.Failed).fault as ExplorerFault.Folder
        say("locked", "failure" to kind(fault.failure), "session" to fault.session)
        assertTrue(fault.failure is SftpFailure.PermissionDenied)
        assertEquals(SftpSessionState.Open, fault.session)
        assertTrue(model.state.value.connected)
        model.back()
        waitListed(model)
        assertEquals(1, model.state.value.opens)
    }

    @Test
    fun filesAreLookedAtBeforeTheViewerOpens() {
        val model = explorer()
        model.tap(model.row("huge.png"))
        waitFor("band") { model.state.value.band != null }
        val band = model.state.value.band as ExplorerBand.TooLarge
        assertEquals(FIFTY_PLUS_ONE.toULong(), band.size)
        model.closeBand()

        model.tap(model.row("confirm.png"))
        waitFor("question") { model.state.value.ask != null }
        assertEquals(
            TEN_PLUS_ONE.toULong(),
            model.state.value.ask
                ?.size,
        )
        model.answer(open = false)

        model.tap(model.row("to-file"))
        assertEquals(ExplorerBand.Unsupported("to-file"), model.state.value.band)

        model.tap(model.row("photo-link.png"))
        waitFor("viewer") { model.state.value.viewer != null }
        assertEquals(
            path("photo-link.png"),
            model.state.value.viewer
                ?.path,
        )
    }

    /** The image viewer of [name], run until it shows an image or a failure. */
    private fun view(name: String): ImageBody {
        val viewer = ImageViewerModel(ViewerFile(path(name), name, null), line)
        ended += viewer::end
        viewer.start()
        waitFor("image $name") {
            viewer.state.value.body
                .let { it is ImageBody.Shown || it is ImageBody.Failed }
        }
        val body = viewer.state.value.body
        say("viewed", "name" to name, "body" to kind(body))
        return body
    }

    private fun failure(body: ImageBody): ViewerFailure = ((body as ImageBody.Failed).fault as ImageFault.File).failure

    @Test
    fun theViewerShowsAnImageAndSaysWhyNot() {
        val side = TextureLimit.maxSide
        say("texture", "maxSide" to side)
        assertTrue("texture side $side", side != null && side >= 2048)

        val shown = (view("small.png") as ImageBody.Shown).image
        assertEquals(40, shown.width)
        assertEquals(30, shown.height)
        assertEquals(40, shown.bitmap.width)

        val wide = failure(view("wide.png")) as ViewerFailure.DecodeTooLarge
        assertEquals(DecodeExcess.Side, wide.excess)
        val many = failure(view("many.png")) as ViewerFailure.DecodeTooLarge
        assertEquals(DecodeExcess.Pixels, many.excess)
        assertEquals(8000L to 6000L, many.width to many.height)
        val said = viewerFeedback(many, "many.png", FeedbackPlace("", 10) { FeedbackAction.TryAgain })
        assertEquals(words(R.string.image_too_big_title), said?.title)
        val body = checkNotNull(said?.body)
        assertEquals(words(R.string.image_too_big_pixels, 8000L, 6000L, 40L), body)
        val text = context.getString(body.id, *body.args.toTypedArray())
        assertTrue(text, "8000" in text && "6000" in text && "40" in text)
        assertTrue(failure(view("bad.png")) is ViewerFailure.DecodeFailed)
        val secret = failure(view("secret.png")) as ViewerFailure.File
        assertTrue(kind(secret.failure), secret.failure is SftpFailure.PermissionDenied)
        // Each viewer closed its session once the bytes came.
        assertEquals(emptyList<SshHandle>(), connections.openHandles)
    }

    @Test
    fun aSessionLostOnTheServerOffersReconnectWhichReadsTheFolderAgain() {
        assumeTrue("no command to end the connections", drop != null)
        val model = explorer()
        model.tap(model.row("sub"))
        waitListed(model)
        endConnections()
        model.reload()
        waitFor("lost") { model.state.value.body is ExplorerBody.Failed }
        val body = model.state.value.body as ExplorerBody.Failed
        say("dropped", "fault" to describe(body))
        val fault = body.fault as ExplorerFault.Folder
        assertEquals(SftpSessionState.Lost, fault.session)
        assertFalse(model.state.value.connected)
        val feedback = checkNotNull(explorerFeedback(fault, PLACE))
        assertEquals(listOf(FeedbackAction.Reconnect), feedback.actions)

        model.reconnect()
        // Reconnect opens on its own thread; the failure stays until the open starts.
        waitFor("reopening") { model.state.value.body !is ExplorerBody.Failed }
        waitListed(model)
        assertEquals(path("sub"), model.state.value.folder)
        assertEquals(listOf("inner.txt"), model.names())
        assertEquals(2, model.state.value.opens)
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
        const val TAG = "ExplorerLive"
        const val KEY_NAME = "explorer-live-test"
        const val ALIAS = "explorer-live"
        const val TEN_PLUS_ONE = 10L * 1024 * 1024 + 1
        const val FIFTY_PLUS_ONE = 50L * 1024 * 1024 + 1
        val WAIT: Duration = Duration.ofSeconds(30)
        val PLACE = FeedbackPlace(ALIAS, 10) { FeedbackAction.TryAgain }

        fun fromHex(hex: String): String =
            hex
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
    }
}
