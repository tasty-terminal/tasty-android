package dev.tasty.android.settings.transfer

import android.net.Uri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import uniffi.tasty_account.SaveInfo
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.CoroutineContext

/** Files by their name: what a picker of the system gives, without one. */
internal class FakeFiles : TransferFiles {
    val contents = mutableMapOf<String, ByteArray>()

    /** Why a file cannot be read or written, by its name. */
    val refuses = mutableMapOf<String, Exception>()

    /** Runs when a file is opened, before its bytes are read. */
    var opened: () -> Unit = {}

    fun uri(name: String): Uri = Uri.parse("content://files/$name")

    override fun name(uri: Uri): String? = uri.lastPathSegment

    override fun open(uri: Uri): InputStream {
        opened()
        refuses[name(uri)]?.let { throw it }
        return contents[name(uri)]?.inputStream() ?: throw IOException("no such file")
    }

    override fun write(
        uri: Uri,
        bytes: ByteArray,
    ) {
        refuses[name(uri)]?.let { throw it }
        contents[checkNotNull(name(uri))] = bytes
    }
}

/** Work that waits until the test lets it [run]. */
internal class Steps : CoroutineDispatcher() {
    private val waiting = ArrayDeque<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = synchronized(waiting) { waiting.addLast(block) }

    fun run() {
        while (true) (synchronized(waiting) { waiting.removeFirstOrNull() } ?: return).run()
    }
}

internal val SAVED = SaveInfo(appVersion = "0.4.0", unixSeconds = 1_797_775_320uL, deviceName = null, slotName = null)

/** A document with one section, [body], under [name], from the desktop app. */
internal fun desktopDocument(
    name: String,
    body: String,
    version: Int = 1,
    schema: Int = 1,
    platform: String = "linux",
): String =
    """
    [tasty_export]
    format = "tasty-settings"
    version = $version
    created_at = "2026-12-20T14:02:00Z"
    """.trimIndent() + "\n" + desktopSection(name, body, schema, platform)

/** Another section for the end of a [desktopDocument]. */
internal fun desktopSection(
    name: String,
    body: String,
    schema: Int = 1,
    platform: String = "linux",
): String =
    "\n\n" +
        """
        [tasty_export.sections.$name]
        platform = "$platform"
        app_version = "0.17.0"
        saved_at = "2026-12-20T14:02:00Z"
        schema = $schema
        """.trimIndent() + "\n\n$body\n"
