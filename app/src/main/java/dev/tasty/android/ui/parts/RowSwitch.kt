package dev.tasty.android.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.tasty.android.ui.TastyTokens as T

/**
 * The switch at the end of a setting row. It only shows the state: the row is the target and a
 * tap turns it. The thumb's place says the state as well as the colors: at the start off, at the
 * end on. A switch whose row cannot be used takes the disabled fills.
 */
@Composable
fun RowSwitch(
    on: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val pill = RoundedCornerShape(percent = 50)
    val track =
        when {
            !enabled -> T.stateDisabledFill
            on -> T.switchTrackBgOn
            else -> T.switchTrackBg
        }
    val thumb =
        when {
            !enabled -> T.stateDisabledFg
            on -> T.switchThumbBgOn
            else -> T.switchThumbBg
        }
    Box(
        modifier
            .size(T.switchTrackWidth, T.switchTrackHeight)
            .background(track, pill)
            .padding(T.switchThumbInset),
        contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(Modifier.size(T.switchThumbSize).background(thumb, pill))
    }
}
