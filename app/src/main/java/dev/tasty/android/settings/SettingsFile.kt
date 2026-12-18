package dev.tasty.android.settings

import org.json.JSONException
import org.json.JSONObject

/**
 * A settings file: every setting of the Settings pages, so another device, or this one later,
 * can take them all at once. It holds the [language] (its stored value; null follows the
 * device), the [keys], [easy] Easy controls, the floating keys ([pad]; null in a file from before
 * there were any) and the SVGs the buttons and the keys use, by file ([svgs]).
 *
 * As JSON it is an object with `format` `tasty-settings`, `version`, `language`, `keybindings`,
 * `easyControls`, `floatingKeys` ([SettingsJson]) and `svgs`, the text of each SVG by its file.
 */
class SettingsFile(
    val language: String?,
    val keys: Keybindings,
    val easy: EasyControls,
    val svgs: Map<String, ByteArray>,
    val pad: FloatingKeys?,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("format", FORMAT)
            put("version", VERSION)
            put("language", language ?: JSONObject.NULL)
            put("keybindings", SettingsJson.keys(keys))
            put("easyControls", SettingsJson.easy(easy))
            pad?.let { put("floatingKeys", SettingsJson.pad(it)) }
            put(
                "svgs",
                JSONObject().apply { for ((file, bytes) in svgs) put(file, bytes.toString(Charsets.UTF_8)) },
            )
        }

    /** How these settings differ from what is in effect, [now]. */
    fun changesFrom(now: SettingsFile): SettingsChanges {
        val keys = AppAction.BINDABLE.filter { this.keys[it] != now.keys[it] }
        return SettingsChanges(
            language = language != now.language,
            keys = keys,
            easyOn = easy.on != now.easy.on,
            buttons = !sameButtons(now),
            padOn = pad != null && pad.on != now.pad?.on,
            padKeys = pad != null && !samePad(pad, now),
        )
    }

    /**
     * These settings in the language [language], and with [now]'s floating keys when the file has
     * none of its own: what the file does not say stays as it is.
     */
    fun over(
        now: SettingsFile,
        language: String?,
    ): SettingsFile {
        if (pad != null || now.pad == null) return SettingsFile(language, keys, easy, svgs, pad)
        val used = now.pad.usedIcons()
        return SettingsFile(
            language,
            keys,
            easy.copy(icons = easy.icons + now.easy.icons.filterKeys { it in used }),
            svgs + now.svgs.filterKeys { it in used },
            now.pad,
        )
    }

    /** Whether the buttons are the same, with the same icons drawn the same way. */
    private fun sameButtons(now: SettingsFile): Boolean {
        if (easy.buttons != now.easy.buttons) return false
        return sameIcons(easy.usedIcons(), now)
    }

    /** Whether [pad] has the size and the keys of [now]'s, with the same icons drawn the same way. */
    private fun samePad(
        pad: FloatingKeys,
        now: SettingsFile,
    ): Boolean = pad == now.pad?.copy(on = pad.on) && sameIcons(pad.usedIcons(), now)

    private fun sameIcons(
        files: Set<String>,
        now: SettingsFile,
    ): Boolean =
        files.all { file ->
            easy.icons[file] == now.easy.icons[file] &&
                svgs[file]?.contentEquals(now.svgs[file] ?: return@all false) == true
        }

    companion object {
        const val FORMAT = "tasty-settings"
        const val VERSION = 1

        /** What [text] holds as a settings file. */
        fun parse(text: String): Parsed {
            val json =
                try {
                    JSONObject(text)
                } catch (_: JSONException) {
                    return Parsed.NotSettings
                }
            if (json.optString("format") != FORMAT) return Parsed.NotSettings
            val svgsJson = json.optJSONObject("svgs") ?: JSONObject()
            val svgs =
                svgsJson.keys().asSequence().associateWith { file ->
                    svgsJson.optString(file).toByteArray(Charsets.UTF_8)
                }
            val easy = json.optJSONObject("easyControls")?.let(SettingsJson::easy) ?: EasyControls.FIRST
            // An icon whose SVG the file does not carry is drawn as its kind's default.
            val carried = easy.copy(icons = easy.icons.filterKeys { it in svgs })
            return Parsed.Read(
                SettingsFile(
                    language = if (json.isNull("language")) null else json.optString("language").ifEmpty { null },
                    keys = json.optJSONObject("keybindings")?.let(SettingsJson::keys) ?: Keybindings.DEFAULT,
                    easy = carried,
                    svgs = svgs.filterKeys { it in carried.icons },
                    pad = json.optJSONObject("floatingKeys")?.let(SettingsJson::pad),
                ),
            )
        }
    }

    /** The result of reading a file. */
    sealed interface Parsed {
        data class Read(
            val file: SettingsFile,
        ) : Parsed

        /** Not a file Tasty wrote. */
        data object NotSettings : Parsed
    }
}

/**
 * What an import changes: the language, the actions whose keys change, Easy controls' switch, the
 * buttons, the floating keys' switch, their size and keys.
 */
data class SettingsChanges(
    val language: Boolean,
    val keys: List<AppAction>,
    val easyOn: Boolean,
    val buttons: Boolean,
    val padOn: Boolean,
    val padKeys: Boolean,
) {
    /** Whether Easy controls or the floating keys change. */
    val controls: Boolean get() = easyOn || buttons || padOn || padKeys

    /** How many settings change: one for each of these, one for each action. */
    val count: Int get() = keys.size + listOf(language, easyOn, buttons, padOn, padKeys).count { it }
}
