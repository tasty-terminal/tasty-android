package dev.tasty.android.remote.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The document frame gives its page no native object: no code of the viewer adds a JavaScript
 * interface, a web message channel or listener, or posts a web message.
 */
class DocFrameSourceTest {
    private val bridges =
        Regex(
            "addJavascriptInterface|createWebMessageChannel|postWebMessage|addWebMessageListener|addDocumentStartJavaScript",
        )

    private fun viewerSources(): List<File> {
        var dir: File? = File(checkNotNull(System.getProperty("user.dir"))).absoluteFile
        while (dir != null) {
            val folder = dir.resolve("app/src/main/java/dev/tasty/android/remote/viewer")
            if (folder.isDirectory && dir.resolve("settings.gradle.kts").isFile) {
                return folder.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            }
            dir = dir.parentFile
        }
        error("the viewer sources were not found above ${System.getProperty("user.dir")}")
    }

    @Test
    fun noViewerCodeGivesThePageANativeObject() {
        val sources = viewerSources()
        assertTrue(sources.map { it.name }.toString(), sources.any { it.name == "DocFrame.kt" })
        val found =
            sources.flatMap { file ->
                bridges.findAll(file.readText()).map { "${file.name}: ${it.value}" }.toList()
            }
        assertEquals(emptyList<String>(), found)
    }

    @Test
    fun theSearchFindsEachWayOfGivingOne() {
        for (call in listOf(
            "view.addJavascriptInterface(o, \"x\")",
            "view.createWebMessageChannel()",
            "view.postWebMessage(m, u)",
            "WebViewCompat.addWebMessageListener(view, \"x\", rules, l)",
            "WebViewCompat.addDocumentStartJavaScript(view, s, rules)",
        )) {
            assertTrue(call, bridges.containsMatchIn(call))
        }
    }
}
