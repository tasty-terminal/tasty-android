package dev.tasty.android.settings.transfer

import android.content.Context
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
     * All of [plan] is in effect and on the disk. With [remake] the caller makes its activity again
     * to show the new language; from Android 13 on the system does that itself.
     */
    class Applied(
        val plan: ImportPlan,
        val remake: Boolean,
    ) : ImportResult

    /** Nothing changed: the settings are the ones from before. */
    data object NotApplied : ImportResult

    /**
     * The disk did not let the import end, neither forward nor back. The next start of the app, or
     * the next import, ends it.
     */
    data object Unfinished : ImportResult
}

/**
 * Applies imports, each as a whole or not at all. The settings, the icon files and the language are
 * kept in three places, so a note of the import ([PendingImport]) goes to the disk in the same step
 * as the settings and is taken away once the language is set too. An app that ends in between finds
 * the note at its next start ([finish]) and sets the language, or puts everything back. A language
 * the user has set since then stays, and so do the settings.
 *
 * The calls block and hold the lock of the settings; call them off the main thread. Only
 * [finishPending] is for the start of the process.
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

    /** What applying the [chosen] sections of [received] would do now. */
    fun plan(
        received: List<ReadSection>,
        chosen: Set<ExportedSection>,
    ): ImportPlan = planImport(received, chosen, values(), settings::iconBytes, LibraryRules)

    /**
     * Applies the [chosen] sections of [received] to the settings of this moment, whatever they were
     * when a plan was shown. Edits of keys that are not saved are dropped when keys were imported.
     */
    fun apply(
        received: List<ReadSection>,
        chosen: Set<ExportedSection>,
    ): ImportResult =
        settings.locked {
            // The note of an earlier import is the only way back from it, so that one ends first.
            if (!finish()) return@locked ImportResult.Unfinished
            val now = values()
            val plan = planImport(received, chosen, now, settings::iconBytes, LibraryRules)
            val pending = pending(plan, now)
            if (!writeIcons(plan.svgs)) return@locked notApplied(pending)
            if (!settings.commit(texts(plan.next, now) + noted(pending))) return@locked notWritten(pending)
            settings.reload()
            when {
                !setLanguage(pending, pending.after) -> {
                    undo(pending)
                }

                !forget(pending) -> {
                    ImportResult.Unfinished
                }

                else -> {
                    tidy(chosen)
                    ImportResult.Applied(plan, remake = pending.after != null && pending.after.system == null)
                }
            }
        }

    /** Ends an import that is pending, forward or else back. False when it is still pending. */
    internal fun finish(): Boolean =
        settings.locked {
            val note = settings.text(SettingsKey.ImportPending) ?: return@locked true
            // It was written in one step with the settings, so they are whole without it.
            val noted =
                PendingImport.of(note) ?: return@locked settings.commit(mapOf(SettingsKey.ImportPending to null))
            val pending = noted.copy(languageDone = noted.languageDone || changedByUser(noted))
            if (pending.undo || !setLanguage(pending, pending.after)) {
                undo(pending) == ImportResult.NotApplied
            } else {
                forget(pending).also { if (it) settings.sweepIcons() }
            }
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
            if (next.layouts != now.layouts) put(SettingsKey.Layouts, SettingsJson.layouts(next.layouts).toString())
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
    private fun notWritten(pending: PendingImport): ImportResult {
        // The disk still has the old ones, so it does not matter whether it takes them now.
        settings.commit(pending.texts + (SettingsKey.ImportPending to null))
        return notApplied(pending)
    }

    /** Puts the settings and the language from before [pending] back. */
    private fun undo(pending: PendingImport): ImportResult {
        val undoing = pending.copy(undo = true)
        // Settings the disk does not take now go there with the next commit, which writes them all.
        if (!pending.undo) settings.commit(pending.texts + noted(undoing))
        settings.reload()
        val back = setLanguage(pending, pending.before) && forget(undoing)
        return if (back) notApplied(pending) else ImportResult.Unfinished
    }

    private fun notApplied(pending: PendingImport): ImportResult {
        for (file in pending.files) File(settings.iconFolder, file).delete()
        return ImportResult.NotApplied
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

    /** What is left once the import has ended. It is applied, whether or not this works out. */
    private fun tidy(chosen: Set<ExportedSection>) {
        if (ExportedSection.Keybindings in chosen) settings.keyDraft.value = null
        settings.sweepIcons()
    }

    private fun noted(pending: PendingImport) = mapOf(SettingsKey.ImportPending to pending.text())

    companion object {
        private val IMPORTED =
            listOf(SettingsKey.Keybindings, SettingsKey.EasyControls, SettingsKey.KeyRemote, SettingsKey.Layouts)

        fun of(context: Context): SettingsImport = SettingsImport(AppSettings.of(context), LanguageSetting.of(context))

        /**
         * Ends an import the last process left pending. For the start of the process, before an
         * activity is made; it does nothing when none is pending.
         */
        fun finishPending(context: Context) {
            if (AppSettings.importPending(context)) of(context).finish()
        }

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
