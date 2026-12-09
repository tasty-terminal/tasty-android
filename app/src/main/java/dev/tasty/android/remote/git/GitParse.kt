package dev.tasty.android.remote.git

import java.io.ByteArrayOutputStream

/*
 * The readers of Git's machine formats, pure functions over the bytes a command wrote. Each takes
 * whether the output was cut at the display limit: a cut output's last record may be partial and
 * is dropped, while an output that was not cut ends with a whole record.
 */

/** What a reader gives. */
sealed interface Parsed<out T> {
    data class Ok<T>(
        val value: T,
    ) : Parsed<T>

    /** The output does not have the form the reader knows. [what] says where, for the logs. */
    data class Unreadable(
        val what: String,
    ) : Parsed<Nothing>

    /** A combined diff (`diff --cc`): its two sign columns do not fit [DiffLine]. */
    data object CombinedDiff : Parsed<Nothing>
}

private const val NUL = 0.toByte()
private const val LF = '\n'.code.toByte()

/** Splits [bytes] at each [separator]; an empty last part (the output ended with one) is left out. */
internal fun splitBytes(
    bytes: ByteArray,
    separator: Byte,
): MutableList<ByteArray> {
    val parts = mutableListOf<ByteArray>()
    var start = 0
    for (i in bytes.indices) {
        if (bytes[i] == separator) {
            parts += bytes.copyOfRange(start, i)
            start = i + 1
        }
    }
    if (start < bytes.size) parts += bytes.copyOfRange(start, bytes.size)
    return parts
}

/** Git's bytes as text: UTF-8, with a replacement character where they are not. */
internal fun text(bytes: ByteArray): String = String(bytes, Charsets.UTF_8)

/** Whether [bytes] are well-formed UTF-8, so a path made of them can be named to SFTP. */
internal fun isUtf8(bytes: ByteArray): Boolean {
    val decoder = Charsets.UTF_8.newDecoder()
    return try {
        decoder.decode(java.nio.ByteBuffer.wrap(bytes))
        true
    } catch (_: java.nio.charset.CharacterCodingException) {
        false
    }
}

/**
 * Undoes Git's C-style quoting of a path (`"a\tb\303\251"`): the escapes `\a \b \t \n \v \f \r
 * \" \\` and three octal digits for a byte. A value not in quotes is returned as it is.
 */
internal fun unquoteC(value: ByteArray): ByteArray {
    if (value.size < 2 || value[0] != '"'.code.toByte() || value[value.size - 1] != '"'.code.toByte()) return value
    val out = ByteArrayOutputStream()
    var i = 1
    val end = value.size - 1
    while (i < end) {
        val b = value[i]
        if (b != '\\'.code.toByte() || i + 1 >= end) {
            out.write(b.toInt())
            i++
            continue
        }
        val e = value[i + 1].toInt().toChar()
        when (e) {
            'a' -> {
                out.write(7)
            }

            'b' -> {
                out.write(8)
            }

            't' -> {
                out.write(9)
            }

            'n' -> {
                out.write(10)
            }

            'v' -> {
                out.write(11)
            }

            'f' -> {
                out.write(12)
            }

            'r' -> {
                out.write(13)
            }

            in '0'..'7' -> {
                if (i + 3 < end && (1..3).all { value[i + it].toInt().toChar() in '0'..'7' }) {
                    val code = (1..3).fold(0) { acc, k -> acc * 8 + (value[i + k] - '0'.code.toByte()) }
                    out.write(code and 0xff)
                    i += 4
                    continue
                }
                out.write(e.code)
            }

            else -> {
                out.write(e.code)
            }
        }
        i += 2
    }
    return out.toByteArray()
}

/** Splits [line] at the first [count] spaces: the last part keeps its spaces (a path). */
private fun fields(
    line: String,
    count: Int,
): List<String>? = line.split(' ', limit = count + 1).takeIf { it.size == count + 1 }

/**
 * Reads `git status --porcelain=v2 -z --branch`: the `# branch.*` headers, then one record per
 * path, NUL after each; a rename or copy record is followed by its old path.
 */
