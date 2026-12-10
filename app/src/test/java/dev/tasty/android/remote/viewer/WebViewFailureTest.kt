package dev.tasty.android.remote.viewer

import dev.tasty.android.net.CloseReason
import dev.tasty.android.remote.files.DecodeExcess
import dev.tasty.android.remote.files.DecodeLimit
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.SftpSessionState
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.ViewerFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshFailure
import java.time.Duration

/**
 * The conversions of the document viewer, each against a table with one row per variant. Each
 * table is checked to name every variant its type has, so a variant added later fails here until
 * its row is written.
 */
class WebViewFailureTest {
    private val blocked = { kind: BlockedKind -> ResourceLoss.Blocked(kind) }

    private val eventCases: List<Pair<DocEvent, WebViewFailure?>> =
        listOf(
            DocEvent.RendererGone(true) to WebViewFailure.RendererGone(true),
            DocEvent.Request(1, "GET", "https://x/", false, emptyMap(), DocRoute.Document) to null,
            DocEvent.NavigationRefused("https://x/", true, true, false) to null,
            DocEvent.DownloadRefused("https://x/") to null,
            DocEvent.PermissionRefused(listOf("camera")) to null,
            DocEvent.GeolocationRefused("https://x") to null,
            DocEvent.WindowRefused to null,
            DocEvent.DialogRefused to null,
            DocEvent.FileChooserRefused to null,
            DocEvent.ServiceWorkerRefused("https://x/sw.js") to null,
            DocEvent.PageStarted("https://x/") to null,
            DocEvent.PageFinished("https://x/") to null,
        )

    private val viewerCases: List<Pair<ViewerFailure, ResourceLoss>> =
        listOf(
            ViewerFailure.File(SftpFailure.NotFound(), SftpSessionState.Open) to blocked(BlockedKind.Read),
            ViewerFailure.Closed(CloseReason.Background) to ResourceLoss.Lost,
            ViewerFailure.TooLarge(9u, SizeLimit.IMAGE) to blocked(BlockedKind.Read),
            ViewerFailure.ConfirmDeclined(9u, SizeLimit.IMAGE) to blocked(BlockedKind.Read),
            ViewerFailure.GrewTooLarge(9, SizeLimit.IMAGE) to blocked(BlockedKind.Read),
            ViewerFailure.DecodeTooLarge(9, 9, DecodeExcess.Side, DecodeLimit.IMAGE) to blocked(BlockedKind.Read),
            ViewerFailure.OutOfMemory(9, SizeLimit.IMAGE) to blocked(BlockedKind.Read),
            ViewerFailure.DecodeFailed(FileFormat.Tiff) to blocked(BlockedKind.Read),
            ViewerFailure.Unsupported(null) to blocked(BlockedKind.Read),
        )

    private val sessionCases: List<Pair<SftpSessionState, ResourceLoss>> =
        listOf(
            SftpSessionState.Lost to ResourceLoss.Lost,
            SftpSessionState.MaybeLost to blocked(BlockedKind.Read),
            SftpSessionState.Open to blocked(BlockedKind.Read),
            SftpSessionState.NotOpened to blocked(BlockedKind.Read),
        )

    private val realPathCases: List<Pair<SftpFailure, ResourceLoss>> =
        listOf(
            SftpFailure.SessionLost() to ResourceLoss.Lost,
            SftpFailure.ChannelTimeout(Duration.ofSeconds(30)) to ResourceLoss.Lost,
            SftpFailure.AlreadyClosed() to ResourceLoss.Lost,
            SftpFailure.NotFound() to blocked(BlockedKind.Read),
            SftpFailure.PermissionDenied() to blocked(BlockedKind.Unverified),
            SftpFailure.Other(4u, "Failure") to blocked(BlockedKind.Unverified),
            SftpFailure.Timeout() to blocked(BlockedKind.Unverified),
            SftpFailure.SubsystemUnavailable() to blocked(BlockedKind.Unverified),
            SftpFailure.EndedBeforeSftp(null, "tail") to blocked(BlockedKind.Unverified),
            SftpFailure.Cancelled() to blocked(BlockedKind.Unverified),
            SftpFailure.Ssh(SshFailure.UserRequired("box")) to blocked(BlockedKind.Unverified),
            SftpFailure.UnknownSshTarget("box") to blocked(BlockedKind.Unverified),
            SftpFailure.NoSshSetup() to blocked(BlockedKind.Unverified),
        )

    private val address = DocAddress.of(5, "/home/dev/docs/README.md", "test")

    /** A request for [url] refused for each reason, and the kind it adds to the band. */
    private val refusalCases: List<Triple<Refusal, String, BlockedKind?>> =
        listOf(
            Triple(Refusal.NotGet, address.origin + "/r/home/dev/docs/a.png", null),
            Triple(Refusal.OtherOrigin, "https://img.example.com/badge.svg", BlockedKind.Web),
            Triple(Refusal.Navigation, address.origin + "/r/home/dev/docs/other.md", null),
            Triple(Refusal.OutsideFolder, address.origin + "/r/home/dev/shared/logo.png", BlockedKind.Outside),
            Triple(Refusal.BadPath, address.origin + "/r/home/dev/docs/%2e%2e/a.png", BlockedKind.Outside),
            Triple(Refusal.Type, address.origin + "/r/home/dev/docs/page.html", BlockedKind.Type),
        )

