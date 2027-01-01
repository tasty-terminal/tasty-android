package dev.tasty.android.ui.remote

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.remote.git.GitWorktrees
import dev.tasty.android.remote.git.WorktreeEntry
import dev.tasty.android.remote.git.WorktreeValidity
import dev.tasty.android.ui.theme.TastyTheme
import io.github.tasty_terminal.tasty.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import dev.tasty.android.ui.TastyTokens as T

@RunWith(AndroidJUnit4::class)
class GitWorktreeRowsDeviceTest {
    @get:Rule
    val rule = createComposeRule()

    private fun entry(
        path: String,
        branch: String?,
    ) = WorktreeEntry(
        name = path.substringAfterLast('/'),
        path = path,
        pathIsUtf8 = true,
        branch = branch,
        oid = "e4f5a6b",
        isMain = false,
        bare = false,
        detached = branch == null,
        locked = false,
        lockReason = null,
        prunable = false,
        prunableReason = null,
    )

    private class Sample(
        val entry: WorktreeEntry,
        val validity: WorktreeValidity,
        vararg val marks: Int,
    )

    private val samples =
        listOf(
            Sample(
                entry("/home/dev/work/tasty", "main").copy(isMain = true),
                WorktreeValidity.Folder,
                R.string.git_wt_main,
            ),
            Sample(entry("/home/dev/work/tasty-image-zoom", "feature/image-zoom"), WorktreeValidity.Folder),
            Sample(entry("/home/dev/work/tasty-release", null), WorktreeValidity.Folder),
            Sample(
                entry("/media/usb/tasty-ssh", "feature/ssh-config").copy(locked = true, lockReason = "on a USB drive"),
                WorktreeValidity.Missing,
                R.string.git_wt_locked,
                R.string.git_wt_missing,
            ),
            Sample(
                entry("/home/dev/work/tasty-old-ui", "feature/old-ui").copy(prunable = true),
                WorktreeValidity.Missing,
                R.string.git_wt_prunable,
                R.string.git_wt_missing,
            ),
            Sample(
                entry("/home/dev/work/tasty-r�sum�", "docs/resume").copy(pathIsUtf8 = false),
                WorktreeValidity.NoSftpPath,
                R.string.explorer_mark_not_utf8,
            ),
            Sample(
                entry("/home/dev/work/tasty-docs", "docs/guide"),
                WorktreeValidity.NotChecked(null),
                R.string.git_wt_unchecked,
            ),
            Sample(
                entry("/home/dev/work/tasty-notes", "docs/notes"),
                WorktreeValidity.NotAFolder,
                R.string.git_wt_not_folder,
            ),
            Sample(entry("/home/shared/tasty-review", "review/ssh"), WorktreeValidity.Denied, R.string.git_wt_denied),
        )

    private fun showRows(
        language: String,
        width: Int,
    ): Context {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(base.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
        val context = base.createConfigurationContext(config)
        val worktrees = GitWorktrees(samples.map { it.entry }, lineBreaksAmbiguous = false, truncated = false)
        val way = WorktreeWay.On(samples.map { it.validity })
        rule.setContent {
            val scale = LocalWindowInfo.current.containerSize.width / 360f
            CompositionLocalProvider(
                LocalDensity provides Density(scale),
                LocalContext provides context,
                LocalConfiguration provides config,
            ) {
                TastyTheme(darkTheme = true) {
                    Box(Modifier.fillMaxSize().background(T.bgPanel)) {
                        Box(Modifier.width(width.dp)) {
                            WorktreesView(worktrees, way) {}
                        }
                    }
                }
            }
        }
        return context
    }

    // A start ellipsis can leave the reported line end unchanged. Check each letter of the folder.
    private fun folderVisible(path: String): Boolean {
        val layout = rule.onNodeWithText(path, useUnmergedTree = true).textLayout()
        return (path.lastIndexOf('/') + 1 until path.length).all { index ->
            val box = layout.getBoundingBox(index)
            box.width > 0 && box.left >= 0 && box.right <= layout.size.width
        }
    }

    private fun checkRows(language: String) {
        val context = showRows(language, 360)
        for (sample in samples) {
            val path = sample.entry.path
            val row = rule.onNodeWithText(path)
            for (id in sample.marks) row.assert(hasText(context.getString(id)))
            assertTrue("$language: $path", folderVisible(path))
        }
        val marks = samples.flatMap { it.marks.toList() }
        for ((id, count) in marks.groupingBy { it }.eachCount()) {
            val text = context.getString(id)
            val nodes = rule.onAllNodesWithText(text, useUnmergedTree = true)
            repeat(count) { index ->
                val layout = nodes[index].textLayout()
                assertEquals("$language: $text", text.length, layout.getLineEnd(0, visibleEnd = true))
            }
        }
    }

    @Test
    fun english() = checkRows("en")

    @Test
    fun japanese() = checkRows("ja")

    @Test
    fun korean() = checkRows("ko")

    @Test
    fun simplifiedChinese() = checkRows("zh-Hans")

    @Test
    fun aNarrowRowCutsIntoTheLastFolder() {
        showRows("en", 160)
        assertFalse(folderVisible("/home/dev/work/tasty-docs"))
    }
}
