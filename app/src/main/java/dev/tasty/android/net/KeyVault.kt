package dev.tasty.android.net

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.WorkerThread
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.WrappedKeyException
import dev.tasty.android.core.wrappedKeyCheckName
import dev.tasty.android.core.wrappedKeyDelete
import dev.tasty.android.core.wrappedKeyGet
import dev.tasty.android.core.wrappedKeyList
import dev.tasty.android.core.wrappedKeyPutIfAbsent
import dev.tasty.android.core.wrappedKeyReplace
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The app's private keys, each wrapped with one Android Keystore AES-256-GCM key and kept as a
 * file `<name>.wrapped` in [dir]. No plaintext private key file is ever written. The vault does
 * not read what it wraps: a key locked with a passphrase is wrapped as it is.
 *
 * A name is 1 to 64 of `A-Z`, `a-z`, `0-9`, `_` and `-`.
 *
 * A wrapped file is, in order:
 * - the magic `TSKV` (4 bytes) and the format version `1` (1 byte),
 * - the IV length (1 byte, always 12) and the IV the Keystore chose,
 * - the AES-GCM ciphertext followed by its 16-byte tag.
 *
 * The additional authenticated data is the magic, the version and the UTF-8 name, so a file
 * copied or renamed to another name does not unwrap.
 *
 * The Keystore key under [alias] is created on the first [store] or [replace] and used from then on. It needs
 * no user authentication. A file whose Keystore key is gone or no longer unwraps it is reported
 * with a [KeyVaultException] and kept: the user makes or imports the key again.
 *
 * Each name has a change count in the process ([generation]): it goes up when [store] inserts a
 * key under the name, when [replace] writes one and when [delete] removes one, in the same lock as
 * the file change, and the
 * change listeners ([addChangeListener]) are called in that lock too, once for each change. A
 * removal whose folder could not be synced after it is counted too: the key is gone. All vaults
 * over one folder share the counts, also when their paths spell the folder differently (by its
 * canonical path).
 *
 * The calls read and write files and use the Keystore, so they must not run on the UI thread.
 */
