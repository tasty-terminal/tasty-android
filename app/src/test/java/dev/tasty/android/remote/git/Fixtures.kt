package dev.tasty.android.remote.git

/**
 * Outputs measured on real shells and Git versions, kept byte for byte next to this package in the
 * test resources. Paths in them were replaced by neutral ones (`/srv/work/…`).
 */
internal object Fixtures {
    fun bytes(name: String): ByteArray =
        checkNotNull(Fixtures::class.java.getResourceAsStream(name)) { "no fixture $name" }.use { it.readBytes() }

    fun <T> ok(parsed: Parsed<T>): T =
        when (parsed) {
            is Parsed.Ok -> parsed.value
            is Parsed.Unreadable -> throw AssertionError("unreadable: ${parsed.what}")
            Parsed.CombinedDiff -> throw AssertionError("combined diff")
        }
}
