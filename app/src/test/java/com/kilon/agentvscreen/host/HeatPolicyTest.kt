package com.kilon.agentvscreen.host

import com.kilon.agentvscreen.host.HeatPolicy.Event
import com.kilon.agentvscreen.host.HeatPolicy.Mode
import org.junit.Assert.*
import org.junit.Test

/** 2.0.3-beta1: system signals first, dwell before acting, automatic recovery, user-selectable mode. */
class HeatPolicyTest {
    private val s = 1_000L

    /** Feed the same reading every 10 s from [from] to [to] (inclusive) and return the last event seen != NONE. */
    private fun hold(p: HeatPolicy, temp: Int?, status: Int?, from: Long, to: Long, headroom: Float? = null): Event {
        var last = Event.NONE
        var t = from
        while (t <= to) {
            val e = p.observe(temp, status, t, headroom)
            if (e != Event.NONE) last = e
            t += 10 * s
        }
        return last
    }

    @Test fun ordinaryWarmthNeverThrottles() {
        val p = HeatPolicy(false, mode = Mode.STANDARD)
        // A warm, charging phone: battery mid-40s with the ROM reporting MODERATE, for ten minutes.
        assertEquals(Event.NONE, hold(p, 455, 2, 0, 600 * s))
        assertFalse(p.limited); assertFalse(p.ocrPaused); assertFalse(p.locked)
    }

    @Test fun singleSpikesDoNothing() {
        val p = HeatPolicy(false, mode = Mode.STANDARD)
        hold(p, 380, 0, 0, 60 * s)
        // One SEVERE callback, one CRITICAL callback and one 53°C battery reading, each followed by normal readings.
        p.observe(380, 3, 61 * s); p.observe(380, 0, 65 * s)
        p.observe(380, 4, 70 * s); p.observe(380, 0, 75 * s)
        p.observe(530, 0, 80 * s); p.observe(380, 0, 81 * s)
        hold(p, 380, 0, 90 * s, 200 * s)
        assertFalse(p.limited); assertFalse(p.ocrPaused); assertFalse(p.locked)
    }

    @Test fun severeStatusThrottlesOnlyAfterDwellAndClearsWithHysteresis() {
        val p = HeatPolicy(false, mode = Mode.STANDARD)
        p.observe(400, 3, 0)
        p.observe(400, 3, 20 * s); assertFalse(p.limited)
        p.observe(400, 3, 30 * s); assertTrue(p.limited); assertFalse(p.ocrPaused); assertFalse(p.locked)
        // SEVERE alone never stops work in the standard profile.
        hold(p, 400, 3, 40 * s, 900 * s); assertTrue(p.limited); assertFalse(p.locked)
        // Back to MODERATE: leaves only after the exit hold.
        p.observe(400, 2, 910 * s); assertTrue(p.limited)
        p.observe(400, 2, 950 * s); assertTrue(p.limited)
        p.observe(400, 2, 970 * s); assertFalse(p.limited)
    }

    @Test fun headroomAloneCanThrottleButNeverStop() {
        val p = HeatPolicy(false, mode = Mode.STANDARD)
        hold(p, 400, 1, 0, 600 * s, headroom = 1.2f)
        assertTrue(p.limited); assertFalse(p.ocrPaused); assertFalse(p.locked)
        assertEquals(1.2f, p.snapshot(600 * s).headroom!!, 0.01f)
    }

    @Test fun criticalStatusStopsAfterSixtySecondsAndRecoversByItself() {
        val p = HeatPolicy(false, mode = Mode.STANDARD)
        hold(p, 420, 1, 0, 30 * s)
        assertEquals(Event.NONE, p.observe(420, 4, 40 * s))
        assertTrue(p.observe(420, 4, 70 * s) == Event.NONE); assertTrue(p.ocrPaused); assertFalse(p.locked)
        assertEquals(Event.TRIPPED, p.observe(420, 4, 100 * s)); assertTrue(p.locked)
        assertEquals(HeatPolicy.Phase.LOCKED_HOT, p.snapshot(100 * s).phase)
        // SEVERE is below the standard stop line (CRITICAL), so cooling starts.
        p.observe(420, 3, 110 * s)
        val snap = p.snapshot(110 * s)
        assertEquals(HeatPolicy.Phase.COOLING, snap.phase); assertEquals(60, snap.retryAfterS)
        p.observe(420, 3, 150 * s); assertTrue(p.locked)
        assertEquals(Event.RECOVERED, p.observe(420, 3, 170 * s))
        assertFalse(p.locked); assertTrue(p.limited); assertFalse(p.ocrPaused)
    }