class KeyVault internal constructor(
    private val dir: File,
    private val alias: String,
    private val deleteFile: (dir: String, name: String) -> FileChange,
) {
    constructor(dir: File, alias: String = APP_ALIAS) : this(dir, alias, ::wrappedKeyDelete)

    /** The result of [delete]. An error thrown instead means the key is still there. */
    sealed interface Removal {
        /** Whether the key is gone now that was there. */
        val removed: Boolean

        /** The name had no key. Nothing was counted. */
        data object Unchanged : Removal {
            override val removed: Boolean = false
        }

        /** The key is gone, and its folder synced after it. */
        data object Removed : Removal {
            override val removed: Boolean = true
        }

        /**
         * The key is gone, but its folder could not be synced after it, so a power loss soon after
         * may bring it back. The removal was counted and told as one.
         */
        class RemovedUnsynced(
            val failure: KeyVaultException,
        ) : Removal {
            override val removed: Boolean = true

            override fun toString(): String = "RemovedUnsynced"
        }
    }

    /** The result of [store]. */
    enum class StoreResult {
        /** This call stored the secret. */
        Inserted,

        /** The name already had a key. It was not changed. */
        Exists,
    }

    /**
     * Wraps [secret] and stores it as [name] unless the name has a key; an existing key is never
     * replaced. Of several first calls for one name only one gets [StoreResult.Inserted].
     *
     * [secret] belongs to the caller and is not cleared; clear it when done with it.
     *
     * [admit] decides in the change lock, after the secret is wrapped, whether the file is
     * written: it calls `insert` (once) and returns what that gave to go on, returns false
     * without calling it to leave the name as it is ([StoreResult.Exists]), or throws to refuse.
     * Whatever lock it holds while it calls `insert` is held over the write; it may take the
     * profile lock (the lock order at [KeyNames]).
     *
     * @throws KeyVaultException when the name is invalid, the secret is longer than
     *   [MAX_SECRET_LEN], the Keystore fails or the file cannot be written.
     */
    @WorkerThread
    fun store(
        name: String,
        secret: ByteArray,
        admit: (insert: () -> Boolean) -> Boolean = { it() },
    ): StoreResult {
        val wrapped = wrap(name, secret)
        val inserted =
            changing(name) { admit { files { wrappedKeyPutIfAbsent(dir.absolutePath, name, wrapped) } } }
        return if (inserted) StoreResult.Inserted else StoreResult.Exists
    }

    /**
     * Wraps [secret] and stores it as [name], over the key the name may have. For a secret that
     * changes under one name; a key a person made is only ever stored with [store].
     *
     * The new file takes the place of the old one in one step, so after an error the name has what
     * it had. It also returns normally when the folder could not be synced afterwards: the new
     * secret is there, and only a power loss soon after may bring the old one back.
     *
     * [secret] belongs to the caller and is not cleared; clear it when done with it.
     *
     * @throws KeyVaultException as [store] does.
     */
    @WorkerThread
    fun replace(
        name: String,
        secret: ByteArray,
    ) {
        val wrapped = wrap(name, secret)
        changing(name) { files { wrappedKeyReplace(dir.absolutePath, name, wrapped) } != FileChange.Unchanged }
    }

    /** The file content of [name] that holds [secret]. */
    private fun wrap(
        name: String,
        secret: ByteArray,
    ): ByteArray {
        checkName(name)
        if (secret.size > MAX_SECRET_LEN) {
            throw KeyVaultException(
                KeyVaultException.Kind.TooLarge,
                "a secret of ${secret.size} bytes is longer than $MAX_SECRET_LEN bytes",
            )
        }
        val cipher = keystoreCall { Cipher.getInstance(TRANSFORMATION) }
        keystoreCall {
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(aad(name))
        }
        val iv = cipher.iv
        if (iv == null || iv.size != IV_LEN) {
            throw KeyVaultException(
                KeyVaultException.Kind.Keystore,
                "the Keystore chose an IV of ${iv?.size ?: 0} bytes, not $IV_LEN",
            )
        }
        val ciphertext = keystoreCall { cipher.doFinal(secret) }
        val wrapped = ByteArray(HEADER_LEN + ciphertext.size)
        MAGIC.copyInto(wrapped)
        wrapped[MAGIC.size] = VERSION
        wrapped[MAGIC.size + 1] = IV_LEN.toByte()
        iv.copyInto(wrapped, MAGIC.size + 2)
        ciphertext.copyInto(wrapped, HEADER_LEN)
        return wrapped
    }

    /**
     * Unwraps the key [name], or returns null when it has none.
     *
     * The returned bytes belong to the caller, who should clear them (`fill(0)`) as soon as they
     * are handed on; [useSecret] does that. The vault keeps no other copy.
     *
     * @throws KeyVaultException when the file cannot be read or unwrapped. The file is kept.
     */
    @WorkerThread
    fun load(name: String): ByteArray? {
        checkName(name)
        val wrapped = files { wrappedKeyGet(dir.absolutePath, name) } ?: return null
        if (wrapped.size < HEADER_LEN + TAG_LEN ||
            !wrapped.copyOfRange(0, MAGIC.size).contentEquals(MAGIC) ||
            wrapped[MAGIC.size] != VERSION ||
            wrapped[MAGIC.size + 1].toInt() != IV_LEN
        ) {
            throw KeyVaultException(
                KeyVaultException.Kind.BadFormat,
                "the wrapped key $name does not have the vault format",
            )
        }
        val key =
            keystoreCall { keyStore().getKey(alias, null) as SecretKey? }
                ?: throw KeyVaultException(
                    KeyVaultException.Kind.KeyMissing,
                    "the Keystore key $alias that wraps $name is gone",
                )
        val cipher = keystoreCall { Cipher.getInstance(TRANSFORMATION) }
        try {
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(TAG_LEN * 8, wrapped, MAGIC.size + 2, IV_LEN),
            )
            cipher.updateAAD(aad(name))
            return cipher.doFinal(wrapped, HEADER_LEN, wrapped.size - HEADER_LEN)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw KeyVaultException(
                KeyVaultException.Kind.KeyInvalidated,
                "the Keystore key $alias that wraps $name is invalidated",
                e,
            )
        } catch (e: AEADBadTagException) {
            throw KeyVaultException(
                KeyVaultException.Kind.Unauthentic,
                "the wrapped key $name does not unwrap: changed, moved from another name or " +
                    "wrapped by another Keystore key",
                e,
            )
        } catch (e: GeneralSecurityException) {
            throw KeyVaultException(KeyVaultException.Kind.Keystore, "cannot unwrap $name: $e", e)
        } catch (e: ProviderException) {
            throw KeyVaultException(KeyVaultException.Kind.Keystore, "cannot unwrap $name: $e", e)
        }
    }

    /**
     * Unwraps the key [name], passes it to [block] and clears it afterwards, also when [block]
     * throws. Returns null without calling [block] when the name has no key.
     *
     * @throws KeyVaultException as [load] does.
     */
    @WorkerThread
    inline fun <T> useSecret(
        name: String,
        block: (ByteArray) -> T,
    ): T? {
        val secret = load(name) ?: return null
        try {
            return block(secret)
        } finally {
            secret.fill(0)
        }
    }

    /**
     * The names of the stored keys, sorted.
     *
     * @throws KeyVaultException when the folder cannot be listed.
     */
    @WorkerThread
    fun list(): List<String> = files { wrappedKeyList(dir.absolutePath) }

    /**
     * Deletes the key [name] and tells what happened: no key, removed, or removed with its folder
     * not synced after it. Each removal is counted once and told to the listeners once, in the
     * change lock; a name with no key changes no count. The Keystore key stays: it wraps the
     * other names.
     *
     * @throws KeyVaultException when the name is invalid or the file cannot be deleted; then the
     *   key is still there.
     */
    @WorkerThread
    fun delete(name: String): Removal {
        checkName(name)
        return withChangeLock {
            val removal =
                when (val change = files { deleteFile(dir.absolutePath, name) }) {
                    FileChange.Unchanged -> {
                        Removal.Unchanged
                    }

                    FileChange.Published -> {
                        Removal.Removed
                    }

                    is FileChange.PublishedUnsynced -> {
                        Removal.RemovedUnsynced(KeyVaultException(KeyVaultException.Kind.Storage, change.reason))
                    }
                }
            if (removal.removed) countLocked(name)
            removal
        }
    }

    /**
     * Deletes the Keystore key under [alias], also one that was invalidated and cannot be replaced
     * otherwise. Every file it wrapped is lost, so delete those first. The next [store] or
     * [replace] makes a new one.
     *
     * @throws KeyVaultException when the Keystore fails.
     */
    @WorkerThread
    fun deleteKeystoreKey() = synchronized(KEY_LOCK) { keystoreCall { keyStore().deleteEntry(alias) } }

    /**
     * The change count of [name] in this folder: how many times this process inserted, replaced or
     * deleted a key under it. Read it under [withChangeLock] to compare it with the files.
     */
    fun generation(name: String): Long = withChangeLock { changes().generations[name] ?: 0L }

    /**
     * Runs [block] in the lock that [store], [replace] and [delete] change the files and the counts in, so no
     * change of this process happens meanwhile. It must not wait on anything slow.
     */
    fun <T> withChangeLock(block: () -> T): T = synchronized(CHANGE_LOCK) { block() }

    /**
     * Calls [listener] with the name after each inserted, replaced or deleted key of this folder, in the
     * change lock. A listener that throws does not stop the change or the other listeners.
     */
    fun addChangeListener(listener: (String) -> Unit) {
        withChangeLock { changes().listeners.add(listener) }
    }

    /** Stops calling [listener]. */
    fun removeChangeListener(listener: (String) -> Unit) {
        withChangeLock { changes().listeners.remove(listener) }
    }

    /** The number of change listeners of this folder in this process; for tests. */
    internal val changeListenerCount: Int get() = withChangeLock { changes().listeners.size }

    /** Runs the file change [block] of [name] in the change lock; when it changed, counts it. */
    private fun changing(
        name: String,
        block: () -> Boolean,
    ): Boolean =
        withChangeLock {
            val changed = block()
            if (changed) countLocked(name)
            changed
        }

    /** Counts a change of [name] and tells the listeners; in the change lock. */
    private fun countLocked(name: String) {
        val changes = changes()
        changes.generations[name] = (changes.generations[name] ?: 0L) + 1
        for (listener in changes.listeners.toList()) {
            try {
                listener(name)
            } catch (_: Exception) {
                // The key is changed already; the other listeners still hear of it.
            }
        }
    }

    private fun changes(): Changes = CHANGES.getOrPut(folderKey()) { Changes() }

    /** The folder's canonical path; its normalized absolute path when that cannot be read. */
    private fun folderKey(): String =
        try {
            dir.canonicalPath
        } catch (_: IOException) {
            dir.absoluteFile.normalize().path
        }

    /** The change counts and listeners of one folder. */
    private class Changes {
        val generations = HashMap<String, Long>()
        val listeners = mutableListOf<(String) -> Unit>()
    }

    /**
     * Refuses a bad [name] with the file store's own rule, before anything touches the Keystore:
     * a bad name must not create the wrapping key, and must not hide behind a Keystore failure.
     */
    private fun checkName(name: String) = files { wrappedKeyCheckName(name) }

    /**
     * The Keystore key under [alias], created when missing. Creation is serialized in the
     * process: two calls generating under one alias would each replace the other's key and make
     * the files wrapped by the first unreadable.
     */
    private fun getOrCreateKey(): SecretKey =
        synchronized(KEY_LOCK) {
            (keyStore().getKey(alias, null) as SecretKey?) ?: generateKey()
        }

    private fun generateKey(): SecretKey {
        val spec =
            KeyGenParameterSpec
                .Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(KEY_BITS)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                // The Keystore chooses every IV, so an IV is never reused by mistake.
                .setRandomizedEncryptionRequired(true)
                // Not asked at each connection; whether to require it is not decided yet.
                .setUserAuthenticationRequired(false)
                // No StrongBox: devices differ in whether they have it and in what it supports,
                // and a key that only some devices can make would split the behaviour.
                .build()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(spec)
        return generator.generateKey()
    }

    /** The additional authenticated data of [name]: magic, version and the UTF-8 name. */
    private fun aad(name: String): ByteArray = MAGIC + VERSION + name.toByteArray(Charsets.UTF_8)

    /** Runs a Keystore call, reporting its failures as [KeyVaultException.Kind.Keystore]. */
    private inline fun <T> keystoreCall(block: () -> T): T =
        try {
            block()
        } catch (e: GeneralSecurityException) {
            throw KeyVaultException(KeyVaultException.Kind.Keystore, "Keystore failed: $e", e)
        } catch (e: ProviderException) {
            throw KeyVaultException(KeyVaultException.Kind.Keystore, "Keystore failed: $e", e)
        } catch (e: IOException) {
            // KeyStore.load reports a broken Keystore as an IOException.
            throw KeyVaultException(KeyVaultException.Kind.Keystore, "Keystore failed: $e", e)
        }

    /** Runs a file store call, reporting its failures as a [KeyVaultException]. */
    private inline fun <T> files(block: () -> T): T =
        try {
            block()
        } catch (e: WrappedKeyException) {
            val kind =
                when (e) {
                    is WrappedKeyException.InvalidName -> KeyVaultException.Kind.InvalidName

                    is WrappedKeyException.TooLarge -> KeyVaultException.Kind.TooLarge

                    is WrappedKeyException.Io,
                    is WrappedKeyException.Unsupported,
                    -> KeyVaultException.Kind.Storage
                }
            throw KeyVaultException(kind, e.message ?: e.toString(), e)
        }

    companion object {
        /** The folder under [Context.getNoBackupFilesDir] that holds the wrapped keys. */
        const val DIR_NAME = "keys"

        /** The Keystore alias of the app's wrapping key. */
        const val APP_ALIAS = "tasty-key-vault"

        /** The longest secret, so the wrapped file stays within the 64 KiB the store takes. */
        const val MAX_SECRET_LEN = 64 * 1024 - 4 - 1 - 1 - 12 - 16

        private const val KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_BITS = 256
        private const val IV_LEN = 12
        private const val TAG_LEN = 16
        private const val VERSION: Byte = 1
        private val MAGIC = "TSKV".toByteArray(Charsets.US_ASCII)
        private val HEADER_LEN = MAGIC.size + 1 + 1 + IV_LEN
        private val KEY_LOCK = Any()

        /**
         * The lock of every file change and its count, for all folders. It is the first in the
         * lock order of keys and profiles ([KeyNames]): the profile lock may be taken in it, and
         * it is never taken in the profile lock.
         */
        private val CHANGE_LOCK = Any()

        /** The changes of each folder, by canonical path; read and written in [CHANGE_LOCK]. */
        private val CHANGES = HashMap<String, Changes>()

        private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

        /**
         * The wrapped keys of this app install, under the no-backup files folder, so they are
         * never part of a cloud backup or a device transfer (the Keystore key would not travel
         * with them anyway).
         */
        fun forApp(context: Context): KeyVault = KeyVault(File(context.noBackupFilesDir, DIR_NAME))
    }
}

/** Why the [KeyVault] failed. Branch on [kind]. */
class KeyVaultException(
    val kind: Kind,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    enum class Kind {
        /** The name is not 1 to 64 of `A-Z`, `a-z`, `0-9`, `_` and `-`. */
        InvalidName,

        /** The secret, or the stored file, is too long. */
        TooLarge,

        /** The file does not start with the vault header. It was kept. */
        BadFormat,

        /** The Keystore key that wraps the file is gone. The file was kept. */
        KeyMissing,

        /** The Keystore key that wraps the file was invalidated. The file was kept. */
        KeyInvalidated,

        /**
         * The file does not unwrap: it was changed, moved from another name, or wrapped by a
         * Keystore key that has since been replaced. The file was kept.
         */
        Unauthentic,

        /** Another Keystore failure. */
        Keystore,

        /** The file could not be read, written, listed or deleted. */
        Storage,
    }
}