fun parseStatus(
    output: ByteArray,
    truncated: Boolean,
    oldGitFsmonitorUnverified: Boolean,
): Parsed<GitStatus> {
    val parts = splitBytes(output, NUL)
    if (truncated && parts.isNotEmpty()) parts.removeAt(parts.size - 1)
    var oid: String? = null
    var head: String? = null
    var upstream: String? = null
    var ahead: Int? = null
    var behind: Int? = null
    val entries = mutableListOf<StatusEntry>()
    var i = 0
    while (i < parts.size) {
        val raw = parts[i]
        val line = text(raw)
        i++
        if (line.isEmpty()) return Parsed.Unreadable("status empty record")
        when (line[0]) {
            '#' -> {
                val header = fields(line, 2) ?: continue
                when (header[1]) {
                    "branch.oid" -> {
                        oid = header[2].takeUnless { it == "(initial)" }
                    }

                    "branch.head" -> {
                        head = header[2].takeUnless { it == "(detached)" }
                    }

                    "branch.upstream" -> {
                        upstream = header[2]
                    }

                    "branch.ab" -> {
                        val ab = header[2].split(' ')
                        ahead = ab.getOrNull(0)?.removePrefix("+")?.toIntOrNull()
                        behind = ab.getOrNull(1)?.removePrefix("-")?.toIntOrNull()
                    }
                }
            }

            '1' -> {
                val f = fields(line, 8) ?: return Parsed.Unreadable("status 1")
                entries += entry(StatusRecord.Changed, f[1], f[8], isUtf8(raw))
                    ?: return Parsed.Unreadable("status 1 xy")
            }

            '2' -> {
                val f = fields(line, 9) ?: return Parsed.Unreadable("status 2")
                // The old path is the next field; a cut output may have lost it.
                if (i >= parts.size) {
                    if (truncated) break
                    return Parsed.Unreadable("status 2 old path")
                }
                val orig = parts[i]
                i++
                entries += entry(StatusRecord.RenamedOrCopied, f[1], f[9], isUtf8(raw) && isUtf8(orig), text(orig))
                    ?: return Parsed.Unreadable("status 2 xy")
            }

            'u' -> {
                val f = fields(line, 10) ?: return Parsed.Unreadable("status u")
                entries += entry(StatusRecord.Unmerged, f[1], f[10], isUtf8(raw))
                    ?: return Parsed.Unreadable("status u xy")
            }

            '?' -> {
                entries += StatusEntry(StatusRecord.Untracked, '?', '?', line.removePrefix("? "), null, isUtf8(raw))
            }

            '!' -> {
                entries += StatusEntry(StatusRecord.Ignored, '!', '!', line.removePrefix("! "), null, isUtf8(raw))
            }

            else -> {
                return Parsed.Unreadable("status record")
            }
        }
    }
    return Parsed.Ok(
        GitStatus(BranchInfo(oid, head, upstream, ahead, behind), entries, truncated, oldGitFsmonitorUnverified),
    )
}

/** A record's entry; [utf8] is whether the record's bytes (its paths; the rest is ASCII) were UTF-8. */
private fun entry(
    record: StatusRecord,
    xy: String,
    path: String,
    utf8: Boolean,
    orig: String? = null,
): StatusEntry? = if (xy.length == 2) StatusEntry(record, xy[0], xy[1], path, orig, utf8) else null

/** The length of the short commit ID, as the desktop app shows it. */
const val SHORT_OID = 7

/**
 * Reads `git log -z --pretty=raw --decorate=short`: one record per commit, NUL between them, the
 * last ending with the output. Each record: `commit <oid>[ (<refs>)]`, the headers, an empty line
 * and the message, each line indented by four spaces.
 */
fun parseLog(
    output: ByteArray,
    truncated: Boolean,
): Parsed<GitLog> {
    val records = splitBytes(output, NUL)
    if (truncated && records.isNotEmpty()) records.removeAt(records.size - 1)
    val entries = mutableListOf<LogEntry>()
    for (record in records) {
        entries += logEntry(text(record)) ?: return Parsed.Unreadable("log record")
    }
    return Parsed.Ok(GitLog(entries, truncated))
}

