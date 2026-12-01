package dev.tasty.android.net

import androidx.annotation.WorkerThread
import dev.tasty.android.core.AliasDestinationProblem
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.core.TastyDiscovery
import dev.tasty.android.core.sshAliasDestinationProblem
import dev.tasty.android.core.tastyDiscoveryResolved
import dev.tasty.android.net.SshTargetException.Kind
import uniffi.tasty_net.KeyFingerprintRecord
import uniffi.tasty_net.MemoryKeyFailure
import uniffi.tasty_net.PortDiscoveryInput
import uniffi.tasty_net.PortModeKind
import uniffi.tasty_net.SshKey
import uniffi.tasty_net.SshTargetFailure
import uniffi.tasty_net.SshTargetInput
import uniffi.tasty_net.TastyNet

/**
 * Registers the SSH profiles as SSH targets of the library ([TastyNet.setSshTarget]), each under
 * its Host alias, with the alias as the destination (so `ssh/config` decides user, host and port),
 * the profile's port discovery with the Tasty defaults filled in, and its [KeyVault] keys in
 * memory. Every call that opens an SSH connection is to call [ensure] first; no app code opens
 * one yet.
 *
 * Reuse and invalidation:
 * - A registration is kept for the process and reused while its profile (alias, key names,
 *   discovery) and the change count of each of its keys ([KeyVault.generation]) are the same.
 *   It is not dropped in the background. A registration the library no longer has (after
 *   [TastyNet.shutdown], for one) is not reused but made again.
 * - When the vault inserts or deletes a key under a name, the registrations that use the name
 *   are removed in the vault's change lock, so an open that starts after the change registers
 *   again. An attempt that already holds the old registration can still finish with the old key.
 * - New keys are made outside the lock (a passphrase may be asked meanwhile). Then, in the lock,
 *   the stored profile is read again and compared with the one the keys were made from, with the
 *   change counts, and registered in the same hold of the lock; when anything changed, the made
 *   keys are closed and the work starts over, so a key deleted meanwhile is never registered.
 * - A profile that keeps its alias is replaced in one [TastyNet.setSshTarget]; when making its
 *   keys fails, the old registration stays. A renamed profile's old alias is removed. [forget]
 *   removes a profile that is gone; it takes the change lock too, so a caller that removes the
 *   stored profile and then calls [forget] leaves no registration of it, also when an [ensure]
 *   of it runs meanwhile.
 * - An alias belongs to the profile that registered it last: registering it takes it from the
 *   registration of another profile, and an alias is removed from the library only while no
 *   registration of this object uses it, so an alias another profile took over stays.
 *
 * The key copies: each key is read from the key store, checked and decoded as UTF-8 text, and
 * handed to the library as a string. The bindings pass the string to the library without another
 * copy on the Rust side, and the library wipes what it receives; libraries it uses to parse the
 * key may keep copies of their own. The byte array from the key store is wiped when the read ends.
 * The decoded string, a typed passphrase and the UTF-8 buffer the bindings make from them stay on
 * the Java heap until they are collected and cannot be wiped, so this class keeps no reference to
 * them after the key is made.
 *
 * Keep one object of this class for each [TastyNet]: the library has one table of targets for each
 * [TastyNet] and replaces a target by its alias, while each object knows only its own
 * registrations, so a second object over the same [TastyNet] can remove or reuse the other's
 * targets. Nothing here checks it.
 *
 * The `SshKey` handles this class makes are closed exactly once on every way out; the
 * registration keeps its own reference to each key. The calls block on the key store and the
 * library, so they must not run on the UI thread.
 */
