package dev.tasty.android.settings.transfer

import android.content.Context
import android.util.Log
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.settings.KeptLanguage
import dev.tasty.android.settings.LanguageSetting
import dev.tasty.android.settings.SettingsJson
import dev.tasty.android.settings.SettingsKey
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uniffi.tasty_account.ReadSection
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** How applying an import ended. */
sealed interface ImportResult {
    /**
     * Whether an import from before that had not ended was put back first. The settings are then the
     * ones from before that one too.
     */
    val earlierCancelled: Boolean

    /**
     * Whether the language of the app is another one now, whatever became of the import, and the
     * caller makes its activity again to show it. From Android 13 on the system does that itself.
     */
    val remake: Boolean

    /** The chosen sections are in effect and on the disk. */
    data class Applied(
        override val earlierCancelled: Boolean,
        override val remake: Boolean,
    ) : ImportResult

    /** It failed and nothing changed: the settings are the ones from before. */
    data class NotApplied(
        override val earlierCancelled: Boolean,
        override val remake: Boolean,
    ) : ImportResult

    /** An import from before could not be ended, so this one did not begin. */
    data class NotStarted(
        override val remake: Boolean,
    ) : ImportResult {
        override val earlierCancelled get() = false
    }

    /**
     * The disk did not let the import end, neither forward nor back. The next start of the app, the
     * next import or [SettingsImport.finish] ends it.
     */
    data class Unfinished(
        override val earlierCancelled: Boolean,
        override val remake: Boolean,
    ) : ImportResult

    /**
     * Nothing was applied, because it would have done something else than what was shown: [items] is
     * what the import does now, and [changed] the chosen sections that differ.
     */
    data class Updated(
        val items: List<ImportItem>,
        val changed: List<ExportedSection>,
        override val earlierCancelled: Boolean,
        override val remake: Boolean,
    ) : ImportResult
}

/** How [SettingsImport.finish] left an import from before. [remake] is as in [ImportResult]. */
data class ImportEnd(
    val how: How,
    val remake: Boolean,
) {
    enum class How {
        /** There was none. */
        None,

        /** It went on to its end. */
        Completed,

        /** The settings from before it are back. */
        Undone,

        /** It could not be ended and is pending still. */
        Pending,
    }
}

/**
 * Applies imports, each as a whole or not at all. The settings, the icon files and the language are
 * kept in three places, so a note of the import ([PendingImport]) goes to the disk in the same step
 * as the settings and is taken away once the language is set too. An app that ends in between finds
 * the note at its next start ([finish]) and sets the language, or puts everything back. A language
 * the user has set since then stays, and so do the settings.
 *
 * The calls block and hold the lock of the settings; call them off the main thread, but for the
 * start of the process.
 */
