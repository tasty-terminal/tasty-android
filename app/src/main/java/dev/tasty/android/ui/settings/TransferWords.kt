package dev.tasty.android.ui.settings

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.transfer.Work
import dev.tasty.android.ui.TastyTokens
import dev.tasty.android.ui.remote.FileValues
import io.github.tasty_terminal.tasty.R
import kotlinx.coroutines.delay
import uniffi.tasty_account.Platform
import uniffi.tasty_account.SectionProvenance
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The names of the sections of a settings document, those of the desktop app too. */
private val SECTION_NAMES =
    mapOf(
        "language" to R.string.settings_language,
        "layouts" to R.string.size_title,
        "keybindings" to R.string.settings_keys,
        "easy_controls" to R.string.a11y_easy,
        "key_remote" to R.string.pad_name,
        "general" to R.string.settings_general,
        "appearance" to R.string.part_appearance,
        "theme" to R.string.part_theme,
        "bars" to R.string.size_bars_heading,
        "terminal_input" to R.string.part_terminal_input,
        "notification" to R.string.part_notification,
        "accessibility" to R.string.settings_accessibility,
        "overlay" to R.string.part_overlay,
        "modifier_hint" to R.string.part_modifier_hint,
        "remote_attach" to R.string.part_remote_attach,
        "task_pipeline" to R.string.part_task_pipeline,
        "anomaly_detection" to R.string.part_anomaly_detection,
        "child_graph" to R.string.part_child_graph,
        "performance" to R.string.part_performance,
        "plugin_settings" to R.string.part_plugin_settings,
    )

/** The name of the section called [id] in a document, or null when the app has no word for it. */
@Composable
internal fun sectionName(id: String): String? = SECTION_NAMES[id]?.let { stringResource(it) }

@Composable
internal fun sectionName(section: ExportedSection): String = sectionName(section.id) ?: section.id

/** Whether the screen is in a language that leaves no space between sentences. */
@Composable
private fun joined(): Boolean = stringResource(R.string.settings_language_on_screen) in setOf("ja", "zh-Hans")

@Composable
internal fun sectionList(sections: List<ExportedSection>): String {
    val names = sections.map { sectionName(it) }
    return names.joinToString(if (joined()) "、" else ", ")
}

/** Sentences one after another; what is null is left out. */
@Composable
internal fun sentences(vararg parts: String?): String = parts.filterNotNull().joinToString(if (joined()) "" else " ")

internal fun platformName(platform: Platform): String =
    when (platform) {
        Platform.LINUX -> "Linux"
        Platform.MACOS -> "macOS"
        Platform.WINDOWS -> "Windows"
        Platform.ANDROID -> "Android"
    }

/** Which app saved a section, and when: the same in every language, the time in [zone]. */
internal fun originLine(
    origin: SectionProvenance,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val app = listOf(platformName(origin.platform), origin.appVersion).filter { it.isNotEmpty() }.joinToString(" ")
    val time =
        try {
            SAVED_AT.format(Instant.parse(origin.savedAt).atZone(zone))
        } catch (_: DateTimeException) {
            origin.savedAt
        }
    return "$app · $time"
}

private val SAVED_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

/** [bytes] as a size, a whole number without its decimal: 4 MiB. */
internal fun shortSize(bytes: Long): String = FileValues.size(bytes).replace(".0 ", " ")

/**
 * A size over a limit of some MiB, rounded up to the last digit it shows so that it never reads as
 * the limit itself.
 */
internal fun sizeOver(bytes: Long): String {
    val tenths = (bytes * 10 + MIB - 1) / MIB
    return shortSize(tenths * MIB / 10)
}

/** [bytes] as a size where the [limit] can be read too. */
internal fun sizeBeside(
    bytes: Long,
    limit: Long,
): String = if (bytes > limit) sizeOver(bytes) else shortSize(bytes)

private const val MIB = 1024L * 1024

/** Whether [work] goes on for longer than a moment, so that it is to be seen. */
@Composable
internal fun isLate(work: Work?): Boolean {
    if (work == null) return false
    val left = { work.since + TastyTokens.MOTION_BUSY_DELAY_MILLIS - SystemClock.uptimeMillis() }
    var late by remember(work.id) { mutableStateOf(left() <= 0) }
    LaunchedEffect(work.id) {
        delay(left().coerceAtLeast(0))
        late = true
    }
    return late
}
