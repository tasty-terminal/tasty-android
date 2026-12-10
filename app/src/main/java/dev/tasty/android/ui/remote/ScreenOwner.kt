package dev.tasty.android.ui.remote

import androidx.annotation.StringRes
import dev.tasty.android.net.AttemptInfo
import dev.tasty.android.net.SshOwner
import io.github.tasty_terminal.tasty.R

/** The kind of screen that opens SSH, named to a screen whose attempt waits behind its attempt. */
enum class OwnerKind(
    @param:StringRes val label: Int,
) {
    /** The connection check of a host page. */
    Check(R.string.conn_owner_check),
    Explorer(R.string.conn_owner_explorer),
    Git(R.string.conn_owner_git),

    /** A file viewer. */
    Viewer(R.string.conn_owner_viewer),
}

/**
 * An owner a remote screen makes ([SshOwner]), with the kind of the screen, so that a screen
 * waiting behind its attempt ([AttemptInfo.owner]) can say who is connecting.
 */
interface ScreenOwner : SshOwner {
    val kind: OwnerKind
}

/** The kind of the screen that made the attempt [info], or null for an owner that is not a screen's. */
fun ownerKind(info: AttemptInfo): OwnerKind? = (info.owner as? ScreenOwner)?.kind
