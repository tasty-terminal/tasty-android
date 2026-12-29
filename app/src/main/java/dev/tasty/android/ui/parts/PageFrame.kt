package dev.tasty.android.ui.parts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.tasty.android.ui.TastyIcons
import dev.tasty.android.ui.controlClick
import io.github.tasty_terminal.tasty.R
import dev.tasty.android.ui.TastyTokens as T

/**
 * An icon action in a page's title row. [label] is its content description. An action that cannot
 * run now is not [enabled] and stays in place.
 */
data class TitleAction(
    val icon: ImageVector,
    val label: String,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** The most icon actions a title row holds; a page with more puts the rest behind More. */
const val TITLE_ACTIONS_MAX = 2

/**
 * The title row of a page: a back button, the [title] with an optional second line, up to
 * [TITLE_ACTIONS_MAX] icon [actions] and a More button. Every target in it is one row unit square.
 *
 * [onBack] null leaves the back button out; with [closes] the button is a close button, for the first
 * page of a popup. [head] gives the row the ground of a surface's head. [sub] is the second line: an alias, cut at its end,
 * or with [subIsPath] a path in the mono face, cut at its start so its last part stays in view.
 * [onMore] adds the More button after the actions; the page opens its list popup from it. [busy]
 * draws an indeterminate progress bar on the row's bottom edge while the page loads.
 */
@Composable
fun TitleRow(
    title: String,
    modifier: Modifier = Modifier,
    sub: String? = null,
    subIsPath: Boolean = false,
    onBack: (() -> Unit)? = null,
    actions: List<TitleAction> = emptyList(),
    onMore: (() -> Unit)? = null,
    busy: Boolean = false,
    closes: Boolean = false,
    head: Boolean = false,
) {
    require(actions.size <= TITLE_ACTIONS_MAX) { "a title row holds at most $TITLE_ACTIONS_MAX actions" }
    val ends = actions.isNotEmpty() || onMore != null
    Box(
        modifier
            .fillMaxWidth()
            .height(T.androidPopupTitleHeight)
            .background(if (head) T.bgSidebar else T.bgPanel)
            .bottomRule(if (head) T.separator else T.menuSeparator),
    ) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) {
                val icon = if (closes) TastyIcons.close else TastyIcons.chevronLeft
                TitleButton(
                    icon,
                    stringResource(if (closes) R.string.popup_close else R.string.page_back),
                    true,
                    onBack,
                )
            }
            Column(
                Modifier
                    .weight(1f)
                    .padding(
                        start = if (onBack == null) T.androidPopupPaddingX else 0.dp,
                        end = if (ends) 0.dp else T.androidPopupPaddingX,
                    ),
            ) {
                LineText(title, T.androidPopupFontSize, T.textPrimary, weight = T.fontWeightSemibold)
                if (sub != null) {
                    val kind = if (subIsPath) LineKind.Path else LineKind.Plain
                    LineText(sub, T.fontSizeCaption, T.textSecondary, kind = kind)
                }
            }
            for (action in actions) {
                TitleButton(action.icon, action.label, action.enabled, action.onClick)
            }
            if (onMore != null) {
                TitleButton(TastyIcons.more, stringResource(R.string.page_more), true, onMore)
            }
        }
        if (busy) {
            // On the row's bottom edge, over its rule.
            ProgressBar(Modifier.align(Alignment.BottomStart))
        }
    }
}

/** A title row button, one row unit square. */
@Composable
private fun TitleButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier
            .size(T.androidPopupRowHeight)
            .background(if (pressed && enabled) T.overlayActive else Color.Transparent)
            .controlClick(
                interactionSource = interaction,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) T.iconButtonFg else T.textDisabled,
            modifier = Modifier.size(T.iconSizeMd),
        )
    }
}

/**
 * A page that covers the area it is placed in, over whatever keeps running under it: the title
 * row, then [content] on the page ground, then an optional bottom [bar] such as a `FormBar`.
 * Taps do not reach what lies under the page. The system back does what the back button does:
 * both call [onBack].
 *
 * The content area takes the height the title row and the bar leave, so the bar sits on the
 * area's bottom edge, above an open on-screen keyboard when the area ends there, and a `Replace`
 * centres in the content area. The title row's other parameters are those of [TitleRow].
 */
@Composable
fun PageFrame(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    sub: String? = null,
    subIsPath: Boolean = false,
    actions: List<TitleAction> = emptyList(),
    onMore: (() -> Unit)? = null,
    busy: Boolean = false,
    closes: Boolean = false,
    bar: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(onBack = onBack)
    Column(
        modifier
            .fillMaxSize()
            .background(T.bgApp)
            .clickable(interactionSource = null, indication = null, onClick = {}),
    ) {
        TitleRow(title, Modifier, sub, subIsPath, onBack, actions, onMore, busy, closes)
        Column(Modifier.weight(1f).fillMaxWidth(), content = content)
        bar?.invoke()
    }
}

/**
 * A surface of a remote host, beside the terminals of a tab. Its head says where the content is: the
 * host's [alias] and the whole [path], cut at its start; the tab says what it is. It has no back
 * button: the system back is the workspace's.
 *
 * The bed under [content] shows whether the surface is [focused], as a terminal's does. With [edge]
 * the content paints a ground of its own, so an edge over the head shows it, whose place is kept
 * without focus. [bar] is a row under the content, on the panel ground.
 */
@Composable
fun SurfaceFrame(
    alias: String,
    path: String?,
    focused: Boolean,
    edge: Boolean = false,
    actions: List<TitleAction> = emptyList(),
    busy: Boolean = false,
    bar: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val bed =
        when {
            edge -> T.bgPanel
            focused -> T.surfaceBedFocused
            else -> T.surfaceBedUnfocused
        }
    Column(Modifier.fillMaxSize().background(bed)) {
        if (edge) {
            val ink = if (focused) T.surfaceFocusEdgeFocused else T.surfaceFocusEdgeUnfocused
            Box(Modifier.fillMaxWidth().height(T.surfaceFocusEdgeWidth).background(ink))
        }
        TitleRow(alias, sub = path, subIsPath = true, actions = actions, busy = busy, head = true)
        Column(Modifier.weight(1f).fillMaxWidth(), content = content)
        if (bar != null) Box(Modifier.fillMaxWidth().background(T.bgPanel)) { bar() }
    }
}
