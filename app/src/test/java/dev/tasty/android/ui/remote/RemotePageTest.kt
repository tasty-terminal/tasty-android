package dev.tasty.android.ui.remote

import dev.tasty.android.core.ProfileShell
import dev.tasty.android.core.SshProfile
import dev.tasty.android.net.HostEndpoint
import dev.tasty.android.net.HostEndpoints
import dev.tasty.android.net.SshProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.tasty_net.SshBackendKindRecord
import uniffi.tasty_net.SshSessionCauseKind
import uniffi.tasty_net.SshSessionCauseRecord
import uniffi.tasty_net.SshSessionHandlesRecord
import uniffi.tasty_net.SshSessionRecord
import uniffi.tasty_net.SshSessionStateKind

/** What the Remote page works out from the hosts, the stored keys and the session records. */
class RemotePageTest {
    private fun profile(
        id: String,
        alias: String = id,
        keys: List<String> = emptyList(),
    ) = SshProfile(id, alias, keys, ProfileShell.AUTO, SshProfiles.NO_DISCOVERY)

    private fun record(
        host: String,
        port: UShort?,
        user: String?,
        state: SshSessionStateKind,
        cause: SshSessionCauseKind? = null,
        retryable: Boolean = false,
    ) = SshSessionRecord(
        1u,
        SshBackendKindRecord.EMBEDDED,
        host,
        port,
        user,
        SshSessionHandlesRecord(0u, 0u, 0u, 0u),
        state,
        cause?.let { SshSessionCauseRecord(it, "code", "the record's text", retryable) },
    )

    @Test
    fun theProblemsComeInTheHostPageOrder() {
        val keys = (1..101).map { "k$it" }
        val problems =
            HostProblems.of(profile("p", keys = keys + "gone"), notDestination = true, storedKeys = keys.toSet())
        assertEquals(
            listOf(HostProblem.NotDestination, HostProblem.TooManyKeys, HostProblem.MissingKey("gone")),
            problems,
        )
    }

    @Test
    fun aHostAtTheKeyLimitHasNoProblem() {
        val keys = (1..HostProblems.MAX_KEYS).map { "k$it" }
        assertEquals(emptyList<HostProblem>(), HostProblems.of(profile("p", keys = keys), false, keys.toSet()))
        assertEquals(100, HostProblems.MAX_KEYS)
    }

    @Test
    fun keysThatCouldNotBeListedAreNotCalledMissing() {
        assertEquals(emptyList<HostProblem>(), HostProblems.of(profile("p", keys = listOf("a")), false, null))
        assertEquals(
            listOf(HostProblem.MissingKey("a"), HostProblem.MissingKey("b")),
            HostProblems.of(profile("p", keys = listOf("a", "b", "c")), false, setOf("c")),
        )
    }

    @Test
    fun aSessionBelongsToTheOneHostThatAnswersToIt() {
        val endpoints =
            mapOf(
                "a" to HostEndpoint("build.example.com", 22, "dev"),
                "b" to HostEndpoint("build.example.com", 2222, "dev"),
                "c" to HostEndpoint("nas", 22, null),
                "d" to HostEndpoint("nas", 22, null),
            )
        val open = SshSessionStateKind.OPEN
        val all = endpoints.keys
        // A record with no port is on 22.
        assertEquals("a", HostEndpoints.owner(record("build.example.com", null, "dev", open), endpoints, all))
        assertEquals("b", HostEndpoints.owner(record("build.example.com", 2222u, "dev", open), endpoints, all))
        // Another user, or two hosts that answer: no host.
        assertNull(HostEndpoints.owner(record("build.example.com", 22u, "root", open), endpoints, all))
        assertNull(HostEndpoints.owner(record("nas", 22u, null, open), endpoints, all))
        assertNull(HostEndpoints.owner(record("other", 22u, "dev", open), emptyMap(), emptySet()))
        // An endpoint of a host that is no longer listed does not count.
        assertEquals("a", HostEndpoints.owner(record("build.example.com", 22u, "dev", open), endpoints, setOf("a")))
    }

