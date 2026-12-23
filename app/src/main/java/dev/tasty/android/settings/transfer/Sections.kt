package dev.tasty.android.settings.transfer

import dev.tasty.android.settings.AppAction
import dev.tasty.android.settings.AppLanguage
import dev.tasty.android.settings.BayWidget
import dev.tasty.android.settings.BayWidth
import dev.tasty.android.settings.EasyControls
import dev.tasty.android.settings.Edge
import dev.tasty.android.settings.FloatingKeys
import dev.tasty.android.settings.GivenWords
import dev.tasty.android.settings.IconRef
import dev.tasty.android.settings.KeyChord
import dev.tasty.android.settings.Keybindings
import dev.tasty.android.settings.LayoutBay
import dev.tasty.android.settings.LayoutSetup
import dev.tasty.android.settings.PadAxis
import dev.tasty.android.settings.PadKey
import dev.tasty.android.settings.PadPlace
import dev.tasty.android.settings.QuickEntry
import dev.tasty.android.settings.UserIcon
import dev.tasty.android.settings.Words
import uniffi.tasty_account.BarWidth
import uniffi.tasty_account.EasyControlEntry
import uniffi.tasty_account.EasyControlsSection
import uniffi.tasty_account.EntryText
import uniffi.tasty_account.GivenText
import uniffi.tasty_account.Icon
import uniffi.tasty_account.KeyRemoteSection
import uniffi.tasty_account.KeyToken
import uniffi.tasty_account.KeybindingsSection
import uniffi.tasty_account.LanguageSection
import uniffi.tasty_account.LayoutBars
import uniffi.tasty_account.LayoutSideBar
import uniffi.tasty_account.LayoutStripBar
import uniffi.tasty_account.LayoutWidget
import uniffi.tasty_account.LayoutsSection
import uniffi.tasty_account.RemoteKey
import uniffi.tasty_account.UserSvg
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import dev.tasty.android.settings.Layout as AppLayout
import uniffi.tasty_account.Layout as DocumentLayout
import uniffi.tasty_account.PadAxis as DocumentAxis
import uniffi.tasty_account.PadPlace as DocumentPlace

/*
 * The app's settings as sections of a settings document, and back. Nothing here calls the document
 * library, reads a file or changes a setting. A section read from a document has what the app does
 * not know already left out.
 */

/**
 * A section made from the app's settings. [leftOut] has the files of the user's icons that are not in
 * it, because their SVG is missing or cannot be in a document: what used one has no icon there.
 */
data class WrittenSection<out T>(
    val section: T,
    val leftOut: Set<String> = emptySet(),
)

/** A [value] made from a section, with the SVGs that came with it: each under the new file name [value] uses. */
class ReceivedValue<out T>(
    val value: T,
    val svgs: List<ReceivedSvg>,
)

/** An SVG of a section, to be kept as the file of [icon]. */
class ReceivedSvg(
    val icon: UserIcon,
    val bytes: ByteArray,
)

/** The language stored as [stored]; null follows the device. A value the app does not know goes out as it is. */
fun languageSection(stored: String?): LanguageSection = LanguageSection(stored?.ifEmpty { null })

/** The language of this section; a code the app does not have follows the device. */
fun LanguageSection.toLanguage(): AppLanguage =
    when (val language = AppLanguage.fromStored(code)) {
        is AppLanguage.NotFound -> AppLanguage.Device
        AppLanguage.Device, is AppLanguage.Listed -> language
    }

/** The code of this section when it names a language the app does not have. */
fun LanguageSection.unknownCode(): String? = (AppLanguage.fromStored(code) as? AppLanguage.NotFound)?.value

fun Keybindings.toSection(): KeybindingsSection =
    KeybindingsSection(AppAction.BINDABLE.associate { action -> action.id to this[action].map { it.toToken() } })

/** The keys of this section. It has every action of the app: the missing ones are filled in before. */
fun KeybindingsSection.toKeybindings(): Keybindings =
    AppAction.BINDABLE.fold(Keybindings.DEFAULT) { keys, action ->
        keys.with(action, actions[action.id].orEmpty().mapNotNull { it.toChord() })
    }

fun KeyChord.toToken(): KeyToken = KeyToken(ctrl = ctrl, alt = alt, extra = meta, shift = shift, key = key)

/** The combination of this token, or null for one the app has no key for. */
fun KeyToken.toChord(): KeyChord? {
    val chord = KeyChord(ctrl = ctrl, alt = alt, meta = extra, shift = shift, key = key ?: return null)
    // Read again from its text: the app has one name for a key a document can name in two ways.
    return KeyChord.parse(chord.token)?.takeIf { it.keyCode != null }
}

/** The buttons as a section, with the SVGs they use; [svg] gives the bytes of a file. */
fun EasyControls.toSection(svg: (String) -> ByteArray?): WrittenSection<EasyControlsSection> {
    val used = usedSvgs(usedIcons(), icons, svg)
    return WrittenSection(
        EasyControlsSection(buttons = buttons.map { it.toEntry(used.icons) }, icons = used.svgs),
        used.leftOut,
    )
}

