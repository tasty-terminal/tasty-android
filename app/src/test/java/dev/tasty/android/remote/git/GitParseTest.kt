package dev.tasty.android.remote.git

import dev.tasty.android.remote.git.Fixtures.bytes
import dev.tasty.android.remote.git.Fixtures.ok
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The readers against outputs Git wrote, and against cut and unusual ones. */
class GitParseTest {
    private val head = "645b8ae44e7941e9600e1aecae4a7c3892e05a0b"

    @Test
    fun statusReadsEveryRecordOfAMeasuredOutput() {
        val status = ok(parseStatus(bytes("status.out"), truncated = false, oldGitFsmonitorUnverified = false))
        assertEquals(BranchInfo(head, "main", null, null, null), status.branch)
        assertEquals(
            listOf(
                StatusEntry(StatusRecord.Changed, '.', 'M', "a.txt"),
                StatusEntry(StatusRecord.Changed, '.', 'D', "gone.txt"),
                StatusEntry(StatusRecord.Changed, 'M', 'M', "mm.txt"),
                StatusEntry(StatusRecord.RenamedOrCopied, 'R', '.', "renamed.txt", "old.txt"),
                StatusEntry(StatusRecord.Untracked, '?', '?', "dir one/nested.txt"),
                StatusEntry(StatusRecord.Untracked, '?', '?', "새파일.txt"),
            ),
            status.entries,
        )
        assertEquals(
            listOf(
                FileStatus.Modified,
                FileStatus.Deleted,
                FileStatus.Modified,
                FileStatus.Renamed,
                FileStatus.Untracked,
                FileStatus.Untracked,
            ),
            status.entries.map { it.status },
        )
        assertFalse(status.truncated)
    }

    @Test
    fun statusReadsAnUnmergedRecord() {
        val status = ok(parseStatus(bytes("status-conflict.out"), truncated = false, oldGitFsmonitorUnverified = false))
        assertEquals(listOf(StatusEntry(StatusRecord.Unmerged, 'U', 'U', "f")), status.entries)
        assertEquals(FileStatus.Conflicted, status.entries.single().status)
    }

    @Test
    fun statusReadsTheBranchHeadersOfANewOrDetachedRepository() {
        val output =
            "# branch.oid (initial)\u0000# branch.head (detached)\u0000# branch.upstream origin/main\u0000" +
                "# branch.ab +2 -3\u00001 A. N... 000000 100644 100644 $head $head added.txt\u0000"
        val status = ok(parseStatus(output.toByteArray(), truncated = false, oldGitFsmonitorUnverified = true))
        assertEquals(BranchInfo(null, null, "origin/main", 2, 3), status.branch)
        assertEquals(FileStatus.Added, status.entries.single().status)
        assertTrue(status.oldGitFsmonitorUnverified)
    }

    @Test
    fun aCutStatusDropsItsLastRecordAndARenameWithoutItsOldPath() {
        val whole = bytes("status.out")
        // Cut inside the last record: it is dropped, the rest stays.
        val cut = whole.copyOf(whole.size - 4)
        val status = ok(parseStatus(cut, truncated = true, oldGitFsmonitorUnverified = false))
        assertEquals(5, status.entries.size)
        assertTrue(status.truncated)
        // Cut right after a rename record, before its old path.
        val text = String(whole, Charsets.UTF_8)
        val afterRename = text.substring(0, text.indexOf("old.txt"))
        val renamedCut =
            ok(parseStatus(afterRename.toByteArray(), truncated = true, oldGitFsmonitorUnverified = false))
        assertEquals(listOf("a.txt", "gone.txt", "mm.txt"), renamedCut.entries.map { it.path })
    }

    @Test
    fun pathsWithLineBreaksTabsAndSpacesComeAsTheyAre() {
        val output =
            "1 .M N... 100644 100644 100644 $head $head new\nline.txt\u0000" +
                "2 R. N... 100644 100644 100644 $head $head R100 tab\there.txt\u0000old  name.txt\u0000" +
                "? sp  ace\n.txt\u0000"
        val status = ok(parseStatus(output.toByteArray(), truncated = false, oldGitFsmonitorUnverified = false))
        assertEquals(listOf("new\nline.txt", "tab\there.txt", "sp  ace\n.txt"), status.entries.map { it.path })
        assertEquals("old  name.txt", status.entries[1].origPath)

        val worktrees = "worktree /srv/a\nb\u0000HEAD $head\u0000branch refs/heads/main\u0000\u0000".toByteArray()
        val list = ok(parseWorktrees(worktrees, nulSeparated = true, truncated = false))
        assertEquals("/srv/a\nb", list.entries.single().path)
    }

