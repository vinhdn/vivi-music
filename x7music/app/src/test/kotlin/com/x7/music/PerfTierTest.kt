package com.x7.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerfTierTest {
    @Test
    fun classify_lowRamAndSmallRam_returnsUltraLow() {
        assertEquals(PerfTier.ULTRA_LOW, Perf.classify(isLowRam = true, totalMemBytes = 4L shl 30, memoryClassMb = 256, cores = 6))
        assertEquals(PerfTier.ULTRA_LOW, Perf.classify(isLowRam = false, totalMemBytes = 1500L shl 20, memoryClassMb = 128, cores = 6))
    }

    @Test
    fun classify_headUnitSpecs() {
        // Beijing X7 i.MX8QM: 6 cores, 4 GB RAM -> STANDARD initially, eligible for runtime frame/mem downgrade.
        assertEquals(PerfTier.STANDARD, Perf.classify(isLowRam = false, totalMemBytes = 4L shl 30, memoryClassMb = 256, cores = 6))
        // 4 cores or 3 GB RAM -> starts directly at LOW.
        assertEquals(PerfTier.LOW, Perf.classify(isLowRam = false, totalMemBytes = 4L shl 30, memoryClassMb = 256, cores = 4))
        assertEquals(PerfTier.LOW, Perf.classify(isLowRam = false, totalMemBytes = 3L shl 30, memoryClassMb = 192, cores = 6))
    }

    @Test
    fun frameTracker_smoothFramesNeverTrigger() {
        val tracker = FrameTracker(16_666_666L)
        var t = 1_000_000_000L
        var triggered = false
        repeat(60 * 25) {
            t += 16_666_666L
            if (tracker.onFrame(t)) triggered = true
        }
        assertFalse(triggered)
    }

    @Test
    fun frameTracker_sustainedJankTriggersOnEighthBadSecond() {
        val tracker = FrameTracker(16_666_666L)
        var t = 1_000_000_000L
        tracker.onFrame(t)
        var triggerSecond = -1
        for (sec in 1..10) {
            // 30 frames of 34ms each (~1s) -> 100% slow frames (>25ms threshold).
            repeat(30) {
                t += 34_000_000L
                if (tracker.onFrame(t) && triggerSecond == -1) triggerSecond = sec
            }
        }
        assertEquals(8, triggerSecond)
    }

    @Test
    fun memoryCacheBytes_staysWithinSafeBounds() {
        val screenBytes = 1920L * 720L * 4L
        val bytes = Perf.memoryCacheBytes(memoryClassMb = 256, screenBytes = screenBytes)
        assertTrue(bytes in (4L shl 20)..(36L shl 20))
    }
}
