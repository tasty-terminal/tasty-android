package dev.tasty.android.hub

import android.content.Context
import android.util.Log
import androidx.annotation.WorkerThread
import dev.tasty.android.core.hubTlsReady

/**
 * The certificate check of the Tasty Hub client. Android does the check, and the Rust side needs the
 * app's [Context] to ask for it. A `HubClient` is made only after [init] returned true: without it
 * the first HTTPS request panics in the library.
 */
object HubTls {
    /**
     * The library's name for `System.loadLibrary`, which has to load it before [initNative] is found.
     * The UniFFI bindings open the same file through JNA.
     */
    private const val LIBRARY = "tasty_mobile_core"
    private const val TAG = "HubTls"

    /**
     * Prepares the certificate check for this process, and tells whether it is ready. It can be
     * called again, also after it failed.
     */
    @WorkerThread
    fun init(context: Context): Boolean =
        try {
            System.loadLibrary(LIBRARY)
            initNative(context.applicationContext)
            // Asked through JNA, as every call of the Hub client goes: it must be the same library.
            hubTlsReady().also { if (!it) Log.w(TAG, "the bindings use another copy of the library") }
        } catch (e: LinkageError) {
            failed(e)
        } catch (e: RuntimeException) {
            failed(e)
        }

    private fun failed(cause: Throwable): Boolean {
        Log.w(TAG, "the certificate check is not ready", cause)
        return false
    }

    /** Gives the certificate check the application [context]; throws when it cannot. */
    @JvmStatic
    private external fun initNative(context: Context): Boolean
}