    @Test
    fun statusPathsThatAreNotUtf8AreMarked() {
        // `caf\xe9.txt` changed, `old\xff.txt` renamed to `new.txt`, `\xe9` untracked, then a UTF-8 one.
        val latin1 = 0xe9.toByte()
        val output =
            "1 .M N... 100644 100644 100644 $head $head caf".toByteArray() + latin1 +
                ".txt\u00002 R. N... 100644 100644 100644 $head $head R100 new.txt\u0000old".toByteArray() +
                0xff.toByte() + ".txt\u0000? ".toByteArray() + latin1 + "\u0000? 한글.txt\u0000".toByteArray()
        val status = ok(parseStatus(output, truncated = false, oldGitFsmonitorUnverified = false))
        assertEquals(listOf(false, false, false, true), status.entries.map { it.pathsAreUtf8 })
        assertEquals("caf\ufffd.txt", status.entries[0].path)
        assertEquals("new.txt", status.entries[1].path)
    }

    @Test
    fun aStatusRecordOfAnUnknownFormIsUnreadable() {
        val parsed =
            parseStatus("x something\u0000".toByteArray(), truncated = false, oldGitFsmonitorUnverified = false)
        assertTrue(parsed is Parsed.Unreadable)
    }

    @Test
    fun logReadsCommitsRefsAndSummaries() {
        val log = ok(parseLog(bytes("log.out"), truncated = false))
        assertEquals(4, log.entries.size)
        val merge = log.entries[0]
        assertEquals(head, merge.oid)
        assertEquals("645b8ae", merge.oidShort)
        assertEquals("merge feature", merge.summary)
        assertEquals("홍길동", merge.author)
        assertEquals(1700004000L, merge.time)
        assertEquals("+0000", merge.timeZone)
        assertEquals(listOf("HEAD -> main", "wt-branch", "locked-branch", "gone-branch"), merge.refs)
        // The committer's time, not the author's.
        assertEquals(1700002000L, log.entries[2].time)
        assertEquals(emptyList<String>(), log.entries[2].refs)
        val root = log.entries[3]
        assertEquals("첫 커밋", root.summary)
        assertEquals(listOf("tag: v1-annotated", "tag: v1"), root.refs)
    }

    @Test
    fun aCutLogDropsItsLastRecord() {
        val whole = bytes("log.out")
        val log = ok(parseLog(whole.copyOf(whole.size - 10), truncated = true))
        assertEquals(3, log.entries.size)
        assertTrue(log.truncated)
        assertTrue(ok(parseLog(ByteArray(0), truncated = false)).entries.isEmpty())
    }

    @Test
    fun aLogRecordWithoutACommitLineIsUnreadable() {
        assertTrue(parseLog("tree x\n\n    m\n".toByteArray(), truncated = false) is Parsed.Unreadable)
    }

    @Test
    fun diffReadsHunksDeletionsAndARenameWithoutHunks() {
        val diff = ok(parseDiff(bytes("diff-head.out"), truncated = false))
        assertEquals(listOf("a.txt", "gone.txt", "mm.txt", "renamed.txt"), diff.files.map { it.filePath })
        val a = diff.files[0]
        assertNull(a.oldPath)
        assertEquals("@@ -2,3 +2,4 @@ one", a.hunks.single().header)
        assertEquals(
            listOf(
                DiffLine(DiffLineKind.Context, "two", 2, 2),
                DiffLine(DiffLineKind.Context, "three", 3, 3),
                DiffLine(DiffLineKind.Context, "four", 4, 4),
                DiffLine(DiffLineKind.Addition, "changed", null, 5),
            ),
            a.hunks.single().lines,
        )
        val gone = diff.files[1].hunks.single()
        assertEquals(listOf(DiffLine(DiffLineKind.Deletion, "gone", 1, null)), gone.lines)
        val renamed = diff.files[3]
        assertEquals("old.txt", renamed.oldPath)
        assertTrue(renamed.hunks.isEmpty())
    }

    @Test
    fun aMergeCommitDiffIsAgainstItsFirstParent() {
        val diff = ok(parseDiff(bytes("show-merge.out"), truncated = false))
        val file = diff.files.single()
        assertEquals("feat.txt", file.filePath)
        assertEquals(listOf(DiffLine(DiffLineKind.Addition, "feat", null, 1)), file.hunks.single().lines)
    }

