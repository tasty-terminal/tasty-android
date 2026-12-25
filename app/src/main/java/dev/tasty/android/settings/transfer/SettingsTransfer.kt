package dev.tasty.android.settings.transfer

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import dev.tasty.android.appVersion
import dev.tasty.android.settings.AppSettings
import dev.tasty.android.settings.ExportedSection
import dev.tasty.android.ui.remote.displayName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.tasty_account.DocumentFailure
import uniffi.tasty_account.SaveInfo
import uniffi.tasty_account.SectionEntry
import uniffi.tasty_account.SectionState
import uniffi.tasty_account.ValueProblem
import uniffi.tasty_account.WriteFailure
import uniffi.tasty_account.limits
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

/** The files the user picks. The calls block. */
interface TransferFiles {
    /** The name to show for [uri], or null when it has none. */
    fun name(uri: Uri): String?

    fun open(uri: Uri): InputStream

    /** Puts [bytes] in place of what [uri] has. */
    fun write(
        uri: Uri,
        bytes: ByteArray,
    )
}

private class ResolverFiles(
    private val resolver: ContentResolver,
) : TransferFiles {
    override fun name(uri: Uri): String? = runCatching { displayName(resolver, uri) }.getOrNull()

    override fun open(uri: Uri): InputStream = resolver.openInputStream(uri) ?: throw IOException()

    override fun write(
        uri: Uri,
        bytes: ByteArray,
    ) = (resolver.openOutputStream(uri, "wt") ?: throw IOException()).use { it.write(bytes) }
}

/**
 * Exports and imports of the settings, for the pages that show them. The work, what the pages hold
 * and how things ended belong to the app process and not to a page: all of it stays when the screen
 * turns or takes another language, and goes on while the app is in the background. When the process
 * ends only an import that is pending stays, on the disk.
 *
 * The calls are for the main thread and do not block.
 */
