package dev.tasty.android.net

import android.content.Context
import androidx.annotation.WorkerThread
import dev.tasty.android.core.FileChange
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.core.ProfilesSetAside
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.core.TastyDiscovery
import dev.tasty.android.core.sshProfileNewId
import dev.tasty.android.core.sshProfilesLoad
import dev.tasty.android.core.sshProfilesSave
import dev.tasty.android.core.sshProfilesSetAside
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The app's own values of the SSH profiles, in `profiles.toml` in [dir]. A profile is one Host of
 * the app's `ssh/config` (see [SshFolder]); this file holds what OpenSSH config has no place for:
 * the profile's lasting ID, its Host alias, the names of the [KeyVault] keys to use for that
 * target, the shell of the remote host ([ProfileShell], [ProfileShell.AUTO] when not given), and
 * how to find the port of the remote Tasty ([TastyDiscovery], every value optional).
 *
 * The ID is given once by [add] and kept by [rename], so records keyed by the profile stay with
 * it when the alias changes. Each change reads the file, changes it and writes it whole, under
 * one lock for the process.
 *
 * The changes of a stored profile ([rename], [update], [remove]) tell the result of the save as
 * [ProfileSave]: nothing to change, not published (with the failure), published, or published
 * with the folder not synced after it. They are the store [SshConnections] changes profiles
 * through; the app calls them only there, so a profile is marked as changing meanwhile.
 *
 * A save that would add to a profile's keys a name being deleted ([KeyNames]) is refused in the
 * lock with [KeyNameBusyException]: [addProfile] throws it, [update] returns it as
 * [ProfileSave.NotPublished]. A name the profile had already is no addition.
 *
 * A file that reads to its end but cannot be used (`BadFile`: not UTF-8, not TOML, another
 * version, a rule broken; or `TooLarge`) is set aside the first time any call reads it: it is
 * renamed in its folder with the time of the move in the name, an empty file starts in its place,
 * and [onSetAside] gets the name it has now. The call then goes on with no profiles. When the
 * rename fails, nothing is written and the call throws the reading's failure, as before. A file
 * that cannot be opened or read (`Io`) is never moved: that failure may pass.
 *
 * The other calls read and write files too, so none may run on the UI thread. They throw
 * [SshProfileException]: `Invalid` when a change breaks a rule (for one, an alias another profile
 * has), `BadFile` or `TooLarge` when the file on disk cannot be used and could not be set aside,
 * and the file and random source failures.
 */
