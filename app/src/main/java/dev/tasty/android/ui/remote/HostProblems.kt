package dev.tasty.android.ui.remote

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.tasty.android.core.SshProfile
import io.github.tasty_terminal.tasty.R

/**
 * Something about a host that makes opening it fail until the user changes it. The Remote page
 * marks a host's row with them; the host page shows each with what to do.
 */
sealed interface HostProblem {
    /** The short name, for a mark on the host's row. */
    @get:StringRes
    val short: Int

    /** SSH reads the alias as something other than a destination. */
    data object NotDestination : HostProblem {
        override val short = R.string.problem_alias_short
    }

    /** The host uses more keys than SSH takes ([HostProblems.MAX_KEYS]). */
    data object TooManyKeys : HostProblem {
        override val short = R.string.problem_keys_short
    }

    /** The host uses the key [name], which is not stored any more. */
    data class MissingKey(
        val name: String,
    ) : HostProblem {
        override val short = R.string.problem_missing_key_short
    }
}

/** The problems of a host. */
object HostProblems {
    /**
     * The most keys one host can use. SSH counts every key it offers, files and keys held in
     * memory alike, against one limit of 100 (OpenSSH's `SSH_MAX_IDENTITY_FILES`, which the
     * library keeps as `MAX_IDENTITY_FILES`), and the library refuses a host past it before it
     * reads any file.
     */
    const val MAX_KEYS = 100

    /**
     * The problems of [profile], in the order the host page lists them: the alias, the number of
     * keys, then each key it uses that [storedKeys] does not hold. [notDestination] says whether
     * SSH reads the alias as something other than a destination. [storedKeys] null means the
     * stored keys could not be read, and no key is called missing.
     */
    fun of(
        profile: SshProfile,
        notDestination: Boolean,
        storedKeys: Set<String>?,
    ): List<HostProblem> {
        val problems = mutableListOf<HostProblem>()
        if (notDestination) problems += HostProblem.NotDestination
        if (profile.keyNames.size > MAX_KEYS) problems += HostProblem.TooManyKeys
        if (storedKeys != null) {
            profile.keyNames.filterNot { it in storedKeys }.forEach { problems += HostProblem.MissingKey(it) }
        }
        return problems
    }
}

/** The mark of a host row: one problem's short name, or the count of two or more; null for none. */
@Composable
fun problemMark(problems: List<HostProblem>): String? =
    when (problems.size) {
        0 -> null
        1 -> stringResource(problems.single().short)
        else -> pluralStringResource(R.plurals.remote_host_problem, problems.size, problems.size)
    }
