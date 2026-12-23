package dev.tasty.android.settings

import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors

/** Changes of the settings from several threads at once, and the sweep of the icon files beside them. */
@RunWith(AndroidJUnit4::class)
class SettingsWritesTest {
    private val stored = StoredSettings("settings_writes_test")
    private val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()

    @Before
    @After
    fun clear() = stored.clear()

    /** Runs each of [works] on a thread of its own, all started together, and fails when one does. */
    private fun together(vararg works: () -> Unit) {
        val start = CyclicBarrier(works.size)
        val threads = Executors.newFixedThreadPool(works.size)
        try {
            works
                .map { work ->
                    threads.submit(
                        Callable {
                            start.await()
                            work()
                        },
                    )
                }.forEach { it.get() }
        } finally {
            threads.shutdownNow()
        }
    }

    @Test
    fun noChangeIsLostAndWhatIsStoredIsInEffect() {
        val settings = stored.read()
        val setup = LayoutSetup.of()

        fun adds(name: String): () -> Unit =
            {
                repeat(TIMES) { count ->
                    settings.updateLayouts { it.withSpares(listOf(Layout("$name$count", name, setup))) }
                    settings.updateEasy { it.copy(icons = it.icons + ("$name$count" to UserIcon("$name$count", true))) }
                    settings.updatePad { it.swapped(0, 0, 0, 1) }
                    settings.saveKeys(Keybindings.DEFAULT.with(AppAction.NewTab, listOf(KeyChord(key = name))))
                }
            }
        repeat(ROUNDS) {
            settings.updateLayouts { Layouts() }
            settings.updateEasy { EasyControls.FIRST }
            together(adds("a"), adds("b"), adds("c"))
            assertEquals(3 * TIMES, settings.layouts.value.spare.size)
            assertEquals(3 * TIMES, settings.easy.value.icons.size)
            val next = stored.read()
            assertEquals(settings.layouts.value, next.layouts.value)
            assertEquals(settings.easy.value, next.easy.value)
            assertEquals(settings.pad.value, next.pad.value)
            assertEquals(settings.keys.value, next.keys.value)
        }
    }

    @Test
    fun anIconAddedDuringASweepHasItsFile() {
        val settings = stored.read()
        repeat(ROUNDS) {
            together(
                { repeat(TIMES) { settings.addIcon(svg, colored = false) } },
                { repeat(TIMES) { settings.sweepIcons() } },
            )
            val files =
                stored.icons
                    .list()
                    .orEmpty()
                    .toSet()
            assertEquals(settings.easy.value.icons.keys, files)
        }
        settings.sweepIcons()
        assertEquals(
            emptyList<String>(),
            stored.icons
                .list()
                .orEmpty()
                .toList(),
        )
    }

    @Test
    fun nothingIsSweptWhileAnImportIsPending() {
        val settings = stored.read()
        val icon = settings.addIcon(svg, colored = false)
        stored.prefs.edit(commit = true) { putString(SettingsKey.ImportPending.id, "{}") }
        settings.sweepIcons()
        assertEquals(setOf(icon.file), settings.easy.value.icons.keys)
        assertEquals(
            listOf(icon.file),
            stored.icons
                .list()
                .orEmpty()
                .toList(),
        )
        stored.prefs.edit(commit = true) { remove(SettingsKey.ImportPending.id) }
        settings.sweepIcons()
        assertEquals(emptySet<String>(), settings.easy.value.icons.keys)
        assertEquals(
            0,
            stored.icons
                .list()
                .orEmpty()
                .size,
        )
    }

    private companion object {
        const val TIMES = 25
        const val ROUNDS = 8
    }
}
