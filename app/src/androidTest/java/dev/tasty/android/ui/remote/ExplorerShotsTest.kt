package dev.tasty.android.ui.remote

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.DisplayMetrics
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.SshOwner
import dev.tasty.android.remote.files.DecodeExcess
import dev.tasty.android.remote.files.DecodeLimit
import dev.tasty.android.remote.files.FileFormat
import dev.tasty.android.remote.files.LinkTarget
import dev.tasty.android.remote.files.RemoteEntry
import dev.tasty.android.remote.files.SftpSessionState
import dev.tasty.android.remote.files.SizeLimit
import dev.tasty.android.remote.files.ViewerFailure
import dev.tasty.android.remote.git.UnavailableReason
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.LanguageDevice
import dev.tasty.android.ui.ScreenShots.shot
import dev.tasty.android.ui.theme.TastyTheme
import dev.tasty.android.workspace.WorkspaceScreen
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SftpFileKindRecord
import java.time.Instant

/**
 * Screenshots of Explorer and the image viewer in each language of the app, drawn from made-up
 * states where the activity draws its pages ([ScreenShots][dev.tasty.android.ui.ScreenShots]), for
 * the review against the design. No connection is opened.
 */
@RunWith(AndroidJUnit4::class)
class ExplorerShotsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val place = FeedbackPlace(ALIAS, 10) { FeedbackAction.TryAgain }

    @After
    fun putBack() = LanguageDevice.reset()

    private fun drawn(
        name: String,
        page: @Composable () -> Unit,
    ) {
        val activity = LanguageDevice.activity()
        instrumentation.runOnMainSync {
            activity.setContent { TastyTheme(darkTheme = true) { WorkspaceScreen { page() } } }
        }
        shot(name)
    }

    private fun entry(
        name: String,
        kind: SftpFileKindRecord = SftpFileKindRecord.FILE,
        size: ULong? = null,
        link: String? = null,
    ): RemoteEntry {
        val mode = if (kind == SftpFileKindRecord.DIR) 0x1EDu else 0x1A4u
        return RemoteEntry(name, "$FOLDER/$name", kind, size, TIME, mode, link)
    }

    private val entries =
        listOf(
            ShownEntry(entry("docs", SftpFileKindRecord.DIR)),
            ShownEntry(entry("src", SftpFileKindRecord.DIR)),
            ShownEntry(entry("to-docs", SftpFileKindRecord.SYMLINK, link = "docs"), LinkTarget.Folder("docs")),
            ShownEntry(
                entry("old-build", SftpFileKindRecord.SYMLINK, link = "../build"),
                LinkTarget.Broken("../build"),
            ),
            ShownEntry(entry("photo.png", size = 2_457_600u)),
            ShownEntry(entry("scan.tiff", size = 31_457_280u)),
            ShownEntry(entry("diagram.svg", size = 18_204u)),
            ShownEntry(entry("README.md", size = 4_096u)),
            ShownEntry(entry("caf�.txt", size = 12u)),
            ShownEntry(entry("growing.log")),
        )

    private val listing = ExplorerState(folder = FOLDER, opens = 1, body = ExplorerBody.Listing(entries))

    private fun explorer(
        name: String,
        state: ExplorerState,
        maybeLost: Boolean = false,
        focused: Boolean = true,
        popup: @Composable () -> Unit = {},
    ) = drawn(name) {
        ExplorerContent(ALIAS, state, place, maybeLost, {}, {}, {}, {}, {}, focused = focused)
        popup()
    }

    private fun viewer(
        name: String,
        body: ImageBody,
        file: ViewerFile = PHOTO,
        focused: Boolean = true,
    ) = drawn(name) { ImageViewerContent(file, ImageViewerState(body), place, false, focused) {} }

    private fun failed(fault: ExplorerFault) = listing.copy(body = ExplorerBody.Failed(fault))

    /** A picture with a clear part, so the checks under a see-through image show. */
    private fun picture(): Bitmap {
        val bitmap = Bitmap.createBitmap(640, 400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        for (band in 0 until 8) {
            paint.color = Color.HSVToColor(floatArrayOf(band * 40f, 0.5f, 0.8f))
            canvas.drawRect(band * 80f, 0f, band * 80f + 80f, 260f, paint)
        }
        paint.color = Color.argb(160, 255, 255, 255)
        canvas.drawCircle(320f, 130f, 90f, paint)
        return bitmap
    }

    @Test
    fun explorerAndViewerInEachLanguage() {
        val image = ShownImage(picture(), 640, 400)
        for (language in AppLanguage.Listed.entries) {
            LanguageDevice.launch()
            LanguageDevice.choose(language)
            LanguageDevice.awaitScreen(language.tag)
            val tag = language.tag
            explorer("explorer-$tag-listing", listing)
            explorer("explorer-$tag-opening", ExplorerState())
            explorer(
                "explorer-$tag-queued",
                ExplorerState(body = ExplorerBody.Opening(queued = true, ahead = AttemptInfo(2, SshOwner { }, "p2"))),
            )
            explorer("explorer-$tag-reading", listing.copy(body = ExplorerBody.Reading))
            explorer("explorer-$tag-empty", listing.copy(body = ExplorerBody.Listing(emptyList())))
            explorer("explorer-$tag-lost", failed(ExplorerFault.Folder(SftpFailure.SessionLost())), maybeLost = true)
            explorer("explorer-$tag-denied", failed(ExplorerFault.Folder(SftpFailure.PermissionDenied())))
            explorer("explorer-$tag-background", failed(ExplorerFault.Background))
            explorer("explorer-$tag-no-network", listing.copy(noNetwork = true))
            explorer("explorer-$tag-unsupported", listing.copy(band = ExplorerBand.Unsupported("README.md")))
            explorer(
                "explorer-$tag-too-large",
                listing.copy(band = ExplorerBand.TooLarge("scan.tiff", 62_914_560u, SizeLimit.IMAGE)),
            )
            val ask = SizeAsk(ViewerFile("$FOLDER/scan.tiff", "scan.tiff", 31_457_280u), 31_457_280u, SizeLimit.IMAGE)
            explorer("explorer-$tag-size-ask", listing) { SizeQuestion(ask) {} }

            viewer("viewer-$tag-receiving", ImageBody.Receiving(1_048_576, 2_457_600u))
            viewer("viewer-$tag-receiving-unknown", ImageBody.Receiving(786_432, null), PHOTO.copy(size = null))
            viewer("viewer-$tag-shown", ImageBody.Shown(image))
            viewer("viewer-$tag-unfocused", ImageBody.Shown(image), focused = false)
            explorer("explorer-$tag-unfocused", listing, focused = false)
            val tooBig = ViewerFailure.DecodeTooLarge(9000, 120, DecodeExcess.Side, DecodeLimit.IMAGE)
            viewer("viewer-$tag-too-big", ImageBody.Failed(ImageFault.File(tooBig)))
            val tooMany = ViewerFailure.DecodeTooLarge(8000, 6000, DecodeExcess.Pixels, DecodeLimit.IMAGE)
            viewer("viewer-$tag-too-many-pixels", ImageBody.Failed(ImageFault.File(tooMany)))
            val undecoded = ViewerFailure.DecodeFailed(FileFormat.Png)
            viewer("viewer-$tag-decode-failed", ImageBody.Failed(ImageFault.File(undecoded)))
            val grew = ViewerFailure.GrewTooLarge(SizeLimit.IMAGE.hard + 1, SizeLimit.IMAGE)
            viewer("viewer-$tag-grew", ImageBody.Failed(ImageFault.File(grew)))
            val lost = ViewerFailure.File(SftpFailure.SessionLost(), SftpSessionState.Lost)
            viewer("viewer-$tag-lost", ImageBody.Failed(ImageFault.File(lost)))
        }
    }

    // Each state of the Git row, by the name of its shot.
    private val gitRows =
        listOf(
            "on" to FolderGit.On,
            "unchecked" to FolderGit.NotChecked,
            "shell" to FolderGit.Off(UnavailableReason.ShellUnknown),
            "none" to FolderGit.Off(UnavailableReason.GitMissing),
            "path-style" to FolderGit.Off(UnavailableReason.PathSchemeUnknown),
            "target" to FolderGit.Off(UnavailableReason.SftpTargetDiffers),
        )

    /** The Git row in each of its states, over a listing and over an empty folder, named with [width]. */
    private fun gitRowShots(width: String) {
        for (language in AppLanguage.Listed.entries) {
            LanguageDevice.launch()
            LanguageDevice.choose(language)
            LanguageDevice.awaitScreen(language.tag)
            val tag = language.tag
            for ((name, git) in gitRows) explorer("explorer-$tag-$width-git-$name", listing.copy(git = git))
            val off = FolderGit.Off(UnavailableReason.PathSchemeUnknown)
            val empty = listing.copy(body = ExplorerBody.Listing(emptyList()), git = off)
            explorer("explorer-$tag-$width-git-empty", empty)
        }
    }

    @Test
    fun theGitRowInEachLanguage() = gitRowShots("phone")

    @Test
    fun theGitRowInEachLanguageAt320Dp() {
        val width = Resources.getSystem().displayMetrics.widthPixels
        shell("wm density ${width * DisplayMetrics.DENSITY_DEFAULT / PHONE_DP}")
        try {
            gitRowShots("320dp")
        } finally {
            shell("wm density reset")
        }
    }

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).close()
        SystemClock.sleep(SHELL_SETTLE_MS)
    }

    private companion object {
        const val PHONE_DP = 320
        const val SHELL_SETTLE_MS = 1_500L
        const val ALIAS = "build-box"
        const val FOLDER = "/home/dev/work"
        val TIME: Instant = Instant.parse("2026-11-30T05:02:17Z")
        val PHOTO = ViewerFile("$FOLDER/photo.png", "photo.png", 2_457_600u)
    }
}
