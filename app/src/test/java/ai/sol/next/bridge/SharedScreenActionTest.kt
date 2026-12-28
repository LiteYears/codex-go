// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import android.view.KeyEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SharedScreenActionTest {
    private val tap = """{"type":"click","x":50,"y":200,"button":"left"}"""
    private val double = tap.replace("click", "double_click")
    private val wait = """{"type":"wait","ms":6000}"""
    private fun parse(raw: String, w: Int = 101, h: Int = 201) =
        SharedScreenAction.parse(Json.parseToJsonElement(raw).jsonObject, w, h)

    @Test fun normalizesScreenPixelsAndSupportsAllWrappers() {
        val expected = listOf(SharedScreenAction("tap", 0.5f, 1f))
        assertEquals(expected, parse(tap))
        assertEquals(expected, parse("""{"action":$tap}"""))
        assertEquals(expected, parse("""{"actions":[$tap]}"""))
        assertEquals(expected + expected, parse(double))
        assertNull(parse(tap, w = 1))
        assertNull(parse(tap, h = 1))
        for (badX in listOf("-1", "100.000001", "101", "\"100\"", "null", "true", "1e999")) {
            assertNull(badX, parse(tap.replace("50", badX)))
        }
        assertNull(parse(tap.replace("left", "right")))
        assertNull(parse("""{"action":$tap,"actions":[$tap]}"""))
        assertNull(parse(tap.dropLast(1) + ""","action":"type"}"""))
    }

    @Test fun validatesEveryActionAndTotalBudgetBeforeExecution() {
        assertEquals(4, parse("""{"actions":[$double,$double]}""")?.size)
        assertNull(parse("""{"actions":[$double,$double,$tap]}"""))
        assertNull(parse("""{"actions":[$tap,$wait,$wait]}"""))
        assertNull(parse("""{"actions":[$tap,{"type":"launch","package":"other"}]}"""))
        assertNull(parse(wait.replace("6000", "500.000001")))
        assertEquals(500L, parse("""{"type":"wait"}""")?.single()?.durationMs)
        assertEquals(10000L, parse(wait.replace("6000", "10000"))?.single()?.durationMs)
        assertNull(parse(wait.replace("6000", "10001")))
    }

    @Test fun rejectsDegenerateGesturesAndReversesScrollForTouch() {
        val scroll = """{"type":"scroll","x":50,"y":100,"scroll_x":-75,"scroll_y":50}"""
        assertEquals(SharedScreenAction("swipe", .5f, .5f, 1f, .25f, durationMs = 1200L), parse(scroll)?.single())
        assertNull(parse("""{"type":"scroll","x":0,"y":0,"scroll_x":0,"scroll_y":50}"""))
        assertNull(parse("""{"type":"scroll","x":5,"y":5,"scroll_x":0.1,"scroll_y":0}"""))
        val drag = """{"type":"drag","path":[{"x":0,"y":0},{"x":50,"y":100},{"x":100,"y":200}]}"""
        val vertices = listOf(0 to 0, 500 to 500, 999 to 999)
        assertEquals(SharedScreenAction("drag", durationMs = 600L, path = vertices), parse(drag)?.single())
        val loop = drag.replace("100,\"y\":200", "0,\"y\":0")
        assertEquals(listOf(0 to 0, 500 to 500, 0 to 0), parse(loop)?.single()?.path)
        assertNull(parse(drag.replace("50", "101")))
        assertNull(parse("""{"type":"drag","path":[{"x":20,"y":20},{"x":20,"y":20}]}"""))
    }

    @Test fun acceptsOneSafeKeyAndBoundsNodeAndTextInput() {
        fun key(keys: String) = parse("""{"type":"keypress","keys":[$keys]}""")
        assertEquals(KeyEvent.KEYCODE_ENTER, key("\"Enter\"")?.single()?.keyCode)
        assertNull(key("\"Power\""))
        assertNull(key("\"Ctrl\",\"A\""))
        assertEquals(1, parse("""{"type":"click_node","node_id":1}""")?.single()?.nodeId)
        assertNull(parse("""{"type":"click_node","node_id":0}"""))
        assertNull(parse("""{"type":"long_click_node","node_id":1201}"""))
        val text = "x".repeat(2000)
        assertEquals(text, parse("""{"type":"type","text":"$text"}""")?.single()?.text)
        assertNull(parse("""{"type":"type","text":"x$text"}"""))
    }
}