/** The buttons of this section; [newFile] gives a file name no icon has. No buttons at all are the first setup. */
fun EasyControlsSection.toEasyControls(newFile: () -> String): ReceivedValue<EasyControls> {
    val received = icons.received(newFile)
    val list = buttons
    return ReceivedValue(
        EasyControls(
            buttons =
                if (list == null) {
                    EasyControls.FIRST.buttons
                } else {
                    list.mapNotNull { it.toQuickEntry(received) }
                },
            icons = received.values.associate { it.icon.file to it.icon },
        ),
        received.values.toList(),
    )
}

/** The pad as a section, with the SVGs its keys use: [icons] says how each is drawn, [svg] gives the bytes of a file. */
fun FloatingKeys.toSection(
    icons: Map<String, UserIcon>,
    svg: (String) -> ByteArray?,
): WrittenSection<KeyRemoteSection> {
    val used = usedSvgs(usedIcons(), icons, svg)
    return WrittenSection(
        KeyRemoteSection(
            rows = rows.toUInt(),
            cols = cols.toUInt(),
            keys = keys.map { key -> key?.let { RemoteKey(it.chord.toToken(), it.icon.toIcon(used.icons)) } },
            icons = used.svgs,
        ),
        used.leftOut,
    )
}

/** The pad of this section; [newFile] gives a file name no icon has. A key the app does not have leaves its cell empty. */
fun KeyRemoteSection.toFloatingKeys(newFile: () -> String): ReceivedValue<FloatingKeys> {
    val received = icons.received(newFile)
    return ReceivedValue(
        FloatingKeys(
            rows = rows.toInt(),
            cols = cols.toInt(),
            keys = keys.map { key -> key?.token?.toChord()?.let { PadKey(it, key.icon.toIconRef(received)) } },
        ),
        received.values.toList(),
    )
}

fun List<AppLayout>.toSection(): LayoutsSection = LayoutsSection(map { it.toDocument() })

fun AppLayout.toDocument(): DocumentLayout {
    fun side(edge: Edge) = setup.bay(edge).let { LayoutSideBar(it.on, it.width?.toDocument(), it.toWidgets()) }

    fun strip(edge: Edge) = setup.bay(edge).let { LayoutStripBar(it.on, it.toWidgets()) }
    return DocumentLayout(
        name = name,
        bars = LayoutBars(side(Edge.Left), side(Edge.Right), strip(Edge.Top), strip(Edge.Bottom)),
        easy = setup.easy,
        list = setup.list,
        pad = setup.pad,
        place = DocumentPlace(setup.place.x.toDocument(), setup.place.y.toDocument()),
    )
}

/** This layout as one of the app's, with an id of its own. The name stays as it is, however long. */
fun DocumentLayout.toLayout(): AppLayout =
    AppLayout.new(
        name,
        LayoutSetup.of(
            bays =
                mapOf(
                    Edge.Left to LayoutBay(bars.left.on, bars.left.width?.toBay(), bars.left.widgets.toBay()),
                    Edge.Right to LayoutBay(bars.right.on, bars.right.width?.toBay(), bars.right.widgets.toBay()),
                    Edge.Top to LayoutBay(bars.top.on, widgets = bars.top.widgets.toBay()),
                    Edge.Bottom to LayoutBay(bars.bottom.on, widgets = bars.bottom.widgets.toBay()),
                ),
            easy = easy,
            list = list,
            pad = pad,
            place = PadPlace(place.x.toAxis(), place.y.toAxis()),
        ),
    )

/** The text of an SVG, or null when a document cannot hold it: it is not UTF-8. */
internal fun svgText(bytes: ByteArray): String? =
    try {
        // A decoder of its own reports what is not UTF-8; the usual reading puts a mark in its place.
        Charsets.UTF_8
            .newDecoder()
            .decode(ByteBuffer.wrap(bytes))
            .toString()
            .takeIf { it.isNotEmpty() }
    } catch (_: CharacterCodingException) {
        null
    }

/** The icons a section can use ([icons], the files), their [svgs], and the files [leftOut]. */
private class UsedSvgs(
    val svgs: List<UserSvg>,
    val leftOut: Set<String>,
) {
    val icons: Set<String> = svgs.map { it.id }.toSet()
}

private fun usedSvgs(
    files: Set<String>,
    icons: Map<String, UserIcon>,
    svg: (String) -> ByteArray?,
): UsedSvgs {
    val svgs =
        files.mapNotNull { file ->
            val icon = icons[file] ?: return@mapNotNull null
            svg(file)?.takeIf { it.size <= MAX_SVG_BYTES }?.let(::svgText)?.let { UserSvg(file, icon.colored, it) }
        }
    return UsedSvgs(svgs, files - svgs.map { it.id }.toSet())
}

/** The largest SVG a document holds; the same as the largest file the app takes as an icon. */
internal const val MAX_SVG_BYTES = 256 * 1024

