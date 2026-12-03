package dev.tasty.android.settings

/** What [moveToSystem] did with a value the app had stored itself. */
internal sealed interface LanguageMove {
    /** Nothing was stored, so there was nothing to move. */
    data object Nothing : LanguageMove

    /** The system already had a language for the app. It stays, and the stored value is dropped. */
    data object SystemWins : LanguageMove

    /** [sent] is in the system now and the stored value [raw] is gone. They differ when the parser normalized [raw]. */
    data class Moved(
        val raw: String,
        val sent: String,
    ) : LanguageMove

    /** The parser made no language of [raw]. It was set aside and is not tried again. */
    data class SetAside(
        val raw: String,
    ) : LanguageMove

    /** The system did not take [sent]. The stored value stays for the next start of the app. */
    data class Waiting(
        val raw: String,
        val sent: String,
    ) : LanguageMove
}

/**
 * Moves a language the app stored itself, on an Android older than 13, into the system's per-app
 * language. [parse] reads a stored value as a list of language tags and gives an empty string
 * when it holds none.
 *
 * A language the system already has wins. Otherwise the stored value goes to the system as [parse]
 * read it, and is dropped once the system gives the same list back. When the system does not, the
 * value stays and the next start of the app tries again.
 */
internal fun moveToSystem(
    store: LanguageStore,
    system: SystemLanguage,
    parse: (String) -> String,
): LanguageMove {
    val raw = store.read() ?: return LanguageMove.Nothing
    val before = runCatching { system.read() }.getOrElse { return LanguageMove.Waiting(raw, "") }
    if (before.isNotEmpty()) {
        store.write(null)
        return LanguageMove.SystemWins
    }
    val sent = parse(raw)
    if (sent.isEmpty()) {
        store.setAside(raw)
        return LanguageMove.SetAside(raw)
    }
    val after =
        runCatching {
            system.write(sent)
            system.read()
        }.getOrNull()
    if (after != sent) return LanguageMove.Waiting(raw, sent)
    store.write(null)
    return LanguageMove.Moved(raw, sent)
}
