package dev.tasty.android.net

import dev.tasty.android.core.SshProfile

/**
 * Renames through [SshProfiles.rename] and returns the stored profile, or null when there is none.
 * A save that failed, or whose folder did not sync, throws its failure.
 */
internal fun SshProfiles.renamed(
    id: String,
    alias: String,
): SshProfile? =
    when (val save = rename(id, alias)) {
        ProfileSave.Unchanged -> null
        ProfileSave.Published -> get(id)
        is ProfileSave.NotPublished -> throw save.failure
        is ProfileSave.PublishedSyncFailed -> throw save.failure
    }
