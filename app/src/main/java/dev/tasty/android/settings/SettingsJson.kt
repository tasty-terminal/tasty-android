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
 * know is left out where it is read, so a file from a newer app still reads. Easy controls and the
 * floating keys of an app from before screen sizes also have `on`, which [wasOn] reads.
 *
 * Screen sizes are the `sizes` with settings of their own, each with `width`, `height`, `split`,
 * `setup` and the sizes that use it (`uses`), the setup before there is one (`first`) and the `last`
 * size. A setup is `bars` by edge, `easy`, `list`, `pad` and `place`.
 *
 * Layouts are the `active` and the `spare` ones, each with `id`, `name` and the keys of a setup, and
 * the `sizes`, each with `width`, `height`, `split`, the id of its `layout` and the edges `collapsed`.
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

    /** The `on` of [json], Easy controls or floating keys written before screen sizes were. */
    fun wasOn(json: JSONObject): Boolean = json.optBoolean("on", true)

    fun sizes(sizes: ScreenSizes): JSONObject =
        JSONObject().apply {
            put(
                "sizes",
                JSONArray(
                    sizes.entries.map { entry ->
                        size(entry.size)
                            .put("setup", setup(entry.setup))
                            .put("uses", JSONArray(entry.uses.map(::size)))
                    },
                ),
            )
            sizes.first?.let { put("first", setup(it)) }
            sizes.last?.let { put("last", size(it)) }
        }

    /** Screen sizes read from [json]; a size that cannot be read is left out. */
    fun sizes(json: JSONObject): ScreenSizes =
        ScreenSizes(
            entries =
                objects(json.optJSONArray("sizes")).mapNotNull { entry ->
                    size(entry)?.let { size ->
                        SizeEntry(
                            size,
                            setup(entry.optJSONObject("setup") ?: JSONObject()),
                            objects(entry.optJSONArray("uses")).mapNotNull(::size),
                        )
                    }
                },
            first = json.optJSONObject("first")?.let(::setup),
            last = json.optJSONObject("last")?.let(::size),
        )

    fun layouts(layouts: Layouts): JSONObject =
        JSONObject().apply {
            put("active", JSONArray(layouts.active.map(::layout)))
            put("spare", JSONArray(layouts.spare.map(::layout)))
            put(
                "sizes",
                JSONArray(
                    layouts.sizes.map { choice ->
                        size(choice.size)
                            .put("layout", choice.layoutId)
                            .put("collapsed", JSONArray(choice.collapsed.map { it.id }))
                    },
                ),
            )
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

    private fun layout(layout: Layout): JSONObject =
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
            size = size(json) ?: throw JSONException("a size with no width or height"),
            layoutId = json.getString("layout"),
            collapsed = (0 until collapsed.length()).mapNotNull { Edge.of(collapsed.getString(it)) }.toSet(),
        )
    }

    /** The objects of [array], which holds nothing else. */
    private fun all(array: JSONArray): List<JSONObject> = List(array.length()) { array.getJSONObject(it) }

    private fun size(size: ScreenSize): JSONObject =
        JSONObject().put("width", size.width).put("height", size.height).put("split", size.split)

    private fun size(json: JSONObject): ScreenSize? {
        val width = json.optInt("width")
        val height = json.optInt("height")
        if (width <= 0 || height <= 0) return null
        return ScreenSize(width, height, json.optBoolean("split"))
    }

    private fun setup(setup: SizeSetup): JSONObject =
        JSONObject().apply {
            put("bars", JSONObject().apply { for ((edge, bay) in setup.bays) put(edge.id, bay(bay)) })
            put("easy", setup.easy)
            put("list", setup.list)
            put("pad", setup.pad)
            put("place", place(setup.place))
        }

    private fun setup(json: JSONObject): SizeSetup {
        val bars = json.optJSONObject("bars") ?: JSONObject()
        val held = mutableSetOf<BayWidget>()
        return SizeSetup(
            bays =
                Edge.entries
                    .mapNotNull { edge -> bars.optJSONObject(edge.id)?.let { edge to bay(edge, it, held) } }
                    .toMap(),
            easy = json.optBoolean("easy", true),
            pad = json.optBoolean("pad", true),
            place = json.optJSONObject("place")?.let(::place) ?: PadPlace.FIRST,
            list = json.optBoolean("list"),
        )
    }

    private fun bay(bay: Bay): JSONObject =
        JSONObject().apply {
            put("on", bay.on)
            put("collapsed", bay.collapsed)
            bay.width?.let { put("width", it.id) }
            put("widgets", JSONArray(bay.widgets.map { it.id }))
        }

    /** The bay of [edge]. A widget stands in one place, so one that is already [held] is left out. */
    private fun bay(
        edge: Edge,
        json: JSONObject,
        held: MutableSet<BayWidget>,
    ): Bay {
        val widgets = json.optJSONArray("widgets") ?: JSONArray()
        return Bay(
            on = json.optBoolean("on"),
            collapsed = json.optBoolean("collapsed"),
            width = BayWidth.of(json.optString("width")),
            widgets =
                (0 until widgets.length())
                    .mapNotNull { BayWidget.of(widgets.optString(it)) }
                    .filter { it.fits(edge) && held.add(it) },
        )
    }

    private fun objects(array: JSONArray?): List<JSONObject> =
        (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }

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