class SshTargets internal constructor(
    private val net: TastyNet,
    private val vault: KeyVault,
    private val profiles: SshProfiles,
    private val keyMaker: KeyMaker,
) {
    constructor(net: TastyNet, vault: KeyVault, profiles: SshProfiles) :
        this(net, vault, profiles, KeyMaker.LIBRARY)

    /** Makes and closes the library's key objects; tests count them. */
    internal interface KeyMaker {
        fun make(text: String): SshKey

        fun makeEncrypted(
            text: String,
            passphrase: String,
        ): SshKey

        fun close(key: SshKey)

        companion object {
            val LIBRARY =
                object : KeyMaker {
                    override fun make(text: String) = SshKey(text)

                    override fun makeEncrypted(
                        text: String,
                        passphrase: String,
                    ) = SshKey.newEncrypted(text, passphrase)

                    override fun close(key: SshKey) = key.close()
                }
        }
    }

    /**
     * What a registration was made from, in copies of its own: the generated records and lists
     * can be changed in place by whoever holds them. Holds no key material.
     */
    private data class Stamp(
        val alias: String,
        val keyNames: List<String>,
        val discovery: TastyDiscovery,
        val generations: List<Long>,
    )

    /** The registration of each profile ID, read and written in the vault's change lock. */
    private val registered = HashMap<String, Stamp>()

    /** Set by [close]; read and written in the vault's change lock. */
    private var closed = false

    private val onKeyChange: (String) -> Unit = { name ->
        // Called in the vault's change lock.
        val gone = registered.filterValues { name in it.keyNames }
        for ((id, stamp) in gone) {
            registered.remove(id)
            removeUnused(stamp.alias)
        }
    }

    init {
        vault.addChangeListener(onKeyChange)
    }

    /**
     * Stops following the key store and removes the registrations this object made. An [ensure]
     * called after it fails with [Kind.Closed] whatever its profile. An [ensure] that runs
     * meanwhile looks again just before it registers, in the same lock: when [close] came first it
     * registers nothing and fails with [Kind.Closed], and when it registered first [close] removes
     * that registration. Until that look it can still end with another failure of its own (a
     * passphrase not given, for one). Its own state is cleared first, so a library that fails to
     * remove a target (one already closed, for one) leaves no registration in this object.
     */
    fun close() =
        vault.withChangeLock {
            closed = true
            vault.removeChangeListener(onKeyChange)
            val aliases = registered.values.map { it.alias }
            registered.clear()
            for (alias in aliases) {
                try {
                    net.removeSshTarget(alias)
                } catch (_: Exception) {
                    // The library object is gone with its targets; the other aliases are still tried.
                }
            }
        }

    /**
     * Registers [profile] unless its registration is still current, and returns the fingerprints
     * of its keys (empty when reused). When the stored profile changed meanwhile, the stored one is
     * registered; when it was removed, nothing is. [passphrase] is asked for a key that is locked with one; it
     * returns the typed characters, which are cleared once used, or null to give up.
     *
     * @throws SshTargetException for this object closed (first, see [close]), the alias, a key, a
     *   profile that was removed or keeps changing, the profile file that could not be read again
     *   ([Kind.ProfileStore]), or the library's refusal. A failure leaves the profile's old
     *   registration as it is.
     */
    @WorkerThread
    fun ensure(
        profile: SshProfile,
        passphrase: (keyName: String) -> CharArray? = { null },
    ): List<KeyFingerprintRecord> {
        var current = profile
        repeat(MAX_TRIES) {
            val stamp =
                vault.withChangeLock {
                    // The alias is read once, like the key names: the caller's profile can change
                    // meanwhile, so the alias checked is the one stamped and looked up.
                    val alias = current.alias
                    // Closed comes before any other failure.
                    if (closed) throw SshTargetException(Kind.Closed, alias)
                    sshAliasDestinationProblem(alias)?.let { problem ->
                        throw SshTargetException(Kind.AliasNotDestination, alias, aliasProblem = problem)
                    }
                    stampOf(current, alias).takeUnless { registered[current.id] == it && isInLibrary(alias) }
                } ?: return emptyList()
            // The keys are made from the stamp's own copy of the names: the caller's list can
            // change meanwhile.
            val id = current.id
            val keys = mutableListOf<SshKey>()
            try {
                for (name in stamp.keyNames) keys += makeKey(name, passphrase)
                val fingerprints =
                    vault.withChangeLock {
                        // Read in the lock that forget and close take, so a profile removed and
                        // forgotten, or this object closed, meanwhile is not registered again.
                        if (closed) throw SshTargetException(Kind.Closed, stamp.alias)
                        val now =
                            try {
                                profiles.get(id)
                            } catch (e: SshProfileException) {
                                throw SshTargetException(Kind.ProfileStore, stamp.alias, cause = e)
                            } ?: throw SshTargetException(Kind.Changed, stamp.alias)
                        current = now
                        if (stampOf(now, now.alias) == stamp) register(now, stamp, keys) else null
                    }
                if (fingerprints != null) return fingerprints
            } finally {
                keys.forEach(keyMaker::close)
            }
        }
        throw SshTargetException(Kind.Changed, current.alias)
    }

    /**
     * Removes the registration of the profile [profileId]; true when the library still had it. The
     * caller that removes a stored profile calls it after the removal.
     */
    fun forget(profileId: String): Boolean =
        vault.withChangeLock {
            val stamp = registered.remove(profileId) ?: return@withChangeLock false
            removeUnused(stamp.alias)
        }

    /** Registers [keys] for [profile] in the change lock; the caller closes its handles after. */
    private fun register(
        profile: SshProfile,
        stamp: Stamp,
        keys: List<SshKey>,
    ): List<KeyFingerprintRecord> {
        val discovery = tastyDiscoveryResolved(profile.discovery)
        val input =
            SshTargetInput(
                destination = profile.alias,
                port = null,
                identityFile = null,
                options = emptyList(),
                discovery =
                    PortDiscoveryInput(
                        mode = PortModeKind.AUTO,
                        remoteProgram = discovery.remoteProgram,
                        remoteArgs = discovery.remoteArgs,
                        dataDir = discovery.dataDir,
                        portFile = discovery.portFile,
                        explicitPortFile = discovery.explicitPortFile,
                    ),
                keys = keys,
            )
        // The record is not closed: that would close the keys, which the caller closes once.
        val fingerprints =
            try {
                net.setSshTarget(profile.alias, input)
            } catch (e: SshTargetFailure) {
                throw SshTargetException(Kind.Refused, profile.alias, cause = e)
            }
        val before = registered.remove(profile.id)
        // The library replaced the target of this alias, whichever profile registered it.
        registered.values.removeAll { it.alias == profile.alias }
        registered[profile.id] = stamp
        if (before != null && before.alias != profile.alias) removeUnused(before.alias)
        return fingerprints
    }

    private fun isInLibrary(alias: String) = net.sshTargets().any { it.alias == alias }

    /**
     * Removes the library's target [alias] unless a registration uses it; in the change lock. True
     * when the library had it and it was removed.
     */
    private fun removeUnused(alias: String): Boolean =
        registered.values.none { it.alias == alias } && net.removeSshTarget(alias)

    /**
     * The stamp of [profile] under [alias], which the caller read before; the names are read once,
     * and their change counts come from that copy.
     */
    private fun stampOf(
        profile: SshProfile,
        alias: String,
    ): Stamp {
        val names = profile.keyNames.toList()
        return Stamp(
            alias,
            names,
            profile.discovery.copy(remoteArgs = profile.discovery.remoteArgs?.toList()),
            names.map(vault::generation),
        )
    }

    /** Makes the key [name]: without a passphrase first, then with one when it is locked. */
    private fun makeKey(
        name: String,
        passphrase: (String) -> CharArray?,
    ): SshKey {
        try {
            return readKey(name) { keyMaker.make(it) }
        } catch (e: MemoryKeyFailure.PassphraseRequired) {
            val typed = passphrase(name) ?: throw SshTargetException(Kind.PassphraseRequired, name, cause = e)
            try {
                val text = String(typed)
                return readKey(name) { keyMaker.makeEncrypted(it, text) }
            } catch (again: MemoryKeyFailure.PassphraseRequired) {
                throw SshTargetException(Kind.PassphraseRequired, name, cause = again)
            } finally {
                typed.fill('\u0000')
            }
        }
    }

    /** Reads the key [name] as text in the key store's read and hands it to [make]. */
    private fun readKey(
        name: String,
        make: (String) -> SshKey,
    ): SshKey {
        val key =
            try {
                vault.useSecret(name) { bytes ->
                    if (!SshKeys.isUtf8(bytes)) {
                        throw SshTargetException(Kind.KeyUnreadable, name)
                    }
                    make(String(bytes, Charsets.UTF_8))
                }
            } catch (e: MemoryKeyFailure) {
                if (e is MemoryKeyFailure.PassphraseRequired) throw e
                val kind =
                    when (e) {
                        is MemoryKeyFailure.PassphraseRequired -> Kind.PassphraseRequired
                        is MemoryKeyFailure.WrongPassphrase -> Kind.WrongPassphrase
                        is MemoryKeyFailure.Unsupported -> Kind.KeyUnsupported
                        is MemoryKeyFailure.NotText, is MemoryKeyFailure.Unreadable -> Kind.KeyUnreadable
                        is MemoryKeyFailure.Other -> Kind.KeyFailed
                    }
                throw SshTargetException(kind, name, cause = e)
            } catch (e: KeyVaultException) {
                throw SshTargetException(Kind.KeyStore, name, cause = e)
            }
        return key ?: throw SshTargetException(Kind.KeyMissing, name)
    }

    companion object {
        /** How many times [ensure] starts over when the profile or its keys change meanwhile. */
        const val MAX_TRIES = 3
    }
}

