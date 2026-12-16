package dev.tasty.android.remote.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** A relative resource the page asked for, inside the document's folder and of a type answered. */
data class DocResource(
    val generation: Long,
    /** The SFTP path of the document the page is. */
    val documentPath: String,
    /** The SFTP path of the resource. */
    val path: String,
    val type: ResourceType,
    /**
     * The address the page gives for the resource as the document wrote it, when it is one of
     * [DocPage.imageAddresses]: what a failed image box shows. Null when the page did not list it.
     */
    val address: String? = null,
)

/** The app's answer to a [DocResource]. */
sealed interface DocReply {
    /**
     * The resource's bytes; the frame closes the stream. An exception the stream throws while it is
     * read ends the answer as a failed read. They are of [ResourceType.mime], or of [mime] for an
     * image answered in place of the image asked for (a placeholder, an image of another type):
     * the frame takes it only for an image and only when it is an image type.
     */
    class Body(
        val stream: InputStream,
        val mime: String? = null,
    ) : DocReply

    /** Nothing to give: the frame answers with an empty failure. */
    data object Failed : DocReply
}

/** What the frame saw and did, for the screen to show and for tests to observe. */
sealed interface DocEvent {
    /** A request the frame answered or refused. */
    data class Request(
        val generation: Long,
        val method: String,
        val url: String,
        val mainFrame: Boolean,
        /** The request's headers as the WebView gave them. */
        val headers: Map<String, String>,
        val route: DocRoute,
    ) : DocEvent

    /** A navigation the frame did not follow. [gesture] tells one the user started (a tap). */
    data class NavigationRefused(
        val url: String,
        val mainFrame: Boolean,
        val gesture: Boolean,
        val redirect: Boolean,
    ) : DocEvent

    data class DownloadRefused(
        val url: String,
    ) : DocEvent

    /** A page's request for device resources (camera, microphone, …), denied. */
    data class PermissionRefused(
        val resources: List<String>,
    ) : DocEvent

    data class GeolocationRefused(
        val origin: String,
    ) : DocEvent

    /** A new window, not opened. */
    data object WindowRefused : DocEvent

    /** An alert, confirm, prompt or leave question, not shown. */
    data object DialogRefused : DocEvent

    data object FileChooserRefused : DocEvent

    /** A request of a service worker, which the frame never lets run. */
    data class ServiceWorkerRefused(
        val url: String,
    ) : DocEvent

    data class PageStarted(
        val url: String,
    ) : DocEvent

    data class PageFinished(
        val url: String,
    ) : DocEvent

    /** The page's renderer ended; the frame is dead and the screen drops its view. */
    data class RendererGone(
        val crashed: Boolean,
    ) : DocEvent
}

/** What the screen does for the frame. */
interface DocListener {
    /**
     * The bytes of [resource]. Called on a WebView thread, never the main one, and may block
     * while the remote is read; several can run at the same time. An exception it throws (an
     * [IOException], an error of the shared code, any other) fails this request only: the frame
     * answers it with an empty failure and the page goes on. For a TIFF ([ResourceType.toPng]) it
     * answers the image decoded and written again as PNG.
     */
    @WorkerThread
    fun resource(resource: DocResource): DocReply

    /**
     * The user tapped a link to [url] in the page; the frame did not follow it. A form the user
     * sends with GET can come here too, its fields in [url]'s query: without scripts the frame
     * cannot tell it from a link, so a page given to the frame has no form.
     */
    @MainThread
    fun linkTapped(url: String)

    /** Something the frame saw or refused. Called on any thread. */
    fun observed(event: DocEvent) {}
}

/** The app's own files the frame answers at [DocAddress.BUNDLED]: its style, fonts and scripts. */
fun interface BundledFiles {
    /** The file [name], or null when there is none. */
    fun open(name: String): InputStream?

    companion object {
        /** The folder of the app's assets that holds them. */
        const val ASSET_FOLDER = "viewer"

        /** The files of [assets] in [ASSET_FOLDER]. */
        fun of(assets: AssetManager): BundledFiles =
            BundledFiles { name ->
                try {
                    assets.open("$ASSET_FOLDER/$name")
                } catch (_: IOException) {
                    null
                }
            }
    }
}

