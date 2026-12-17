package dev.tasty.android.settings

/**
 * The keys of every action that takes keys ([AppAction.BINDABLE]), in the order they were added.
 * An action with no keys has an empty list. A combination runs one action at most: [with] and
 * [reassigned] keep it so.
 */
class Keybindings private constructor(
    private val keys: Map<AppAction, List<KeyChord>>,
) {
    /** The keys of [action], first to last; none for an action that takes no keys. */
    operator fun get(action: AppAction): List<KeyChord> = keys[action].orEmpty()

    /** These keys with [action]'s keys replaced by [chords]. */
    fun with(
        action: AppAction,
        chords: List<KeyChord>,
    ): Keybindings = Keybindings(keys + (action to chords.distinct()))

    /** The action [chord] runs, or null when it runs none. */
    fun actionOf(chord: KeyChord): AppAction? = AppAction.BINDABLE.firstOrNull { chord in get(it) }

    /** These keys with [chord] added last to [action]'s, taken away from the action that had it. */
    fun reassigned(
        chord: KeyChord,
        action: AppAction,
    ): Keybindings {
        val from = actionOf(chord)
        val freed = if (from == null || from == action) this else with(from, get(from) - chord)
        return freed.with(action, freed[action] - chord + chord)
    }

    /** The actions whose keys differ from [other]'s, in their order. */
    fun changedFrom(other: Keybindings): List<AppAction> = AppAction.BINDABLE.filter { get(it) != other[it] }

    /** The preset these keys are, or null when they are none of them. */
    fun preset(): Preset? = Preset.entries.firstOrNull { it.keys == this }

    override fun equals(other: Any?): Boolean = other is Keybindings && changedFrom(other).isEmpty()

    override fun hashCode(): Int = AppAction.BINDABLE.map(::get).hashCode()

    override fun toString(): String = AppAction.BINDABLE.joinToString { "${it.id}=${get(it)}" }

    companion object {
        /** Keys made from stored [tokens] by action; an action left out has none, and a token that names no key is dropped. */
        fun of(tokens: Map<AppAction, List<String>>): Keybindings =
            Keybindings(
                AppAction.BINDABLE.associateWith { action ->
                    tokens[action].orEmpty().mapNotNull(KeyChord::parse).distinct()
                },
            )

        /** The keys a new install has: the Tasty preset. */
        val DEFAULT: Keybindings get() = Preset.Tasty.keys
    }
}

/**
 * The desktop's keybinding presets, as far as the app's actions go. The values are the desktop's
 * own (`alt` is the desktop's Alt position, Command on a Mac keyboard there and Alt here).
 */
enum class Preset(
    val label: String,
    private val tokens: Map<AppAction, List<String>>,
) {
    Tasty(
        "Tasty",
        mapOf(
            AppAction.NewWorkspace to listOf("alt+n"),
            AppAction.CloseWorkspace to listOf("alt+shift+w"),
            AppAction.SplitPaneRight to listOf("alt+e"),
            AppAction.SplitPaneDown to listOf("alt+shift+e"),
            AppAction.ClosePane to listOf("ctrl+shift+w"),
            AppAction.NewTab to listOf("alt+t"),
            AppAction.CloseTab to listOf("ctrl+w"),
            AppAction.RenameTab to listOf("f2"),
            AppAction.SplitSurfaceRight to listOf("alt+d"),
            AppAction.SplitSurfaceDown to listOf("alt+shift+d"),
            AppAction.CloseSurface to listOf("alt+w"),
        ),
    ),
    Mac(
        "Mac",
        mapOf(
            AppAction.NewWorkspace to listOf("alt+n"),
            AppAction.SplitPaneRight to listOf("alt+e"),
            AppAction.SplitPaneDown to listOf("alt+shift+e"),
            AppAction.ClosePane to listOf("alt+shift+w"),
            AppAction.NewTab to listOf("alt+t"),
            AppAction.RenameTab to listOf("f2"),
            AppAction.SplitSurfaceRight to listOf("alt+d"),
            AppAction.SplitSurfaceDown to listOf("alt+shift+d"),
            AppAction.CloseSurface to listOf("alt+w"),
        ),
    ),
    Windows(
        "Windows",
        mapOf(
            AppAction.NewWorkspace to listOf("alt+n"),
            AppAction.CloseWorkspace to listOf("alt+shift+w"),
            AppAction.SplitPaneRight to listOf("alt+shift+e"),
            AppAction.SplitPaneDown to listOf("alt+shift+d"),
            AppAction.ClosePane to listOf("ctrl+shift+w"),
            AppAction.NewTab to listOf("alt+t"),
            AppAction.CloseTab to listOf("ctrl+w"),
            AppAction.RenameTab to listOf("f2"),
            AppAction.SplitSurfaceRight to listOf("alt+d"),
            AppAction.SplitSurfaceDown to listOf("alt+e"),
            AppAction.CloseSurface to listOf("alt+w"),
        ),
    ),
    Linux(
        "Linux",
        mapOf(
            AppAction.NewWorkspace to listOf("alt+n"),
            AppAction.CloseWorkspace to listOf("alt+shift+w"),
            AppAction.SplitPaneRight to listOf("alt+shift+e"),
            AppAction.SplitPaneDown to listOf("alt+shift+d"),
            AppAction.ClosePane to listOf("ctrl+shift+w"),
            AppAction.NewTab to listOf("alt+t"),
            AppAction.CloseTab to listOf("ctrl+w"),
            AppAction.RenameTab to listOf("f2"),
            AppAction.SplitSurfaceRight to listOf("alt+d"),
            AppAction.SplitSurfaceDown to listOf("alt+e"),
            AppAction.CloseSurface to listOf("alt+w"),
        ),
    ),
    ;

    /** The preset's keys. */
    val keys: Keybindings get() = Keybindings.of(tokens)
}
