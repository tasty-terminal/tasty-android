package dev.tasty.android.settings

import org.json.JSONArray
import org.json.JSONObject

/**
 * The JSON form of the app's settings, the same in the app's own storage and in a settings file.
 *
 * Keybindings are an object of action ids, each an array of the desktop's key tokens. Easy controls
 * are `on`, the `buttons` and the `icons` the buttons use: a button or item is an object with
 * `run` (an action id) or `menu` (its `items` and `number`), and may have `name`, `note` and
 * `icon`. Words are a string the user typed, `{"given": id}` or `{"action": id}`; an icon is `{"tasty": name}` or
 * `{"user": file}`. A name the app does not know is left out where it is read, so a file from a
 * newer app still reads.
 */
object SettingsJson {
    fun keys(keys: Keybindings): JSONObject =
        JSONObject().apply {
            for (action in AppAction.BINDABLE) put(action.id, JSONArray(keys[action].map { it.token }))
        }

    /** Keys read from [json]; an action it leaves out keeps its default keys. */
    fun keys(json: JSONObject): Keybindings {
        val defaults = Keybindings.DEFAULT
        return Keybindings.of(
            AppAction.BINDABLE.associateWith { action ->
                val tokens = json.optJSONArray(action.id) ?: return@associateWith defaults[action].map { it.token }
                (0 until tokens.length()).mapNotNull { tokens.opt(it) as? String }
            },
        )
    }

    fun easy(easy: EasyControls): JSONObject =
        JSONObject().apply {
            put("on", easy.on)
            put("buttons", entries(easy.buttons))
            put(
                "icons",
                JSONObject().apply {
                    for (icon in easy.icons.values) put(icon.file, JSONObject().put("colored", icon.colored))
                },
            )
        }

    /** Easy controls read from [json]. An entry that cannot be read is left out; icons no button uses are dropped. */
    fun easy(json: JSONObject): EasyControls {
        val icons = json.optJSONObject("icons") ?: JSONObject()
        val read =
            EasyControls(
                on = json.optBoolean("on", true),
                buttons = entries(json.optJSONArray("buttons")).take(EasyControls.MAX_BUTTONS),
                icons =
                    icons.keys().asSequence().associateWith { file ->
                        UserIcon(file, icons.optJSONObject(file)?.optBoolean("colored", false) ?: false)
                    },
            )
        return read.swept()
    }

    private fun entries(list: List<QuickEntry>): JSONArray = JSONArray(list.map(::entry))

    private fun entry(entry: QuickEntry): JSONObject =
        JSONObject().apply {
            when (entry) {
                is QuickEntry.Run -> {
                    put("run", entry.action.id)
                }

                is QuickEntry.Menu -> {
                    put("menu", entries(entry.items))
                    put("number", entry.number)
                    words(entry.note)?.let { put("note", it) }
                }
            }
            words(entry.name)?.let { put("name", it) }
            when (val icon = entry.icon) {
                is IconRef.Tasty -> {
                    put("icon", JSONObject().put("tasty", icon.name))
                }

                is IconRef.User -> {
                    put("icon", JSONObject().put("user", icon.file))
                }

                null -> {}
            }
        }

    private fun entries(
        array: JSONArray?,
        level: Int = 1,
    ): List<QuickEntry> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            (array.opt(index) as? JSONObject)?.let { entry(it, level) }
        }
    }

    private fun entry(
        json: JSONObject,
        level: Int,
    ): QuickEntry? {
        val name = words(json.opt("name"))
        val icon =
            json.optJSONObject("icon")?.let { icon ->
                icon.optString("tasty").takeIf { it.isNotEmpty() }?.let(IconRef::Tasty)
                    ?: icon.optString("user").takeIf { it.isNotEmpty() }?.let(IconRef::User)
            }
        val run = json.optString("run")
        if (run.isNotEmpty()) return AppAction.of(run)?.let { QuickEntry.Run(it, name, icon) }
        val menu = json.optJSONArray("menu") ?: return null
        return QuickEntry.Menu(
            number = json.optInt("number", 0),
            // A menu deeper than the most a menu goes keeps no items of its own menus.
            items = entries(menu, level + 1).filter { level < EasyControls.MAX_LEVEL || it is QuickEntry.Run },
            name = name,
            note = words(json.opt("note")),
            icon = icon,
        )
    }

    private fun words(words: Words): Any? =
        when (words) {
            Words.Default -> null
            is Words.Given -> JSONObject().put("given", words.key.id)
            is Words.ActionName -> JSONObject().put("action", words.action.id)
            is Words.Own -> words.text
        }

    private fun words(json: Any?): Words =
        when (json) {
            is String -> {
                Words.Own(json)
            }

            is JSONObject -> {
                GivenWords.of(json.optString("given"))?.let(Words::Given)
                    ?: AppAction.of(json.optString("action"))?.let(Words::ActionName)
                    ?: Words.Default
            }

            else -> {
                Words.Default
            }
        }
}