private fun logEntry(record: String): LogEntry? {
    val lines = record.split('\n')
    val first = lines.firstOrNull()?.removePrefix("commit ") ?: return null
    if (!lines[0].startsWith("commit ")) return null
    val oid = first.substringBefore(' ')
    if (!isOid(oid)) return null
    val refs =
        first
            .substringAfter(' ', "")
            .takeIf { it.startsWith("(") && it.endsWith(")") }
            ?.removeSurrounding("(", ")")
            ?.split(", ")
            ?.filter { it.isNotEmpty() }
            .orEmpty()
    var author: String? = null
    var time: Long? = null
    var zone: String? = null
    var i = 1
    while (i < lines.size && lines[i].isNotEmpty()) {
        val line = lines[i]
        when {
            line.startsWith("author ") -> {
                author = person(line.removePrefix("author "))?.first
            }

            line.startsWith("committer ") -> {
                val p = person(line.removePrefix("committer ")) ?: return null
                time = p.second
                zone = p.third
            }
        }
        i++
    }
    val message = lines.drop(i + 1).map { it.removePrefix("    ") }
    val summary = message.firstOrNull { it.isNotBlank() }.orEmpty()
    if (author == null || time == null || zone == null) return null
    return LogEntry(oid, oid.take(SHORT_OID), summary, author, time, zone, refs)
}

/** `<name> <<mail>> <seconds> <zone>`: the name, the seconds, the zone. */
private fun person(value: String): Triple<String, Long, String>? {
    val zone = value.substringAfterLast(' ')
    val rest = value.substringBeforeLast(' ', "")
    val seconds = rest.substringAfterLast(' ').toLongOrNull() ?: return null
    val who = rest.substringBeforeLast(' ', "")
    val name = who.substringBeforeLast(" <", who).trimEnd()
    return Triple(name, seconds, zone)
}

/** A full object ID: 40 (SHA-1) or 64 (SHA-256) lower-case hex digits. */
fun isOid(value: String): Boolean =
    (value.length == 40 || value.length == 64) && value.all { it in '0'..'9' || it in 'a'..'f' }

