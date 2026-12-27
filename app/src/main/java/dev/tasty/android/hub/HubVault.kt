package dev.tasty.android.hub

import android.content.Context
import android.util.Log
import androidx.annotation.WorkerThread
import dev.tasty.android.net.KeyVault
import dev.tasty.android.net.KeyVaultException
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/** The wrapped files under the [HubVault], as the [KeyVault] keeps them; a test puts its own here. */
internal interface HubSecrets {
    /** The content of [name], which the caller clears; null when there is none. Throws [KeyVaultException]. */
    fun load(name: String): ByteArray?

    /** Writes [secret] over what [name] has. Throws [KeyVaultException], and then nothing changed. */
    fun replace(
        name: String,
        secret: ByteArray,
    )

    /** Deletes [name]; also returns when there was none. Throws [KeyVaultException] when it is still there. */
    fun delete(name: String)

    /** Deletes the Keystore key that wraps the files. Throws [KeyVaultException]. */
    fun deleteKeystoreKey()
}

/** The refresh token of a sign-in and its account. Whoever gets it closes it, which clears the token. */
internal class StoredLogin(
    val accountId: String,
    val refreshToken: ByteArray,
) : AutoCloseable {
    override fun close() = refreshToken.fill(0)

    override fun toString(): String = "StoredLogin"
}

/**
 * The data key of the slots and what it belongs to. Whoever gets it closes it, which clears the
 * key. It opens slots only while [isFor] is true.
 */
internal class StoredSlotKey(
    private val accountId: String,
    private val fingerprint: ByteArray,
    val key: ByteArray,
) : AutoCloseable {
    /**
     * Whether this is the key of [accountId] under the key state with [fingerprint]. The key epoch
     * alone would not do: a Hub that was restored from a backup reaches the same number again with
     * another key.
     */
    fun isFor(
        accountId: String,
        fingerprint: ByteArray,
    ): Boolean = isOf(accountId) && this.fingerprint.contentEquals(fingerprint)

    /** Whether this is a key of [accountId], under whichever key state. */
    fun isOf(accountId: String): Boolean = this.accountId == accountId

    override fun close() = key.fill(0)

    override fun toString(): String = "StoredSlotKey"
}

/** What reading one of the wrapped files gave. */
internal sealed interface VaultRead<out T> {
    class Found<T>(
        val value: T,
    ) : VaultRead<T> {
        override fun toString(): String = "Found"
    }

    /** There is none. A damaged file was deleted. */
    data object Missing : VaultRead<Nothing>

    /**
     * The Keystore key is gone or was invalidated, so nothing it wrapped can be read again. Both
     * files and that key were deleted: this device is signed out.
     */
    data object KeyLost : VaultRead<Nothing>

    /** The Keystore did not open, which may pass. The files are as they were. */
    data object Locked : VaultRead<Nothing>

    /** The file could not be read, or not deleted where it had to be. */
    data object Failed : VaultRead<Nothing>
}

/** What became of a sign-in that was to be stored. Only with [Stored] it is on the device. */
internal enum class LoginStore {
    Stored,

    /** The seat may not write: it is closed, or another one owns the files. They were not touched. */
    Refused,

    /** The sign-in could not be written, because the Keystore did not open. */
    Locked,

    /** The sign-in could not be written, or the data key of another account could not be deleted. */
    Failed,

    /**
     * There is a data key and the Keystore did not open to read whose it is, which may pass. Nothing
     * changed. [HubVault.probeSlotKey] tries to read it again.
     */
    SlotKeyLocked,

    /** Like [SlotKeyLocked], for any other reason; also a damaged key that could not be deleted. */
    SlotKeyUnread,
}

/** How far a sign-out came. */
internal enum class SignOut {
    /** Both files are gone, and the seat owns nothing any more. */
    Done,

    /** The data key could not be deleted. Both files may be there still. */
    SlotKeyLeft,

