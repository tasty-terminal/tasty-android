package dev.tasty.android.remote.files

/**
 * Paths as SFTP names them: `/` separates folders, a path that starts with `/` is absolute and any
 * other is under the user's home folder. The remote system is not guessed from how a path looks
 * (a drive letter, a separator): a Windows server gives its paths as `/C:/…` and they follow the
 * same rule.
 *
 * The functions work on the text only. They expect a path the server gave (from `canonicalize`,
 * or a listed name joined to it), so they do not resolve `.`, `..` or links.
 */
object SftpPath {
    /** The root of an absolute path. */
    const val ROOT = "/"

    /** [name] (one listed entry: not empty, no `/`, not `.` or `..`) inside [folder]. */
    fun join(
        folder: String,
        name: String,
    ): String {
        require(isEntryName(name)) { "not one entry name" }
        return when {
            folder.isEmpty() -> name
            folder.endsWith('/') -> folder + name
            else -> "$folder/$name"
        }
    }

    /**
     * The folder that holds [path], or null when the text names none: the root, an empty path, or
     * a relative path of one name (its folder is the home folder, which only the server can name).
     * Separators at the end and doubled separators before the last name do not count.
     */
    fun parent(path: String): String? {
        val trimmed = trimEnd(path)
        if (trimmed.isEmpty() || trimmed == ROOT) return null
        val cut = trimmed.lastIndexOf('/')
        if (cut < 0) return null
        if (cut == 0) return ROOT
        return trimEnd(trimmed.substring(0, cut)).ifEmpty { ROOT }
    }

    /** The last name of [path], or null for the root and an empty path. */
    fun name(path: String): String? {
        val trimmed = trimEnd(path)
        if (trimmed.isEmpty() || trimmed == ROOT) return null
        return trimmed.substring(trimmed.lastIndexOf('/') + 1)
    }

    /** Whether [name] can be one entry of a folder. */
    fun isEntryName(name: String): Boolean = name.isNotEmpty() && '/' !in name && name != "." && name != ".."

    /** [path] without separators at its end, keeping the root. */
    private fun trimEnd(path: String): String {
        val trimmed = path.trimEnd('/')
        return if (trimmed.isEmpty() && path.isNotEmpty()) ROOT else trimmed
    }
}
