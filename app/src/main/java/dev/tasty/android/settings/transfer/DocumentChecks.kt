package dev.tasty.android.settings.transfer

import dev.tasty.android.ui.QUICK_ICONS
import dev.tasty.android.ui.SvgIcon
import uniffi.tasty_account.AppChecks
import uniffi.tasty_account.KeyToken

/**
 * What the document library asks the app while it reads a section: whether there is an icon of a
 * name, whether a key can be typed here, and whether an SVG can be drawn, as when the user adds one.
 */
object DocumentChecks : AppChecks {
    private val icons = QUICK_ICONS.map { it.first }.toSet()

    override fun knowsIcon(name: String): Boolean = name in icons

    override fun knowsKey(token: KeyToken): Boolean = token.toChord() != null

    override fun acceptsSvg(svg: String): Boolean = SvgIcon.vector(svg.toByteArray()) != null
}