    // The failures of the native layer print through it: a test names them by their class.
    private fun name(value: Any): String = value.javaClass.simpleName

    private fun variants(type: Class<*>): Set<String> =
        type.declaredClasses
            .filter { it != type && type.isAssignableFrom(it) }
            .map { it.simpleName }
            .toSet()

    private fun checkCovers(
        type: Class<*>,
        values: List<Any>,
        count: Int,
    ) {
        val names = values.map { it.javaClass.simpleName }
        assertEquals(type.simpleName, names.size, names.toSet().size)
        assertEquals(type.simpleName, variants(type), names.toSet())
        assertEquals(type.simpleName, count, names.size)
    }

    @Test
    fun everyVariantHasARow() {
        checkCovers(DocEvent::class.java, eventCases.map { it.first }, 12)
        checkCovers(ViewerFailure::class.java, viewerCases.map { it.first }, 9)
        checkCovers(SftpFailure::class.java, realPathCases.map { it.first }, 13)
        assertEquals(SftpSessionState.entries.toSet(), sessionCases.map { it.first }.toSet())
        assertEquals(SftpSessionState.entries.size, sessionCases.size)
        assertEquals(Refusal.entries.toSet(), refusalCases.map { it.first }.toSet())
        assertEquals(Refusal.entries.size, refusalCases.size)
    }

    @Test
    fun eachVariantGivesTheValueOfItsRow() {
        for ((event, expected) in eventCases) assertEquals(event.toString(), expected, webViewFailure(event))
        for ((failure, expected) in viewerCases) assertEquals(name(failure), expected, resourceLoss(failure))
        for ((state, expected) in sessionCases) {
            val failure = ViewerFailure.File(SftpFailure.Other(null, "x"), state)
            assertEquals(state.toString(), expected, resourceLoss(failure))
        }
        for ((failure, expected) in realPathCases) assertEquals(name(failure), expected, realPathLoss(failure))
        for ((reason, url, expected) in refusalCases) {
            assertEquals(reason.toString(), expected, blockedKind(reason, url))
        }
    }

    @Test
    fun anotherOriginIsTheWebOrAnotherScheme() {
        assertEquals(BlockedKind.Web, blockedKind(Refusal.OtherOrigin, "http://127.0.0.1:8080/a.png"))
        assertEquals(BlockedKind.Web, blockedKind(Refusal.OtherOrigin, "HTTPS://EXAMPLE.COM/a.png"))
        for (url in listOf("ftp://example.com/a.png", "file:///sdcard/a.png", "content://x/a", "blob:https://x/1")) {
            assertEquals(url, BlockedKind.Scheme, blockedKind(Refusal.OtherOrigin, url))
        }
        // A late request of a page shown before, at its own origin, is not the page's.
        val before = DocAddress.of(4, "/home/dev/docs/README.md", "test").origin + "/r/home/dev/docs/a.png"
        assertNull(blockedKind(Refusal.OtherOrigin, before))
        assertNull(blockedKind(Refusal.OtherOrigin, "about:blank"))
    }

    @Test
    fun theFaviconAfterEveryPageAddsNothing() {
        assertNull(blockedKind(Refusal.OutsideFolder, address.origin + "/favicon.ico"))
        assertEquals(BlockedKind.Outside, blockedKind(Refusal.OutsideFolder, address.origin + "/favicon.ico?v=2"))
        assertEquals(BlockedKind.Outside, blockedKind(Refusal.OutsideFolder, address.origin + "/r/favicon.ico"))
    }

    @Test
    fun onlyARefusedSubresourceOfAPageShownAddsAKind() {
        val url = "https://img.example.com/a.png"
        val refused = DocRoute.Refused(Refusal.OtherOrigin)

        fun request(
            generation: Long = 5,
            mainFrame: Boolean = false,
            route: DocRoute = refused,
        ) = DocEvent.Request(generation, "GET", url, mainFrame, emptyMap(), route)
        assertEquals(BlockedKind.Web, blockedKind(request()))
        assertNull(blockedKind(request(generation = -1)))
        assertNull(blockedKind(request(mainFrame = true)))
        assertNull(blockedKind(request(route = DocRoute.Document)))
        val answered = DocRoute.Resource("/a.png", ResourceType(ResourceKind.Image, "image/png"))
        assertNull(blockedKind(request(route = answered)))
    }

    @Test
    fun theKindsAreInTheOrderOfTheBand() {
        assertEquals(
            listOf("Web", "Scheme", "Outside", "Unverified", "Type", "Read"),
            BlockedKind.entries.map { it.name },
        )
    }
}