    @Test
    fun aSessionBelongsToNoHostWhileAnyHostsEndpointIsUnknown() {
        val open = record("box.example.com", 22u, "dev", SshSessionStateKind.OPEN)
        // Two hosts lead to the same place; only the first was checked.
        val first = mapOf("a" to HostEndpoint("box.example.com", 22, "dev"))
        val both = setOf("a", "b")
        assertNull(HostEndpoints.owner(open, first, both))
        val summary = SessionSummary.of(listOf(open), first, both)
        assertEquals(emptyMap<String, Int>(), summary.openByProfile)
        // Once the second is known, two answer: still no host.
        val second = first + ("b" to HostEndpoint("box.example.com", 22, "dev"))
        assertNull(HostEndpoints.owner(open, second, both))
        // A host that leads elsewhere, once known, leaves the session to the first.
        val elsewhere = first + ("b" to HostEndpoint("nas.example.com", 22, "dev"))
        assertEquals("a", HostEndpoints.owner(open, elsewhere, both))
    }

    @Test
    fun theSetAsideNoteStaysUntilItsBandIsUpAndTheBandShowsOnce() {
        val note =
            object : SetAsideNote {
                var marked = true

                override fun peek() = marked

                override fun take() {
                    marked = false
                }
            }
        // A read found the note, and the page went before it put the band up: the note stays.
        assertTrue(note.peek())
        assertFalse(SetAsideBand().takesNote(note.peek()))
        // The next page reads it again and puts the band up; then the note is taken.
        val read = note.peek()
        val band = SetAsideBand().afterRead(read)
        assertEquals(SetAsideBand(shown = true, told = true), band)
        assertTrue(band.takesNote(read))
        note.take()
        assertFalse(note.peek())
        // Closed, the band stays closed for the same read, and for a page made again with its state.
        val closed = band.closed()
        assertEquals(closed, closed.afterRead(read))
        assertFalse(closed.afterRead(read).shown)
        // A read without the note shows nothing.
        assertEquals(SetAsideBand(), SetAsideBand().afterRead(false))
    }

    @Test
    fun theSummaryCountsEverySessionAndEachHostItsOwn() {
        val endpoints = mapOf("a" to HostEndpoint("box", 22, "me"))
        val records =
            listOf(
                record("box", 22u, "me", SshSessionStateKind.OPEN),
                record("box", 22u, "me", SshSessionStateKind.CLOSED, SshSessionCauseKind.Released),
                record("far", 2200u, "me", SshSessionStateKind.CLOSED, SshSessionCauseKind.Lost("reset by peer")),
                record("far", 22u, null, SshSessionStateKind.CLOSED, SshSessionCauseKind.Other, retryable = true),
            )
        val summary = SessionSummary.of(records, endpoints, setOf("a"))
        assertEquals(1, summary.open)
        assertEquals(mapOf("a" to 1), summary.openByProfile)
        assertEquals(mapOf("a" to 1), summary.closedByProfile)
        assertEquals(
            listOf(
                ClosedSession("a", "me@box", SshSessionCauseKind.Released, "the record's text", false),
                ClosedSession(
                    null,
                    "me@far:2200",
                    SshSessionCauseKind.Lost("reset by peer"),
                    "the record's text",
                    false,
                ),
                ClosedSession(null, "far", SshSessionCauseKind.Other, "the record's text", true),
            ),
            summary.closed,
        )
    }

    @Test
    fun aClosedSessionWithoutACauseKeepsNoText() {
        val summary =
            SessionSummary.of(listOf(record("box", 22u, "me", SshSessionStateKind.CLOSED)), emptyMap(), emptySet())
        assertEquals(listOf(ClosedSession(null, "me@box", null, "", false)), summary.closed)
    }

    @Test
    fun shellValuesAreWrittenAsSshSettingsWriteThem() {
        assertEquals(
            listOf("auto", "posix", "powershell", "cmd"),
            ProfileShell.entries.map(::shellValue),
        )
    }

    @Test
    fun aBackStackReadsBackAsItWasKept() {
        val routes =
            listOf(
                RemoteRoute.Hosts,
                RemoteRoute.Destination(RemotePlace("git", "p1", "/srv/repo")),
                RemoteRoute.Destination(RemotePlace("explorer", "p1", null)),
            )
        for (route in routes) assertEquals(route, RemoteRoute.decode(RemoteRoute.encode(route)))
        assertNull(RemoteRoute.decode("something else"))
        assertNull(RemoteRoute.decode(""))
    }