class SettingsImport internal constructor(
    private val settings: AppSettings,
    private val language: LanguageSetting,
) {
    /** The settings as they are now. */
    fun values(): SettingsValues =
        settings.locked {
            SettingsValues(
                language.current(),
                settings.keys.value,
                settings.easy.value,
                settings.pad.value,
                settings.layouts.value,
            )
        }

    /** What importing each section of [received] would do now. */
    fun items(received: List<ReadSection>): List<ImportItem> =
        settings.locked { plan(received, ExportedSection.entries.toSet(), values()).items }

    /**
     * Applies the [chosen] sections of [received] to the settings of this moment, as long as that
     * does what [shown] says of them. Edits of keys that are not saved are dropped when keys were
     * imported.
     */
    fun apply(
        received: List<ReadSection>,
        chosen: Set<ExportedSection>,
        shown: List<ImportItem>,
    ): ImportResult =
        settings.locked {
            val before = language.kept()
            // The note of an earlier import is the only way back from it, so that one ends first.
            val earlier = endPending()
            if (earlier == ImportEnd.How.Pending) return@locked ImportResult.NotStarted(remakes(before))
            val cancelled = earlier == ImportEnd.How.Undone
            val items = items(received)
            val changed = chosen.sorted().filter { kind -> items.of(kind) != shown.of(kind) }
            if (changed.isNotEmpty()) {
                return@locked ImportResult.Updated(items, changed, cancelled, remakes(before))
            }
            when (applyNow(received, chosen)) {
                ImportEnd.How.Completed -> ImportResult.Applied(cancelled, remakes(before))
                ImportEnd.How.Pending -> ImportResult.Unfinished(cancelled, remakes(before))
                ImportEnd.How.None, ImportEnd.How.Undone -> ImportResult.NotApplied(cancelled, remakes(before))
            }
        }

    /** Ends an import that is pending, forward or else back. */
    fun finish(): ImportEnd =
        settings.locked {
            val before = language.kept()
            ImportEnd(endPending(), remakes(before))
        }

    private fun List<ImportItem>.of(kind: ExportedSection) = firstOrNull { it.section == kind }

    private fun plan(
        received: List<ReadSection>,
        chosen: Set<ExportedSection>,
        now: SettingsValues,
    ) = planImport(received, chosen, now, settings::iconBytes, LibraryRules, draft = settings.keyDraft.value != null)

    /** Whether the app itself keeps the language and it is not the one in [before] any more. */
    private fun remakes(before: KeptLanguage): Boolean =
        language.kept().let { it.system == null && it.store != before.store }

    private fun applyNow(
        received: List<ReadSection>,
        chosen: Set<ExportedSection>,
    ): ImportEnd.How {
        val now = values()
        val plan = plan(received, chosen, now)
        val pending = pending(plan, now)
        if (!writeIcons(plan.svgs)) return notApplied(pending)
        if (!settings.commit(texts(plan.next, now) + noted(pending))) return notWritten(pending)
        settings.reload()
        if (!setLanguage(pending, pending.after)) return undo(pending)
        // All of it is in effect, whether or not the note goes: later edits are not this import's to drop.
        if (ExportedSection.Keybindings in chosen) settings.keyDraft.value = null
        if (!forget(pending)) return ImportEnd.How.Pending
        settings.sweepIcons()
        return ImportEnd.How.Completed
    }

    private fun endPending(): ImportEnd.How {
        val note = settings.text(SettingsKey.ImportPending) ?: return ImportEnd.How.None
        val noted = PendingImport.of(note)
        if (noted == null) {
            // It was written in one step with the settings, so they are whole without it.
            Log.w(TAG, "the note of an import could not be read; the language may be the one from before it")
            val gone = settings.commit(mapOf(SettingsKey.ImportPending to null))
            return if (gone) ImportEnd.How.None else ImportEnd.How.Pending
        }
        val pending = noted.copy(languageDone = noted.languageDone || changedByUser(noted))
        if (pending.undo || !setLanguage(pending, pending.after)) return undo(pending)
        if (!forget(pending)) return ImportEnd.How.Pending
        settings.sweepIcons()
        return ImportEnd.How.Completed
    }

    /** Leaves the language to the user's choice: an import that is pending does not set it any more. */
    internal fun languageChosen() =
        settings.locked {
            val pending = settings.text(SettingsKey.ImportPending)?.let(PendingImport::of)
            // When the disk does not take it, the next change of a setting takes it there.
            if (pending != null) settings.commit(noted(pending.copy(languageDone = true)))
        }

    private fun changedByUser(pending: PendingImport): Boolean =
        pending.before != null && pending.after != null && language.changedFrom(pending.before, pending.after)

    private fun pending(
        plan: ImportPlan,
        now: SettingsValues,
    ): PendingImport {
        val changed = plan.next.language != now.language
        return PendingImport(
            texts = IMPORTED.associateWith(settings::text),
            before = if (changed) language.kept() else null,
            after = if (changed) language.kept(plan.next.language) else null,
            files = plan.svgs.map { it.icon.file },
            undo = false,
            languageDone = false,
        )
    }

    /** The texts of the values that differ between [next] and [now]. */
    private fun texts(
        next: SettingsValues,
        now: SettingsValues,
    ): Map<SettingsKey, String?> =
        buildMap {
            if (next.keys != now.keys) put(SettingsKey.Keybindings, SettingsJson.keys(next.keys).toString())
            if (next.easy != now.easy) put(SettingsKey.EasyControls, SettingsJson.easy(next.easy).toString())
            if (next.pad != now.pad) put(SettingsKey.KeyRemote, SettingsJson.pad(next.pad).toString())
            if (next.layouts != now.layouts) put(SettingsKey.Layouts, SettingsJson.text(next.layouts))
        }

    /** Writes the SVGs through to the disk; false when one cannot be. */
    private fun writeIcons(svgs: List<ReceivedSvg>): Boolean =
        try {
            if (svgs.isNotEmpty()) settings.iconFolder.mkdirs()
            for (svg in svgs) {
                FileOutputStream(File(settings.iconFolder, svg.icon.file)).use {
                    it.write(svg.bytes)
                    it.fd.sync()
                }
            }
            true
        } catch (_: IOException) {
            false
        }

    /** Sets the language to [kept] unless that part of [pending] is done, or it has none. */
    private fun setLanguage(
        pending: PendingImport,
        kept: KeptLanguage?,
    ): Boolean = pending.languageDone || kept == null || language.keep(kept)

    /** The settings were not written, but the preferences in memory have them: puts the old ones back there. */
    private fun notWritten(pending: PendingImport): ImportEnd.How {
        // The disk still has the old ones, so it does not matter whether it takes them now.
        settings.commit(pending.texts + (SettingsKey.ImportPending to null))
        return notApplied(pending)
    }

    /** Puts the settings and the language from before [pending] back. */
    private fun undo(pending: PendingImport): ImportEnd.How {
        val undoing = pending.copy(undo = true)
        // Settings the disk does not take now go there with the next commit, which writes them all.
        if (!pending.undo) settings.commit(pending.texts + noted(undoing))
        settings.reload()
        val back = setLanguage(pending, pending.before) && forget(undoing)
        return if (back) notApplied(pending) else ImportEnd.How.Pending
    }

    private fun notApplied(pending: PendingImport): ImportEnd.How {
        for (file in pending.files) File(settings.iconFolder, file).delete()
        return ImportEnd.How.Undone
    }

    /**
     * Takes the note of [pending] away, whose language is set. False when the disk did not take that:
     * then the note is there still, and says that the language is done.
     */
    private fun forget(pending: PendingImport): Boolean {
        if (settings.commit(mapOf(SettingsKey.ImportPending to null))) return true
        settings.commit(noted(pending.copy(languageDone = true)))
        return false
    }

    private fun noted(pending: PendingImport) = mapOf(SettingsKey.ImportPending to pending.text())

    companion object {
        private const val TAG = "SettingsImport"

        private val IMPORTED =
            listOf(SettingsKey.Keybindings, SettingsKey.EasyControls, SettingsKey.KeyRemote, SettingsKey.Layouts)

        fun of(context: Context): SettingsImport = SettingsImport(AppSettings.of(context), LanguageSetting.of(context))

        /**
         * Ends an import the last process left pending, and says how; null when there was none. For
         * the start of the process, before an activity is made.
         */
        fun finishPending(context: Context): ImportEnd? =
            if (AppSettings.importPending(context)) of(context).finish() else null

        /** Tells an import that is pending that the user has chosen a language. */
        internal fun languageChosen(context: Context) {
            if (AppSettings.importPending(context)) of(context).languageChosen()
        }
    }
}

