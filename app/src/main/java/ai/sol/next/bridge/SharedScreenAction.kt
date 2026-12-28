// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import android.view.KeyEvent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.util.Locale
import kotlin.math.roundToInt

internal data class SharedScreenAction(
    val action: String,
    val x: Float = 0f,
    val y: Float = 0f,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val text: String = "",
    val keyCode: Int = -1,
    val nodeId: Int = -1,
    val durationMs: Long = 320L,
    val path: List<Pair<Int, Int>> = emptyList(),
) {
    companion object {
        const val GUIDE: String = "Send {\"actions\":[...]} or one action object. Use fresh accessibility node IDs for click_node/long_click_node {node_id} when available. Coordinates are screen pixels: click/double_click {x,y}; drag {path:[{x,y},...]}; scroll {x,y,scroll_x,scroll_y}; type {text}; keypress one safe key such as ENTER, TAB, DEL, BACKSPACE, DELETE, ESC, SPACE, UP, DOWN, LEFT, RIGHT, PAGEUP, PAGEDOWN, END, BACK, or HOME; wait {ms} (ms optional); screenshot."

        const val MAX_ACTIONS = 4
        const val DEFAULT_WAIT_MS = 500L
        const val MAX_WAIT_MS = 10_000L
        private const val MAX_TEXT_LENGTH = 2_000
        private const val SCROLL_DURATION_MS = 1_200L

        /** Parses a computer-use action list or one model-produced action into normalized input. */
        fun parse(raw: JsonObject, width: Int, height: Int): List<SharedScreenAction>? {
            if (width <= 1 || height <= 1) return null

            val entries: List<JsonObject> = when {
                raw.containsKey("actions") -> {
                    if (!raw.keys.all { it == "actions" }) return null
                    val actions = raw["actions"] as? JsonArray ?: return null
                    if (actions.isEmpty() || actions.size > MAX_ACTIONS) return null
                    actions.map { it as? JsonObject ?: return null }
                }
                raw["action"] is JsonObject -> {
                    if (raw.keys != setOf("action")) return null
                    listOf(raw["action"] as JsonObject)
                }
                else -> listOf(raw)
            }

            val out = ArrayList<SharedScreenAction>(entries.size)
            var waitMs = 0L
            for (entry in entries) {
                if (entry.containsKey("type") && entry.containsKey("action") && entry["type"] != entry["action"]) return null
                val typeValue = entry["type"] ?: entry["action"] ?: return null
                val type = (typeValue as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?.lowercase(Locale.ROOT) ?: return null
                val parsed = parseOne(type, entry, width, height) ?: return null
                // The dispatcher has a single deadline for the whole batch. Reject excessive
                // delays before it executes a preceding tap or text input.
                if (type == "wait") {
                    waitMs += parsed.single().durationMs
                    if (waitMs > MAX_WAIT_MS) return null
                }
                out += parsed
                if (out.size > MAX_ACTIONS) return null
            }
            return out.takeIf { it.isNotEmpty() }
        }

        private fun parseOne(type: String, obj: JsonObject, width: Int, height: Int): List<SharedScreenAction>? {
            return when (type) {
                "click" -> {
                    if (!onlyKeys(obj, "type", "action", "x", "y", "button")) return null
                    if (!leftButtonOnly(obj)) return null
                    val (x, y) = point(obj, width, height) ?: return null
                    listOf(SharedScreenAction("tap", x = x, y = y))
                }
                "double_click" -> {
                    if (!onlyKeys(obj, "type", "action", "x", "y", "button")) return null
                    if (!leftButtonOnly(obj)) return null
                    val (x, y) = point(obj, width, height) ?: return null
                    listOf(SharedScreenAction("tap", x = x, y = y), SharedScreenAction("tap", x = x, y = y))
                }
                "click_node", "long_click_node" -> {
                    if (!onlyKeys(obj, "type", "action", "node_id")) return null
                    val id = integer(obj["node_id"]) ?: return null
                    if (id !in 1..1_200) return null
                    listOf(SharedScreenAction(if (type == "click_node") "node_click" else "node_long_click", nodeId = id))
                }
                "scroll" -> {
                    if (!onlyKeys(obj, "type", "action", "x", "y", "scroll_x", "scroll_y")) return null
                    val (startPixelX, startPixelY) = pixelPoint(obj, width, height) ?: return null
                    val dx = number(obj["scroll_x"]) ?: return null
                    val dy = number(obj["scroll_y"]) ?: return null
                    val endX = (startPixelX - dx).coerceIn(0.0, (width - 1).toDouble())
                    val endY = (startPixelY - dy).coerceIn(0.0, (height - 1).toDouble())
                    swipe(startPixelX to startPixelY, endX to endY, width, height, SCROLL_DURATION_MS)
                }
                "drag" -> {
                    if (!onlyKeys(obj, "type", "action", "path")) return null
                    val path = obj["path"] as? JsonArray ?: return null
                    if (path.size !in 2..64) return null
                    val points = path.map {
                        val pointObj = it as? JsonObject ?: return null
                        if (!onlyKeys(pointObj, "x", "y")) return null
                        pixelPoint(pointObj, width, height) ?: return null
                    }
                    // Preserve all waypoints, including paths returning to their origin.
                    val normalized = points.map { (x, y) ->
                        (999.0 * x / (width - 1)).roundToInt() to (999.0 * y / (height - 1)).roundToInt()
                    }
                    if (normalized.all { it == normalized.first() } || points.all { (x, y) ->
                            kotlin.math.abs(x - points.first().first) < 1 &&
                                kotlin.math.abs(y - points.first().second) < 1
                        }) return null
                    listOf(SharedScreenAction("drag", durationMs = 600L, path = normalized))
                }
                "type" -> {
                    if (!onlyKeys(obj, "type", "action", "text")) return null
                    val text = string(obj["text"]) ?: return null
                    if (text.isEmpty() || text.length > MAX_TEXT_LENGTH) return null
                    listOf(SharedScreenAction("type", text = text))
                }
                "keypress" -> {
                    if (!onlyKeys(obj, "type", "action", "keys")) return null
                    val keys = obj["keys"] as? JsonArray ?: return null
                    if (keys.size != 1) return null
                    val key = string(keys.single())?.uppercase(Locale.ROOT) ?: return null
                    val code = when (key) {
                        "BACK" -> KeyEvent.KEYCODE_BACK
                        "HOME" -> KeyEvent.KEYCODE_HOME
                        "ENTER" -> KeyEvent.KEYCODE_ENTER
                        "TAB" -> KeyEvent.KEYCODE_TAB
                        "DEL", "BACKSPACE" -> KeyEvent.KEYCODE_DEL
                        "DELETE" -> KeyEvent.KEYCODE_FORWARD_DEL
                        "ESCAPE", "ESC" -> KeyEvent.KEYCODE_ESCAPE
                        "SPACE" -> KeyEvent.KEYCODE_SPACE
                        "UP", "ARROWUP" -> KeyEvent.KEYCODE_DPAD_UP
                        "DOWN", "ARROWDOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
                        "LEFT", "ARROWLEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
                        "RIGHT", "ARROWRIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
                        "PAGEUP", "PAGE_UP" -> KeyEvent.KEYCODE_PAGE_UP
                        "PAGEDOWN", "PAGE_DOWN" -> KeyEvent.KEYCODE_PAGE_DOWN
                        "END" -> KeyEvent.KEYCODE_MOVE_END
                        else -> return null
                    }
                    listOf(SharedScreenAction("key", keyCode = code))
                }
                "wait" -> {
                    if (!onlyKeys(obj, "type", "action", "ms")) return null
                    val ms = obj["ms"]?.let { integer(it)?.toLong() ?: return null } ?: DEFAULT_WAIT_MS
                    if (ms !in 0L..MAX_WAIT_MS) return null
                    listOf(SharedScreenAction("wait", durationMs = ms))
                }
                "screenshot" -> {
                    if (!onlyKeys(obj, "type", "action")) return null
                    listOf(SharedScreenAction("screenshot"))
                }
                // Android touch displays have no persistent mouse pointer. A move is a fresh
                // observation boundary so the model can inspect the current screen again.
                "move" -> {
                    if (!onlyKeys(obj, "type", "action", "x", "y")) return null
                    point(obj, width, height) ?: return null
                    listOf(SharedScreenAction("screenshot"))
                }
                else -> null
            }
        }

        private fun onlyKeys(obj: JsonObject, vararg allowed: String): Boolean = obj.keys.all { it in allowed }

        private fun leftButtonOnly(obj: JsonObject): Boolean {
            val button = obj["button"] ?: return true
            return string(button)?.lowercase(Locale.ROOT) == "left"
        }

        private fun point(obj: JsonObject, width: Int, height: Int): Pair<Float, Float>? {
            val (px, py) = pixelPoint(obj, width, height) ?: return null
            return (px / (width - 1)).toFloat() to (py / (height - 1)).toFloat()
        }

        private fun swipe(
            from: Pair<Double, Double>, to: Pair<Double, Double>, width: Int, height: Int,
            durationMs: Long = 320L,
        ): List<SharedScreenAction>? {
            // A zero-length or subpixel swipe can be interpreted by Android as a tap/hold.
            if (kotlin.math.abs(from.first - to.first) < 1 && kotlin.math.abs(from.second - to.second) < 1) return null
            return listOf(SharedScreenAction(
                "swipe", (from.first / (width - 1)).toFloat(), (from.second / (height - 1)).toFloat(),
                (to.first / (width - 1)).toFloat(), (to.second / (height - 1)).toFloat(),
                durationMs = durationMs,
            ))
        }

        private fun pixelPoint(obj: JsonObject, width: Int, height: Int): Pair<Double, Double>? {
            val px = number(obj["x"]) ?: return null
            val py = number(obj["y"]) ?: return null
            if (px !in 0.0..(width - 1).toDouble() || py !in 0.0..(height - 1).toDouble()) return null
            return px to py
        }

        private fun number(value: JsonElement?): Double? {
            val primitive = value as? JsonPrimitive ?: return null
            if (primitive.isString || primitive.booleanOrNull != null) return null
            return primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() }
        }

        private fun string(value: JsonElement?): String? {
            val primitive = value as? JsonPrimitive ?: return null
            return primitive.content.takeIf { primitive.isString }
        }

        private fun integer(value: JsonElement?): Int? {
            val primitive = value as? JsonPrimitive ?: return null
            if (primitive.isString || primitive.booleanOrNull != null) return null
            return primitive.content.toIntOrNull()
        }
    }
}
