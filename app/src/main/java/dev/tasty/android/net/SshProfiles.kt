package dev.tasty.android.net

import android.content.Context
import androidx.annotation.WorkerThread
import dev.tasty.android.core.SshProfile
import dev.tasty.android.core.SshProfileException
import dev.tasty.android.core.TastyDiscovery
import dev.tasty.android.core.sshProfileNewId
import dev.tasty.android.core.sshProfilesLoad
import dev.tasty.android.core.sshProfilesSave
import java.io.File

/**
 * The app's own values of the SSH profiles, in `profiles.toml` in [dir]. A profile is one Host of
 * the app's `ssh/config` (see [SshFolder]); this file holds what OpenSSH config has no place for:
 * the profile's lasting ID, its Host alias, the names of the [KeyVault] keys to use for that
 * target, and how to find the port of the remote Tasty ([TastyDiscovery], every value optional).
 *
 * The ID is given once by [add] and kept by [rename], so records keyed by the profile stay with
 * it when the alias changes. Each change reads the file, changes it and writes it whole, under
 * one lock for the process.
 *
 * The calls read and write files, so they must not run on the UI thread. They throw
 * [SshProfileException]: `Invalid` when a change breaks a rule (for one, an alias another profile
 * has), `BadFile` when the file on disk does not read (it is kept as it is), and the file and
 * random source failures.
 */
class SshProfiles(
    val dir: File,
) {
    /** The profiles, in the order they were added. */
    @WorkerThread
    fun list(): List<SshProfile> = synchronized(LOCK) { load() }

    /** The profile [id], or null when there is none. */
    @WorkerThread
    fun get(id: String): SshProfile? = list().find { it.id == id }

    /** Adds a profile for the Host [alias] with a new ID and returns it. */
    @WorkerThread
    fun add(
        alias: String,
        keyNames: List<String> = emptyList(),
        discovery: TastyDiscovery = NO_DISCOVERY,
    ): SshProfile =
        synchronized(LOCK) {
            val profile = SshProfile(sshProfileNewId(), alias, keyNames, discovery)
            save(load() + profile)
            profile
        }

    /** Gives the profile [id] the Host alias [alias], keeping its ID. Returns null when there is none. */
    @WorkerThread
    fun rename(
        id: String,
        alias: String,
    ): SshProfile? = change(id) { it.copy(alias = alias) }

    /** Replaces the profile with the ID of [profile]. Returns false when there is none. */
    @WorkerThread
    fun update(profile: SshProfile): Boolean = change(profile.id) { profile } != null

    /** Removes the profile [id]. Returns whether there was one. */
    @WorkerThread
    fun remove(id: String): Boolean =
        synchronized(LOCK) {
            val profiles = load()
            val kept = profiles.filter { it.id != id }
            if (kept.size == profiles.size) return false
            save(kept)
            true
        }

    private fun change(
        id: String,
        block: (SshProfile) -> SshProfile,
    ): SshProfile? =
        synchronized(LOCK) {
            val profiles = load()
            val index = profiles.indexOfFirst { it.id == id }
            if (index < 0) return null
            val changed = block(profiles[index])
            save(profiles.toMutableList().apply { set(index, changed) })
            changed
        }

    private fun load(): List<SshProfile> = sshProfilesLoad(dir.absolutePath)

    private fun save(profiles: List<SshProfile>) = sshProfilesSave(dir.absolutePath, profiles)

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

        /** One lock for every instance: the app is one process and all of them share the file. */
        private val LOCK = Any()

        /** The profiles of this app install. They hold no secret, so they are under the files folder. */
        fun forApp(context: Context): SshProfiles = SshProfiles(File(context.filesDir, DIR_NAME))
    }
}
