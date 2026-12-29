package com.x7.music

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.view.Choreographer
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArrayList

enum class PerfTier { ULTRA_LOW, LOW, STANDARD }

/**
 * Classifies the head unit and steps down automatically if frames drop or RAM gets tight,
 * matching the 3-tier runtime downgrade strategy used on weak automotive GPUs.
 */
object Perf {
    private const val COOLDOWN_MS = 60_000L
    private const val IDLE_STOP_NS = 3_000_000_000L

    @Volatile var tier: PerfTier = PerfTier.STANDARD
        private set

    private val listeners = CopyOnWriteArrayList<(PerfTier) -> Unit>()
    private val tracker = FrameTracker()
    private var lastDowngradeMs = Long.MIN_VALUE
    private var initialized = false
    private var watching = false
    private var frameScheduled = false
    private var lastActiveNs = 0L

    val allowAnimations: Boolean get() = tier == PerfTier.STANDARD
    val allowTint: Boolean get() = tier == PerfTier.STANDARD

    val itemCacheSize: Int get() = when (tier) {
        PerfTier.ULTRA_LOW -> 2
        PerfTier.LOW -> 3
        PerfTier.STANDARD -> 5
    }

    fun poolCap(standard: Int): Int = when (tier) {
        PerfTier.ULTRA_LOW -> 0
        PerfTier.LOW -> (standard / 2).coerceAtLeast(2)
        PerfTier.STANDARD -> standard
    }

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        tier = classify(
            isLowRam = am?.isLowRamDevice == true,
            totalMemBytes = info.totalMem,
            memoryClassMb = am?.memoryClass ?: 64,
            cores = Runtime.getRuntime().availableProcessors(),
        )
        Timber.i("perf tier=%s totalMem=%dMB memClass=%dMB cores=%d",
            tier, info.totalMem shr 20, am?.memoryClass ?: 0, Runtime.getRuntime().availableProcessors())
    }

    fun classify(isLowRam: Boolean, totalMemBytes: Long, memoryClassMb: Int, cores: Int): PerfTier {
        val hasTotal = totalMemBytes > 0L
        if (isLowRam) return PerfTier.ULTRA_LOW
        if (hasTotal && totalMemBytes <= 1_610_612_736L) return PerfTier.ULTRA_LOW // <= 1.5 GB
        if (!hasTotal && memoryClassMb <= 128) return PerfTier.ULTRA_LOW
        val enoughRam = if (hasTotal) totalMemBytes > 3_221_225_472L else memoryClassMb > 128 // > 3 GB
        return if (enoughRam && cores >= 6) PerfTier.STANDARD else PerfTier.LOW
    }

    fun memoryCacheBytes(memoryClassMb: Int, screenBytes: Long): Long {
        val memClass = if (memoryClassMb > 0) memoryClassMb else 64
        val (screens, memFraction) = when (tier) {
            PerfTier.ULTRA_LOW -> 0.5 to 0.10
            PerfTier.LOW -> 0.75 to 0.15
            PerfTier.STANDARD -> 1.25 to 0.22
        }
        val byScreen = (screenBytes * screens).toLong()
        val byClass = (memClass.toLong() * 1024L * 1024L * memFraction).toLong()
        return minOf(byScreen, byClass).coerceIn(4L * 1024 * 1024, 36L * 1024 * 1024)
    }

    fun diskCacheBytes(): Long = when (tier) {
        PerfTier.ULTRA_LOW -> 48L * 1024 * 1024
        PerfTier.LOW -> 80L * 1024 * 1024
        PerfTier.STANDARD -> 128L * 1024 * 1024
    }

    fun addListener(listener: (PerfTier) -> Unit) { listeners.add(listener) }
    fun removeListener(listener: (PerfTier) -> Unit) { listeners.remove(listener) }

    @Synchronized
    fun downgrade(reason: String, nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (tier == PerfTier.ULTRA_LOW) return false
        if (lastDowngradeMs != Long.MIN_VALUE && nowMs - lastDowngradeMs < COOLDOWN_MS) return false
        val next = if (tier == PerfTier.STANDARD) PerfTier.LOW else PerfTier.ULTRA_LOW
        val prev = tier
        tier = next
        lastDowngradeMs = nowMs
        Timber.i("perf_auto_downgrade %s -> %s (%s)", prev, next, reason)
        listeners.forEach { it(next) }
        return true
    }

    fun startFrameWatch() {
        if (tier == PerfTier.ULTRA_LOW) return
        watching = true
        noteActivity()
    }

    fun stopFrameWatch() {
        watching = false
        if (frameScheduled) {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            frameScheduled = false
        }
        tracker.reset()
    }

    fun noteActivity() {
        if (!watching || tier == PerfTier.ULTRA_LOW) return
        lastActiveNs = System.nanoTime()
        if (!frameScheduled) {
            frameScheduled = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            frameScheduled = false
            if (!watching || tier == PerfTier.ULTRA_LOW) return
            if (System.nanoTime() - lastActiveNs > IDLE_STOP_NS) {
                tracker.reset()
                return
            }
            if (tracker.onFrame(frameTimeNanos)) {
                downgrade("frame")
            }
            if (watching && tier != PerfTier.ULTRA_LOW) {
                frameScheduled = true
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }
}

/** Counts slow frames (>1.5x 60fps interval). Signals downgrade when >=8 of the last 20 seconds had >30% slow frames. */
internal class FrameTracker(private val frameIntervalNs: Long = 16_666_666L) {
    private val badSeconds = ArrayDeque<Boolean>(WINDOW_SECONDS)
    private var lastFrameNs = Long.MIN_VALUE
    private var windowStartNs = 0L
    private var framesInSec = 0
    private var slowInSec = 0

    fun reset() {
        lastFrameNs = Long.MIN_VALUE
        framesInSec = 0
        slowInSec = 0
    }

    fun onFrame(frameTimeNs: Long): Boolean {
        val prev = lastFrameNs
        lastFrameNs = frameTimeNs
        if (prev == Long.MIN_VALUE) {
            windowStartNs = frameTimeNs
            return false
        }
        framesInSec++
        if (frameTimeNs - prev > (frameIntervalNs * 1.5).toLong()) {
            slowInSec++
        }
        if (frameTimeNs - windowStartNs < ONE_SECOND_NS) return false

        val bad = framesInSec > 0 && slowInSec.toDouble() / framesInSec > BAD_FRAME_RATIO
        framesInSec = 0
        slowInSec = 0
        windowStartNs = frameTimeNs

        badSeconds.addLast(bad)
        while (badSeconds.size > WINDOW_SECONDS) badSeconds.removeFirst()

        if (badSeconds.count { it } >= BAD_SECONDS_THRESHOLD) {
            badSeconds.clear()
            return true
        }
        return false
    }

    companion object {
        private const val ONE_SECOND_NS = 1_000_000_000L
        private const val WINDOW_SECONDS = 20
        private const val BAD_SECONDS_THRESHOLD = 8
        private const val BAD_FRAME_RATIO = 0.30
    }
}