    @Test
    fun aCombinedDiffIsReportedAsSuch() {
        val output = "diff --cc f\nindex 1,2..3\n--- a/f\n+++ b/f\n@@@ -1,1 -1,1 +1,1 @@@\n".toByteArray()
        assertEquals(Parsed.CombinedDiff, parseDiff(output, truncated = false))
    }

    @Test
    fun diffReadsQuotedPathsBinaryFilesAndAPathWithASpace() {
        val output =
            (
                "diff --git \"a/tab\\there\" \"b/tab\\there\"\n--- \"a/tab\\there\"\n" +
                    "+++ \"b/tab\\there\"\n@@ -1 +1 @@\n-x\n+y\n" +
                    "diff --git a/img.png b/img.png\nBinary files a/img.png and b/img.png differ\n" +
                    "diff --git a/two words b/two words\n--- a/two words\t\n+++ b/two words\t\n@@ -1 +1 @@\n-p\n+q\n" +
                    "diff --git \"a/\\352\\260\\200.txt\" \"b/\\352\\260\\200.txt\"\nnew file mode 100644\n" +
                    "--- /dev/null\n+++ \"b/\\352\\260\\200.txt\"\n@@ -0,0 +1 @@\n+k\n"
            ).toByteArray()
        val diff = ok(parseDiff(output, truncated = false))
        assertEquals(listOf("tab\there", "img.png", "two words", "가.txt"), diff.files.map { it.filePath })
        assertTrue(diff.files[1].binary)
        assertTrue(diff.files[1].hunks.isEmpty())
    }

    @Test
    fun aCutDiffKeepsWhatCameAndSaysSo() {
        val whole = bytes("diff-head.out")
        val diff = ok(parseDiff(whole.copyOf(whole.size - 3), truncated = true))
        assertTrue(diff.truncated)
        assertEquals("a.txt", diff.files.first().filePath)
    }

    private fun onlyLines(diff: GitDiff): List<DiffLine> {
        val file = diff.files.single()
        return file.hunks.single().lines
    }

    // An untracked file of [lines] as Git compares it with nothing.
    private fun untrackedDiff(lines: List<String>): ByteArray =
        (
            "diff --git a/f.txt b/f.txt\nnew file mode 100644\n--- /dev/null\n+++ b/f.txt\n" +
                "@@ -0,0 +1,${lines.size} @@\n" + lines.joinToString("") { "+$it\n" }
        ).toByteArray()

    @Test
    fun aDiffOfMoreRowsThanAPageShowsIsCutAtThem() {
        // The file and its hunk header are rows of the page too: 10 rows hold 8 lines.
        val diff = ok(parseDiff(untrackedDiff(List(30) { "l$it" }), truncated = false, maxLines = 10))
        assertTrue(diff.truncated)
        assertEquals((0 until 8).map { "l$it" }, onlyLines(diff).map { it.content })
        val whole = ok(parseDiff(untrackedDiff(List(8) { "l$it" }), truncated = false, maxLines = 10))
        assertFalse(whole.truncated)
        assertEquals(8, onlyLines(whole).size)
    }

    @Test
    fun aDiffOfMillionsOfEmptyLinesIsReadOnlyToTheLimit() {
        val lines = 2_000_000
        val body = ByteArray(lines * 2) { if (it % 2 == 0) '+'.code.toByte() else '\n'.code.toByte() }
        val head =
            "diff --git a/e.txt b/e.txt\nnew file mode 100644\n--- /dev/null\n+++ b/e.txt\n" +
                "@@ -0,0 +1,$lines @@\n"
        var read = 0
        val output = head.toByteArray() + body
        val diff = ok(readDiff(output, truncated = false, DIFF_LINES_SHOWN, DIFF_LINE_CHARS) { read++ })
        assertTrue(diff.truncated)
        assertEquals(DIFF_LINES_SHOWN - 2, onlyLines(diff).size)
        // The lines past the limit are not read: the five header lines, the rows, the one that did not fit.
        assertEquals(5 + DIFF_LINES_SHOWN - 2 + 1, read)
    }

    @Test
    fun aCommitOfManyFilesWhoseModeChangedIsCutAtTheLimit() {
        val output =
            (0 until 50).joinToString("") { "diff --git a/f$it b/f$it\nold mode 100644\nnew mode 100755\n" }
        val diff = ok(parseDiff(output.toByteArray(), truncated = false, maxLines = 20))
        assertTrue(diff.truncated)
        assertEquals((0 until 20).map { "f$it" }, diff.files.map { it.filePath })
        val few = ok(parseDiff(output.toByteArray(), truncated = false, maxLines = 50))
        assertFalse(few.truncated)
        assertEquals(50, few.files.size)
    }

