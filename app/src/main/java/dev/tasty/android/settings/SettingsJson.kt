package dev.tasty.android.settings

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The JSON form of the app's settings, the same in the app's own storage and in a settings file.
 *
 * Keybindings are an object of action ids, each an array of the desktop's key tokens. Easy controls
 * are the `buttons` and the `icons` the buttons use: a button or item is an object with
 * `run` (an action id) or `menu` (its `items` and `number`), and may have `name`, `note` and
 * `icon`. Words are a string the user typed, `{"given": id}` or `{"action": id}`; an icon is `{"tasty": name}` or
 * `{"user": file}`. The floating keys are `rows`, `cols` and `keys`, one per cell in reading
 * order: null, or an object with `key` (a key token) and maybe `icon`. A name the app does not
 * know is left out where it is read, so a file from a newer app still reads.
 *
 * Layouts are the `active` and the `spare` ones, each with `id`, `name`, `bars` by edge, `easy`,
 * `list`, `pad` and `place`, and the `sizes`, each with `width`, `height`, `split`, the id of its
 * `layout`, the edges `collapsed` and its place in the order the sizes were `met`.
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
            put("buttons", entries(easy.buttons))
            put(
                "icons",
                JSONObject().apply {
                    for (icon in easy.icons.values) put(icon.file, JSONObject().put("colored", icon.colored))
                },
            )
        }

    /**
     * Easy controls read from [json], with every icon it lists: the floating keys may use one that
     * no button does. An entry that cannot be read is left out.
     */
    fun easy(json: JSONObject): EasyControls {
        val icons = json.optJSONObject("icons") ?: JSONObject()
        return EasyControls(
            buttons = entries(json.optJSONArray("buttons")).take(EasyControls.MAX_BUTTONS),
            icons =
                icons.keys().asSequence().associateWith { file ->
                    UserIcon(file, icons.optJSONObject(file)?.optBoolean("colored", false) ?: false)
                },
        )
    }

    fun pad(pad: FloatingKeys): JSONObject =
        JSONObject().apply {
            put("rows", pad.rows)
            put("cols", pad.cols)
            val cells =
                pad.keys.map { key ->
                    if (key == null) {
                        JSONObject.NULL
                    } else {
                        JSONObject().put("key", key.chord.token).apply { icon(key.icon)?.let { put("icon", it) } }
                    }
                }
            put("keys", JSONArray(cells))
        }

    /** The floating keys read from [json]. A cell whose key cannot be read is empty. */
    fun pad(json: JSONObject): FloatingKeys {
        val first = FloatingKeys.FIRST
        val rows = json.optInt("rows", first.rows).coerceIn(1, FloatingKeys.MAX_ROWS)
        val cols = json.optInt("cols", first.cols).coerceIn(1, FloatingKeys.MAX_COLS)
        val keys = json.optJSONArray("keys") ?: JSONArray()
        return FloatingKeys(
            rows = rows,
            cols = cols,
            keys = List(rows * cols) { index -> keys.optJSONObject(index)?.let(::padKey) },
        )
    }

    /**
     * The text of [layouts]. It is put together from the text each layout has ([Layout.json]), so a
     * change of one layout does not write the others anew, however many or long they are.
     */
    fun text(layouts: Layouts): String {
        val sizes =
            layouts.sizes.map { choice ->
                size(choice.size)
                    .put("layout", choice.layoutId)
                    .put("collapsed", JSONArray(choice.collapsed.map { it.id }))
                    .put("met", choice.met)
            }
        return buildString {
            append("{\"active\":")
            layouts.active.joinTo(this, ",", "[", "]") { it.json }
            append(",\"spare\":")
            layouts.spare.joinTo(this, ",", "[", "]") { it.json }
            append(",\"sizes\":").append(JSONArray(sizes)).append('}')
        }
    }

    /**
     * The layouts read from [json].
     *
     * @throws JSONException when a part is missing or the parts do not fit together ([Layouts]).
     */
    fun layouts(json: JSONObject): Layouts {
        val active = all(json.getJSONArray("active")).map(::layout)
        val spare = all(json.getJSONArray("spare")).map(::layout)
        val sizes = all(json.getJSONArray("sizes")).map(::choice)
        return try {
            Layouts(active, spare, sizes)
        } catch (e: IllegalArgumentException) {
            throw JSONException("layouts that do not fit together").apply { initCause(e) }
        }
    }

    fun layout(layout: Layout): JSONObject =
        JSONObject().apply {
            put("id", layout.id)
            put("name", layout.name)
            put("bars", JSONObject().apply { for ((edge, bay) in layout.setup.bays) put(edge.id, bay(bay)) })
            put("easy", layout.setup.easy)
            put("list", layout.setup.list)
            put("pad", layout.setup.pad)
            put("place", place(layout.setup.place))
        }

    private fun layout(json: JSONObject): Layout {
        val bars = json.getJSONObject("bars")
        return Layout(
            id = json.getString("id"),
            name = json.getString("name"),
            setup =
                LayoutSetup.of(
                    bays = Edge.entries.associateWith { layoutBay(bars.getJSONObject(it.id)) },
                    easy = json.getBoolean("easy"),
                    list = json.getBoolean("list"),
                    pad = json.getBoolean("pad"),
                    place = place(json.getJSONObject("place")),
                ),
        )
    }

    private fun bay(bay: LayoutBay): JSONObject =
        JSONObject().apply {
            put("on", bay.on)
            bay.width?.let { put("width", it.id) }
            put("widgets", JSONArray(bay.widgets.map { it.id }))
        }

    private fun layoutBay(json: JSONObject): LayoutBay {
        val widgets = json.getJSONArray("widgets")
        return LayoutBay(
            on = json.getBoolean("on"),
            width = BayWidth.of(json.optString("width")),
            widgets = (0 until widgets.length()).mapNotNull { BayWidget.of(widgets.getString(it)) },
        )
    }

    private fun choice(json: JSONObject): SizeChoice {
        val collapsed = json.getJSONArray("collapsed")
        return SizeChoice(
            size = size(json),
            layoutId = json.getString("layout"),
            collapsed = (0 until collapsed.length()).mapNotNull { Edge.of(collapsed.getString(it)) }.toSet(),
            met = json.getInt("met"),
        )
    }

    /** The objects of [array], which holds nothing else. */
    private fun all(array: JSONArray): List<JSONObject> = List(array.length()) { array.getJSONObject(it) }

    private fun size(size: ScreenSize): JSONObject =
        JSONObject().put("width", size.width).put("height", size.height).put("split", size.split)

    private fun size(json: JSONObject): ScreenSize {
        val width = json.getInt("width")
        val height = json.getInt("height")
        if (width <= 0 || height <= 0) throw JSONException("a size with no width or height")
        return ScreenSize(width, height, json.optBoolean("split"))
    }

    private fun padKey(json: JSONObject): PadKey? =
        KeyChord.parse(json.optString("key"))?.takeIf { it.keyCode != null }?.let { PadKey(it, icon(json)) }

    fun place(place: PadPlace): JSONObject = JSONObject().put("x", axis(place.x)).put("y", axis(place.y))

    fun place(json: JSONObject): PadPlace =
        PadPlace(
            axis(json.opt("x")) ?: PadPlace.FIRST.x,
            axis(json.opt("y")) ?: PadPlace.FIRST.y,
        )

    private fun axis(axis: PadAxis): Any =
        when (axis) {
            PadAxis.Start -> "start"
            PadAxis.End -> "end"
            is PadAxis.Free -> axis.share.toDouble()
        }

    private fun axis(json: Any?): PadAxis? =
        when (json) {
            "start" -> PadAxis.Start
            "end" -> PadAxis.End
            is Number -> PadAxis.Free(json.toFloat())
            else -> null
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
            icon(entry.icon)?.let { put("icon", it) }
        }

    private fun icon(icon: IconRef?): JSONObject? =
        when (icon) {
            is IconRef.Tasty -> JSONObject().put("tasty", icon.name)
            is IconRef.User -> JSONObject().put("user", icon.file)
            null -> null
        }

    /** The icon of the button, item or key [json], or null when it has none. */
    private fun icon(json: JSONObject): IconRef? =
        json.optJSONObject("icon")?.let { icon ->
            icon.optString("tasty").takeIf { it.isNotEmpty() }?.let(IconRef::Tasty)
                ?: icon.optString("user").takeIf { it.isNotEmpty() }?.let(IconRef::User)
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
        val icon = icon(json)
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