class SettingsTransfer internal constructor(
    private val settings: AppSettings,
    private val imports: SettingsImport,
    private val files: TransferFiles,
    private val info: () -> SaveInfo,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    first: TransferState = TransferState(),
) {
    private val all = MutableStateFlow(first)
    private val made = MutableStateFlow(0)
    private val ids = AtomicLong()
    private var readJob: Job? = null
    private var makeJob: Job? = null

    /**
     * Held from before an import is applied or ended until [state] says what came of it, so that what
     * is said last is what is on the disk.
     */
    private val journal = Mutex()

    /** The results the user had seen when they tapped the row or the button that asks for a file. */
    private var seenAtExport = emptySet<Long>()
    private var seenAtImport = emptySet<Long>()

    val state: StateFlow<TransferState> = all.asStateFlow()

    /** Counts the times the app got another language here. An activity from before the last has to be made again. */
    val remakes: StateFlow<Int> = made.asStateFlow()

    private fun work() = Work(ids.incrementAndGet(), SystemClock.uptimeMillis())

    private fun result(outcome: TransferOutcome) = TransferResult(ids.incrementAndGet(), outcome)

    // Results

    /** The result [id] was drawn on screen with the app in front. */
    fun seen(id: Long) {
        fun List<TransferResult>.marked() = map { if (it.id == id) it.copy(seen = true) else it }
        all.update { it.copy(exports = it.exports.marked(), imports = it.imports.marked()) }
    }

    /** Takes the result [id] away. */
    fun close(id: Long) {
        fun List<TransferResult>.without() = filter { it.id != id }
        all.update { it.copy(exports = it.exports.without(), imports = it.imports.without()) }
    }

    // Export

    /** Opens the page that picks what goes to a file, with [chosen] picked. An open one stays as it is. */
    fun openExport(chosen: Set<ExportedSection>) = openExport(ExportForm(chosen))

    internal fun openExport(form: ExportForm) = all.update { if (it.export == null) it.copy(export = form) else it }

    fun closeExport() = all.update { it.copy(export = null) }

    /**
     * Picks [section] for the file, or no longer. A document of what was picked before is not saved any
     * more: one that was asked for is made again, unless nothing is picked now.
     */
    fun toggleExport(section: ExportedSection) {
        val before = all.value.export ?: return
        makeJob?.cancel()
        form { it.copy(chosen = it.chosen.toggled(section), making = null, made = null, asks = false) }
        if (before.making != null || before.asks) makeChosen()
    }

    fun closeProblem() = form { it.copy(problem = null) }

    /** Makes the document. Once it is there the page asks the user for a file: [ExportForm.asks]. */
    fun makeDocument() {
        if (all.value.export?.making != null) return
        seenAtExport = seen(all.value.exports)
        makeChosen()
    }

    private fun makeChosen() {
        val chosen =
            all.value.export
                ?.chosen
                .orEmpty()
        if (chosen.isEmpty()) return
        val work = work()
        form { it.copy(making = work, made = null, asks = false, problem = null) }
        makeJob =
            scope.launch {
                val done = make(chosen)
                form { form ->
                    when {
                        form.making != work -> form
                        done.document != null -> form.copy(making = null, made = done.document, asks = true)
                        done.sizes.isEmpty() -> form.copy(making = null, problem = done.problem)
                        else -> form.copy(making = null, problem = done.problem, sizes = done.sizes)
                    }
                }
            }
    }

    /** The user is to be asked where [document] goes. False when it is not the one to be saved any more. */
    fun ask(document: MadeDocument): Boolean {
        val form = all.value.export
        if (form?.made !== document || !form.asks) return false
        form { it.copy(asks = false) }
        return true
    }

    /**
     * Writes the document to [uri], the file the user picked, and closes the page. It is made now when
     * there is none: of what is picked, or of the [chosen] sections when the process ended while the
     * user picked the file.
     */
    fun save(
        uri: Uri,
        chosen: Set<ExportedSection>,
    ) {
        val form = all.value.export
        val work = work()
        all.update {
            it.copy(export = null, saving = it.saving + work, exports = it.exports.afterStart(seenAtExport))
        }
        scope.launch {
            val name = files.name(uri) ?: uri.lastPathSegment.orEmpty()
            val made = form?.made?.let { Made(it) } ?: make(form?.chosen ?: chosen)
            val outcome =
                if (made.document == null) {
                    TransferOutcome.ExportFailed(name, (made.problem as? ExportProblem.NotMade)?.detail)
                } else {
                    runCatching { files.write(uri, made.document.bytes) }.fold(
                        { TransferOutcome.Exported(name, made.document.left) },
                        { TransferOutcome.ExportFailed(name, it.localizedMessage) },
                    )
                }
            val result = result(outcome)
            all.update { it.copy(saving = it.saving - work, exports = it.exports.withNewest(result)) }
        }
    }

    private class Made(
        val document: MadeDocument?,
        val problem: ExportProblem? = null,
        val sizes: Map<ExportedSection, Long> = emptyMap(),
    )

    private fun make(chosen: Set<ExportedSection>): Made =
        // No icon file goes while it is read.
        settings.locked {
            try {
                val written = SettingsDocuments.write(info(), imports.values(), chosen, settings::iconBytes)
                if (written.refused.size == chosen.size) {
                    Made(null, ExportProblem.NothingLeft)
                } else {
                    Made(MadeDocument(written.bytes, written.left()))
                }
            } catch (e: WriteFailure.TooLarge) {
                Made(null, ExportProblem.TooLarge(e.size.toLong()), sizes())
            } catch (e: WriteFailure) {
                Made(null, ExportProblem.NotMade(e.toString()))
            } catch (e: Exception) {
                Made(null, ExportProblem.NotMade(e.localizedMessage))
            }
        }

    private fun WrittenDocument.left() =
        LeftOut(
            refused = refused.map { it.section },
            icons = leftOut.size,
            repaired = ExportedSection.entries.filter { kind -> repaired.any { it.substringBefore('.') == kind.id } },
        )

    /** How large a document with only one section is, for each of them. */
    private fun sizes(): Map<ExportedSection, Long> {
        val values = imports.values()
        return ExportedSection.entries.associateWith { section ->
            try {
                SettingsDocuments
                    .write(info(), values, setOf(section), settings::iconBytes)
                    .bytes.size
                    .toLong()
            } catch (e: WriteFailure.TooLarge) {
                e.size.toLong()
            }
        }
    }

    private fun form(change: (ExportForm) -> ExportForm) = all.update { it.copy(export = it.export?.let(change)) }

    // Import

    /**
     * The user wants to be asked for a file to import. False when one that was picked before is about to
     * open. Until [read] or [pickerClosed] what an earlier file has waits.
     */
    fun askForImport(): Boolean {
        if (all.value.held != null) return false
        seenAtImport = seen(all.value.imports)
        all.update { it.copy(picking = true) }
        return true
    }

    /** The user is not being asked for a file any more. A file from before counts again if none was picked. */
    fun pickerClosed() = all.update { it.copy(picking = false) }

    /** Reads the file at [uri]. Only the last one that was picked counts, whatever becomes of it. */
    fun read(uri: Uri) {
        val work = work()
        readJob?.cancel()
        all.update {
            it.copy(
                picking = false,
                reading = work,
                held = null,
                imports = it.imports.afterStart(seenAtImport),
            )
        }
        readJob =
            scope.launch {
                val name = files.name(uri) ?: uri.lastPathSegment.orEmpty()
                val read = runCatching { files.open(uri).use(SettingsDocuments::read) }.mapCatching { held(name, it) }
                val failed = read.exceptionOrNull()?.let { result(TransferOutcome.NotRead(name, problem(it))) }
                all.update {
                    when {
                        it.reading != work -> it
                        failed != null -> it.copy(reading = null, imports = it.imports.withNewest(failed))
                        else -> it.copy(reading = null, held = read.getOrThrow())
                    }
                }
            }
    }

    /** Drops the file that is being read. */
    fun cancelReading() {
        readJob?.cancel()
        all.update { it.copy(reading = null) }
    }

    /** The page that asks for a file closed without opening one: drops all that was picked. */
    fun leaveImport() {
        readJob?.cancel()
        all.update { it.copy(picking = false, reading = null, held = null) }
    }

    private fun problem(failure: Throwable): ReadProblem =
        when (failure) {
            is DocumentFailure.TooLarge -> {
                ReadProblem.TooLarge
            }

            is DocumentFailure.NotUtf8, is DocumentFailure.Syntax, is DocumentFailure.NotSettingsDocument -> {
                ReadProblem.NotSettings
            }

            is DocumentFailure.NewerVersion -> {
                ReadProblem.Newer
            }

            is DocumentFailure.Header, is DocumentFailure.NotATable, is DocumentFailure.InvalidSectionName,
            is DocumentFailure.MissingProvenance, is DocumentFailure.MissingSection,
            -> {
                ReadProblem.Damaged
            }

            else -> {
                ReadProblem.Unreadable
            }
        }

    private fun held(
        name: String,
        contents: SettingsContents,
    ): HeldImport {
        val available =
            contents.sections.mapNotNull { entry ->
                (entry.state as? SectionState.Available)?.let { it.read to entry.provenance }
            }
        val received = available.map { it.first }
        return HeldImport(
            id = ids.incrementAndGet(),
            name = name,
            received = received,
            origins = available.associate { (read, origin) -> read.section.kind to origin },
            items = imports.items(received),
            unread = contents.sections.mapNotNull(::unread),
            unused =
                contents.sections
                    .filter { it.state is SectionState.NotOnThisPlatform }
                    .map { UnusedSection(it.name, it.provenance) },
            chosen = received.map { it.section.kind }.toSet(),
        )
    }

    private fun unread(entry: SectionEntry): UnreadSection? {
        val problem = (entry.state as? SectionState.Unreadable)?.problem ?: return null
        val reason =
            when (problem) {
                is ValueProblem.UnknownSection -> {
                    UnreadReason.Unknown
                }

                is ValueProblem.UnsupportedSchema -> {
                    UnreadReason.Newer
                }

                is ValueProblem.TooLong -> {
                    if (problem.max == limits().svgBytes) UnreadReason.IconTooLarge else UnreadReason.Invalid
                }

                is ValueProblem.WrongType, is ValueProblem.Missing, is ValueProblem.OutOfRange,
                is ValueProblem.NotAllowed, is ValueProblem.WrongLength, is ValueProblem.TooDeep,
                is ValueProblem.Duplicate, is ValueProblem.DanglingReference, is ValueProblem.SvgRefused,
                is ValueProblem.WouldBeDropped, is ValueProblem.Other,
                -> {
                    UnreadReason.Invalid
                }
            }
        return UnreadSection(entry.name, reason)
    }

    /** Closes the page of the import. One that is being applied goes on, and its end waits among the results. */
    fun closeImport() = all.update { it.copy(held = null) }

    /** Picks [section] to be imported, or no longer. */
    fun toggleImport(section: ExportedSection) =
        held { if (it.applying == null) it.copy(chosen = it.chosen.toggled(section)) else it }

    fun closeNote() = held { it.copy(note = null) }

    /** Applies the picked sections, as long as that does what the page shows. */
    fun apply() {
        val held = all.value.held ?: return
        if (held.applying != null || held.chosen.isEmpty() || !held.changes) return
        held { it.copy(applying = work(), note = null) }
        scope.launch {
            journal.withLock {
                val result = imports.apply(held.received, held.chosen, held.items)
                val id = ids.incrementAndGet()
                all.update { it.applied(held, result, id) }
                if (result.remake) made.update { it + 1 }
            }
        }
    }

    /** What waits among the results of imports, with the page of this one [open] or not. */
    private fun ImportResult.outcome(
        name: String,
        open: Boolean,
    ): TransferOutcome? =
        when (this) {
            is ImportResult.Applied -> {
                TransferOutcome.Imported(earlierCancelled)
            }

            is ImportResult.Unfinished -> {
                TransferOutcome.EarlierCancelled.takeIf { earlierCancelled }
            }

            is ImportResult.NotApplied -> {
                TransferOutcome.ImportFailed(name, ImportFailure.Cancelled, earlierCancelled).takeUnless { open }
            }

            is ImportResult.NotStarted -> {
                TransferOutcome.ImportFailed(name, ImportFailure.NotStarted, earlierCancelled).takeUnless { open }
            }

            is ImportResult.Updated -> {
                TransferOutcome.ImportFailed(name, ImportFailure.SettingsChanged, earlierCancelled).takeUnless { open }
            }
        }

    private fun TransferState.applied(
        held: HeldImport,
        result: ImportResult,
        id: Long,
    ): TransferState {
        val pending =
            when (result) {
                // A try to end it that waits for its turn goes on.
                is ImportResult.Unfinished -> UnfinishedImport(held.name, unfinished?.trying)

                is ImportResult.NotStarted -> unfinished ?: UnfinishedImport(null)

                is ImportResult.Applied, is ImportResult.NotApplied, is ImportResult.Updated -> null
            }
        val page = this.held?.takeIf { it.id == held.id }?.let { it.copy(applying = null, answers = it.answers + 1) }
        val newest = result.outcome(held.name, open = page != null)
        return copy(
            unfinished = pending,
            imports = if (newest == null) imports else imports.withNewest(TransferResult(id, newest)),
            held =
                if (page == null) {
                    this.held
                } else {
                    when (result) {
                        is ImportResult.Applied, is ImportResult.Unfinished -> null
                        is ImportResult.NotApplied -> page.copy(note = ImportNote.Failed(result.earlierCancelled))
                        is ImportResult.NotStarted -> page.copy(note = ImportNote.EarlierPending)
                        is ImportResult.Updated -> page.updated(result)
                    }
                },
        )
    }

    private fun HeldImport.updated(result: ImportResult.Updated): HeldImport {
        val next = copy(items = result.items)
        return next.copy(
            note =
                when {
                    next.changes -> ImportNote.Updated(result.changed, result.earlierCancelled)
                    result.earlierCancelled -> ImportNote.EarlierCancelled
                    else -> null
                },
        )
    }

    /** Tries again to end the import that is pending. */
    fun tryAgain() {
        val pending = all.value.unfinished ?: return
        if (pending.trying != null) return
        val seen = seen(all.value.imports)
        all.update { it.copy(unfinished = pending.copy(trying = work()), imports = it.imports.afterStart(seen)) }
        // Another import can have taken its place by then.
        scope.launch { journal.withLock { ended(imports.finish(), all.value.unfinished?.name) } }
    }

    /** Takes in how an import from before ended; [name] is its file, null when it is not known. */
    internal fun ended(
        end: ImportEnd,
        name: String?,
    ) {
        val newest =
            when (end.how) {
                ImportEnd.How.Completed -> TransferOutcome.Imported(earlierCancelled = false)
                ImportEnd.How.Undone -> TransferOutcome.ImportFailed(name, ImportFailure.Cancelled, false)
                ImportEnd.How.None, ImportEnd.How.Pending -> null
            }?.let(::result)
        all.update {
            it.copy(
                unfinished = if (end.how == ImportEnd.How.Pending) UnfinishedImport(name) else null,
                imports = if (newest == null) it.imports else it.imports.withNewest(newest),
            )
        }
        if (end.remake) made.update { it + 1 }
    }

    private fun held(change: (HeldImport) -> HeldImport) = all.update { it.copy(held = it.held?.let(change)) }

    private fun seen(results: List<TransferResult>): Set<Long> = results.filter { it.seen }.map { it.id }.toSet()

    private fun Set<ExportedSection>.toggled(section: ExportedSection) =
        if (section in this) this - section else this + section

    companion object {
        @Volatile private var app: SettingsTransfer? = null

        /** The one of this process. */
        fun of(context: Context): SettingsTransfer =
            app ?: synchronized(this) {
                app ?: context.applicationContext
                    .let { ctx ->
                        SettingsTransfer(
                            AppSettings.of(ctx),
                            SettingsImport.of(ctx),
                            ResolverFiles(ctx.contentResolver),
                            info = {
                                SaveInfo(
                                    appVersion = appVersion(ctx),
                                    unixSeconds = (System.currentTimeMillis() / 1000).toULong(),
                                    deviceName = null,
                                    slotName = null,
                                )
                            },
                        )
                    }.also { app = it }
            }

        /**
         * Ends an import the last process left pending and keeps how it ended for the pages. For the
         * start of the process, before an activity is made.
         */
        fun finishPending(context: Context) {
            SettingsImport.finishPending(context)?.let { of(context).ended(it, name = null) }
        }
    }
}