    @Test
    fun aLineLongerThanAPageShowsIsCut() {
        val long = "a".repeat(1024 * 1024)
        val diff = ok(parseDiff(untrackedDiff(listOf(long, "b")), truncated = false))
        assertTrue(diff.truncated)
        val lines = onlyLines(diff)
        assertEquals(listOf(DIFF_LINE_CHARS, 1), lines.map { it.content.length })
        assertEquals(listOf(1, 2), lines.map { it.newLineno })
    }

    @Test
    fun worktreesWithNulReadEveryKindOfEntry() {
        val list = ok(parseWorktrees(bytes("worktrees-z.out"), nulSeparated = true, truncated = false))
        assertFalse(list.lineBreaksAmbiguous)
        assertEquals(
            listOf(
                "/srv/work/repo",
                "/srv/work/wt 한글",
                "/srv/work/wt-detached",
                "/srv/work/wt-gone",
                "/srv/work/wt-locked",
            ),
            list.entries.map { it.path },
        )
        val main = list.entries[0]
        assertTrue(main.isMain)
        assertEquals("repo", main.name)
        assertEquals("main", main.branch)
        assertEquals("645b8ae", main.oid)
        assertEquals("wt 한글", list.entries[1].name)
        assertTrue(list.entries[2].detached)
        assertNull(list.entries[2].branch)
        assertTrue(list.entries[3].prunable)
        assertEquals("gitdir file points to non-existent location", list.entries[3].prunableReason)
        assertTrue(list.entries[4].locked)
        assertEquals("보관 중", list.entries[4].lockReason)
        assertTrue(list.entries.drop(1).none { it.isMain })
        assertTrue(list.entries.all { it.pathIsUtf8 })
    }

    @Test
    fun worktreesWithoutNulGiveTheSameEntriesAndSayLineBreaksAreAmbiguous() {
        val z = ok(parseWorktrees(bytes("worktrees-z.out"), nulSeparated = true, truncated = false))
        val lines = ok(parseWorktrees(bytes("worktrees.out"), nulSeparated = false, truncated = false))
        assertEquals(z.entries, lines.entries)
        assertTrue(lines.lineBreaksAmbiguous)
    }

    @Test
    fun aQuotedReasonWithoutNulIsUnquoted() {
        val output = "worktree /srv/r\nHEAD $head\nbranch refs/heads/main\nlocked \"two\\nlines\"\n\n".toByteArray()
        val entry = ok(parseWorktrees(output, nulSeparated = false, truncated = false)).entries.single()
        assertEquals("two\nlines", entry.lockReason)
    }

    @Test
    fun aBareMainWorktreeAndAPathThatIsNotUtf8() {
        val output =
            byteArrayOf(*"worktree /srv/r.git\u0000bare\u0000\u0000worktree /srv/".toByteArray(), 0xff.toByte()) +
                "x\u0000HEAD $head\u0000detached\u0000\u0000".toByteArray()
        val list = ok(parseWorktrees(output, nulSeparated = true, truncated = false))
        assertTrue(list.entries[0].bare)
        assertFalse(list.entries[1].pathIsUtf8)
    }

    @Test
    fun aCutWorktreeListKeepsOnlyWholeRecords() {
        val whole = bytes("worktrees-z.out")
        val list = ok(parseWorktrees(whole.copyOf(whole.size - 5), nulSeparated = true, truncated = true))
        assertEquals(4, list.entries.size)
        assertTrue(list.truncated)
    }

    @Test
    fun cQuotingIsUndone() {
        assertEquals("plain", String(unquoteC("plain".toByteArray())))
        assertEquals("a\tb\"c\\d", String(unquoteC("\"a\\tb\\\"c\\\\d\"".toByteArray())))
        assertEquals("가", String(unquoteC("\"\\352\\260\\200\"".toByteArray()), Charsets.UTF_8))
        // An octal escape cut short at the end stays as it came.
        assertEquals("x1", String(unquoteC("\"x\\1\"".toByteArray())))
    }

    @Test
    fun objectIdsAreFullLowerCaseHex() {
        assertTrue(isOid(head))
        assertTrue(isOid("a".repeat(64)))
        assertFalse(isOid(head.take(7)))
        assertFalse(isOid(head.uppercase()))
        assertFalse(isOid("-" + head.drop(1)))
    }
}
