package dev.tasty.android.ui.remote

import androidx.annotation.StringRes
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.tasty.android.ui.parts.ListRow
import dev.tasty.android.ui.parts.Mark
import dev.tasty.android.ui.parts.MarkTone
import dev.tasty.android.ui.parts.ProgressRow
import io.github.tasty_terminal.tasty.R

/**
 * Where a run of steps is: the step at [at] runs, or it [failed] there. The steps before it are
 * done and the ones after it wait.
 */
data class StepAt(
    val at: Int,
    val failed: Boolean,
)

/** The steps [steps] as rows: done, the one that runs as a progress row or that failed, and the ones that wait. */
fun LazyListScope.stepRows(
    key: String,
    @StringRes steps: List<Int>,
    at: StepAt,
) {
    steps.forEachIndexed { index, step ->
        item(key = "$key-$index") { StepRow(step, index, at) }
    }
}

@Composable
private fun StepRow(
    @StringRes step: Int,
    index: Int,
    at: StepAt,
) {
    val label = stringResource(step)
    if (index == at.at && !at.failed) {
        ProgressRow(label)
        return
    }
    val (word, tone) =
        when {
            index < at.at -> R.string.step_done to MarkTone.Success
            index == at.at -> R.string.step_failed to MarkTone.Danger
            else -> R.string.step_waiting to MarkTone.Neutral
        }
    val mark = stringResource(word)
    ListRow(name = label, end = { Mark(mark, tone = tone) })
}