    /** The data key is gone, but the sign-in could not be deleted. The seat still owns it. */
    LoginLeft,

    /** Another seat owns the files, or none. They were not touched. */
    NotOwner,
}

/**
 * The sign-in to one Hub and the data key of its slots, wrapped by a Keystore key of their own, in a
 * folder of their own (`hub/<hash of the address>` under the no-backup folder). So a file that was
 * moved from another Hub's folder does not open, and a Keystore key that is lost takes nothing of
 * another Hub or of SSH with it.
 *
 * **Seats.** Each sign-in of the process has a number, its seat ([newSeat]). One seat at most owns
 * the files, and only the owner changes them. It changes when the app starts with the stored
 * sign-in ([readLogin]), when the first [saveLogin] of a new seat takes over, and when a sign-out
 * has deleted both files. So a session that ends late cannot delete or overwrite the sign-in that
 * came after it. An owner whose sign-in expired is closed ([close]): it writes nothing more, but it
 * can still delete, because the data key outlives the sign-in and a later sign-out has to find it.
 *
 * There is one vault for each Hub in the process. The Hub client calls the token store with its own
 * session lock held, so never call a session with [lock] held.
 */
internal class HubVault(
    private val secrets: HubSecrets,
    private val log: (String) -> Unit = { Log.w(TAG, it) },
) {
    /** The lock of everything here, and of the [HubRecordFile] next to it. */
    val lock = Any()

    // Guarded by the lock.
    private var lastSeat = 0L
    private var owner: Long? = null
    private var ownerAccount: String? = null
    private var ownerClosed = false

    /** The seats that have stored nothing yet and still may. */
    private val fresh = HashSet<Long>()

    /** The number of a new seat, which owns nothing yet. */
    fun newSeat(): Long =
        synchronized(lock) {
            lastSeat += 1
            fresh += lastSeat
            lastSeat
        }

    /**
     * Ends the writing of [seat]: its sign-in expired, or its sign-in attempt was given up. An
     * owner stays the owner, for [clearLogin] and [signOut].
     */
    fun close(seat: Long) {
        synchronized(lock) {
            fresh -= seat
            if (owner == seat) ownerClosed = true
        }
    }

    /** Whether the files are those of [seat], also when it is closed. */
    fun owns(seat: Long): Boolean = synchronized(lock) { owner == seat }

    /**
     * Reads the stored sign-in at the start of the app and makes the new [seat] its owner. Nobody
     * else may own the files yet. The owner can read it again, for another try at [forget].
     */
    @WorkerThread
    fun readLogin(seat: Long): VaultRead<StoredLogin> =
        synchronized(lock) {
            check(owner == seat || (owner == null && seat in fresh)) { "the files are not for this seat" }
            val read = read(LOGIN, HubSecretLayout::login)
            if (owner == null && read is VaultRead.Found) own(seat, read.value.accountId)
            read
        }

    /**
     * Stores the sign-in of [seat], which has [accountId] and [refreshToken]. The first one of a new
     * seat takes the files over from any owner, and deletes the data key of another account before.
     * [refreshToken] belongs to the caller, who clears it.
     */
    @WorkerThread
    fun saveLogin(
        seat: Long,
        accountId: String,
        refreshToken: ByteArray,
    ): LoginStore =
        synchronized(lock) {
            when {
                seat in fresh -> {
                    val inTheWay = dropSlotKeyOfAnother(accountId)
                    if (inTheWay != null) return inTheWay
                }

                owner != seat || ownerClosed -> {
                    return LoginStore.Refused
                }
            }
            val stored = write(LOGIN, HubSecretLayout.login(accountId, refreshToken))
            if (stored == LoginStore.Stored) own(seat, accountId)
            stored
        }

    /**
     * Deletes the stored sign-in because the Hub refused it; false when it is still there. For a
     * [seat] that does not own the files it does nothing and returns true.
     */
    @WorkerThread
    fun clearLogin(seat: Long): Boolean = synchronized(lock) { owner != seat || delete(LOGIN) }

    /**
     * Reads the data key of the owner [seat]; [VaultRead.Missing] for any other. A key of another
     * account is deleted. Whether the key fits the key state is known only once that was read
     * ([StoredSlotKey.isFor]); when it does not, [deleteSlotKey] is next.
     */
    @WorkerThread
    fun readSlotKey(seat: Long): VaultRead<StoredSlotKey> =
        synchronized(lock) {
            val account = ownerAccount
            if (owner != seat || account == null) return VaultRead.Missing
            val read = read(SLOT_KEY, HubSecretLayout::slotKey)
            if (read !is VaultRead.Found || read.value.isOf(account)) return read
            read.value.close()
            if (delete(SLOT_KEY)) VaultRead.Missing else VaultRead.Failed
        }

    /**
     * Tries to read the data key for nobody, whoever owns it: whether a sign-in that was refused with
     * [LoginStore.SlotKeyLocked] or [LoginStore.SlotKeyUnread] could be stored now. The key is
     * cleared at once. It changes no owner, and deletes only what cannot be read any more.
     */
    @WorkerThread
    fun probeSlotKey(): VaultRead<Unit> =
        synchronized(lock) {
            read(SLOT_KEY) { HubSecretLayout.slotKey(it)?.close() }
        }

    /**
     * Stores [key], the data key under the key state with [fingerprint], for the owner [seat]. The
     * old key is deleted first, so a failure never leaves it behind the new key state. False when
     * the new one is not on the device; the app goes on with the one in memory, and asks for the
     * passphrase at its next start. [key] belongs to the caller, who clears it.
     */
    @WorkerThread
    fun saveSlotKey(
        seat: Long,
        fingerprint: ByteArray,
        key: ByteArray,
    ): Boolean =
        synchronized(lock) {
            val account = ownerAccount
            if (owner != seat || ownerClosed || account == null || !delete(SLOT_KEY)) return false
            write(SLOT_KEY, HubSecretLayout.slotKey(account, fingerprint, key)) == LoginStore.Stored
        }

    /**
     * Deletes the data key of the owner [seat]; false when it is still there. For a seat that does
     * not own the files it does nothing and returns true.
     */
    @WorkerThread
    fun deleteSlotKey(seat: Long): Boolean = synchronized(lock) { owner != seat || delete(SLOT_KEY) }

    /**
     * Deletes the data key and then the sign-in of the owner [seat], also when it is closed or its
     * sign-in is gone already. It stops at the first that cannot be deleted, and can be called
     * again. After [SignOut.Done] nothing the seat still does reaches the files.
     */
    @WorkerThread
    fun signOut(seat: Long): SignOut =
        synchronized(lock) {
            when {
                owner != seat -> {
                    SignOut.NotOwner
                }

                !delete(SLOT_KEY) -> {
                    SignOut.SlotKeyLeft
                }

                !delete(LOGIN) -> {
                    SignOut.LoginLeft
                }

                else -> {
                    owner = null
                    ownerAccount = null
                    SignOut.Done
                }
            }
        }

    /**
     * Deletes both files like [signOut], also when nobody owns them: a data key can be left without
     * a sign-in, and then [readLogin] made no owner. For deleting a damaged record, before the
     * record itself. [SignOut.NotOwner] when a seat other than [seat] owns them.
     */
    @WorkerThread
    fun forget(seat: Long): SignOut =
        synchronized(lock) {
            val nobodys = owner == null
            if (nobodys) owner = seat
            val end = signOut(seat)
            if (nobodys) owner = null
            end
        }

    private fun own(
        seat: Long,
        accountId: String,
    ) {
        fresh -= seat
        owner = seat
        ownerAccount = accountId
        ownerClosed = false
    }

    /** Makes room for the sign-in of [accountId]; says why the sign-in cannot be stored, or null. */
    private fun dropSlotKeyOfAnother(accountId: String): LoginStore? =
        when (val read = read(SLOT_KEY, HubSecretLayout::slotKey)) {
            is VaultRead.Found -> {
                val same = read.value.use { it.isOf(accountId) }
                if (same || delete(SLOT_KEY)) null else LoginStore.Failed
            }

            VaultRead.Missing,
            VaultRead.KeyLost,
            -> {
                null
            }

            // Whose key it is cannot be told, and it may be read again later.
            VaultRead.Locked -> {
                LoginStore.SlotKeyLocked
            }

            VaultRead.Failed -> {
                LoginStore.SlotKeyUnread
            }
        }

    private fun <T : Any> read(
        name: String,
        parse: (ByteArray) -> T?,
    ): VaultRead<T> {
        val content =
            try {
                secrets.load(name) ?: return VaultRead.Missing
            } catch (e: KeyVaultException) {
                log("$name could not be read: ${e.kind}")
                return unreadable(name, e.kind)
            } catch (e: Exception) {
                log("$name could not be read: ${e.javaClass.simpleName}")
                return VaultRead.Failed
            }
        val value =
            try {
                parse(content)
            } finally {
                content.fill(0)
            }
        return if (value != null) VaultRead.Found(value) else damaged(name)
    }

    private fun unreadable(
        name: String,
        kind: KeyVaultException.Kind,
    ): VaultRead<Nothing> =
        when (kind) {
            KeyVaultException.Kind.KeyMissing,
            KeyVaultException.Kind.KeyInvalidated,
            -> {
                keyLost()
            }

            KeyVaultException.Kind.BadFormat,
            KeyVaultException.Kind.Unauthentic,
            KeyVaultException.Kind.TooLarge,
            -> {
                damaged(name)
            }

            KeyVaultException.Kind.Keystore -> {
                VaultRead.Locked
            }

            KeyVaultException.Kind.InvalidName,
            KeyVaultException.Kind.Storage,
            -> {
                VaultRead.Failed
            }
        }

    private fun damaged(name: String): VaultRead<Nothing> = if (delete(name)) VaultRead.Missing else VaultRead.Failed

    private fun keyLost(): VaultRead<Nothing> {
        val gone = delete(SLOT_KEY) && delete(LOGIN) && attempt("the Keystore key") { secrets.deleteKeystoreKey() }
        return if (gone) VaultRead.KeyLost else VaultRead.Failed
    }

    /** Writes [content] as [name] and clears it. */
    private fun write(
        name: String,
        content: ByteArray,
    ): LoginStore =
        try {
            secrets.replace(name, content)
            LoginStore.Stored
        } catch (e: KeyVaultException) {
            log("$name could not be written: ${e.kind}")
            if (e.kind == KeyVaultException.Kind.Keystore) LoginStore.Locked else LoginStore.Failed
        } catch (e: Exception) {
            log("$name could not be written: ${e.javaClass.simpleName}")
            LoginStore.Failed
        } finally {
            content.fill(0)
        }

    /** Whether [name] is gone now. */
    private fun delete(name: String): Boolean = attempt(name) { secrets.delete(name) }

    private inline fun attempt(
        what: String,
        delete: () -> Unit,
    ): Boolean =
        try {
            delete()
            true
        } catch (e: KeyVaultException) {
            log("$what could not be deleted: ${e.kind}")
            false
        } catch (e: Exception) {
            log("$what could not be deleted: ${e.javaClass.simpleName}")
            false
        }

    companion object {
        /** The name of the wrapped sign-in. */
        const val LOGIN = "login"

        /** The name of the wrapped data key. */
        const val SLOT_KEY = "slot-key"

        private const val TAG = "HubVault"

        /** The folder of the Hub at [address] (`HubClient.address()`), in the no-backup folder. */
        fun folder(
            context: Context,
            address: String,
        ): File = File(File(context.noBackupFilesDir, "hub"), hash(address))

        /** The Keystore alias of the Hub at [address]. */
        fun alias(address: String): String = "tasty-hub-${hash(address)}"

        /** The vault of the Hub at [address]; make one for the process. */
        fun forHub(
            context: Context,
            address: String,
        ): HubVault = HubVault(KeyVaultSecrets(KeyVault(folder(context, address), alias(address))))

        /** 16 hex digits of the SHA-256 of [address]. */
        private fun hash(address: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(address.toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(Locale.ROOT, it) }
    }
}

/** The [HubSecrets] in a [KeyVault]. */
internal class KeyVaultSecrets(
    private val vault: KeyVault,
) : HubSecrets {
    override fun load(name: String): ByteArray? = vault.load(name)

    override fun replace(
        name: String,
        secret: ByteArray,
    ) = vault.replace(name, secret)

    override fun delete(name: String) {
        // Also a removal that a power loss may undo: the token was revoked, and a key that comes back
        // does not fit the key state.
        vault.delete(name)
    }

    override fun deleteKeystoreKey() = vault.deleteKeystoreKey()
}

/**
 * The bytes in the wrapped files. Both begin with the version 1 (1 byte), the length of the account
 * id (1 byte) and the account id (ASCII). The refresh token follows in `login`; the fingerprint of
 * the key state and the data key, 32 bytes each, in `slot-key`.
 */
internal object HubSecretLayout {
    private const val VERSION: Byte = 1
    private const val HEAD = 2

    /** The bytes of a SHA-256 and of a data key. */
    const val KEY_LEN = 32

    /** The hyphenated form of a UUID, in lower case, as the Hub client gives an account id. */
    private val UUID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    fun isAccountId(text: String): Boolean = UUID.matches(text)

    fun login(
        accountId: String,
        refreshToken: ByteArray,
    ): ByteArray = join(accountId, refreshToken)

    fun slotKey(
        accountId: String,
        fingerprint: ByteArray,
        key: ByteArray,
    ): ByteArray {
        require(fingerprint.size == KEY_LEN && key.size == KEY_LEN) { "a fingerprint and a key have $KEY_LEN bytes" }
        return join(accountId, fingerprint, key)
    }

    /** The sign-in in [content]; null when it does not have the form. */
    fun login(content: ByteArray): StoredLogin? {
        val account = account(content) ?: return null
        val start = HEAD + account.length
        if (content.size == start) return null
        return StoredLogin(account, content.copyOfRange(start, content.size))
    }

    /** The data key in [content]; null when it does not have the form. */
    fun slotKey(content: ByteArray): StoredSlotKey? {
        val account = account(content) ?: return null
        val start = HEAD + account.length
        if (content.size != start + 2 * KEY_LEN) return null
        return StoredSlotKey(
            account,
            content.copyOfRange(start, start + KEY_LEN),
            content.copyOfRange(start + KEY_LEN, content.size),
        )
    }

    private fun account(content: ByteArray): String? {
        if (content.size < HEAD || content[0] != VERSION) return null
        val end = HEAD + content[1].toInt()
        if (end !in HEAD..content.size) return null
        return String(content, HEAD, end - HEAD, Charsets.US_ASCII).takeIf(::isAccountId)
    }

    private fun join(
        accountId: String,
        vararg parts: ByteArray,
    ): ByteArray {
        require(isAccountId(accountId)) { "an account id is a UUID" }
        val account = accountId.toByteArray(Charsets.US_ASCII)
        val content = ByteArray(HEAD + account.size + parts.sumOf { it.size })
        content[0] = VERSION
        content[1] = account.size.toByte()
        account.copyInto(content, HEAD)
        var at = HEAD + account.size
        for (part in parts) {
            part.copyInto(content, at)
            at += part.size
        }
        return content
    }
}
