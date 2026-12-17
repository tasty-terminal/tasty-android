package dev.tasty.android.settings

import org.json.JSONException
import org.json.JSONObject

/**
 * A settings file: every setting of the Settings pages, so another device, or this one later,
 * can take them all at once. It holds the [language] (its stored value; null follows the
 * device), the [keys], [easy] Easy controls and the SVGs its buttons use, by file ([svgs]).
 *
 * As JSON it is an object with `format` `tasty-settings`, `version`, `language`, `keybindings`,
 * `easyControls` ([SettingsJson]) and `svgs`, the text of each SVG by its file.
 */
class SettingsFile(
    val language: String?,
    val keys: Keybindings,
    val easy: EasyControls,
    val svgs: Map<String, ByteArray>,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("format", FORMAT)
            put("version", VERSION)
            put("language", language ?: JSONObject.NULL)
            put("keybindings", SettingsJson.keys(keys))
            put("easyControls", SettingsJson.easy(easy))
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
        )
    }

    /** Whether the buttons are the same, with the same icons drawn the same way. */
    private fun sameButtons(now: SettingsFile): Boolean {
        if (easy.buttons != now.easy.buttons) return false
        return easy.usedIcons().all { file ->
            easy.icons[file] == now.easy.icons[file] &&
                svgs[file]?.contentEquals(now.svgs[file] ?: return@all false) == true
        }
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

/** What an import changes: the language, the actions whose keys change, Easy controls' switch, the buttons. */
data class SettingsChanges(
    val language: Boolean,
    val keys: List<AppAction>,
    val easyOn: Boolean,
    val buttons: Boolean,
) {
    /** How many settings change: one for each of these, one for each action. */
    val count: Int get() = keys.size + listOf(language, easyOn, buttons).count { it }
}
