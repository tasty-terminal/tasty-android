package dev.tasty.android.remote.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.os.Message
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The comparison for each attempt: a WebView as it comes, with scripts and Web Storage on and
 * none of the frame's closing. It loads what it is given; for the addresses in [served] it answers
 * itself, everything else goes where it points. It goes past the certificate error of the
 * [Lookout], whose own certificate no one signed. With [windows] a page may open windows, which
 * are counted and not opened. Dialogs are not shown.
 */
class PlainFrame(
    context: Context,
    /** Answers by address: the type and the text. */
    private val served: Map<String, Pair<String, String>> = emptyMap(),
    windows: Boolean = false,
) {
    @SuppressLint("SetJavaScriptEnabled")
    val view: WebView =
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            if (windows) {
                settings.setSupportMultipleWindows(true)
                settings.javaScriptCanOpenWindowsAutomatically = true
            }
            webViewClient = Client()
            webChromeClient = Chrome()
            setDownloadListener { url, _, _, _, _ -> downloads += url }
        }

    /** The addresses the view asked for, in order. */
    val requests = CopyOnWriteArrayList<String>()

    /** The pages that finished loading. */
    val finished = CopyOnWriteArrayList<String>()

    /** The loads that failed, as `address: description`. */
    val errors = CopyOnWriteArrayList<String>()

    /** The downloads the view started. */
    val downloads = CopyOnWriteArrayList<String>()

    /** The windows a page asked the view to open. */
    val windowsOpened = AtomicInteger()

    /** Loads [html] as if it came from [base]. */
    fun load(
        base: String,
        html: String,
    ) = view.loadDataWithBaseURL(base, html, "text/html", "utf-8", null)

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse? {
            val url = request.url.toString()
            requests += url
            val (mime, text) = served[url] ?: return null
            return WebResourceResponse(mime, "utf-8", ByteArrayInputStream(text.toByteArray()))
        }

        override fun onPageFinished(
            view: WebView,
            url: String,
        ) {
            finished += url
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            errors += "${request.url}: ${error.description}"
        }

        // The lookout's certificate is its own; the comparison talks to it anyway.
        override fun onReceivedSslError(
            view: WebView,
            handler: SslErrorHandler,
            error: SslError,
        ) {
            handler.proceed()
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            windowsOpened.incrementAndGet()
            return false
        }

        override fun onJsAlert(
            view: WebView,
            url: String,
            message: String,
            result: JsResult,
        ): Boolean = cancel(result)

        override fun onJsConfirm(
            view: WebView,
            url: String,
            message: String,
            result: JsResult,
        ): Boolean = cancel(result)

        override fun onJsPrompt(
            view: WebView,
            url: String,
            message: String,
            defaultValue: String,
            result: JsPromptResult,
        ): Boolean = cancel(result)

        private fun cancel(result: JsResult): Boolean {
            result.cancel()
            return true
        }
    }
}
