package dev.tasty.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/**
 * Design token values from the Tasty design canon (tasty-page `vendor/tokens/tasty.tokens.json`),
 * Catppuccin Mocha theme. Each name is the canon token without its `--tasty-` prefix. Lengths read
 * as dp and type sizes as sp, one to one.
 */
object TastyTokens {
    // Colors.
    val tabBg = Color(0xFF181825)
    val tabFg = Color(0xFFA6ADC8)

    /** `tab-bg-hover`: bg-panel 60% mixed with bg-sidebar. */
    val tabBgHover = Color(0xFF1C1C2A)
    val tabFgHover = Color(0xFFBAC2DE)
    val tabBgActive = Color(0xFF1E1E2E)
    val tabFgActive = Color(0xFFCDD6F4)
    val tabIndicator = Color(0xFF89B4FA)
    val tabSeparator = Color(0x14FFFFFF)
    val separator = Color(0x14FFFFFF)
    val iconButtonFg = Color(0xFFBAC2DE)
    val overlayActive = Color(0x1FFFFFFF)
    val surfaceRaised = Color(0xFF313244)
    val bgSidebar = Color(0xFF181825)
    val bgPanel = Color(0xFF1E1E2E)
    val bgApp = Color(0xFF11111B)
    val scrimBg = Color(0x80000000)
    val borderFrame = Color(0xFF585B70)

    /** `surface-active`: primitive color-neutral-500. */
    val surfaceActive = Color(0xFF585B70)
    val textOnActive = Color(0xFFCDD6F4)
    val textOnActiveHover = Color(0xFFFFFFFF)

    /** `accent-primary-on-active`: color-blue 65% mixed with white. */
    val accentPrimaryOnActive = Color(0xFFB2CEFC)
    val menuSeparator = Color(0xFF45475A)

    /** `border-strong`: primitive color-neutral-400. */
    val borderStrong = Color(0xFF45475A)
    val textPrimary = Color(0xFFCDD6F4)
    val textSecondary = Color(0xFFBAC2DE)
    val textMuted = Color(0xFFA6ADC8)
    val textDisabled = Color(0xFF7F849C)
    val accentPrimary = Color(0xFF89B4FA)

    /** `accent-primary-raised`: in Mocha the same as accent-primary. */
    val accentPrimaryRaised = Color(0xFF89B4FA)
    val inputBg = Color(0xFF313244)
    val inputFg = Color(0xFFCDD6F4)
    val inputBorder = Color(0xFF6C7086)
    val inputBorderFocus = Color(0xFF89B4FA)
    val inputPlaceholder = Color(0xFFA6ADC8)
    val selectionBg = Color(0xFF585B70)
    val buttonPrimaryBg = Color(0xFF89B4FA)
    val buttonPrimaryFg = Color(0xFF11111B)
    val stateDisabledFill = Color(0xFF313244)
    val stateDisabledFg = Color(0xFF7F849C)
    val stateDisabledBorder = Color(0xFF313244)
    val borderFocus = Color(0xFF89B4FA)
    val borderDefault = Color(0xFF313244)
    val borderControl = Color(0xFF6C7086)
    val inputBorderInvalid = Color(0xFFF38BA8)
    val textSecondaryRaised = Color(0xFFBAC2DE)
    val textMutedRaised = Color(0xFFA6ADC8)
    val textOnAccent = Color(0xFF11111B)
    val accentDanger = Color(0xFFF38BA8)
    val accentDangerRaised = Color(0xFFF38BA8)

    /** `accent-danger-strong`: color-red 75% mixed with white. */
    val accentDangerStrong = Color(0xFFF6A8BE)
    val accentInfoRaised = Color(0xFF89DCEB)
    val accentInfoStrong = Color(0xFF89DCEB)
    val accentSuccessRaised = Color(0xFFA6E3A1)
    val accentSuccessStrong = Color(0xFFA6E3A1)
    val accentWarningGlyph = Color(0xFFF9E2AF)
    val accentWarningRaised = Color(0xFFF9E2AF)

    /** `surface-bed-focused`, also `surface-terminal-focused-bg` and `md-doc-bg`: the ground of the surface in focus. */
    val surfaceBedFocused = Color(0xFF000000)

    /** `surface-bed-unfocused`, also `surface-terminal-unfocused-bg`: the ground of any other surface. */
    val surfaceBedUnfocused = Color(0xFF1E1E2E)
    val surfaceTerminalFocusedFg = Color(0xFFCDD6F4)
    val surfaceTerminalUnfocusedFg = Color(0xFFA6ADC8)
    val surfaceFocusEdgeFocused = Color(0xFFBAC2DE)
    val surfaceFocusEdgeUnfocused = Color(0xFF181825)
    val progressFillBg = Color(0xFF89B4FA)

    /** `git-diff-hunk-bg`: tint-info-bg, accent-info at the tint fill alpha (0.12). */
    val gitDiffHunkBg = Color(0x1F89DCEB)

    /** `git-diff-add-bg`: tint-success-bg, accent-success at the tint fill alpha (0.12). */
    val gitDiffAddBg = Color(0x1FA6E3A1)

