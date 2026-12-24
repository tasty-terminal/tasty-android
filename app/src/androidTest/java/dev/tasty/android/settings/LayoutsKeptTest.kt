package dev.tasty.android.settings

import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The layouts between two starts: they read back as they were, and a value that is broken starts anew. */
@RunWith(AndroidJUnit4::class)
class LayoutsKeptTest {
    private val stored = StoredSettings("layouts_kept_test")

    private val bays =
        mapOf(
            Edge.Left to LayoutBay(on = true, BayWidth.Wide, listOf(BayWidget.Workspaces, BayWidget.Logo)),
            Edge.Right to LayoutBay(on = false, BayWidth.Narrow),
            Edge.Bottom to LayoutBay(on = true, widgets = listOf(BayWidget.Buttons)),
        )
    private val place = PadPlace(PadAxis.Free(0.33335f), PadAxis.End)
    private val full =
        Layouts(
            active =
                listOf(
                    Layout("a", "Desk", LayoutSetup.of(bays, easy = false, list = true, pad = false, place = place)),
                    Layout("b", "", LayoutSetup.of()),
                ),
            spare = listOf(Layout("c", "세로 \"2\"", LayoutSetup.of(place = PadPlace(PadAxis.Start, PadAxis.Free(1f))))),
            sizes =
                listOf(
                    SizeChoice(ScreenSize(800, 360), "a", setOf(Edge.Left, Edge.Bottom)),
                    SizeChoice(ScreenSize(360, 400, split = true), "b", met = 3),
                ),
        )

    @Before
    @After
    fun clear() = stored.clear()

    @Test
    fun layoutsReadBackAsTheyWereWritten() {
        assertEquals(Layouts(), stored.read().layouts.value)
        stored.read().updateLayouts { full }
        assertEquals(full, stored.read().layouts.value)
        assertEquals(full, SettingsJson.layouts(JSONObject(SettingsJson.text(full))))
    }

    @Test
    fun aBrokenValueStartsWithNoLayoutAndLeavesTheOtherSettings() {
        val sound = SettingsJson.text(full)

        fun broken(change: JSONObject.() -> Unit) = JSONObject(sound).apply(change).toString()

        fun JSONObject.first(list: String) = getJSONArray(list).getJSONObject(0)
        val values =
            listOf(
                "",
                "not json",
                "{}",
                broken { remove("spare") },
                broken { first("active").remove("id") },
                broken { first("active").getJSONObject("bars").remove("top") },
                broken { first("sizes").put("width", 0) },
                broken { first("sizes").remove("met") },
                broken { first("sizes").put("layout", "c") },
                broken { first("spare").put("id", "a") },
                broken {
                    put(
                        "active",
                        JSONArray(List(6) { JSONObject(first("active").toString()).put("id", "n$it") }),
                    )
                },
            )
        for (value in values) {
            stored.prefs.edit(commit = true) {
                putString(SettingsKey.Layouts.id, value)
                putString(SettingsKey.KeyRemote.id, "{\"rows\":1,\"cols\":1,\"keys\":[null]}")
            }
            val read = stored.read()
            assertEquals(value, Layouts(), read.layouts.value)
            assertEquals(1, read.pad.value.rows)
            assertThrows(JSONException::class.java) { SettingsJson.layouts(JSONObject(value)) }
        }
    }

    @Test
    fun aChangeThatChangesNothingKeptIsNotWritten() {
        val settings = stored.read()
        settings.updateLayouts { full }
        // A mark in place of the text: a write would take it away.
        stored.prefs.edit(commit = true) { putString(SettingsKey.Layouts.id, MARK) }
        settings.updateLayouts { it }
        settings.updateLayouts { it.rested(ScreenSize(800, 360), "unused") }
        settings.updateLayouts { it.changed("a") { setup -> setup } }
        // A size that has no choice yet keeps what is put away there to itself.
        settings.updateLayouts { it.toggled(ScreenSize(700, 360), Edge.Left) }
        assertEquals(
            emptySet<Edge>(),
            settings.layouts.value
                .shown(ScreenSize(700, 360))
                .away - Edge.Bottom,
        )
        assertEquals(MARK, settings.text(SettingsKey.Layouts))
        settings.updateLayouts { it.changed("a") { setup -> setup.with(list = false) } }
        assertEquals(full.changed("a") { it.with(list = false) }, stored.read().layouts.value)
    }

    @Test
    fun aNameThisAppDoesNotKnowIsLeftOut() {
        val json = JSONObject(SettingsJson.text(full))
        val left =
            json
                .getJSONArray("active")
                .getJSONObject(0)
                .getJSONObject("bars")
                .getJSONObject("left")
        left.put("width", "vast").getJSONArray("widgets").put("clock")
        json
            .getJSONArray("sizes")
            .getJSONObject(0)
            .getJSONArray("collapsed")
            .put("middle")
        val read = SettingsJson.layouts(json)
        val kept = bays.getValue(Edge.Left).copy(width = null)
        assertEquals(full.changed("a") { it.with(it.bays + (Edge.Left to kept)) }, read)
    }

    @Test
    fun whatAnAppFromBeforeTheLayoutsKeptIsNotRead() {
        stored.prefs.edit(commit = true) {
            putString("screen_sizes", "{\"sizes\":[{\"width\":360,\"height\":800,\"setup\":{\"easy\":false}}]}")
            putString("floating_keys_place", "{\"x\":\"start\",\"y\":0.25}")
            putString(SettingsKey.EasyControls.id, "{\"on\":false,\"buttons\":[]}")
        }
        assertEquals(Layouts(), stored.read().layouts.value)
    }

    private companion object {
        const val MARK = "a mark"
    }
}