class SshProfiles internal constructor(
    val dir: File,
    private val loadFile: (dir: String) -> List<SshProfile> = ::sshProfilesLoad,
    private val setAside: (dir: String, stamp: String) -> ProfilesSetAside = ::sshProfilesSetAside,
    private val clock: () -> Instant = Instant::now,
    private val onSetAside: (backupName: String) -> Unit = {},
    private val saveFile: (dir: String, profiles: List<SshProfile>) -> FileChange,
) : ProfileStore {
    constructor(dir: File, onSetAside: (backupName: String) -> Unit = {}) :
        this(dir, saveFile = ::sshProfilesSave, onSetAside = onSetAside)

    /** The result of [addProfile]: the profile, and the save that added it. */
    data class Added(
        val profile: SshProfile,
        /**
         * [ProfileSave.Published] or [ProfileSave.PublishedSyncFailed]; [ProfileSave.Unchanged]
         * when [profileFor] found the profile there.
         */
        val save: ProfileSave,
    )

    /** The profiles, in the order they were added. */
    @WorkerThread
    fun list(): List<SshProfile> = synchronized(LOCK) { load() }

    /** The profile [id], or null when there is none. */
    @WorkerThread
    fun get(id: String): SshProfile? = list().find { it.id == id }

    /**
     * Adds a profile for the Host [alias] with a new ID and returns it. A folder that could not be
     * synced after the file was replaced is not told here; [addProfile] tells it.
     */
    @WorkerThread
    fun add(
        alias: String,
        keyNames: List<String> = emptyList(),
        discovery: TastyDiscovery = NO_DISCOVERY,
        shell: ProfileShell = ProfileShell.AUTO,
    ): SshProfile = addProfile(alias, keyNames, discovery, shell).profile

    /**
     * Adds a profile for the Host [alias] with a new ID, and tells whether the folder synced after
     * the file was replaced.
     *
     * @throws SshProfileException when nothing was added.
     * @throws KeyNameBusyException when one of [keyNames] is being deleted; nothing was added.
     */
    @WorkerThread
    fun addProfile(
        alias: String,
        keyNames: List<String> = emptyList(),
        discovery: TastyDiscovery = NO_DISCOVERY,
        shell: ProfileShell = ProfileShell.AUTO,
    ): Added =
        synchronized(LOCK) {
            checkAddedKeyNames(keyNames, emptyList())
            val profile = SshProfile(sshProfileNewId(), alias, keyNames, shell, discovery)
            Added(profile, save(load() + profile))
        }

    /**
     * The profile of the Host [alias], step 2 of adding a host block: the one already there, or a
     * new one with [keyNames] and [shell] added for it. One check and one save in the process
     * lock, so a retry after the config was published finds the profile the first try added and
     * does not add a second. [Added.save] is [ProfileSave.Unchanged] when it was there.
     *
     * @throws SshProfileException when nothing was added.
     * @throws KeyNameBusyException when one of [keyNames] is being deleted; nothing was added.
     */
    @WorkerThread
    fun profileFor(
        alias: String,
        keyNames: List<String> = emptyList(),
        shell: ProfileShell = ProfileShell.AUTO,
    ): Added =
        synchronized(LOCK) {
            val profiles = load()
            profiles.find { it.alias == alias }?.let { return Added(it, ProfileSave.Unchanged) }
            checkAddedKeyNames(keyNames, emptyList())
            val profile = SshProfile(sshProfileNewId(), alias, keyNames, shell, NO_DISCOVERY)
            Added(profile, save(profiles + profile))
        }

    /** Gives the profile [id] the Host alias [alias], keeping its ID; [ProfileSave.Unchanged] when there is none. */
    @WorkerThread
    override fun rename(
        id: String,
        alias: String,
    ): ProfileSave = change(id) { it.copy(alias = alias) }

    /** Replaces the profile with the ID of [profile]. [ProfileSave.Unchanged] when there is none. */
    @WorkerThread
    override fun update(profile: SshProfile): ProfileSave =
        change(profile.id) { stored ->
            checkAddedKeyNames(profile.keyNames, stored.keyNames)
            profile
        }

    /** The IDs of the profiles whose keys name [name], in file order. */
    @WorkerThread
    override fun usersOfKey(name: String): List<String> = list().filter { name in it.keyNames }.map { it.id }

    /**
     * Runs [block] in the profile lock unless the keys of a profile name [name], so no save adds
     * the name to a profile between the check and the end of [block]. [SshKeys] stores a new key
     * in it: a name a profile still points at gets no new key.
     *
     * @throws KeyNameInUseException when a profile names [name]; [block] did not run.
     * @throws SshProfileException when the profile file cannot be read, so nothing tells whether
     *   the name is used; [block] did not run.
     */
    @WorkerThread
    internal fun <T> whileKeyUnused(
        name: String,
        block: () -> T,
    ): T =
        synchronized(LOCK) {
            val users = load().filter { name in it.keyNames }.map { it.id }
            if (users.isNotEmpty()) throw KeyNameInUseException(name, users)
            block()
        }

    /**
     * Takes [name] out of the keys of every profile, from the latest list, in one save.
     * [ProfileSave.Unchanged] when no profile names it.
     */
    @WorkerThread
    override fun dropKeyName(name: String): ProfileSave =
        saving {
            synchronized(LOCK) {
                val profiles = load()
                if (profiles.none { name in it.keyNames }) {
                    ProfileSave.Unchanged
                } else {
                    save(profiles.map { it.copy(keyNames = it.keyNames - name) })
                }
            }
        }

    /** Removes the profile [id]. [ProfileSave.Unchanged] when there is none. */
    @WorkerThread
    override fun remove(id: String): ProfileSave =
        saving {
            synchronized(LOCK) {
                val profiles = load()
                val kept = profiles.filter { it.id != id }
                if (kept.size == profiles.size) ProfileSave.Unchanged else save(kept)
            }
        }

    private fun change(
        id: String,
        block: (SshProfile) -> SshProfile,
    ): ProfileSave =
        saving {
            synchronized(LOCK) {
                val profiles = load()
                val index = profiles.indexOfFirst { it.id == id }
                if (index < 0) {
                    ProfileSave.Unchanged
                } else {
                    save(profiles.toMutableList().apply { set(index, block(profiles[index])) })
                }
            }
        }

    /**
     * Runs [block]; a failure before the file was replaced (also a rule broken, or a key name
     * being deleted) is [ProfileSave.NotPublished].
     */
    private inline fun saving(block: () -> ProfileSave): ProfileSave =
        try {
            block()
        } catch (e: SshProfileException) {
            ProfileSave.NotPublished(e)
        } catch (e: KeyNameBusyException) {
            ProfileSave.NotPublished(e)
        }

    /** Throws [KeyNameBusyException] when a name of [names] not in [had] is being deleted; in [LOCK]. */
    private fun checkAddedKeyNames(
        names: List<String>,
        had: List<String>,
    ) {
        names.firstOrNull { it !in had && KeyNames.keyNameBusy(it) }?.let { throw KeyNameBusyException(it) }
    }

    /** The profiles in the file; an unusable file is set aside first (see the class). In [LOCK]. */
    private fun load(): List<SshProfile> =
        try {
            loadFile(dir.absolutePath)
        } catch (e: SshProfileException) {
            if (!setsAside(e)) throw e
            val aside =
                try {
                    setAside(dir.absolutePath, setAsideStamp(clock()))
                } catch (_: SshProfileException) {
                    // Not moved: the file stays as it was, and so does the failure.
                    throw e
                }
            onSetAside(aside.backupName)
            loadFile(dir.absolutePath)
        }

    /** Replaces the file with [profiles]: published, or published with the folder not synced. */
    private fun save(profiles: List<SshProfile>): ProfileSave =
        when (val change = saveFile(dir.absolutePath, profiles)) {
            FileChange.Unchanged -> {
                ProfileSave.Unchanged
            }

            FileChange.Published -> {
                ProfileSave.Published
            }

            is FileChange.PublishedUnsynced -> {
                ProfileSave.PublishedSyncFailed(SshProfileException.Io(change.reason))
            }
        }

    companion object {
        /** The folder under [Context.getFilesDir] that holds the app's own Tasty files. */
        const val DIR_NAME = "tasty"

        /** The file name of the profile file. */
        const val FILE_NAME = "profiles.toml"

        /** Port discovery with every value left to the Tasty default. */
        val NO_DISCOVERY =
            TastyDiscovery(
                remoteProgram = null,
                remoteArgs = null,
                dataDir = null,
                portFile = null,
                explicitPortFile = null,
            )

        /**
         * One lock for every instance: the app is one process and all of them share the file.
         * It is the second in the lock order of keys and profiles ([KeyNames]): nothing here
         * takes the key vault's change lock, and the key names are only read in it.
         */
        private val LOCK = Any()

        /** The time in the name of a file set aside: UTC, to the second. */
        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

        /** The stamp of a file set aside at [at], such as `20261204-103000`. */
        internal fun setAsideStamp(at: Instant): String = STAMP.format(at)

        /**
         * Whether a load that failed with [failure] sets the file aside: the file read to its end
         * and cannot be used. A failure to open or read it may pass, so it moves nothing.
         */
        internal fun setsAside(failure: SshProfileException): Boolean =
            when (failure) {
                is SshProfileException.BadFile, is SshProfileException.TooLarge -> true

                is SshProfileException.Io,
                is SshProfileException.Invalid,
                is SshProfileException.Random,
                is SshProfileException.Unsupported,
                -> false
            }

        /**
         * The profiles of this app install. They hold no secret, so they are under the files
         * folder. A file set aside is noted for the Remote page ([ProfilesSetAsideNote]).
         */
        fun forApp(context: Context): SshProfiles {
            val app = context.applicationContext
            return SshProfiles(File(app.filesDir, DIR_NAME)) { ProfilesSetAsideNote.mark(app) }
        }
    }
}

/**
 * The key name [name] has no key, but the profiles [profileIds] still name it; no key was stored.
 * Take the name out of those profiles first, so none of them gets a key it did not choose.
 */
class KeyNameInUseException(
    val name: String,
    val profileIds: List<String>,
) : Exception("the key name $name is still named by ${profileIds.size} profile(s)")
