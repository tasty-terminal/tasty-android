package dev.tasty.android.ui.parts

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.TastyTokens as T

/**
 * What a [Mark] reports. Each tone has its ink and, but for [Neutral], a glyph; on a pressed row
 * both take the step that keeps them readable there.
 */
enum class MarkTone(
    internal val ink: Color,
    internal val inkPressed: Color,
    internal val glyphInk: Color,
    internal val glyphInkPressed: Color,
    internal val glyph: ImageVector?,
) {
    Neutral(T.textSecondary, T.textSecondaryRaised, T.textSecondary, T.textSecondaryRaised, null),
    Info(T.accentInfoRaised, T.accentInfoStrong, T.accentInfoRaised, T.accentInfoRaised, TastyIcons.info),
    Success(
        T.accentSuccessRaised,
        T.accentSuccessStrong,
        T.accentSuccessRaised,
        T.accentSuccessRaised,
        TastyIcons.check,
    ),
    Warning(
        T.accentWarningRaised,
        T.accentWarningRaised,
        T.accentWarningGlyph,
        T.accentWarningRaised,
        TastyIcons.alertTriangle,
    ),
    Danger(T.accentDangerRaised, T.accentDangerStrong, T.accentDanger, T.accentDanger, TastyIcons.alertCircle),
}

/**
 * A short word in a thin box, with a glyph before it when the word reports a problem or a result.
 * It is read, not tapped. The word carries the meaning, so the text beside it gives way first; the
 * word is cut at its end only when the row has no other width left, as beside a row's button on a
 * narrow screen with large text. [glyph] false drops the tone's glyph. Inside a pressed list row it
 * takes its pressed ink.
 */
@Composable
fun Mark(
    text: String,
    modifier: Modifier = Modifier,
    tone: MarkTone = MarkTone.Neutral,
    glyph: Boolean = true,
) {
    val pressed = LocalRowPressed.current
    val language = LocalConfiguration.current.locales[0].language
    Row(
        modifier
            .border(T.borderWidth, T.separator, RoundedCornerShape(T.radius))
            .padding(horizontal = T.borderWidth + T.spaceXs, vertical = T.borderWidth),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(T.spaceXs),
    ) {
        if (glyph && tone.glyph != null) {
            Icon(
                tone.glyph,
                contentDescription = null,
                tint = if (pressed) tone.glyphInkPressed else tone.glyphInk,
                modifier = Modifier.size(T.iconSizeXs),
            )
        }
        Text(
            text = text,
            style =
                lineStyle(
                    T.fontSizeCaption,
                    if (pressed) tone.inkPressed else tone.ink,
                    family = T.fontLabel(language),
                ),
            modifier = Modifier.weight(1f, fill = false),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
