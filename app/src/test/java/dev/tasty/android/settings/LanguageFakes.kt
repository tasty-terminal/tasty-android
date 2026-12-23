package dev.tasty.android.settings

/** A store in memory that counts its edits. */
internal class FakeStore(
    var value: String? = null,
) : LanguageStore {
    var kept: String? = null
    var edits = 0

    override fun read(): String? = value

    override fun write(value: String?) {
        edits++
        this.value = value
    }

    override fun writeNow(value: String?): Boolean {
        write(value)
        return true
    }

    override fun setAside(value: String) {
        edits++
        kept = value
        this.value = null
    }
}

/**
 * A system language in memory. [take] is what the system keeps of a list it is given; [failing]
 * makes every write throw.
 */
internal class FakeSystem(
    var tags: String = "",
    var failing: Boolean = false,
    var take: (String) -> String = { it },
) : SystemLanguage {
    val written = mutableListOf<String>()

    override fun read(): String = tags

    override fun write(tags: String) {
        if (failing) error("the system refused")
        written += tags
        this.tags = take(tags)
    }
}
