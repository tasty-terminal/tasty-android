package dev.tasty.android.net.remote

import dev.tasty.android.core.OverviewException
import dev.tasty.android.core.RemoteErrorKind
import dev.tasty.android.core.RemoteWorkspaceOverview
import dev.tasty.android.core.classifyRemoteError
import dev.tasty.android.core.parseWorkspaceOverview

/**
 * Reads the texts a remote Tasty sends. The real one is [NativeOverviewInterpreter], which calls
 * the Rust core; the unit tests run on the host JVM without the app's native library and put in a
 * fake.
 */
interface OverviewInterpreter {
    /** The `result` of a `workspace.overview` answer, or null when it is not of that shape. */
    fun parseOverview(json: String): RemoteWorkspaceOverview?

    /** What a remote error object means to the app. */
    fun classifyError(errorJson: String): RemoteErrorKind
}

/** The Rust core's readers (`parse_workspace_overview`, `classify_remote_error`). */
object NativeOverviewInterpreter : OverviewInterpreter {
    override fun parseOverview(json: String): RemoteWorkspaceOverview? =
        try {
            parseWorkspaceOverview(json)
        } catch (e: OverviewException) {
            null
        }

    override fun classifyError(errorJson: String): RemoteErrorKind = classifyRemoteError(errorJson)
}
