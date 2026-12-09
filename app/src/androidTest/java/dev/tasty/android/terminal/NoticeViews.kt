package dev.tasty.android.terminal

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.system.Os
import android.util.TypedValue
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import kotlin.math.ceil

/**
 * A text a view drew: where it starts, its baseline [y], how wide its paint measures it, the top
 * of the row it sits in by its paint's font (the baseline less the font's ascent), and the height
 * of a terminal row in that font.
 */
internal data class DrawnText(
    val text: String,
    val left: Float,
    val y: Float,
    val width: Float,
    val rowTop: Float,
    val rowHeight: Float,
)

private fun drawn(
    text: String,
    x: Float,
    y: Float,
    paint: Paint,
) = paint.fontMetrics.let { font ->
    DrawnText(text, x, y, paint.measureText(text), y + font.ascent, ceil(font.descent - font.ascent))
}

/** A canvas over a bitmap that keeps every text drawn on it, in order. */
internal class RecordingCanvas(
    bitmap: Bitmap,
) : Canvas(bitmap) {
    val texts = mutableListOf<DrawnText>()

    override fun drawText(
        text: String,
        x: Float,
        y: Float,
        paint: Paint,
    ) {
        texts += drawn(text, x, y, paint)
        super.drawText(text, x, y, paint)
    }

    override fun drawText(
        text: String,
        start: Int,
        end: Int,
        x: Float,
        y: Float,
        paint: Paint,
    ) {
        val part = text.substring(start, end)
        texts += drawn(part, x, y, paint)
        super.drawText(text, start, end, x, y, paint)
    }
}

/** Terminal views on their own, out of any window, in a chosen language and size. */
internal object NoticeViews {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target: Context = instrumentation.targetContext
    private const val WAIT_MS = 10_000L
    private const val STEP_MS = 50L
    private var nextSurface = 1_000_000L

    /** The app's languages, as resource tags. */
    val languages = listOf("en", "ja", "ko", "zh-Hans")

    /** Narrow and wide: half of a 320 dp phone, and the device's whole width in pixels. */
    fun widths(): List<Int> = listOf(px(HALF_OF_320_DP), target.resources.displayMetrics.widthPixels)

    fun px(dp: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, target.resources.displayMetrics).toInt()

    /** The app's context with its resources in [tag]. */
    fun inLanguage(tag: String): Context {
        val config = Configuration(target.resources.configuration)
        config.setLocale(Locale.forLanguageTag(tag))
        return target.createConfigurationContext(config)
    }

    /** A view of [width] by [height] pixels over a new session; laying it out starts the shell. */
    fun open(
        context: Context,
        width: Int,
        height: Int = px(VIEW_HEIGHT_DP),
    ): Pair<TerminalView, SurfaceSession> {
        lateinit var opened: Pair<TerminalView, SurfaceSession>
        instrumentation.runOnMainSync {
            val session = SurfaceSession(context, nextSurface++) {}
            val view = TerminalView(context, session)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, width, height)
            opened = view to session
        }
        return opened
    }

    /** Draws [view] once and returns what it drew. */
    fun draw(view: TerminalView): RecordingCanvas {
        lateinit var canvas: RecordingCanvas
        instrumentation.runOnMainSync {
            canvas = RecordingCanvas(Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888))
            view.draw(canvas)
        }
        return canvas
    }

    /** Ends the shell with `exit` and draws until the view has seen it end. */
    fun exit(
        view: TerminalView,
        session: SurfaceSession,
    ) {
        val end = SystemClock.uptimeMillis() + WAIT_MS
        while (session.session == null) {
            check(SystemClock.uptimeMillis() < end) { "the shell did not start: ${session.status}" }
            SystemClock.sleep(STEP_MS)
        }
        checkNotNull(session.session).write("exit\n".toByteArray())
        while (!session.status.exited) {
            check(SystemClock.uptimeMillis() < end) { "the shell did not exit" }
            draw(view)
            SystemClock.sleep(STEP_MS)
        }
    }

    /**
     * Puts [status] in as the session's own. The reason of a start failure is the system's text,
     * so a reason of a chosen length is put in this way.
     */
    fun putStatus(
        session: SurfaceSession,
        status: TerminalStatus,
    ) {
        instrumentation.runOnMainSync {
            SurfaceSession::class.java
                .getDeclaredMethod("updateStatus", TerminalStatus::class.java)
                .apply { isAccessible = true }
                .invoke(session, status)
        }
    }

    /** Runs [block] while the shell cannot start: its home, the app's files folder, cannot be entered. */
    fun withoutShell(block: () -> Unit) {
        val home = target.filesDir.path
        val mode = Os.stat(home).st_mode and MODE_BITS
        Os.chmod(home, 0)
        try {
            block()
        } finally {
            Os.chmod(home, mode)
        }
    }

    fun close(session: SurfaceSession) {
        instrumentation.runOnMainSync { session.close() }
    }

    /** [text] without its white space, so lines can be compared with the words they came from. */
    fun bare(text: String): String = text.filterNot(Char::isWhitespace)

    // The permission bits of a file mode (octal 7777).
    private const val MODE_BITS = 0xFFF
    private const val HALF_OF_320_DP = 160f
    private const val VIEW_HEIGHT_DP = 200f
}