    @Test fun hotBatteryStopsOnlyWhenSustainedAndRecoveryIsStrictAfterRepeat() {
        val p = HeatPolicy(false, mode = Mode.STANDARD)
        hold(p, 400, 0, 0, 30 * s)
        // 53°C, sustained: the smoothed value has to cross 52°C and then hold for 60 s.
        val ev = hold(p, 530, 0, 40 * s, 400 * s)
        assertEquals(Event.TRIPPED, ev); assertTrue(p.locked)
        // Cool to 47°C: below 52 - 3 = 49°C, so cooling starts and recovers after 60 s.
        assertEquals(Event.RECOVERED, hold(p, 470, 0, 410 * s, 700 * s))
        assertFalse(p.locked)
        // Re-trip within an hour: recovery now needs < 46°C (52 - 6) held 180 s.
        assertEquals(Event.TRIPPED, hold(p, 540, 0, 710 * s, 1_200 * s))
        assertTrue(p.strictUnlock)
        hold(p, 470, 0, 1_210 * s, 1_800 * s); assertTrue(p.locked)
        assertEquals(460, p.snapshot(1_800 * s).unlockTempTenths)
        assertEquals(Event.RECOVERED, hold(p, 440, 0, 1_810 * s, 2_100 * s)); assertFalse(p.locked)
    }

    @Test fun extremeReadingsStopImmediately() {
        val a = HeatPolicy(false, mode = Mode.STANDARD)
        assertEquals(Event.TRIPPED, a.observe(400, 5, 0)); assertTrue(a.locked)
        val b = HeatPolicy(false, mode = Mode.STANDARD)
        assertEquals(Event.TRIPPED, b.observe(555, 0, 0)); assertTrue(b.locked)
    }

    @Test fun defaultIsRelaxedAndIgnoresSevere() {
        val p = HeatPolicy(false)
        assertEquals(Mode.RELAXED, p.mode)
        hold(p, 480, 3, 0, 900 * s, headroom = 1.3f)
        assertFalse(p.limited); assertFalse(p.locked)
        // 56°C for 20 s is not yet a stop in relaxed mode (needs 60 s at 55°C, or 58°C at once).
        hold(p, 560, 0, 910 * s, 930 * s); assertFalse(p.locked)
    }

    @Test fun relaxedModeToleratesCriticalBriefly() {
        val p = HeatPolicy(false, mode = Mode.RELAXED)
        hold(p, 480, 3, 0, 600 * s)
        assertFalse(p.limited); assertFalse(p.locked)
        hold(p, 480, 4, 610 * s, 1_200 * s)
        assertTrue(p.limited); assertTrue(p.ocrPaused); assertFalse(p.locked)
        assertEquals(Event.TRIPPED, hold(p, 480, 5, 1_210 * s, 1_300 * s))
        assertTrue(p.locked)
    }

    @Test fun offModeNeverThrottlesAndWarnsOnce() {
        val p = HeatPolicy(false, mode = Mode.OFF)
        hold(p, 540, 4, 0, 300 * s)
        assertFalse(p.limited); assertFalse(p.ocrPaused); assertFalse(p.locked)
        assertTrue(p.consumeDangerAlert()); assertFalse(p.consumeDangerAlert())
        hold(p, 540, 4, 310 * s, 600 * s); assertFalse(p.consumeDangerAlert())
        assertFalse(p.snapshot(600 * s).hardStopEnabled)
    }

    @Test fun switchingOffUnlocksAndBackOnStartsClean() {
        val p = HeatPolicy(false, mode = Mode.STANDARD)
        assertEquals(Event.TRIPPED, p.observe(400, 5, 0))
        val off = p.setMode(Mode.OFF, 1 * s)
        assertTrue(off.unlocked); assertFalse(p.locked); assertFalse(p.limited)
        // Back on with a hot-but-not-extreme reading: dwell starts again rather than tripping at once.
        p.observe(400, 4, 2 * s)
        val on = p.setMode(Mode.STANDARD, 3 * s)
        assertFalse(on.tripped); assertFalse(p.locked)
    }

    @Test fun persistedLockClearsAtOnceWhenCoolLongEnough() {
        // An old process tripped, the phone has been cool for 10 minutes since: first cool reading recovers.
        val p = HeatPolicy(initiallyLocked = true, mode = Mode.STANDARD, cooledCreditMs = 600 * s)
        assertTrue(p.locked)
        assertEquals(Event.RECOVERED, p.observe(380, 0, 0)); assertFalse(p.locked)
        // Without credit it still recovers by itself, after the hold.
        val q = HeatPolicy(initiallyLocked = true, mode = Mode.STANDARD)
        q.observe(380, 0, 0); assertTrue(q.locked)
        assertEquals(Event.RECOVERED, q.observe(380, 0, 60 * s))
        // Credit never helps while the phone is still hot.
        val r = HeatPolicy(initiallyLocked = true, mode = Mode.STANDARD, cooledCreditMs = 600 * s)
        r.observe(400, 4, 0); assertTrue(r.locked)
        r.observe(380, 0, 10 * s); assertTrue(r.locked)
    }

    @Test fun manualResumeWorksAsSoonAsCool() {
        val p = HeatPolicy(false, mode = Mode.STANDARD)
        p.observe(400, 5, 0); assertTrue(p.locked)
        assertFalse(p.resume(1 * s))
        p.observe(400, 1, 2 * s)
        assertTrue(p.resume(3 * s)); assertFalse(p.locked); assertTrue(p.limited)
    }
}