private val HUNK = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@.*""")

/** The most diff lines a diff page shows: past them the diff is cut, as at the display limit. */
const val DIFF_LINES_SHOWN = 20_000

/** The most characters of one diff line a diff page shows; a longer line is cut. */
const val DIFF_LINE_CHARS = 2_000

/**
 * Reads unified diff output (`git diff`, `git show --format=`): a `diff --git` header per file,
 * then its hunks. A combined diff (`diff --cc`, `diff --combined`) gives [Parsed.CombinedDiff].
 * The output is read line by line from the start, and only [maxLines] rows are kept (a file, a
 * hunk header and a line each count one), each line to [maxLineChars] characters: a diff that has
 * more is read as [truncated] and the rest is not read, so a page does not hold more than it can
 * show.
 */
fun parseDiff(
    output: ByteArray,
    truncated: Boolean,
    maxLines: Int = DIFF_LINES_SHOWN,
    maxLineChars: Int = DIFF_LINE_CHARS,
): Parsed<GitDiff> = readDiff(output, truncated, maxLines, maxLineChars) {}

/** [parseDiff], telling [lineRead] of each line it reads. */
internal fun readDiff(
    output: ByteArray,
    truncated: Boolean,
    maxLines: Int,
    maxLineChars: Int,
    lineRead: () -> Unit,
): Parsed<GitDiff> {
    val end = if (truncated) lastLineStart(output) else output.size
    val files = mutableListOf<DiffData>()
    var file: FileBuilder? = null
    var hunk: HunkBuilder? = null
    var rows = 0
    var cut = false

    // Whether one more row fits; at the limit the diff is cut there. A line cut short is not the limit.
    fun room(): Boolean {
        if (rows < maxLines) return true
        cut = true
        return false
    }

    fun endHunk() {
        hunk?.let { file?.hunks?.add(DiffHunk(it.header, it.lines)) }
        hunk = null
    }

    fun endFile() {
        endHunk()
        file?.let { files += it.build() ?: return@let }
        file = null
    }
    var at = 0
    while (at < end) {
        val stop = output.indexOf(LF, at, end)
        val from = at
        at = stop + 1
        lineRead()
        val first = if (stop > from) output[from].toInt().toChar() else LINE_END
        val open = hunk
        if (open != null && (first in CONTENT_MARKS)) {
            if (!room()) break
            rows++
            val content = lineText(output, from + (if (first == LINE_END) 0 else 1), stop, maxLineChars) { cut = true }
            open.lines +=
                when (first) {
                    '+' -> DiffLine(DiffLineKind.Addition, content, null, open.new++)
                    '-' -> DiffLine(DiffLineKind.Deletion, content, open.old++, null)
                    else -> DiffLine(DiffLineKind.Context, content, open.old++, open.new++)
                }
            continue
        }
        if (open != null && first == '\\') continue
        val raw = output.copyOfRange(from, stop)
        val line = text(raw)
        if (line.startsWith("diff --cc ") || line.startsWith("diff --combined ")) return Parsed.CombinedDiff
        if (line.startsWith("diff --git ")) {
            endFile()
            if (!room()) break
            rows++
            file = FileBuilder(raw)
            continue
        }
        val current = file ?: continue
        val match = HUNK.matchEntire(line)
        if (match != null) {
            endHunk()
            if (!room()) break
            rows++
            hunk = HunkBuilder(line, match.groupValues[1].toInt(), match.groupValues[3].toInt())
            continue
        }
        when {
            line.startsWith("--- ") -> {
                current.minus = sidePath(raw, 4, "a/")
            }

            line.startsWith("+++ ") -> {
                current.plus = sidePath(raw, 4, "b/")
            }

            line.startsWith("rename from ") || line.startsWith("copy from ") -> {
                current.from = namePath(raw, line.indexOf(" from ") + 6)
            }

            line.startsWith("rename to ") || line.startsWith("copy to ") -> {
                current.to = namePath(raw, line.indexOf(" to ") + 4)
            }

            line.startsWith("Binary files ") || line == "GIT binary patch" -> {
                current.binary = true
            }
        }
    }
    endFile()
    return Parsed.Ok(GitDiff(files, truncated || cut))
}

// The first character of an empty line, which a hunk reads as an empty context line.
private const val LINE_END = '\n'
private val CONTENT_MARKS = setOf('+', '-', ' ', LINE_END)

/** Where the last line of [bytes] starts: a cut output's last line may be partial and is left out. */
private fun lastLineStart(bytes: ByteArray): Int {
    var start = if (bytes.isNotEmpty() && bytes.last() == LF) bytes.size - 1 else bytes.size
    while (start > 0 && bytes[start - 1] != LF) start--
    return start
}

/** The first [byte] at or after [from] and before [until]; [until] when there is none. */
private fun ByteArray.indexOf(
    byte: Byte,
    from: Int,
    until: Int,
): Int {
    var i = from
    while (i < until && this[i] != byte) i++
    return i
}

/**
 * The text of bytes [from] to [until], to [maxChars] characters. Only as many bytes as that many
 * characters can take are read; a longer line calls [cutShort].
 */
private fun lineText(
    bytes: ByteArray,
    from: Int,
    until: Int,
    maxChars: Int,
    cutShort: () -> Unit,
): String {
    val readTo = minOf(until, from + maxChars * UTF8_MAX_BYTES)
    val text = String(bytes, from, readTo - from, Charsets.UTF_8)
    if (text.length <= maxChars && readTo == until) return text
    cutShort()
    return text.take(maxChars)
}

private const val UTF8_MAX_BYTES = 4

private class HunkBuilder(
    val header: String,
    var old: Int,
    var new: Int,
) {
    val lines = mutableListOf<DiffLine>()
}

private class FileBuilder(
    private val header: ByteArray,
) {
    var minus: String? = null
    var plus: String? = null
    var from: String? = null
    var to: String? = null
    var binary = false
    val hunks = mutableListOf<DiffHunk>()

    fun build(): DiffData? {
        val oldSide = from ?: minus
        val newSide = to ?: plus
        val path = newSide ?: oldSide ?: headerPath() ?: return null
        val old = oldSide?.takeIf { (from != null) && it != path }
        return DiffData(path, old, hunks.toList(), binary)
    }

    /** `diff --git a/<p> b/<p>` with the same path twice, unquoted: the second half. */
    private fun headerPath(): String? {
        val rest = text(header).removePrefix("diff --git ")
        if (rest.startsWith("\"")) {
            val end = rest.indexOf("\" ", 1)
            return if (end < 0) null else sidePathText(rest.substring(end + 2), "b/")
        }
        val half = (rest.length - 1) / 2
        if (rest.length % 2 == 0 || rest[half] != ' ') return null
        val a = rest.substring(0, half)
        val b = rest.substring(half + 1)
        return if (a.removePrefix("a/") == b.removePrefix("b/")) b.removePrefix("b/") else null
    }
}

/** The path of a `---`/`+++` line from [start]: unquoted, its prefix taken off; null for /dev/null. */
private fun sidePath(
    raw: ByteArray,
    start: Int,
    prefix: String,
): String? {
    var value = raw.copyOfRange(start, raw.size)
    // Git ends the name with a tab when it holds a space, for patch(1).
    if (value.isNotEmpty() && value.last() == '\t'.code.toByte() && value.first() != '"'.code.toByte()) {
        value = value.copyOf(value.size - 1)
    }
    val name = text(unquoteC(value))
    if (name == "/dev/null") return null
    return name.removePrefix(prefix)
}

private fun sidePathText(
    value: String,
    prefix: String,
): String = text(unquoteC(value.toByteArray(Charsets.UTF_8))).removePrefix(prefix)

private fun namePath(
    raw: ByteArray,
    start: Int,
): String = text(unquoteC(raw.copyOfRange(start, raw.size)))

/**
 * Reads `git worktree list --porcelain`, with `-z` ([nulSeparated]: NUL after each line, an
 * empty line after each record) or without it (line breaks). The first record is the main
 * worktree.
 */
fun parseWorktrees(
    output: ByteArray,
    nulSeparated: Boolean,
    truncated: Boolean,
): Parsed<GitWorktrees> {
    val lines = splitBytes(output, if (nulSeparated) NUL else LF)
    if (truncated) {
        // Only whole records count: drop what follows the last empty line.
        val lastEnd = lines.indexOfLast { it.isEmpty() }
        while (lines.size > lastEnd + 1) lines.removeAt(lines.size - 1)
    }
    val entries = mutableListOf<WorktreeEntry>()
    var current: WorktreeBuilder? = null
    for (raw in lines) {
        if (raw.isEmpty()) {
            current?.let { entries += it.build(entries.isEmpty()) }
            current = null
            continue
        }
        val line = text(raw)
        val key = line.substringBefore(' ')
        val value = if (line.contains(' ')) line.substringAfter(' ') else null
        if (key == "worktree") {
            current?.let { entries += it.build(entries.isEmpty()) }
            current = WorktreeBuilder(value ?: return Parsed.Unreadable("worktree path"), isUtf8(raw))
            continue
        }
        val open = current ?: return Parsed.Unreadable("worktree record")
        when (key) {
            "HEAD" -> {
                open.head = value
            }

            "branch" -> {
                open.branch = value
            }

            "detached" -> {
                open.detached = true
            }

            "bare" -> {
                open.bare = true
            }

            "locked" -> {
                open.locked = true
                open.lockReason = value?.let { reason(it, nulSeparated) }
            }

            "prunable" -> {
                open.prunable = true
                open.prunableReason = value?.let { reason(it, nulSeparated) }
            }
        }
    }
    current?.let { entries += it.build(entries.isEmpty()) }
    return Parsed.Ok(GitWorktrees(entries, lineBreaksAmbiguous = !nulSeparated, truncated = truncated))
}

/** Without `-z`, Git quotes a reason that holds a line break. */
private fun reason(
    value: String,
    nulSeparated: Boolean,
): String = if (nulSeparated) value else text(unquoteC(value.toByteArray(Charsets.UTF_8)))

private class WorktreeBuilder(
    val path: String,
    val pathIsUtf8: Boolean,
) {
    var head: String? = null
    var branch: String? = null
    var detached = false
    var bare = false
    var locked = false
    var lockReason: String? = null
    var prunable = false
    var prunableReason: String? = null

    fun build(isMain: Boolean) =
        WorktreeEntry(
            name = path.trimEnd('/').substringAfterLast('/'),
            path = path,
            pathIsUtf8 = pathIsUtf8,
            branch = branch?.removePrefix("refs/heads/"),
            oid = head?.take(SHORT_OID).orEmpty(),
            isMain = isMain,
            bare = bare,
            detached = detached,
            locked = locked,
            lockReason = lockReason,
            prunable = prunable,
            prunableReason = prunableReason,
        )
}