/**
 * Why [SshTargets.ensure] did not register a profile. [subject] is the alias or the key name the
 * kind is about. No message carries key material or a passphrase.
 */
class SshTargetException(
    val kind: Kind,
    val subject: String,
    val aliasProblem: AliasDestinationProblem? = null,
    cause: Throwable? = null,
) : Exception("${kind.name}: $subject", cause) {
    enum class Kind {
        /** The alias reads as another destination ([aliasProblem]); it cannot be an SSH target. */
        AliasNotDestination,

        /** The key store has no key under the name. */
        KeyMissing,

        /** The key store failed to read the key (see the cause). */
        KeyStore,

        /** The stored key is not UTF-8 text or not a key the library reads. */
        KeyUnreadable,

        /** A key format the library does not take. */
        KeyUnsupported,

        /** The key is locked and no passphrase was given. */
        PassphraseRequired,

        /** The passphrase does not open the key. */
        WrongPassphrase,

        /** Another failure of the library's key reading. */
        KeyFailed,

        /** The profile or its keys kept changing while the keys were made. */
        Changed,

        /** The profile file could not be read again before registering (see the cause). */
        ProfileStore,

        /** The library refused the target (see the cause). */
        Refused,

        /** The targets object was closed ([SshTargets.close]). */
        Closed,
    }
}
