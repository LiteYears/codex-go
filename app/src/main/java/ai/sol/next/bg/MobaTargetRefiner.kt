// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.kernel.SolNativeKernel.MobaServoObservation
import ai.sol.next.kernel.SolNativeKernel.ViewportRect
import android.graphics.Bitmap
import kotlin.math.roundToInt

/**
 * Use one per servo. Recent motion can break a tie between current
 * candidates, but never produces an observation without new pixel evidence.
 */
internal class MobaTargetRefiner {
    internal companion object {
        const val ROWS = 48
        const val MAX_COLS = 224
    }

    private var line = IntArray(0)
    private val pixels = IntArray(MAX_COLS)
    private val marked = BooleanArray(ROWS * MAX_COLS)
    private val queue = IntArray(ROWS * MAX_COLS)
    private val rowMass = IntArray(ROWS)
    private val colors = IntArray(ROWS * MAX_COLS)
    private val identity = MobaIdentityLock()
    private var lastViewport: ViewportRect? = null
    private var lastSize = 0L
    private var sequence = 0L
    val generation get() = identity.generation
    val confirmed get() = identity.confirmed

    fun reset() {
        identity.clear()
    }

    /** On-device timestamps include dropped frames. Unclocked observations are useful for replay. */
    fun forControl(bitmap: Bitmap, vp: ViewportRect, raw: MobaServoObservation, now: Long): MobaServoObservation {
        val result = sample(bitmap, vp, raw, now)
        // The native fallback can include motion and the centroid of several
        // red objects. Preserve hazard/health, never shoot that centroid.
        return if (confirmed) result else result.copy(enemyWeightedX = 0f, enemyWeightedY = 0f, enemyWeight = 0f)
    }

    private fun fallback(observation: MobaServoObservation): MobaServoObservation {
        reset()
        return observation
    }

    fun refine(bitmap: Bitmap, vp: ViewportRect, observation: MobaServoObservation): MobaServoObservation =
        sample(bitmap, vp, observation, null)

    private fun sample(
        bitmap: Bitmap, vp: ViewportRect, observation: MobaServoObservation, clock: Long?,
    ): MobaServoObservation {
        if (bitmap.isRecycled) return fallback(observation)
        return try {
            refineRows(bitmap.width, bitmap.height, vp, observation, clock) { x, y, width, dest ->
                bitmap.getPixels(dest, 0, width, x, y, width, 1)
            }
        } catch (_: IllegalStateException) {
            // A hardware or concurrently retired bitmap cannot be read via getPixels.
            fallback(observation)
        } catch (_: IllegalArgumentException) {
            fallback(observation)
        }
    }

    internal fun refineRows(
        width: Int, height: Int, vp: ViewportRect, observation: MobaServoObservation,
        clock: Long? = null,
        read: (x: Int, y: Int, width: Int, dest: IntArray) -> Unit,
    ): MobaServoObservation {
        if (width !in 64..8192 || height !in 64..8192 ||
            vp.left !in 0f..999f || vp.right !in 0f..999f || vp.top !in 0f..999f || vp.bottom !in 0f..999f
        ) return fallback(observation)
        val size = (width.toLong() shl 32) or height.toLong()
        if (lastSize != size || lastViewport != vp) {
            reset()
            lastSize = size
            lastViewport = vp
        }
        val left = (vp.left * (width - 1) / 999f).roundToInt()
        val top = (vp.top * (height - 1) / 999f).roundToInt()
        val w = (vp.right * (width - 1) / 999f).roundToInt() - left + 1
        val h = (vp.bottom * (height - 1) / 999f).roundToInt() - top + 1
        if (w < 64 || h < 64) return fallback(observation)
        val aspect = w.toFloat() / h
        // Undated still-image sequences have order only. The live path
        // always supplies elapsedRealtime, including the gaps between frames.
        identity.begin(clock ?: (++sequence * 8L))
        val cols = (80f * aspect).roundToInt().coerceIn(32, MAX_COLS)
        if (line.size < w) line = IntArray(w)
        marked.fill(false, 0, cols * ROWS)
        for (i in 0 until cols) pixels[i] = ((i + 0.5f) * w / cols).toInt()
        // One bulk read per sampled row. Exclude score banners, minimap,
        // joystick, ability fan, bottom status line and edge warnings.
        var count = 0
        for (j in 6..35) {
            val y = (j + 0.5f) / ROWS
            read(left, top + (y * h).toInt(), w, line)
            for (i in 0 until cols) {
                val x = (i + 0.5f) / cols
                if (x !in 0.055f..0.945f || x < 0.25f && (y < 0.28f || y > 0.55f) ||
                    x > 0.62f && y > 0.52f) continue
                val color = line[pixels[i]]
                val r = color ushr 16 and 255
                val g = color ushr 8 and 255
                val b = color and 255
                if (r <= 175 || r - g <= 65 || r - b <= 65) continue
                // Preserve the native warning classifier around the player.
                if (x in 0.36f..0.64f && y in 0.36f..0.66f &&
                    (observation.hazardScore >= 2f || r > 195 && g < 145 && b < 78 && g > b)) continue
                colors[j * cols + i] = color
                marked[j * cols + i] = true
                count++
            }
        }
        if (count > cols * 4) return fallback(observation)
        if (count < 3) {
            if (clock == null) reset() else identity.select()
            return observation
        }
        separateBars(cols, aspect)
        return bestComponent(cols, aspect, observation)
    }