    @Test
    fun aSettingsCheckKeepsTheCommandAPageHandedIn() {
        val command = "LC_ALL=C git -C '/srv/my repo' status --porcelain=v1 -z"
        val routes =
            listOf(RemoteRoute.Inspect("p1"), RemoteRoute.Inspect("p1", command), RemoteRoute.Inspect("p1", ""))
        for (route in routes) assertEquals(route, RemoteRoute.decode(RemoteRoute.encode(route)))
        // The host page's settings check is written as it was before commands came in.
        assertEquals("inspect\u001Fp1", RemoteRoute.encode(RemoteRoute.Inspect("p1")))
        // A command that cannot be kept in one line opens the page as without one.
        val split = RemoteRoute.Inspect("p1", "a\u001Fb")
        assertEquals(RemoteRoute.Inspect("p1"), RemoteRoute.decode(RemoteRoute.encode(split)))
    }

    private val host = RemoteRoute.Host("p1")
    private val git = RemoteRoute.Destination(RemotePlace("git", "p1", "/srv/repo"))
    private val explorer = RemoteRoute.Destination(RemotePlace("explorer", "p1", null))

    @Test
    fun aHostPageIsKeptOnlyUnderADestination() {
        fun kept(vararg over: RemoteRoute): Boolean {
            val stack = listOf(RemoteRoute.Hosts, host) + over
            return KeptPages.keptUnder(stack, KeptPages.slotsOf(stack)[1])
        }
        assertTrue(kept(git))
        assertTrue(kept(explorer))
        assertTrue(kept(git, RemoteRoute.Inspect("p1")))
        // Under the keys, the SSH config or the settings check, the page reads its host again when it comes back.
        assertFalse(kept(RemoteRoute.Keys))
        assertFalse(kept(RemoteRoute.Config))
        assertFalse(kept(RemoteRoute.Inspect("p1")))
        assertFalse(kept())
        // Not in the stack any more.
        val stack = listOf(RemoteRoute.Hosts, git)
        assertFalse(KeptPages.keptUnder(stack, KeptPages.slotsOf(listOf(RemoteRoute.Hosts, host, git))[1]))
    }

    @Test
    fun aKeptHostPageIsReleasedWhenItLeavesTheStackAlsoAfterARecreation() {
        val dropped = mutableListOf<String>()
        val kept = KeptPages { dropped += it }
        val stack = listOf(RemoteRoute.Hosts, host, git)
        val slots = KeptPages.slotsOf(stack)
        kept.keep(slots[1], "model-1")
        assertEquals(emptyList<String>(), kept.settle(slots))
        assertTrue(kept.holds(slots[1]))
        // The activity is made again: nothing of the screen that kept the page is left but the
        // kept pages themselves, and the new screen folds the stack to the Remote page.
        assertEquals(listOf(slots[1]), kept.settle(KeptPages.slotsOf(listOf(RemoteRoute.Hosts))))
        assertEquals(listOf("model-1"), dropped)
        assertFalse(kept.holds(slots[1]))
    }

    @Test
    fun aKeptHostPageThatShowsAgainIsNoLongerKept() {
        val dropped = mutableListOf<String>()
        val kept = KeptPages { dropped += it }
        val slots = KeptPages.slotsOf(listOf(RemoteRoute.Hosts, host, git))
        kept.keep(slots[1], "model-1")
        // Back from Git: the host page is on top and owns its model again.
        assertEquals(emptyList<String>(), kept.settle(slots.take(2)))
        assertFalse(kept.holds(slots[1]))
        assertEquals(emptyList<String>(), dropped)
        // The remote screens close with a page kept: it is released.
        kept.keep(slots[1], "model-2")
        kept.dropAll()
        assertEquals(listOf("model-2"), dropped)
    }

    @Test
    fun explorerIsKeptOnlyUnderADestination() {
        fun kept(vararg over: RemoteRoute): Boolean {
            val stack = listOf(RemoteRoute.Hosts, host, explorer) + over
            return KeptPages.keptUnder(stack, KeptPages.slotsOf(stack)[2])
        }
        assertTrue(kept(git))
        assertTrue(kept(RemoteRoute.Destination(RemotePlace("explorer", "p1", "/srv/repo"))))
        assertTrue(kept(git, RemoteRoute.Inspect("p1")))
        assertFalse(kept(RemoteRoute.Inspect("p1")))
        assertFalse(kept())
    }

    @Test
    fun gitIsKeptOnlyUnderADestination() {
        fun kept(vararg over: RemoteRoute): Boolean {
            val stack = listOf(RemoteRoute.Hosts, host, git) + over
            return KeptPages.keptUnder(stack, KeptPages.slotsOf(stack)[2])
        }
        assertTrue(kept(RemoteRoute.Destination(RemotePlace("explorer", "p1", "/srv/repo-side"))))
        assertTrue(kept(explorer, RemoteRoute.Inspect("p1")))
        // Under the settings check, the page reads its repository again when it comes back.
        assertFalse(kept(RemoteRoute.Inspect("p1")))
        assertFalse(kept())
        // A destination this build does not know keeps nothing under it.
        val unknown = RemoteRoute.Destination(RemotePlace("other", "p1", "/srv/repo"))
        val stack = listOf(RemoteRoute.Hosts, host, unknown, explorer)
        assertFalse(KeptPages.keptUnder(stack, KeptPages.slotsOf(stack)[2]))
    }

