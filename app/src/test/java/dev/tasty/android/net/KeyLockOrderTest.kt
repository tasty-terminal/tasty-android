package dev.tasty.android.net

import dev.tasty.android.core.FileChange
import dev.tasty.android.core.ProfileShell
import dev.tasty.android.core.SshProfile
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The key vault's change lock, the profile lock and the table of key names are taken in one order
 * (see [KeyNames]), so the three works that use more than one of them end when they overlap.
 *
 * The profile save is the real call. Adding a key and registering a profile cannot run whole on
 * the JVM (the Keystore, the Rust library), so each takes its locks here through the calls it
 * makes them with: [SshKeys] adds a key in [KeyNames.whileNotDeleting], the vault's change lock
 * and the profile lock; [SshTargets.ensure] reads the stored profile in the vault's change lock.
 */
class KeyLockOrderTest {
    @Test
    fun addingAKeyRegisteringAndSavingAProfileTogetherAllEnd() {
        val stored = SshProfile("p1", "box", emptyList(), ProfileShell.AUTO, SshProfiles.NO_DISCOVERY)
        val adding = CountDownLatch(1)
        val registering = CountDownLatch(1)
        val saving = CountDownLatch(1)
        val wait = { others: List<CountDownLatch> -> others.forEach { it.await(STEP_SECONDS, TimeUnit.SECONDS) } }
        val profiles =
            SshProfiles(
                File("unused-profiles"),
                loadFile = {
                    // Only the save waits here: it holds the profile lock while the others get to
                    // the lock each of them holds.
                    if (Thread.currentThread().name == SAVER) {
                        saving.countDown()
                        wait(listOf(adding, registering))
                    }
                    listOf(stored)
                },
            ) { _, _ -> FileChange.Published }
        val vault = KeyVault(File("unused-keys"), "unused") { _, _ -> FileChange.Unchanged }
        val results = arrayOfNulls<Any>(3)
        val workers =
            listOf(
                thread(name = "adder", isDaemon = true) {
                    results[0] =
                        KeyNames.whileNotDeleting(KEY) {
                            adding.countDown()
                            wait(listOf(registering, saving))
                            vault.withChangeLock { profiles.list().size }
                        }
                },
                thread(name = "opener", isDaemon = true) {
                    results[1] =
                        vault.withChangeLock {
                            registering.countDown()
                            wait(listOf(adding, saving))
                            profiles.get(stored.id)
                        }
                },
                thread(name = SAVER, isDaemon = true) {
                    results[2] = profiles.update(stored.copy(keyNames = listOf(KEY)))
                },
            )
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(END_SECONDS)
        for (worker in workers) worker.join(maxOf(1, TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())))
        assertEquals("still running", emptyList<String>(), workers.filter { it.isAlive }.map { it.name })
        assertEquals(listOf(1, stored, ProfileSave.Published), results.toList())
    }

    private companion object {
        const val KEY = "lock-order-key"
        const val SAVER = "saver"
        const val STEP_SECONDS = 2L
        const val END_SECONDS = 15L
    }
}