/**
 * A WebView that shows one remote document at a time and lets nothing of it out. It loads only
 * from its own virtual origin, answered by the app: the page from [show], the app's own files, the
 * files the app made for the page ([DocPage.files]), and the page's relative images, styles and
 * fonts in its folder (no styles for a Markdown page), read through [DocListener.resource].
 * Everything else is answered with an empty failure. It follows no navigation and keeps no history
 * to go back to; a tapped link goes to [DocListener.linkTapped]. It opens no window, starts no
 * download, grants no permission, keeps no cookie or cache, and lets no service worker run. Each
 * page gets an origin no other page gets (see [DocAddress]), and what [WebStorage] deletes of what
 * a page kept there (IndexedDB) is deleted when the next page starts and when the frame closes.
 * Only a diagram page runs scripts, and only the app's (see [DocPolicy]); what one put in Cache
 * Storage, which WebStorage does not delete, the app's script deletes in the page before the next
 * page loads and before the frame closes.
 *
 * Make it, use it and close it on the main thread.
 */
class DocFrame(
    private val context: Context,
    private val listener: DocListener,
    private val bundled: BundledFiles = BundledFiles.of(context.assets),
) {
    val view: WebView = WebView(context)

    private class Shown(
        val address: DocAddress,
        val page: DocPage,
        val body: ByteArray,
        val headers: Map<String, String>,
    ) {
        val served = AtomicBoolean(false)

        /** The SFTP path of each image address of the page that names a resource, to that address; the first one wins. */
        val images: Map<String, String> =
            buildMap {
                for (given in page.imageAddresses) {
                    val path = address.resourcePathOf(given, page.kind) ?: continue
                    if (path !in this) put(path, given)
                }
            }
    }

    @Volatile private var shown: Shown? = null

    /** The fragment the page shown last went to. */
    private var fragment: String? = null

    private var generation = 0L
    private var closed = false

    /** The kind of the page the view was last told to load, while its caches may hold something. */
    private var loaded: DocKind? = null

    /** The origins of the pages shown whose storage is not deleted yet. */
    private val origins = mutableSetOf<String>()

    init {
        // What frames of an earlier run kept, if it ended before they closed.
        if (swept.compareAndSet(false, true)) WebStorage.getInstance().deleteAllData()
        ServiceWorkers.install()
        ServiceWorkers.frames += this
        closeSettings(view.settings)
        CookieManager.getInstance().setAcceptCookie(false)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
        view.webViewClient = Client()
        view.webChromeClient = Chrome()
        view.setDownloadListener { url, _, _, _, _ -> listener.observed(DocEvent.DownloadRefused(url)) }
        view.isSaveEnabled = false
        view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    }

    /** Whether the frame's surface is in focus: the ground a Markdown page shows through it says so. */
    var focused: Boolean = true
        @MainThread
        set(value) {
            if (field == value) return
            field = value
            if (!closed) ground()
        }

    /** The ground under the page: the surface's bed for a Markdown page, white for one that sets its own. */
    @MainThread
    private fun ground() {
        val fitted = view.settings.useWideViewPort
        val bed = if (focused) MARKDOWN_BED else MARKDOWN_BED_UNFOCUSED
        view.setBackgroundColor(if (fitted) Color.WHITE else bed)
    }

    /** The generation of the page shown last, 0 before the first. */
    val currentGeneration: Long get() = generation

    /**
     * Shows [page] in place of the one shown, at an origin of its own. Returns its generation,
     * which comes back in [DocResource.generation]: counted for all frames of the process, so no
     * two pages get the same one.
     */
    @MainThread
    @SuppressLint("SetJavaScriptEnabled")
    fun show(page: DocPage): Long {
        check(!closed) { "the frame is closed" }
        generation = generations.incrementAndGet()
        val address = DocAddress.of(generation, page.path)
        shown =
            Shown(address, page, page.text.toByteArray(Charsets.UTF_8), DocPolicy.headers(page.kind, page.scriptNonce))
        fragment = null
        origins += address.origin
        view.stopLoading()
        val next = shown
        afterCaches {
            // A later show or the close took over.
            if (!closed && shown === next) {
                // A diagram page runs the app's scripts; its policy lets only those with its nonce run.
                view.settings.javaScriptEnabled = page.kind == DocKind.Diagram
                look(page.kind)
                loaded = page.kind
                view.loadUrl(address.documentUrl)
            }
        }
        return generation
    }

    /**
     * Moves the page shown to the element whose id is [id] (a heading's in a Markdown page), or to
     * its top when [id] is null. A move to an id is a move inside the page: the frame asks for
     * nothing, and the history keeps no entry of it. Nothing happens for an id the page lacks.
     */
    @MainThread
    fun goTo(id: String?) {
        val current = shown ?: return
        if (id == null) {
            view.scrollTo(0, 0)
        } else {
            // The same address again would load the page again: a second move to a place writes it another way.
            val next = DocAddress.encode(id).takeIf { it != fragment } ?: DocAddress.encodeWhole(id)
            fragment = next
            view.loadUrl(current.address.documentUrl + "#" + next)
        }
    }

    /** The number of the link of the page shown at [url], or null when it is none (see [DocAddress.linkOf]). */
    fun linkOf(url: String): Int? = shown?.address?.linkOf(url)

    /**
     * Sets the view for a page of [kind]. A Markdown page (and a diagram page) has no pinch zoom,
     * and its text follows the system font size; its ground is the document's. An HTML or SVG page
     * wider than the screen opens fitted to the width and zooms with two fingers, with no zoom
     * buttons; its text is as the page sets it, on the WebView's white. The WebView never darkens a
     * page.
     */
    @MainThread
    private fun look(kind: DocKind) {
        val settings = view.settings
        val fitted =
            when (kind) {
                DocKind.Markdown, DocKind.Diagram -> false
                DocKind.Html, DocKind.Svg -> true
            }
        settings.setSupportZoom(fitted)
        settings.builtInZoomControls = fitted
        settings.displayZoomControls = false
        settings.useWideViewPort = fitted
        settings.loadWithOverviewMode = fitted
        val fontScale = context.resources.configuration.fontScale
        settings.textZoom = if (fitted) FULL_TEXT_ZOOM else Math.round(fontScale * FULL_TEXT_ZOOM)
        ground()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            settings.isAlgorithmicDarkeningAllowed = false
        } else {
            @Suppress("DEPRECATION")
            settings.forceDark = WebSettings.FORCE_DARK_OFF
        }
    }

    /**
     * Stops the page, lets the view go and deletes what its pages kept; then runs [done]. When the
     * page shown is a diagram page, its caches are deleted first, which takes a moment: the view
     * goes once that ended.
     */
    @MainThread
    fun close(done: () -> Unit = {}) {
        if (closed) {
            done()
            return
        }
        closed = true
        shown = null
        ServiceWorkers.frames -= this
        view.stopLoading()
        afterCaches {
            view.destroy()
            deleteStorage(keep = null)
            done()
        }
    }

    /**
     * Runs [then] once what the page in the view put in Cache Storage is deleted, right away when
     * the page could put nothing there: only a diagram page runs scripts. The page's own origin is
     * the only one a script reaches, and WebStorage does not delete Cache Storage, so the app's
     * script in the page deletes every cache of it. When that does not end in [CACHES_WAIT_MS] (the
     * renderer is gone, a script failed), [then] runs anyway.
     */
    @MainThread
    private fun afterCaches(then: () -> Unit) {
        if (loaded != DocKind.Diagram) {
            then()
            return
        }
        loaded = null
        val once = AtomicBoolean(false)
        val main = Handler(Looper.getMainLooper())
        val finish = Runnable { if (once.compareAndSet(false, true)) then() }
        main.postDelayed(finish, CACHES_WAIT_MS)
        view.evaluateJavascript(DELETE_CACHES) { started ->
            if (started == "1") pollCaches(main, finish, once) else finish.run()
        }
    }

    /** Asks the page whether its caches are deleted, until they are or [finish] ran. */
    @MainThread
    private fun pollCaches(
        main: Handler,
        finish: Runnable,
        once: AtomicBoolean,
    ) {
        if (once.get()) return
        view.evaluateJavascript(CACHES_DELETED) { state ->
            if (state == "1" || state == "2") {
                finish.run()
            } else {
                main.postDelayed({ pollCaches(main, finish, once) }, CACHES_POLL_MS)
            }
        }
    }

    /** Deletes the storage of the origins of the pages shown, but [keep]'s. */
    @MainThread
    private fun deleteStorage(keep: String?) {
        val storage = WebStorage.getInstance()
        val gone = origins.filter { it != keep }
        for (origin in gone) storage.deleteOrigin(origin)
        origins -= gone.toSet()
    }

    private fun answer(request: WebResourceRequest): WebResourceResponse {
        val method = request.method ?: "GET"
        val url = request.url.toString()
        val current = shown
        if (current == null) {
            val route = DocRoute.Refused(Refusal.OtherOrigin)
            listener.observed(
                DocEvent.Request(-1, method, url, request.isForMainFrame, request.requestHeaders.orEmpty(), route),
            )
            return refusal(DocPolicy.closedHeaders())
        }
        val route = current.address.route(method, url, request.isForMainFrame, current.page.kind)
        val shownGeneration = current.address.generation
        listener.observed(
            DocEvent.Request(
                shownGeneration,
                method,
                url,
                request.isForMainFrame,
                request.requestHeaders.orEmpty(),
                route,
            ),
        )
        return when (route) {
            DocRoute.Document -> {
                if (current.served.compareAndSet(false, true)) {
                    response(current.page.kind.mime, current.headers, ByteArrayInputStream(current.body))
                } else {
                    refusal(current.headers)
                }
            }

            is DocRoute.Bundled -> {
                val stream =
                    try {
                        bundled.open(route.name)
                    } catch (_: Exception) {
                        null
                    }
                stream?.let { response(route.type.mime, current.headers, Guarded(it)) } ?: refusal(current.headers)
            }

            is DocRoute.Made -> {
                val bytes = current.page.files[route.name]
                if (bytes != null) {
                    response(route.type.mime, current.headers, ByteArrayInputStream(bytes))
                } else {
                    refusal(current.headers)
                }
            }

            is DocRoute.Resource -> {
                val resource =
                    DocResource(
                        current.address.generation,
                        current.address.documentPath,
                        route.path,
                        route.type,
                        current.images[route.path],
                    )
                val reply =
                    try {
                        listener.resource(resource)
                    } catch (_: Exception) {
                        // Any failure of the app's reading, checked or not, fails this request only.
                        DocReply.Failed
                    }
                when (reply) {
                    is DocReply.Body -> {
                        response(DocPolicy.answeredType(route.type, reply.mime), current.headers, Guarded(reply.stream))
                    }

                    DocReply.Failed -> {
                        refusal(current.headers)
                    }
                }
            }

            is DocRoute.Refused -> {
                refusal(current.headers)
            }
        }
    }

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse = answer(request)

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            val url = request.url.toString()
            val tapped = request.isForMainFrame && request.hasGesture() && !request.isRedirect
            listener.observed(
                DocEvent.NavigationRefused(url, request.isForMainFrame, request.hasGesture(), request.isRedirect),
            )
            if (tapped) listener.linkTapped(url)
            return true
        }

        override fun onPageStarted(
            view: WebView,
            url: String,
            favicon: Bitmap?,
        ) {
            // The page before is gone: what it kept at its origin goes too.
            val current = shown?.address?.origin
            if (current != null && url == shown?.address?.documentUrl) deleteStorage(keep = current)
            listener.observed(DocEvent.PageStarted(url))
        }

        override fun onPageFinished(
            view: WebView,
            url: String,
        ) {
            // The pages shown before are not in the history to go back to.
            if (url == shown?.address?.documentUrl) view.clearHistory()
            listener.observed(DocEvent.PageFinished(url))
        }

        override fun doUpdateVisitedHistory(
            view: WebView,
            url: String,
            isReload: Boolean,
        ) {
            // A move inside the page (a fragment, a state an app script pushed) is not kept either.
            if (shown != null) view.clearHistory()
        }

        override fun onReceivedHttpAuthRequest(
            view: WebView,
            handler: HttpAuthHandler,
            host: String,
            realm: String,
        ) {
            handler.cancel()
        }

        override fun onReceivedSslError(
            view: WebView,
            handler: SslErrorHandler,
            error: SslError,
        ) {
            handler.cancel()
        }

        override fun onReceivedClientCertRequest(
            view: WebView,
            request: ClientCertRequest,
        ) {
            request.cancel()
        }

        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail,
        ): Boolean {
            shown = null
            listener.observed(DocEvent.RendererGone(detail.didCrash()))
            return true
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest) {
            listener.observed(DocEvent.PermissionRefused(request.resources.toList()))
            request.deny()
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String,
            callback: GeolocationPermissions.Callback,
        ) {
            listener.observed(DocEvent.GeolocationRefused(origin))
            callback.invoke(origin, false, false)
        }

        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            listener.observed(DocEvent.WindowRefused)
            return false
        }

        override fun onJsAlert(
            view: WebView,
            url: String,
            message: String,
            result: JsResult,
        ): Boolean = refuseDialog(result)

        override fun onJsConfirm(
            view: WebView,
            url: String,
            message: String,
            result: JsResult,
        ): Boolean = refuseDialog(result)

        override fun onJsPrompt(
            view: WebView,
            url: String,
            message: String,
            defaultValue: String,
            result: JsPromptResult,
        ): Boolean = refuseDialog(result)

        override fun onJsBeforeUnload(
            view: WebView,
            url: String,
            message: String,
            result: JsResult,
        ): Boolean = refuseDialog(result)

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean {
            listener.observed(DocEvent.FileChooserRefused)
            filePathCallback.onReceiveValue(null)
            return true
        }

        // The page's console holds remote text, which is not logged.
        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true

        private fun refuseDialog(result: JsResult): Boolean {
            listener.observed(DocEvent.DialogRefused)
            result.cancel()
            return true
        }
    }

    /**
     * The service worker side, which belongs to the whole process: every request of a service
     * worker is refused, and the frames alive are told. Set again by each new frame.
     */
    private object ServiceWorkers {
        val frames = CopyOnWriteArraySet<DocFrame>()

        @MainThread
        fun install() {
            val controller = ServiceWorkerController.getInstance()
            with(controller.serviceWorkerWebSettings) {
                allowContentAccess = false
                allowFileAccess = false
                blockNetworkLoads = true
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            controller.setServiceWorkerClient(
                object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse {
                        val event = DocEvent.ServiceWorkerRefused(request.url.toString())
                        for (frame in frames) frame.listener.observed(event)
                        return refusal(DocPolicy.closedHeaders())
                    }
                },
            )
        }
    }

    /**
     * A body stream whose failures, of any kind, end the answer as a failed read: the WebView
     * takes an [IOException] as that, while another exception thrown on its thread would end
     * the process.
     */
    private class Guarded(
        private val stream: InputStream,
    ) : InputStream() {
        private inline fun <T> guard(block: () -> T): T =
            try {
                block()
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("the resource could not be read", e)
            }

        override fun read(): Int = guard { stream.read() }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int = guard { stream.read(b, off, len) }

        override fun skip(n: Long): Long = guard { stream.skip(n) }

        override fun available(): Int = guard { stream.available() }

        override fun close() = guard { stream.close() }
    }

    companion object {
        private const val FORBIDDEN = 403

        /** How long the deleting of a diagram page's caches may take before the frame goes on. */
        private const val CACHES_WAIT_MS = 3_000L
        private const val CACHES_POLL_MS = 50L

        /**
         * Starts deleting every cache of the page's origin: `1` when it started, `0` when the page
         * has no Cache Storage. [CACHES_DELETED] then reads `1` once all are deleted, `2` when one
         * could not be.
         */
        private const val DELETE_CACHES =
            "(function(){if(!self.caches)return 0;self.tastyCachesDeleted=0;" +
                "caches.keys().then(function(k){return Promise.all(k.map(function(n){return caches.delete(n)}))})" +
                ".then(function(){self.tastyCachesDeleted=1},function(){self.tastyCachesDeleted=2});return 1})()"
        private const val CACHES_DELETED = "self.tastyCachesDeleted"

        /** The text zoom of text at the size the page sets. */
        private const val FULL_TEXT_ZOOM = 100

        /** The ground of a Markdown page (`md-doc-bg`), drawn before the page's own. */
        private const val MARKDOWN_BED = 0xFF000000.toInt()

        /** `surface-markdown-unfocused-bg`, the ground of a Markdown page without focus. */
        private const val MARKDOWN_BED_UNFOCUSED = 0xFF1E1E2E.toInt()

        /** The generations of all frames of the process. */
        private val generations = AtomicLong()

        /**
         * Whether the first frame of the process deleted the storage of all origins, which only
         * the frames' pages have: the app has no other WebView.
         */
        private val swept = AtomicBoolean(false)

        /** Sets [settings] to the closed state the frame starts from. */
        private fun closeSettings(settings: WebSettings) {
            with(settings) {
                javaScriptEnabled = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                blockNetworkLoads = true
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                setGeolocationEnabled(false)
                cacheMode = WebSettings.LOAD_NO_CACHE
                mediaPlaybackRequiresUserGesture = true
                safeBrowsingEnabled = false
            }
        }

        private val DocKind.mime: String
            get() =
                when (this) {
                    DocKind.Markdown, DocKind.Diagram, DocKind.Html -> "text/html"
                    DocKind.Svg -> "image/svg+xml"
                }

        private fun response(
            mime: String,
            headers: Map<String, String>,
            body: InputStream,
        ): WebResourceResponse {
            val encoding = if (mime.startsWith("text/") || mime == "image/svg+xml") "utf-8" else null
            return WebResourceResponse(mime, encoding, OK, "OK", headers, body)
        }

        /** The empty failure every refused request gets; never null, which would let the request out. */
        fun refusal(headers: Map<String, String>): WebResourceResponse =
            WebResourceResponse(
                "text/plain",
                "utf-8",
                FORBIDDEN,
                "Forbidden",
                headers,
                ByteArrayInputStream(ByteArray(0)),
            )

        private const val OK = 200
    }
}