    @Test
    fun aPageThatLeavesFromTheTopLeavesItsSavedStateToo() {
        val withExplorer = KeptPages.slotsOf(listOf(RemoteRoute.Hosts, host, git, explorer))
        val back = KeptPages.slotsOf(listOf(RemoteRoute.Hosts, host, git))
        // Explorer closed on top: its place goes, though no kept page names it.
        assertEquals(listOf(withExplorer[3]), KeptPages.leftBetween(withExplorer, back))
        // Covered by another page, nothing leaves.
        val covered = KeptPages.slotsOf(listOf(RemoteRoute.Hosts, host, git, explorer, git))
        assertEquals(emptyList<String>(), KeptPages.leftBetween(withExplorer, covered))
        // A fold to the Remote page takes every page above it.
        assertEquals(withExplorer.drop(1), KeptPages.leftBetween(withExplorer, withExplorer.take(1)))
        // Right after a recreation there is no composition before: nothing goes.
        assertEquals(emptyList<String>(), KeptPages.leftBetween(emptyList(), withExplorer))
        // Another page at the same depth is another place.
        val other = KeptPages.slotsOf(listOf(RemoteRoute.Hosts, host, git, RemoteRoute.Inspect("p1")))
        assertEquals(listOf(withExplorer[3]), KeptPages.leftBetween(withExplorer, other))
    }

    @Test
    fun aKeptGitPageIsReleasedByItsOwnReleaseWhenItLeavesTheStack() {
        val gitsDropped = mutableListOf<String>()
        val kept = KeptPages { error("the host pages' release is not the Git page's") }
        val slots = KeptPages.slotsOf(listOf(RemoteRoute.Hosts, host, git, explorer))
        kept.keep(slots[2], "git-1") { gitsDropped += it }
        // Back from Explorer: Git is on top and owns its model again; nothing is released.
        assertEquals(emptyList<String>(), kept.settle(slots.take(3)))
        assertFalse(kept.holds(slots[2]))
        assertEquals(emptyList<String>(), gitsDropped)
        // Covered again, then the stack folds to the host page (also after a recreation).
        kept.keep(slots[2], "git-1") { gitsDropped += it }
        assertEquals(listOf(slots[2]), kept.settle(slots.take(2)))
        assertEquals(listOf("git-1"), gitsDropped)
        // The remote screens close with Git kept: its own release runs.
        kept.keep(slots[2], "git-2") { gitsDropped += it }
        kept.dropAll()
        assertEquals(listOf("git-1", "git-2"), gitsDropped)
    }

    @Test
    fun aKeptExplorerIsReleasedByItsOwnReleaseWhenItLeavesTheStack() {
        val hostsDropped = mutableListOf<String>()
        val explorersDropped = mutableListOf<String>()
        val kept = KeptPages { hostsDropped += it }
        val slots = KeptPages.slotsOf(listOf(RemoteRoute.Hosts, host, explorer, git))
        kept.keep(slots[1], "host-1")
        kept.keep(slots[2], "explorer-1") { explorersDropped += it }
        // Back from Git: Explorer is on top and owns its model again; nothing is released.
        assertEquals(emptyList<String>(), kept.settle(slots.take(3)))
        assertFalse(kept.holds(slots[2]))
        assertTrue(kept.holds(slots[1]))
        assertEquals(emptyList<String>(), explorersDropped)
        // Covered again, then the stack folds to the Remote page (also after a recreation).
        kept.keep(slots[2], "explorer-1") { explorersDropped += it }
        assertEquals(listOf(slots[1], slots[2]), kept.settle(KeptPages.slotsOf(listOf(RemoteRoute.Hosts))))
        assertEquals(listOf("explorer-1"), explorersDropped)
        assertEquals(listOf("host-1"), hostsDropped)
        // The remote screens close with Explorer kept: its own release runs.
        kept.keep(slots[2], "explorer-2") { explorersDropped += it }
        kept.dropAll()
        assertEquals(listOf("explorer-1", "explorer-2"), explorersDropped)
    }
}