private fun List<UserSvg>.received(newFile: () -> String): Map<String, ReceivedSvg> =
    associate { svg -> svg.id to ReceivedSvg(UserIcon(newFile(), svg.colored), svg.svg.toByteArray()) }

private fun IconRef?.toIcon(files: Set<String>): Icon? =
    when (this) {
        null -> null
        is IconRef.Tasty -> Icon.App(name)
        is IconRef.User -> if (file in files) Icon.User(file) else null
    }

private fun Icon?.toIconRef(received: Map<String, ReceivedSvg>): IconRef? =
    when (this) {
        null -> null
        is Icon.App -> IconRef.Tasty(name)
        is Icon.User -> received[id]?.let { IconRef.User(it.icon.file) }
    }

private fun QuickEntry.toEntry(files: Set<String>): EasyControlEntry =
    when (this) {
        is QuickEntry.Run -> {
            EasyControlEntry.Run(action.id, name.toText(), icon.toIcon(files))
        }

        is QuickEntry.Menu -> {
            EasyControlEntry.Menu(
                number = number.toUInt(),
                items = items.map { it.toEntry(files) },
                name = name.toText(),
                note = note.toText(),
                icon = icon.toIcon(files),
            )
        }
    }

private fun EasyControlEntry.toQuickEntry(received: Map<String, ReceivedSvg>): QuickEntry? =
    when (this) {
        is EasyControlEntry.Run -> {
            AppAction.of(action)?.let { QuickEntry.Run(it, name.toWords(), icon.toIconRef(received)) }
        }

        is EasyControlEntry.Menu -> {
            QuickEntry.Menu(
                number = number.toInt(),
                items = items.mapNotNull { it.toQuickEntry(received) },
                name = name.toWords(),
                note = note.toWords(),
                icon = icon.toIconRef(received),
            )
        }
    }

private fun Words.toText(): EntryText? =
    when (this) {
        Words.Default -> null
        is Words.Given -> EntryText.Given(key.toDocument())
        is Words.ActionName -> EntryText.ActionName(action.id)
        is Words.Own -> EntryText.Own(text)
    }

private fun EntryText?.toWords(): Words =
    when (this) {
        null -> Words.Default
        is EntryText.Given -> Words.Given(id.toWords())
        is EntryText.ActionName -> AppAction.of(action)?.let(Words::ActionName) ?: Words.Default
        is EntryText.Own -> Words.Own(text)
    }

private fun GivenWords.toDocument(): GivenText =
    when (this) {
        GivenWords.Workspace -> GivenText.WORKSPACE
        GivenWords.Pane -> GivenText.PANE
        GivenWords.Tab -> GivenText.TAB
        GivenWords.Surface -> GivenText.SURFACE
        GivenWords.ConfirmClose -> GivenText.CONFIRM_CLOSE
        GivenWords.Confirm -> GivenText.CONFIRM
        GivenWords.Cancel -> GivenText.CANCEL
    }

private fun GivenText.toWords(): GivenWords =
    when (this) {
        GivenText.WORKSPACE -> GivenWords.Workspace
        GivenText.PANE -> GivenWords.Pane
        GivenText.TAB -> GivenWords.Tab
        GivenText.SURFACE -> GivenWords.Surface
        GivenText.CONFIRM_CLOSE -> GivenWords.ConfirmClose
        GivenText.CONFIRM -> GivenWords.Confirm
        GivenText.CANCEL -> GivenWords.Cancel
    }

private fun BayWidth.toDocument(): BarWidth =
    when (this) {
        BayWidth.Narrow -> BarWidth.NARROW
        BayWidth.Medium -> BarWidth.MEDIUM
        BayWidth.Wide -> BarWidth.WIDE
    }

private fun BarWidth.toBay(): BayWidth =
    when (this) {
        BarWidth.NARROW -> BayWidth.Narrow
        BarWidth.MEDIUM -> BayWidth.Medium
        BarWidth.WIDE -> BayWidth.Wide
    }

private fun LayoutBay.toWidgets(): List<LayoutWidget> =
    widgets.map {
        when (it) {
            BayWidget.Logo -> LayoutWidget.LOGO
            BayWidget.Workspaces -> LayoutWidget.WORKSPACES
            BayWidget.Buttons -> LayoutWidget.BUTTONS
        }
    }

private fun List<LayoutWidget>.toBay(): List<BayWidget> =
    map {
        when (it) {
            LayoutWidget.LOGO -> BayWidget.Logo
            LayoutWidget.WORKSPACES -> BayWidget.Workspaces
            LayoutWidget.BUTTONS -> BayWidget.Buttons
        }
    }

private fun PadAxis.toDocument(): DocumentAxis =
    when (this) {
        PadAxis.Start -> DocumentAxis.Start
        PadAxis.End -> DocumentAxis.End
        is PadAxis.Free -> DocumentAxis.At(share)
    }

private fun DocumentAxis.toAxis(): PadAxis =
    when (this) {
        DocumentAxis.Start -> PadAxis.Start
        DocumentAxis.End -> PadAxis.End
        is DocumentAxis.At -> PadAxis.Free(share)
    }
