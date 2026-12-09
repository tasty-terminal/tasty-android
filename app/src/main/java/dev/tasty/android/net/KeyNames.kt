package dev.tasty.android.net

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The key names being deleted and being added, for the process. [SshConnections.deleteKey] marks
 * a name as being deleted from its first step to its last. While it is marked:
 * - no key of that name is made or imported ([whileNotDeleting], used by [SshKeys]), so no new key
 *   or public key file of the name appears between the delete of the key and that of its public
 *   key file;
 * - no profile save adds the name to a profile's keys ([keyNameBusy], checked by [SshProfiles]
 *   in its lock), so no profile points at the key again between the drop of its references and
 *   the delete of the key.
 *
 * A second delete of a marked name does not start ([beginDeleting] is false).
 *
 * The lock order of keys and profiles, for the process. A thread that holds one of these takes
 * only those after it:
 * 1. the key vault's change lock ([KeyVault.withChangeLock]);
 * 2. the profile lock (every [SshProfiles] call);
 * 3. this table.
 *
 * This table is the last: its lock is held only to read or change the marks, never while another
 * lock is taken or other code runs, and [beginDeleting], the one call that waits here, is called
 * with neither of the other two held. So [SshKeys] marks its name here, then takes the change lock
 * and in it the profile lock; [SshTargets.ensure] reads the stored profile in the change lock; and
 * a profile save reads the marks in the profile lock. No profile call takes the change lock.
 */
internal object KeyNames {
    private val lock = ReentrantLock()
    private val ended = lock.newCondition()

    // Guarded by the lock.
    private val deletingKeyNames = HashSet<String>()

    // The names whileNotDeleting runs for, each with how many runs; guarded by the lock.
    private val addingKeyNames = HashMap<String, Int>()

    /** Whether [name] is being deleted. */
    fun keyNameBusy(name: String): Boolean = lock.withLock { name in deletingKeyNames }

    /** The names being deleted now. */
    fun deletingNames(): Set<String> = lock.withLock { deletingKeyNames.toSet() }

    /**
     * Marks [name] as being deleted; false when it is already. Waits for the [whileNotDeleting]
     * runs of the name that began before; none begins once the name is marked. Call it with no
     * lock held.
     */
    fun beginDeleting(name: String): Boolean =
        lock.withLock {
            if (!deletingKeyNames.add(name)) return false
            while (name in addingKeyNames) ended.awaitUninterruptibly()
            true
        }

    /** Takes the mark of [name] away. */
    fun endDeleting(name: String) {
        lock.withLock { deletingKeyNames.remove(name) }
    }

    /**
     * Runs [block] unless [name] is being deleted; a delete of the name that begins meanwhile
     * waits until [block] returns. [block] runs outside this table's lock, so it may take the
     * other locks.
     *
     * @throws KeyNameBusyException when [name] is being deleted.
     */
    fun <T> whileNotDeleting(
        name: String,
        block: () -> T,
    ): T {
        lock.withLock {
            if (name in deletingKeyNames) throw KeyNameBusyException(name)
            addingKeyNames[name] = (addingKeyNames[name] ?: 0) + 1
        }
        try {
            return block()
        } finally {
            lock.withLock {
                val left = (addingKeyNames[name] ?: 1) - 1
                if (left > 0) addingKeyNames[name] = left else addingKeyNames.remove(name)
                ended.signalAll()
            }
        }
    }
}

/** The key name [name] is being deleted; the call did nothing. Try again once the delete ended. */
class KeyNameBusyException(
    val name: String,
) : Exception("the key name $name is being deleted")
