// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.os.SolOsAccessibilityService
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.roundToInt

/**
 * Local, conflated notifications only. Pixels stay in the display's existing frame ring.
 * A wakeup never authorizes a screenshot or input. Both still require the full lease check.
 */
internal class SharedFrameStream(private val display: SolVirtualDisplay, private val pkg: String) :
    AutoCloseable, SolVirtualDisplay.SharedFrameListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val closed = AtomicBoolean()
    private val lastEvent = MutableStateFlow(0L)
    private val measured = MutableStateFlow(0)
    val fps = measured.asStateFlow()
    private val timings = SharedFrameTimings()
    val lastUiUptimeMs get() = lastEvent.value
    @Volatile var lastPublicationMs = 0L
        private set
    val frameEpoch get() = display.frameEpoch

    override fun onSharedFrame(epoch: Long, publishedUptimeMs: Long) {
        if (!closed.get()) {
            lastPublicationMs = publishedUptimeMs
            timings.publish(epoch, publishedUptimeMs)
        }
    }

    init {
        display.beginSharedRead(this)
        scope.launch {
            SolOsAccessibilityService.uiEvents.collect { event ->
                if (event.displayId == display.displayId && event.pkg == pkg && !display.isSecureProtected) {
                    lastEvent.value = event.timestampMs
                }
            }
        }
        scope.launch {
            var at = SystemClock.uptimeMillis()
            while (isActive && display.aliveCached && !display.isSecureProtected) {
                delay(1000)
                if (!isActive || closed.get() || display.isSecureProtected) break
                val sample = timings.drain()
                val now = SystemClock.uptimeMillis()
                measured.value = frameRate(sample.count, now - at)
                if (sample.count > 0 && ai.sol.next.BuildConfig.DEBUG) {
                    // Only publication times. No screen content, package or user identifiers.
                    Log.d("SolSharedFrames", "display=${display.displayId} frames=${sample.count} ms=${now - at}" +
                        " uptime_ms=$now times=${sample.times.joinToString(",")}")
                }
                at = now
            }
        }
    }

    suspend fun awaitUpdate(epoch: Long, at: Long, timeoutMs: Long, uiOnly: Boolean = false): Boolean {
        fun ready(event: Long) = closed.get() || !display.aliveCached || display.isSecureProtected ||
            (!uiOnly && display.frameEpoch > epoch) || event > at
        return withTimeoutOrNull(timeoutMs.coerceIn(1L, 10_000L)) {
            if (uiOnly) lastEvent.first(::ready)
            else combine(display.frameSequence, lastEvent) { _, event -> ready(event) }.first { it }
            true
        } == true
    }

    /** Captured under the publication lock. Never log or resample on the render thread. */
    internal class SharedFrameTimings {
        data class Sample(val count: Long, val times: LongArray)
        private var lastEpoch = -1L
        private var count = 0L
        private val times = LongArray(256)

        @Synchronized fun publish(epoch: Long, uptimeMs: Long) {
            if (epoch <= lastEpoch) return
            lastEpoch = epoch
            if (count < times.size) times[count.toInt()] = uptimeMs
            count++
        }

        @Synchronized fun drain(): Sample {
            val sample = Sample(count, times.copyOf(minOf(count, times.size.toLong()).toInt()))
            count = 0
            return sample
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        lastEvent.value = Long.MAX_VALUE
        display.endSharedRead(this)
    }

    companion object {
        fun frameRate(frames: Long, ms: Long): Int =
            if (frames <= 0L || ms <= 0L) 0 else (frames * 1000.0 / ms).roundToInt()
    }
}
