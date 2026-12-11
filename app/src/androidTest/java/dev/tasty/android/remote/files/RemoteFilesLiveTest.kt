package dev.tasty.android.remote.files

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.net.AndroidLocalNetworkPermission
import dev.tasty.android.net.AppEvent
import dev.tasty.android.net.CloseReason
import dev.tasty.android.net.KeyVault
import dev.tasty.android.net.LocalNetworkGate
import dev.tasty.android.net.NetworkEntry
import dev.tasty.android.net.OpenResult
import dev.tasty.android.net.SftpHandle
import dev.tasty.android.net.SftpResult
import dev.tasty.android.net.SshConnections
import dev.tasty.android.net.SshHandle
import dev.tasty.android.net.SshKeyFixtures
import dev.tasty.android.net.SshKeys
import dev.tasty.android.net.SshOpenBackendNet
import dev.tasty.android.net.SshOwner
import dev.tasty.android.net.SshProfiles
import dev.tasty.android.net.SshPromptBroker
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord
import java.io.File
import java.security.KeyStore

/**
 * The remote files layer against a real SSH server over SFTP, with no screen. The run names the
 * server with the instrumentation arguments `filesHost`, `filesPort`, `filesUser`,
 * `filesKnownHostsHex` (its known hosts line, as hex) and `filesRoot` (the test folder on the
 * server). The server is to accept the test key [SshKeyFixtures.OPENSSH_PLAIN]. Without them every
 * test is skipped.
 *
 * The test folder holds: the folders `Beta`, `locked` (no permissions, holding `inner`) and `sub`;
 * the files `alpha.txt`, `b.txt` ("hello\n"), `doc.md`, `Zeta.txt`, `notes.xyz`, a file whose
 * name is "caf" and the byte E9 then ".txt", `secret.txt` (no permissions), `range.bin`
 * (3 MiB + 123 bytes, byte i is i mod 251), `ten.bin` (10 MiB + 1 bytes) and `fifty.bin`
 * (50 MiB + 1 bytes); the images `small.png` and `small.tif` (40 × 30, grey), `big.png`
 * (6400 × 6400) and `wide.tif` (a header naming 8193 × 8); and the links `to-dir` (to `sub`),
 * `to-file` (to `b.txt`), `broken` (to `nowhere`), `to-denied` (to `locked/inner`) and `to-other`
 * (to `/dev/null`).
 *
 * Each test has its own entry, SSH folder, key vault, profiles and connections over a folder and a
 * Keystore key of its own, all ended after it. The logs carry counts and kinds only.
 */