    // Disconnect thin horizontal health bars before labelling. Otherwise a
    // shared bar joins two independent bodies before they even overlap.
    private fun separateBars(cols: Int, aspect: Float) {
        val threshold = (cols * 0.113f / aspect).roundToInt()
        for (row in 6..34) {
            var at = row * cols
            val end = at + cols
            while (at < end) {
                if (!marked[at]) {
                    at++
                    continue
                }
                val start = at
                while (at < end && marked[at]) at++
                val n = at - start
                if (n < threshold) continue
                var above = 0
                var below = 0
                var twoBelow = 0
                var lower = 0
                for (i in start until at) {
                    if (marked[i - cols]) above++
                    if (marked[i + cols]) below++
                    if (marked[i + cols * 2]) twoBelow++
                    if (marked[i + cols * 3]) lower++
                }
                if (above * 2 >= n || below + twoBelow + lower < 3) continue
                val rows = if (below * 5 >= n * 4) 2 else 1
                if (rows == 2 && twoBelow * 5 >= n * 4 || rows == 1 && below == 0) continue
                if (rows == 2 && twoBelow == 0 || twoBelow + lower < 3) continue
                for (r in 0 until rows) marked.fill(false, start + r * cols, at + r * cols)
            }
        }
    }

    private fun colorDistance(a: Int, b: Int): Int {
        val red = (a ushr 16 and 255) - (b ushr 16 and 255)
        val green = (a ushr 8 and 255) - (b ushr 8 and 255)
        val blue = (a and 255) - (b and 255)
        return red * red + green * green + blue * blue
    }

    private fun bestComponent(cols: Int, aspect: Float, observation: MobaServoObservation): MobaServoObservation {
        for (first in 6 * cols until 36 * cols) {
            if (!marked[first]) continue
            queue[0] = first
            marked[first] = false
            var n = 1
            var read = 0
            var minX = cols
            var maxX = 0
            var minY = ROWS
            var maxY = 0
            var sumX = 0
            var sumY = 0
            var dominant = 0
            var votes = 0
            rowMass.fill(0)
            while (read < n) {
                val index = queue[read++]
                val x = index % cols
                val y = index / cols
                sumX += x
                sumY += y
                val color = colors[index]
                if (votes == 0) dominant = color
                votes += if (color == dominant) 1 else -1
                rowMass[y]++
                minX = minOf(x, minX)
                maxX = maxOf(x, maxX)
                minY = minOf(y, minY)
                maxY = maxOf(y, maxY)
                // Unmarked borders on all four edges keep all neighbours in bounds.
                for (dy in -1..1) for (dx in -1..1) {
                    val next = index + dy * cols + dx
                    if (marked[next] && colorDistance(colors[next], color) <= 900) {
                        marked[next] = false
                        queue[n++] = next
                    }
                }
            }
            val spanX = maxX - minX + 1
            val spanY = maxY - minY + 1
            if (n < 3 || spanX < 2 || spanY > 13 || spanX * aspect / cols > 0.42f) continue
            val strip = spanY <= 2 && spanX >= 5 * spanY
            if (!strip && (spanY < 2 || n < 4 || n * 4 < spanX * spanY)) continue
            // In a coarse sample grid a thin health bar can touch the sprite below.
            // Separate a dense horizontal cap only when the remaining body is
            // narrower, tall enough and has its own substantial pixel evidence.
            if (spanY >= 5 && spanX >= 5 && rowMass[minY] * 5 >= spanX * 4) {
                val capRows = if (rowMass[minY + 1] * 5 >= spanX * 4) 2 else 1
                var bodyLeft = cols
                var bodyRight = 0
                var capX = 0
                var capY = 0
                var capCount = 0
                for (i in 0 until n) {
                    val x = queue[i] % cols
                    val y = queue[i] / cols
                    if (y < minY + capRows) {
                        capX += x
                        capY += y
                        capCount++
                    } else {
                        bodyLeft = minOf(bodyLeft, x)
                        bodyRight = maxOf(bodyRight, x)
                    }
                }
                val bodyWidth = bodyRight - bodyLeft + 1
                if (bodyWidth >= 2 && bodyWidth * 5 <= spanX * 4 && n - capCount >= 5) {
                    n -= capCount
                    sumX -= capX
                    sumY -= capY
                }
            }
            val x = (sumX.toFloat() / n + 0.5f) / cols - 0.5f
            val y = (sumY.toFloat() / n + 0.5f) / ROWS - 0.5f
            identity.add(x * aspect, y, spanX * aspect / cols, spanY.toFloat() / ROWS,
                n, dominant, strip)
        }
        if (!identity.select()) return observation
        val weight = maxOf(3.5f, observation.enemyWeight)
        return observation.copy(enemyWeightedX = identity.x / aspect * weight,
            enemyWeightedY = identity.y * weight, enemyWeight = weight)
    }
}
