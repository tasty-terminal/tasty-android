package dev.tasty.android.net

import android.content.Context
import androidx.annotation.WorkerThread
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.SshFileException
import dev.tasty.android.core.SshKeyException
import dev.tasty.android.core.WrappedKeyException
import dev.tasty.android.core.makeEd25519Key
import dev.tasty.android.core.opensshPublicLine
import dev.tasty.android.core.wrappedKeyCheckName
import java.io.InputStream

/**
 * The app's SSH user keys: the private key wrapped in [vault] and the public key line in
 * [folder] (`<name>.pub`), under one name. No plaintext private key file is ever written.
 *
 * A key is either made here (Ed25519, stored as the text of an OpenSSH private key file without
 * a passphrase) or imported as the bytes of a private key file, stored as they are. A key locked
 * with a passphrase stays locked; the passphrase is asked when the key is used and never stored.
 *
 * The wrapped key is stored first, then the public key file. When the second step fails, or the
 * public key file is missing or holds anything else than the stored key's line, [publicLine]
 * writes it again from the stored key; [make] and [importKey] do that when the name already has
 * a key.
 *
 * Private key bytes are cleared once they are wrapped or read, on every way out. This is best
 * effort: the key bytes cross to the Rust core when a key is made and when its public key is read,
 * and UniFFI copies them into buffers of its own on the way (on both sides of the boundary) that
 * it frees without clearing. Only the arrays this class holds are cleared.
 *
 * A key of a name being deleted ([KeyNames]) is neither made nor imported: [make] and
 * [importKey] throw [KeyNameBusyException], and a delete of the name that begins meanwhile waits
 * until they return. A key is deleted through [SshConnections.deleteKey], with this class as its
 * [KeyFiles].
 *
 * A name that has no key but that a profile of [profiles] still names gets no new key either:
 * [make] and [importKey] throw [KeyNameInUseException], so a profile left pointing at a deleted
 * key never gets a key it did not choose. The check and the write of the key are one hold of the
 * profile lock, so no profile save adds the name between them.
 *
 * The calls use the Keystore and read and write files, so they must not run on the UI thread.
 * They throw [KeyVaultException] from the vault, [SshFileException] from the folder, and the
 * errors listed on each call.
 */