@RunWith(AndroidJUnit4::class)
class RemoteFilesLiveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val host = args.getString("filesHost")
    private val port = args.getString("filesPort")
    private val user = args.getString("filesUser")
    private val knownHosts = args.getString("filesKnownHostsHex")?.let(::fromHex)
    private val root = args.getString("filesRoot")

    private val owner = SshOwner { }
    private lateinit var dir: File
    private lateinit var vaultAlias: String
    private lateinit var entry: NetworkEntry
    private lateinit var backend: SshOpenBackendNet
    private lateinit var connections: SshConnections
    private lateinit var profileId: String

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
        dir = File(context.cacheDir, "files-live-${System.nanoTime()}")
        vaultAlias = "tasty-key-vault-files-live-${System.nanoTime()}"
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
    }

    @After
    fun tearDown() {
        if (!::dir.isInitialized) return
        if (::connections.isInitialized) {
            connections.release(owner)
            assertEquals(emptyList<SshHandle>(), connections.openHandles)
        }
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

    private fun open(): SftpHandle {
        val opened = connections.openSftp(owner, profileId).await()
        return (opened as? OpenResult.Opened)?.value ?: throw AssertionError("open: ${kind(opened)}")
    }

    private fun files(handle: SftpHandle = open()) = RemoteFiles(FileSource.of(handle))

    private fun path(name: String) = SftpPath.join(checkNotNull(root), name)

    private fun <T> ok(result: SftpResult<T>): T =
        (result as? SftpResult.Ok)?.value ?: throw AssertionError(describe(result))

    /** The result's kind and, for a failure, the failure's kind; no text the server sent. */
    private fun describe(result: SftpResult<*>): String =
        when (result) {
            is SftpResult.Ok -> "Ok"
            is SftpResult.Failed -> "Failed(${kind(result.failure)})"
            is SftpResult.Closed -> "Closed(${result.reason})"
        }

    private fun bytes(received: Received): ByteArray =
        (received as? Received.Bytes)?.bytes ?: throw AssertionError("not received: $received")

    @Test
    fun theStartFolderIsAnAbsolutePath() {
        val start = ok(files().start())
        assertTrue(start.startsWith("/"))
    }

    @Test
    fun aFolderListsFoldersFirstThenTheRestWithoutCase() {
        val entries = ok(files().list(checkNotNull(root)))
        say("list", "entries" to entries.size)
        val expected =
            listOf(
                "Beta",
                "locked",
                "sub",
                "alpha.txt",
                "b.txt",
                "big.png",
                "broken",
                "caf${RemoteEntry.REPLACEMENT}.txt",
                "doc.md",
                "fifty.bin",
                "notes.xyz",
                "range.bin",
                "secret.txt",
                "small.png",
                "small.tif",
                "ten.bin",
                "to-denied",
                "to-dir",
                "to-file",
                "to-other",
                "wide.tif",
                "Zeta.txt",
            )
        assertEquals(expected, entries.map { it.name })
        val byName = entries.associateBy { it.name }
        assertEquals(SftpFileKindRecord.SYMLINK, byName.getValue("to-dir").kind)
        assertEquals(path("b.txt"), byName.getValue("b.txt").path)
        assertEquals(6uL, byName.getValue("b.txt").size)
    }

    @Test
    fun aNameThatIsNotUtf8IsMarkedReplaced() {
        val entries = ok(files().list(checkNotNull(root)))
        val replaced = entries.filter { it.nameReplaced }
        assertEquals(listOf("caf${RemoteEntry.REPLACEMENT}.txt"), replaced.map { it.name })
        assertEquals(1, entries.count { RemoteEntry.REPLACEMENT in it.name })
    }

    @Test
    fun linksSayWhatTheyPointAt() {
        val files = files()
        val links = ok(files.list(checkNotNull(root))).filter { it.isLink }.associateBy { it.name }
        assertEquals(setOf("broken", "to-denied", "to-dir", "to-file", "to-other"), links.keys)
        val resolved = links.mapValues { files.resolveLink(it.value) }
        say("links", "kinds" to resolved.mapValues { kind(it.value) })
        assertEquals(LinkTarget.Folder("sub"), resolved["to-dir"])
        assertEquals(LinkTarget.File("b.txt", 6uL), resolved["to-file"])
        assertEquals(LinkTarget.Broken("nowhere"), resolved["broken"])
        assertEquals(LinkTarget.Denied("locked/inner"), resolved["to-denied"])
        assertEquals(LinkTarget.Other("/dev/null"), resolved["to-other"])
    }

    @Test
    fun anEntryLookedAtAgainKeepsALinkALink() {
        val files = files()
        assertEquals(SftpFileKindRecord.SYMLINK, ok(files.entryAgain(path("to-dir"), "sub")).kind)
        assertEquals(SftpFileKindRecord.DIR, ok(files.entryAgain(path("sub"))).kind)
        assertEquals(SftpFileKindRecord.DIR, ok(files.entryAgain("/")).kind)
    }

    @Test
    fun sizesAreJudgedAgainstTheLimits() {
        val files = files()
        assertEquals(SizeVerdict.Open(6uL), ok(files.sizeOf(path("b.txt"), SizeLimit.IMAGE)))
        assertEquals(
            SizeVerdict.Confirm(TEN_PLUS_ONE.toULong()),
            ok(files.sizeOf(path("ten.bin"), SizeLimit.IMAGE)),
        )
        assertEquals(
            SizeVerdict.TooLarge(FIFTY_PLUS_ONE.toULong()),
            ok(files.sizeOf(path("fifty.bin"), SizeLimit.IMAGE)),
        )
        assertEquals(
            SizeVerdict.TooLarge(TEN_PLUS_ONE.toULong()),
            ok(files.sizeOf(path("ten.bin"), SizeLimit.DOCUMENT)),
        )
    }

    @Test
    fun rangesAndPiecesBothGiveTheWholeFile() {
        val files = files()
        val expected = ByteArray(RANGE_SIZE) { (it % 251).toByte() }
        for (mode in ReadMode.entries) {
            var last = 0L
            val receiving = files.receive(path("range.bin"), SizeLimit.IMAGE, mode)
            val got = bytes(receiving.run { last = it })
            say("receive", "mode" to mode, "bytes" to got.size)
            assertArrayEquals("$mode", expected, got)
            assertEquals(RANGE_SIZE.toLong(), last)
            assertEquals(RANGE_SIZE.toLong(), receiving.received)
        }
    }

    /**
     * Runs [check] on [received], or, when this app's heap is too small to hold [bytes] with room
     * to spare (an emulator can give an app 16 MiB), lets [received] be a full heap instead.
     */
    private fun assertReceived(
        received: Received,
        bytes: Long,
        check: (Received) -> Unit,
    ) {
        val heap = Runtime.getRuntime().maxMemory()
        say("heap", "maxMiB" to heap / (1024 * 1024), "received" to kind(received))
        val full = received is Received.Failed && received.failure is ViewerFailure.OutOfMemory
        if (heap < 4 * bytes && full) return
        check(received)
    }

    @Test
    fun aFilePastTheConfirmSizeIsReceivedWhole() {
        val files = files()
        val size = (ok(files.sizeOf(path("ten.bin"), SizeLimit.IMAGE)) as SizeVerdict.Confirm).size
        val received = files.receive(path("ten.bin"), SizeLimit.IMAGE, ReadMode.Ranges, size).run()
        assertReceived(received, TEN_PLUS_ONE.toLong()) {
            val got = bytes(it)
            assertEquals(TEN_PLUS_ONE, got.size)
            assertTrue(got.all { byte -> byte == ZERO })
        }
    }

    @Test
    fun receivingStopsOneBytePastTheHardLimit() {
        val received = files().receive(path("fifty.bin"), SizeLimit.IMAGE, ReadMode.Ranges).run()
        assertReceived(received, SizeLimit.IMAGE.hard + 1) {
            assertEquals(Received.Failed(ViewerFailure.GrewTooLarge(SizeLimit.IMAGE.hard + 1, SizeLimit.IMAGE)), it)
        }
        val pieces = files().receive(path("ten.bin"), SizeLimit.DOCUMENT, ReadMode.Pieces).run()
        assertReceived(pieces, SizeLimit.DOCUMENT.hard + 1) {
            val limit = SizeLimit.DOCUMENT
            assertEquals(Received.Failed(ViewerFailure.GrewTooLarge(limit.hard + 1, limit)), it)
        }
    }

    @Test
    fun aWholeReadAsksOneByteMoreThanTheLimit() {
        val files = files()
        val doc = files.readWhole(path("doc.md"), SizeLimit.DOCUMENT.hard) as WholeRead.Bytes
        assertEquals("# Title\n\nbody\n", doc.bytes.toString(Charsets.UTF_8))
        assertEquals(
            WholeRead.PastLimit(SizeLimit.DOCUMENT.hard),
            files.readWhole(path("ten.bin"), SizeLimit.DOCUMENT.hard),
        )
        val exact = files.readWhole(path("b.txt"), 6) as WholeRead.Bytes
        assertEquals(6, exact.bytes.size)
        assertEquals(WholeRead.PastLimit(5), files.readWhole(path("b.txt"), 5))
    }

    @Test
    fun refusalsOfTheServerAreFileFailuresOfAnOpenSession() {
        val files = files()
        val denied = files.receive(path("secret.txt"), SizeLimit.IMAGE, ReadMode.Ranges).run()
        val deniedFailure = ((denied as Received.Failed).failure as ViewerFailure.File)
        assertTrue(kind(deniedFailure.failure), deniedFailure.failure is SftpFailure.PermissionDenied)
        assertEquals(SftpSessionState.Open, deniedFailure.session)
        val missing = files.sizeOf(path("nowhere"), SizeLimit.IMAGE)
        assertTrue(describe(missing), (missing as SftpResult.Failed).failure is SftpFailure.NotFound)
        val locked = files.list(path("locked"))
        assertTrue(describe(locked), (locked as SftpResult.Failed).failure is SftpFailure.PermissionDenied)
        // The session is still there.
        assertEquals(22, ok(files.list(checkNotNull(root))).size)
    }

    @Test
    fun eachImageGoesToItsDecoderWithinTheLimits() {
        val files = files()
        val cases =
            listOf(
                "small.png" to "40x30",
                "small.tif" to "40x30",
                "big.png" to "DecodeTooLarge(width=6400, height=6400, excess=Pixels)",
                "wide.tif" to "DecodeTooLarge(width=8193, height=8, excess=Side)",
            )
        for ((name, expected) in cases) {
            val viewer = ViewerDispatch.viewerOf(name) as Viewer.Image
            val got = bytes(files.receive(path(name), SizeLimit.IMAGE, ReadMode.Ranges).run())
            val outcome =
                when (val result = ImageDecode.decode(got, viewer)) {
                    is ImageResult.Decoded -> "${result.width}x${result.height}".also { result.bitmap.recycle() }
                    is ImageResult.Failed -> result.failure.toString().substringBefore(", limit=") + ")"
                }
            say("image", "name" to name, "decoder" to viewer.decoder, "outcome" to outcome)
            assertEquals(name, expected, outcome)
        }
        assertEquals(Viewer.None(null), ViewerDispatch.viewerOf("notes.xyz"))
        assertEquals(Viewer.Document(FileFormat.Markdown), ViewerDispatch.viewerOf("doc.md"))
    }

    @Test
    fun aClosedSessionGivesClosedAndANewOneReadsAgain() {
        val handle = open()
        val files = files(handle)
        val reader = (FileSource.of(handle).openRead(path("range.bin")) as SftpResult.Ok).value
        handle.close()
        val listed = files.list(checkNotNull(root))
        val read = reader.read(16u)
        reader.close()
        val received = files.receive(path("b.txt"), SizeLimit.IMAGE, ReadMode.Pieces).run()
        say("closed", "list" to describe(listed), "read" to describe(read), "receive" to received)
        assertEquals(SftpResult.Closed(CloseReason.Owner), listed)
        assertTrue(describe(read), read is SftpResult.Closed)
        assertEquals(Received.Failed(ViewerFailure.Closed(CloseReason.Owner)), received)
        val again = files()
        assertEquals(22, ok(again.list(checkNotNull(root))).size)
    }

    @Test
    fun aCancelledReceiveClosesItsReader() {
        val receiving = files().receive(path("ten.bin"), SizeLimit.IMAGE, ReadMode.Ranges)
        val got = receiving.run { if (it >= 1L shl 20) receiving.cancel() }
        assertEquals(Received.Cancelled, got)
        assertTrue(receiving.received < TEN_PLUS_ONE)
    }

    @Test
    fun aCancelFromTheProgressOfTheLastPieceEndsAsCancelled() {
        for (mode in ReadMode.entries) {
            val receiving = files().receive(path("range.bin"), SizeLimit.IMAGE, mode)
            val got = receiving.run { if (it == RANGE_SIZE.toLong()) receiving.cancel() }
            assertEquals("$mode", Received.Cancelled, got)
            assertEquals("$mode", RANGE_SIZE.toLong(), receiving.received)
        }
    }

    private companion object {
        const val TAG = "RemoteFilesLive"
        const val KEY_NAME = "files-live-test"
        const val ALIAS = "files-live"
        const val RANGE_SIZE = 3 * 1024 * 1024 + 123
        const val TEN_PLUS_ONE = 10 * 1024 * 1024 + 1
        const val FIFTY_PLUS_ONE = 50 * 1024 * 1024 + 1
        const val ZERO: Byte = 0

        fun fromHex(hex: String): String =
            hex
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
    }
}
