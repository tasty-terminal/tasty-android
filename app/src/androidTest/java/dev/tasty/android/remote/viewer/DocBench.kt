package dev.tasty.android.remote.viewer

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** A value with the time it came, in milliseconds since the bench started. */
data class Stamped<T>(
    val at: Long,
    val thread: String,
    val value: T,
)

/**
 * A [DocFrame] in an activity, with everything it tells recorded: the requests it answered or
 * refused, the resources it asked the app for, the links it handed over and the other events.
 * Resources are answered by [reply], small valid files by default.
 */
class DocBench : AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val scenario: ActivityScenario<ComponentActivity> = ActivityScenario.launch(ComponentActivity::class.java)
    private val started = SystemClock.elapsedRealtime()
    private lateinit var root: FrameLayout

    lateinit var frame: DocFrame
        private set

    val events = CopyOnWriteArrayList<Stamped<DocEvent>>()
    val resources = CopyOnWriteArrayList<Stamped<DocResource>>()
    val links = CopyOnWriteArrayList<String>()

    /** How the app answers a resource; called on a WebView thread. */
    @Volatile var reply: (DocResource) -> DocReply = ::smallFile

    private fun now(): Long = SystemClock.elapsedRealtime() - started

    private fun <T> stamp(value: T) = Stamped(now(), Thread.currentThread().name, value)

    private val listener =
        object : DocListener {
            override fun resource(resource: DocResource): DocReply {
                resources += stamp(resource)
                return reply(resource)
            }

            override fun linkTapped(url: String) {
                links += url
            }

            override fun observed(event: DocEvent) {
                events += stamp(event)
            }
        }

    init {
        onMain { activity ->
            root = FrameLayout(activity)
            activity.setContentView(root)
            frame = DocFrame(activity, listener, testFiles(activity))
            root.addView(frame.view, FILL)
        }
    }

    /** Shows [page] and gives its generation. */
    fun show(page: DocPage): Long = onMain { frame.show(page) }

    /**
     * Shows [page] and waits until the resource named [last] of it was asked for, which a page
     * puts at its end: the parser and the scripts before it have run.
     */
    fun showAndWait(
        page: DocPage,
        last: String = DONE,
    ): Long {
        val generation = show(page)
        check(waitFor { resources.any { it.value.generation == generation && it.value.path.endsWith("/$last") } }) {
            "the page did not ask for $last"
        }
        return generation
    }

    /** The requests of [generation] the frame saw. */
    fun requests(generation: Long): List<DocEvent.Request> =
        events.mapNotNull { (it.value as? DocEvent.Request)?.takeIf { request -> request.generation == generation } }

    /** The events of type [T]. */
    inline fun <reified T : DocEvent> seen(): List<T> = events.mapNotNull { it.value as? T }

    /** The resources of [generation] whose path ends with [name]. */
    fun asked(
        generation: Long,
        name: String,
    ): Int = resources.count { it.value.generation == generation && it.value.path.endsWith("/$name") }

    /** The address the view shows. */
    fun shownUrl(): String? = onMain { frame.view.url }

    /** The entries of the view's history, the shown one included. */
    fun historySize(): Int = onMain { frame.view.copyBackForwardList().size }

    /** Runs [script] in the page (a diagram page, where scripts run) and gives its JSON result. */
    fun eval(script: String): String = evalIn(frame.view, script)

    /** Taps the middle of the view as a finger would. */
    fun tap() = tapOn(frame.view)

    /** Puts [view] in place of what the activity shows (the frame is kept alive but out). */
    fun swapIn(view: View) =
        onMain { _ ->
            root.removeAllViews()
            root.addView(view, FILL)
        }

    /** Runs [block] on the main thread with the activity and gives its result. */
    fun <T> onMain(block: (Activity) -> T): T {
        val result = AtomicReference<Result<T>>()
        scenario.onActivity { activity -> result.set(runCatching { block(activity) }) }
        return result.get().getOrThrow()
    }

    /** Taps the middle of [view] with injected touch events. */
    fun tapOn(view: View) {
        val place = IntArray(2)
        val size = IntArray(2)
        onMain {
            view.getLocationOnScreen(place)
            size[0] = view.width
            size[1] = view.height
        }
        val x = place[0] + size[0] / 2f
        val y = place[1] + size[1] / 2f
        val down = SystemClock.uptimeMillis()
        instrumentation.sendPointerSync(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0))
        instrumentation.sendPointerSync(MotionEvent.obtain(down, down + TAP_MS, MotionEvent.ACTION_UP, x, y, 0))
    }

    /** Runs [script] in [view] and gives its JSON result. */
    fun evalIn(
        view: WebView,
        script: String,
    ): String {
        val latch = CountDownLatch(1)
        val result = AtomicReference<String>()
        onMain {
            view.evaluateJavascript(script) { json ->
                result.set(json)
                latch.countDown()
            }
        }
        check(latch.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the script gave no result" }
        return result.get()
    }

    override fun close() {
        try {
            val closed = CountDownLatch(1)
            onMain { frame.close { closed.countDown() } }
            check(closed.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the frame did not close" }
        } finally {
            scenario.close()
        }
    }

    /** One line in the log of the measurements, tag [TAG]. */
    fun say(
        label: String,
        vararg fields: Pair<String, Any?>,
    ) {
        val parts = listOf("api=${Build.VERSION.SDK_INT}", label) + fields.map { "${it.first}=${it.second}" }
        Log.i(TAG, parts.joinToString(" "))
    }

    companion object {
        const val TAG = "DocBench"

        /** The name of the last resource of every attempt page. */
        const val DONE = "done.png"

        const val WAIT_MS = 20_000L
        const val POLL_MS = 50L

        /** How long a page gets after its last resource for anything late to come. */
        const val SETTLE_MS = 2_000L
        private const val TAP_MS = 50L

        private val FILL =
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )

        /** Whether [condition] holds within [ms], polling. */
        fun waitFor(
            ms: Long = WAIT_MS,
            condition: () -> Boolean,
        ): Boolean {
            val end = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < end) {
                if (condition()) return true
                Thread.sleep(POLL_MS)
            }
            return condition()
        }

        fun settle(ms: Long = SETTLE_MS) = Thread.sleep(ms)

        /** The text of the test asset [name] (in `doc-bench/`). */
        fun asset(name: String): String =
            InstrumentationRegistry
                .getInstrumentation()
                .context.assets
                .open("doc-bench/$name")
                .use { it.readBytes().toString(Charsets.UTF_8) }

        /** A one pixel PNG. */
        val PNG: ByteArray by lazy { png(1, 1) }

        /** A PNG of [width] by [height] pixels. */
        fun png(
            width: Int,
            height: Int,
        ): ByteArray {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            return out.toByteArray()
        }

        /** The name the test font is answered at among the app's files (`/a/`). */
        const val TEST_FONT = "bench-font.ttf"

        /**
         * A monospaced font of the device's own: the test font, read where the system keeps it, so
         * that no font file is part of the tests.
         */
        fun systemMonospace(): File {
            val fonts = File("/system/fonts")
            val known =
                listOf(
                    "DroidSansMono.ttf",
                    "CutiveMono.ttf",
                ).map { fonts.resolve(it) }.firstOrNull { it.isFile }
            return known
                ?: fonts.listFiles { file -> file.name.contains("Mono") && file.name.endsWith(".ttf") }?.firstOrNull()
                ?: error("the device has no monospaced font in ${fonts.path}")
        }

        /** Bytes that stand for a font: the request is what is looked at, not the glyphs. */
        val FONT: ByteArray = ByteArray(64) { it.toByte() }

        /** A small valid file of the resource's type, empty for a style. */
        fun smallFile(resource: DocResource): DocReply =
            DocReply.Body(
                ByteArrayInputStream(
                    when (resource.type.kind) {
                        ResourceKind.Image -> {
                            if (resource.type.mime == "image/svg+xml") SVG.toByteArray() else PNG
                        }

                        ResourceKind.Style -> {
                            ByteArray(0)
                        }

                        ResourceKind.Font -> {
                            FONT
                        }

                        ResourceKind.Script -> {
                            ByteArray(0)
                        }
                    },
                ),
            )

        private const val SVG = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"1\" height=\"1\"/>"

        /**
         * The test's own files at the app's file path first (`doc-bench/`, and [TEST_FONT]), then
         * the app's.
         */
        private fun testFiles(activity: Activity): BundledFiles {
            val app = BundledFiles.of(activity.assets)
            val tests = InstrumentationRegistry.getInstrumentation().context.assets
            return BundledFiles { name ->
                if (name == TEST_FONT) {
                    systemMonospace().inputStream()
                } else {
                    try {
                        tests.open("doc-bench/$name")
                    } catch (_: IOException) {
                        app.open(name)
                    }
                }
            }
        }
    }
}