class SshKeys internal constructor(
    private val vault: KeyVault,
    private val folder: SshFolder,
    private val profiles: SshProfiles,
    private val readLine: (privateKey: ByteArray) -> String?,
) : KeyFiles {
    constructor(vault: KeyVault, folder: SshFolder, profiles: SshProfiles) :
        this(vault, folder, profiles, ::opensshPublicLine)

    /**
     * The names of the stored keys, sorted: what a screen checks a profile's key names against.
     *
     * @throws KeyVaultException when the key folder cannot be listed.
     */
    @WorkerThread
    fun names(): List<String> = vault.list()

    /** The names of the keys being deleted now ([SshConnections.deleteKey]): a screen marks them. */
    fun deleting(): Set<String> = KeyNames.deletingNames()

    /** The result of [make] and [importKey]. */
    data class Added(
        /** Whether this call stored the key, or the name already had one (left unchanged). */
        val stored: KeyVault.StoreResult,
        /**
         * The public key line of the key under the name as [publicLine] gives it, or null when it
         * cannot be read from the key: the key is stored and no public key file is written for it.
         */
        val publicLine: String?,
        /**
         * Why the public key file could not be written, or null when it was written or there is
         * none to write. The key itself is stored (or kept) all the same.
         */
        val publicFailure: SshFileException? = null,
    )

    /**
     * Makes an Ed25519 key with [comment] and stores it as [name] unless the name has a key. The
     * made private key text is cleared right after it is wrapped.
     *
     * @throws SshKeyException when the comment has a control character or is longer than 1024
     *   bytes, or the OS random source fails.
     * @throws KeyNameBusyException when [name] is being deleted.
     * @throws KeyNameInUseException when [name] has no key and a profile still names it.
     * @throws dev.tasty.android.core.SshProfileException when [name] has no key and the profile
     *   file cannot be read.
     */
    @WorkerThread
    fun make(
        name: String,
        comment: String,
    ): Added {
        val made = makeEd25519Key(comment)
        try {
            return KeyNames.whileNotDeleting(name) {
                val stored = storeNew(name, made.privateOpenssh)
                made.privateOpenssh.fill(0)
                when (stored) {
                    KeyVault.StoreResult.Inserted -> {
                        Added(stored, made.publicLine, writePublic(name, made.publicLine))
                    }

                    KeyVault.StoreResult.Exists -> {
                        kept(name)
                    }
                }
            }
        } finally {
            made.privateOpenssh.fill(0)
        }
    }

    /**
     * Stores the bytes of a private key file, as a file picker or a paste gives them, as [name]
     * unless the name has a key. [privateKey] is cleared when this returns or throws.
     *
     * The bytes are checked only as far as [checkImportable] says; the SSH library decides
     * whether it can use the key when it is handed the key. The public key file is written when
     * the public key can be read from the bytes (see [publicLine]).
     *
     * @throws SshKeyImportException when [checkImportable] refuses the bytes.
     * @throws KeyNameBusyException when [name] is being deleted.
     * @throws KeyNameInUseException when [name] has no key and a profile still names it.
     * @throws dev.tasty.android.core.SshProfileException when [name] has no key and the profile
     *   file cannot be read.
     */
    @WorkerThread
    fun importKey(
        name: String,
        privateKey: ByteArray,
    ): Added {
        try {
            checkImportable(privateKey)
            return KeyNames.whileNotDeleting(name) {
                val stored = storeNew(name, privateKey)
                if (stored == KeyVault.StoreResult.Exists) {
                    kept(name)
                } else {
                    val line = opensshPublicLine(privateKey)
                    Added(stored, line, line?.let { writePublic(name, it) })
                }
            }
        } finally {
            privateKey.fill(0)
        }
    }

    /** Writes the public key file of a key just stored; the failure, or null when it was written. */
    private fun writePublic(
        name: String,
        line: String,
    ): SshFileException? =
        try {
            folder.writePublicKey(name, line)
            null
        } catch (failure: SshFileException) {
            failure
        }

    /** The result for a name that already had a key: kept, with its public key file as [publicLine] leaves it. */
    private fun kept(name: String): Added =
        try {
            Added(KeyVault.StoreResult.Exists, publicLine(name))
        } catch (failure: SshFileException) {
            Added(KeyVault.StoreResult.Exists, null, failure)
        }

    /**
     * Stores [secret] as [name] unless the name has a key. A name without a key is given one only
     * while no profile names it; that check and the write are in the vault's change lock and the
     * profile lock, in that order.
     */
    private fun storeNew(
        name: String,
        secret: ByteArray,
    ): KeyVault.StoreResult =
        vault.store(name, secret) { insert ->
            if (name in vault.list()) false else profiles.whileKeyUnused(name, insert)
        }

    /**
     * Reads a private key file from [input] (for one, a content URI opened from a file picker)
     * and imports it as [importKey] does. The stream is not closed. A file longer than
     * [KeyVault.MAX_SECRET_LEN] is refused with [KeyVaultException.Kind.TooLarge] after reading
     * one byte past the limit.
     *
     * @throws java.io.IOException when the stream fails.
     */
    @WorkerThread
    fun importKey(
        name: String,
        input: InputStream,
    ): Added {
        // One buffer of the full size, so no growing copy is left behind.
        val buffer = ByteArray(KeyVault.MAX_SECRET_LEN + 1)
        try {
            var length = 0
            while (length < buffer.size) {
                val read = input.read(buffer, length, buffer.size - length)
                if (read < 0) break
                length += read
            }
            if (length > KeyVault.MAX_SECRET_LEN) {
                throw KeyVaultException(
                    KeyVaultException.Kind.TooLarge,
                    "the key file is longer than ${KeyVault.MAX_SECRET_LEN} bytes",
                )
            }
            return importKey(name, buffer.copyOf(length))
        } finally {
            buffer.fill(0)
        }
    }

    /**
     * The public key line of the key [name], read from the stored key, or null when the name has
     * no key or its public key cannot be read from it. A line that was not read from the stored
     * key is never returned.
     *
     * The public key is read when the stored key is the text of an OpenSSH private key file
     * holding one key; that part of the file is not encrypted, so a key locked with a passphrase
     * gives it too, but its comment only when the key is Ed25519 and not locked. A locked key is
     * read when its cipher is one of the OpenSSH AEAD ciphers (chacha20-poly1305, aes128-gcm,
     * aes256-gcm), which put a 16-byte tag after the private part, or another cipher, which puts
     * nothing there; a file with other bytes there gives none. Other formats (PEM, PKCS#8) give
     * none, and then the public key file is not touched: a file left from an earlier key under
     * the name is not returned.
     *
     * The public key file is made to hold exactly the line and a line break: when it is missing,
     * larger than the limit, not UTF-8, more than one line or anything else than the line, it is
     * written again. A file that is a link or not a regular file is not written: that throws
     * [SshFileException.Io].
     *
     * The file is checked and written in the vault's change lock, and only while the name's change
     * count ([KeyVault.generation]) is the one read before the key: when the key was deleted or
     * another key was stored under the name meanwhile, nothing is written for the key read
     * before, and the name is read again. So a deleted key's public key file is not brought back
     * and a new key's file is not written over with the old line.
     *
     * This unwraps the private key each time.
     */
    @WorkerThread
    fun publicLine(name: String): String? {
        while (true) {
            val seen = vault.generation(name)
            val line = vault.useSecret(name) { readLine(it) } ?: return null
            val current =
                vault.withChangeLock {
                    if (vault.generation(name) != seen) {
                        false
                    } else {
                        val written =
                            try {
                                folder.readPublicKey(name)
                            } catch (e: SshFileException.InvalidContent) {
                                null
                            } catch (e: SshFileException.TooLarge) {
                                null
                            }
                        if (written != line) folder.writePublicKey(name, line)
                        true
                    }
                }
            if (current) return line
        }
    }

    /** Deletes the wrapped key [name]; for [SshConnections.deleteKey] only. */
    @WorkerThread
    override fun deleteKey(name: String): KeyVault.Removal = vault.delete(name)

    /** Deletes the public key file of [name]; for [SshConnections.deleteKey] only. */
    @WorkerThread
    override fun deletePublicKey(name: String): FileChange = folder.removePublicKey(name)

    companion object {
        /**
         * Whether [name] is a key name the store takes: 1 to 64 letters, digits, `_` or `-`. A
         * screen checks it as the name is typed; [make] and [importKey] refuse a bad one anyway.
         */
        fun isKeyName(name: String): Boolean =
            try {
                wrappedKeyCheckName(name)
                true
            } catch (_: WrappedKeyException) {
                false
            }

        /** The first line of a PuTTY private key file (`PuTTY-User-Key-File-2:` or `-3:`). */
        private val PUTTY_MAGIC = "PuTTY-User-Key-File-".toByteArray(Charsets.US_ASCII)

        /** The white space skipped before the PuTTY check. */
        private const val ASCII_SPACE = " \t\r\n"

        /**
         * Refuses bytes that cannot be a private key the SSH library reads. The rule, and all of
         * it:
         * - empty bytes are [SshKeyImportException.Kind.Empty];
         * - bytes that are not valid UTF-8 are [SshKeyImportException.Kind.NotText]: the library
         *   takes private key files as text (OpenSSH, PEM and PKCS#8, also encrypted);
         * - text whose first characters after spaces, tabs and line breaks are `PuTTY-User-Key-File-` is
         *   [SshKeyImportException.Kind.Unsupported]: the library does not read PuTTY keys.
         *
         * Anything else is accepted and stored as it is; the library decides when it is handed
         * the key, and refuses there what it does not read.
         */
        fun checkImportable(privateKey: ByteArray) {
            if (privateKey.isEmpty()) {
                throw SshKeyImportException(SshKeyImportException.Kind.Empty, "the key file is empty")
            }
            // Both checks read the bytes in place: a decoded or copied part would be a copy of the
            // secret that nothing clears.
            if (!isUtf8(privateKey)) {
                throw SshKeyImportException(SshKeyImportException.Kind.NotText, "the key file is not UTF-8 text")
            }
            var start = 0
            while (start < privateKey.size && privateKey[start].toInt().toChar() in ASCII_SPACE) start++
            val isPutty =
                privateKey.size - start >= PUTTY_MAGIC.size &&
                    PUTTY_MAGIC.indices.all { privateKey[start + it] == PUTTY_MAGIC[it] }
            if (isPutty) {
                throw SshKeyImportException(
                    SshKeyImportException.Kind.Unsupported,
                    "PuTTY key files are not supported; convert the key to the OpenSSH format",
                )
            }
        }

        /**
         * Whether [bytes] are well-formed UTF-8 (RFC 3629): no stray continuation byte, no
         * truncated sequence, no overlong form, no surrogate and nothing above U+10FFFF. Reads
         * the bytes in place.
         */
        internal fun isUtf8(bytes: ByteArray): Boolean {
            var i = 0
            while (i < bytes.size) {
                val lead = bytes[i].toInt() and 0xff
                if (lead < 0x80) {
                    i++
                    continue
                }
                // The number of continuation bytes, and the range the second byte must fall in.
                val (count, low, high) =
                    when (lead) {
                        in 0xc2..0xdf -> Triple(1, 0x80, 0xbf)
                        0xe0 -> Triple(2, 0xa0, 0xbf)
                        in 0xe1..0xec, 0xee, 0xef -> Triple(2, 0x80, 0xbf)
                        0xed -> Triple(2, 0x80, 0x9f)
                        0xf0 -> Triple(3, 0x90, 0xbf)
                        in 0xf1..0xf3 -> Triple(3, 0x80, 0xbf)
                        0xf4 -> Triple(3, 0x80, 0x8f)
                        else -> return false
                    }
                if (i + count >= bytes.size) return false
                for (k in 1..count) {
                    val next = bytes[i + k].toInt() and 0xff
                    val (min, max) = if (k == 1) low to high else 0x80 to 0xbf
                    if (next !in min..max) return false
                }
                i += count + 1
            }
            return true
        }

        /** The SSH keys of this app install: the app's [KeyVault], [SshFolder] and [SshProfiles]. */
        fun forApp(context: Context): SshKeys =
            SshKeys(KeyVault.forApp(context), SshFolder.forApp(context), SshProfiles.forApp(context))
    }
}

/** Why [SshKeys.importKey] refused the bytes of a private key file. Branch on [kind]. */
class SshKeyImportException(
    val kind: Kind,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    enum class Kind {
        /** The key file is empty. */
        Empty,

        /** The key file is not UTF-8 text. */
        NotText,

        /** The key file is in a format the SSH library does not read (PuTTY). */
        Unsupported,
    }
}
