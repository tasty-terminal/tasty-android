package dev.tasty.android.net

/**
 * The key names being deleted, for the process. [SshConnections.deleteKey] marks a name from its
 * first step to its last. While it is marked:
 * - no key of that name is made or imported ([whileNotDeleting], used by [SshKeys]), so no new key
 *   or public key file of the name appears between the delete of the key and that of its public
 *   key file;
 * - no profile save adds the name to a profile's keys ([keyNameBusy], checked by [SshProfiles]
 *   in its lock), so no profile points at the key again between the drop of its references and
 *   the delete of the key.
 *
 * A second delete of a marked name does not start ([beginDeleting] is false).
 */
internal object KeyNames {
    // Guarded by this object.
    private val deletingKeyNames = HashSet<String>()

    /** Whether [name] is being deleted. */
    fun keyNameBusy(name: String): Boolean = synchronized(this) { name in deletingKeyNames }

    /**
     * Marks [name] as being deleted; false when it is already. Waits for a [whileNotDeleting]
     * that runs.
     */
    fun beginDeleting(name: String): Boolean = synchronized(this) { deletingKeyNames.add(name) }

    /** Takes the mark of [name] away. */
    fun endDeleting(name: String) {
        synchronized(this) { deletingKeyNames.remove(name) }
    }

    /**
     * Runs [block] unless [name] is being deleted; a delete of the name that begins meanwhile
     * waits until [block] returns.
     *
     * @throws KeyNameBusyException when [name] is being deleted.
     */
    fun <T> whileNotDeleting(
        name: String,
        block: () -> T,
    ): T =
        synchronized(this) {
            if (name in deletingKeyNames) throw KeyNameBusyException(name)
            block()
        }
}

/** The key name [name] is being deleted; the call did nothing. Try again once the delete ended. */
class KeyNameBusyException(
    val name: String,
) : Exception("the key name $name is being deleted")