/**
 * An import that has not ended: the [texts] of the settings from before it, the language [before]
 * and [after] it (null when it changes none), and the icon [files] it added. With [undo] the
 * settings from before are back and the rest is to follow. With [languageDone] the language is as it
 * should be, or the user has chosen one since, and it is not set again.
 */
internal data class PendingImport(
    val texts: Map<SettingsKey, String?>,
    val before: KeptLanguage?,
    val after: KeptLanguage?,
    val files: List<String>,
    val undo: Boolean,
    val languageDone: Boolean = false,
) {
    fun text(): String =
        JSONObject()
            .put("settings", JSONObject().also { for ((key, text) in texts) it.put(key.id, text ?: JSONObject.NULL) })
            .putOpt("before", before?.let(::language))
            .putOpt("after", after?.let(::language))
            .put("files", JSONArray(files))
            .put("undo", undo)
            .put("language_done", languageDone)
            .toString()

    companion object {
        /** The import [text] tells of, or null when it cannot be read. */
        fun of(text: String): PendingImport? =
            try {
                val json = JSONObject(text)
                val texts = json.getJSONObject("settings")
                val files = json.getJSONArray("files")
                PendingImport(
                    texts = SettingsKey.entries.filter { texts.has(it.id) }.associateWith { texts.textOrNull(it.id) },
                    before = json.optJSONObject("before")?.let(::language),
                    after = json.optJSONObject("after")?.let(::language),
                    files = List(files.length()) { files.getString(it) },
                    undo = json.getBoolean("undo"),
                    languageDone = json.getBoolean("language_done"),
                )
            } catch (_: JSONException) {
                null
            }

        private fun language(kept: KeptLanguage): JSONObject =
            JSONObject().putOpt("system", kept.system).putOpt("store", kept.store)

        private fun language(json: JSONObject) = KeptLanguage(json.textOrNull("system"), json.textOrNull("store"))

        private fun JSONObject.textOrNull(name: String): String? = if (isNull(name)) null else getString(name)
    }
}
