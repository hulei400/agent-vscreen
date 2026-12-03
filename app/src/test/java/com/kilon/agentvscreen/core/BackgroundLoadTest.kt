package com.kilon.agentvscreen.core

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 2.0.3-beta2 (#83): background work slows down on an animated screen while no command runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackgroundLoadTest {
    @Test
    fun backgroundReadingBacksOffOnAnAnimatedScreenBetweenCommands() {
        val base = 1_000L
        assertEquals(base, VScreenPerception.backgroundOcrGap(base, 0, commandRunning = false))
        assertEquals(base, VScreenPerception.backgroundOcrGap(base, VScreenPerception.ANIMATED_STREAK - 1, commandRunning = false))
        assertEquals(2_000L, VScreenPerception.backgroundOcrGap(base, VScreenPerception.ANIMATED_STREAK, commandRunning = false))
        assertEquals(4_000L, VScreenPerception.backgroundOcrGap(base, VScreenPerception.ANIMATED_STREAK + 1, commandRunning = false))
        assertEquals(VScreenPerception.ANIMATED_MAX_GAP_MS, VScreenPerception.backgroundOcrGap(base, 50, commandRunning = false))
        // A slow engine never gets a gap below its own base.
        assertEquals(9_000L, VScreenPerception.backgroundOcrGap(9_000L, 50, commandRunning = false))
    }

    @Test
    fun aRunningCommandKeepsTheBaseGap() {
        assertEquals(1_000L, VScreenPerception.backgroundOcrGap(1_000L, 50, commandRunning = true))
    }

    @Test
    fun recordingOffKeepsOneFrameASecondBetweenCommands() {
        assertEquals(VScreenRecorder.OFF_IDLE_GAP_MS, VScreenRecorder.minGapMs(on = false, commandRunning = false))
        assertEquals(VScreenRecorder.minGapMs(on = true, commandRunning = false), VScreenRecorder.minGapMs(on = false, commandRunning = true))
        assert(VScreenRecorder.minGapMs(on = true, commandRunning = false) < VScreenRecorder.OFF_IDLE_GAP_MS)
    }
}