    /** `git-diff-del-bg`: tint-danger-bg, accent-danger at the tint fill alpha (0.12). */
    val gitDiffDelBg = Color(0x1FF38BA8)

    // Shape and type.
    val borderWidth = 1.dp
    val radius = 4.dp
    val radiusSm = 2.dp
    val spaceSm = 8.dp
    val inputPaddingX = 12.dp
    val inputRadius = 4.dp
    val focusRingWidth = 2.dp
    val iconSizeMd = 16.dp
    val fontSizeCaption = 11.sp
    val fontSizeBody = 13.sp
    val fontWeightSemibold = FontWeight.SemiBold
    val spaceXs = 4.dp
    val spaceMd = 12.dp
    val spaceLg = 16.dp
    val spaceXl = 24.dp
    val iconSizeXs = 12.dp
    val iconSizeLg = 24.dp
    val selectionEdgeWidth = 2.dp
    val tintEdgeWidth = 2.dp
    val surfaceFocusEdgeWidth = 2.dp
    val progressHeight = 4.dp
    val progressRadius = 2.dp

    /** `spinner-duration`, in milliseconds: one pass of an indeterminate progress bar. */
    const val SPINNER_DURATION_MILLIS = 900

    /** `motion-busy-delay`, in milliseconds: work shows that it goes on once it takes longer. */
    const val MOTION_BUSY_DELAY_MILLIS = 200L

    /** `line-height-ui`: one line of UI text, as a multiple of its type size. */
    val lineHeightUi = 1.4.em

    /** `font-ui`: the app draws UI text in the system's default face. */
    val fontUi: FontFamily = FontFamily.Default

    /** `font-mono`: the app uses the system monospace face. */
    val fontMono: FontFamily = FontFamily.Monospace

    /**
     * `font-label`, the face of a small translated label, for the BCP 47 [language] it is shown in:
     * the UI face in Japanese and Chinese, the mono face in every other language.
     */
    fun fontLabel(language: String): FontFamily = if (language == "ja" || language == "zh") fontUi else fontMono

    // Tab bar.
    val tabPaddingX = 8.dp
    val tabIndicatorWidth = 2.dp
    val androidTabHeight = 32.dp
    val androidTabMinWidth = 96.dp
    val androidTabMaxWidth = 240.dp
    val androidTabButtonWidth = 40.dp
    val androidTabButtonReach = 8.dp
    val androidTabLogoSize = 20.dp

    // Bays. The widths of a sidebar are `BayWidth`'s, from `android-bay-narrow`, `-medium` and `-wide`.
    val androidBayHeight = 40.dp

    /** The most width and height of the picture of a screen, and the box of the small one in a row. */
    val androidScreenPictureWidth = 240.dp
    val androidScreenPictureHeight = 160.dp
    val androidScreenPictureSmallWidth = 40.dp
    val androidScreenPictureSmallHeight = 32.dp

    // List popup.
    val androidPopupMaxWidth = 320.dp
    val androidPopupWideWidth = 480.dp
    val androidPopupMargin = 16.dp
    val androidPopupTitleHeight = 48.dp
    val androidPopupRowHeight = 48.dp
    val androidPopupPaddingX = 16.dp
    val androidPopupFontSize = 14.sp
    val androidPopupLaneWidth = 24.dp
    val androidPopupLaneGlyph = 16.dp
    val androidPopupThumbWidth = 4.dp

    // Key chip (the desktop Kbd's colors).
    val kbdBg = surfaceRaised
    val kbdBorder = borderStrong
    val kbdFg = textSecondaryRaised
    val kbdPlusFg = textMutedRaised
    val kbdRadius = radiusSm

    // Floating keys.

    /** `android-pad-bg`: bg-panel at 60%, over whatever is under the pad. */
    val androidPadBg = Color(0x991E1E2E)

    /** `android-pad-key-bg`: bg-panel at 60%, over the pad. */
    val androidPadKeyBg = Color(0x991E1E2E)
    val androidPadKeySize = 48.dp
    val androidPadGap = 4.dp
    val androidPadGlyphSize = 20.dp
    val androidPadMarkSize = 12.dp
    val androidPadSnap = 8.dp

    /** `border-control-raised`: primitive color-neutral-700. */
    val borderControlRaised = Color(0xFF7F849C)

    /** `font-size-max` as a length, for a key's legend: it does not grow with the font size. */
    val androidPadLegendSize = 14.dp

    // Switch.
    val switchTrackWidth = 28.dp
    val switchTrackHeight = 16.dp
    val switchThumbSize = 12.dp
    val switchThumbInset = 2.dp
    val switchTrackBg = borderControl
    val switchTrackBgOn = accentPrimary

    /** `switch-thumb-bg`: control-thumb, neutral-1100. */
    val switchThumbBg = Color(0xFFCDD6F4)
    val switchThumbBgOn = textOnAccent

    /** `state-dim-opacity`: an item that keeps its own colors, dimmed while it cannot be used. */
    const val STATE_DIM_OPACITY = 0.5f

    // Document viewer.

    /** `android-doc-placeholder-cell`: the cell the glyph repeats in, in the placeholder image. */
    val androidDocPlaceholderCell = 48.dp
}
