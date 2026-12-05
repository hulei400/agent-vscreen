package com.kilon.agentvscreen.host

import kotlin.math.exp

/**
 * Thermal policy (2.0.3-beta1 redesign). Pure logic: battery in tenths of a degree, system thermal status on the
 * Android 0..6 scale, thermal headroom as reported by PowerManager (1.0 = the platform's own SEVERE point), elapsed
 * time only.
 *
 * Why the redesign: the old policy treated a single instantaneous battery reading (45/46/47°C) or a single
 * THERMAL_STATUS_SEVERE callback as an emergency. Battery temperature is dominated by charging and ambient heat and
 * routinely sits in the mid-40s on a phone that is merely warm; many vendor ROMs report SEVERE for ordinary skin-temp
 * throttling. One spike latched a persisted hard stop that also survived app restarts and needed a manual resume, so
 * the app was often "overheated" right after opening it.
 *
 * Now:
 *  - The system's own calibrated signals lead (thermal status, headroom); battery temperature is a smoothed safety net
 *    with thresholds near where batteries are actually at risk, not where phones feel warm.
 *  - Every tier needs its condition to hold for a dwell time ([Profile]); only extreme readings act at once.
 *  - Leaving a tier needs a margin below the entry point held for a while (no flapping).
 *  - The hard stop recovers by itself once cool for [COOL_UNLOCK_HOLD_MS] (stricter after a recent re-trip); the
 *    user may resume earlier from the power menu once the readings are cool.
 *  - Three user-selectable [Mode]s: RELAXED (default), STANDARD, OFF (no app-side throttling or stop; one warning
 *    notification when STANDARD would have stopped).
 *
 * Tiers, from mild to severe:
 *  - [limited]: pauses continuous background work and downgrades heavy OCR.
 *  - [ocrPaused]: pauses all OCR.
 *  - [locked]: stops background work until the phone cools down.
 */
internal class HeatPolicy(
    initiallyLocked: Boolean,
    mode: Mode = DEFAULT_MODE,
    private var lastResumedAt: Long? = null,
    initiallyStrictUnlock: Boolean = false,
    /** Time the phone has already been out of the danger zone before this instance existed (persisted lock). */
    cooledCreditMs: Long = 0L,
) {
    enum class Mode(val key: String) {
        RELAXED("relaxed"),
        STANDARD("standard"),
        OFF("off");

        companion object {
            fun of(key: String?): Mode? = entries.firstOrNull { it.key == key }
        }
    }

    enum class Phase(val key: String) {
        NORMAL("normal"),
        LOCKED_HOT("locked_hot"),
        COOLING("cooling"),
        READY("ready"),
    }

    enum class Event { NONE, TRIPPED, RECOVERED }

    /** Entry thresholds per mode. Temperatures in tenths of °C, dwell in ms. A null headroom means "not used". */
    data class Profile(
        val limitStatus: Int,
        val limitHeadroom: Float?,
        val limitTemp: Int,
        val limitDwellMs: Long,
        val ocrStatus: Int,
        val ocrTemp: Int,
        val ocrDwellMs: Long,
        val stopStatus: Int,
        val stopTemp: Int,
        val stopDwellMs: Long,
        val instantStatus: Int,
        val instantTemp: Int,
    )

    data class ToggleResult(val unlocked: Boolean, val tripped: Boolean)

    data class Snapshot(
        val locked: Boolean,
        val limited: Boolean,
        val ocrPaused: Boolean,
        val hardStopEnabled: Boolean,
        val phase: Phase,
        val strictUnlock: Boolean,
        val tempTenths: Int?,
        val status: Int?,
        val unlockTempTenths: Int,
        val unlockMaxStatusExclusive: Int,
        val holdMs: Long,
        val retryAfterS: Int?,
        val mode: Mode = DEFAULT_MODE,
        val headroom: Float? = null,
    )

    /** One tier: enters after its condition held for a dwell, leaves after its exit condition held for a dwell. */
    private class Tier {
        var on = false
        private var enterSince: Long? = null
        private var exitSince: Long? = null

        fun step(enter: Boolean, instant: Boolean, exit: Boolean, enterDwell: Long, exitDwell: Long, now: Long) {
            if (!on) {
                exitSince = null
                if (instant) { on = true; enterSince = null; return }
                if (!enter) { enterSince = null; return }
                val s = enterSince ?: now.also { enterSince = it }
                if (now - s >= enterDwell) { on = true; enterSince = null }
            } else {
                enterSince = null
                if (!exit) { exitSince = null; return }
                val s = exitSince ?: now.also { exitSince = it }
                if (now - s >= exitDwell) { on = false; exitSince = null }
            }
        }

        fun force(value: Boolean) { on = value; enterSince = null; exitSince = null }

        /** Only the entry half (the lock's exit is handled by the cooling hold). */
        fun arm(enter: Boolean, instant: Boolean, dwell: Long, now: Long): Boolean {
            if (instant) { enterSince = null; return true }
            if (!enter) { enterSince = null; return false }
            val s = enterSince ?: now.also { enterSince = it }
            if (now - s >= dwell) { enterSince = null; return true }
            return false
        }
    }

    @Volatile var mode: Mode = mode; private set
    val hardStopEnabled: Boolean get() = mode != Mode.OFF
    @Volatile var locked: Boolean = initiallyLocked && mode != Mode.OFF; private set
    @Volatile var limited: Boolean = this.locked; private set
    @Volatile var ocrPaused: Boolean = this.locked; private set
    @Volatile var strictUnlock: Boolean = this.locked && initiallyStrictUnlock; private set

    private val limitTier = Tier().apply { force(locked) }
    private val ocrTier = Tier().apply { force(locked) }
    private val stopTier = Tier()
    private val alertTier = Tier()
    private var coolSince: Long? = null
    private var credit: Long = if (locked) cooledCreditMs.coerceAtLeast(0L) else 0L

    private var rawTemp: Int? = null
    private var lastStatus: Int? = null
    private var tempEma: Double? = null
    private var headroomEma: Double? = null
    private var lastSampleAt: Long? = null
    private var pendingDangerAlert: Boolean = false

    private fun profile(m: Mode = mode): Profile = if (m == Mode.RELAXED) RELAXED else STANDARD

    private val smoothTemp: Int? get() = tempEma?.let { Math.round(it).toInt() }

    private fun ema(prev: Double?, value: Double?, dt: Long, tau: Long): Double? {
        if (value == null) return null
        if (prev == null || dt <= 0L) return prev ?: value
        val a = 1.0 - exp(-dt.toDouble() / tau)
        return prev + a * (value - prev)
    }

    private fun stopCond(p: Profile): Boolean {
        val t = smoothTemp; val s = lastStatus
        return (t != null && t >= p.stopTemp) || (s != null && s >= p.stopStatus)
    }

    private fun instantCond(p: Profile): Boolean {
        val t = rawTemp; val s = lastStatus
        return (t != null && t >= p.instantTemp) || (s != null && s >= p.instantStatus)
    }

    private fun isHot(p: Profile = profile()): Boolean = stopCond(p) || instantCond(p)

    private fun unlockTemp(p: Profile = profile()): Int = p.stopTemp - if (strictUnlock) STRICT_UNLOCK_MARGIN else COOL_UNLOCK_MARGIN
    private fun unlockMaxStatusExclusive(p: Profile = profile()): Int = if (strictUnlock) p.stopStatus - 1 else p.stopStatus
    private fun unlockHoldMs(): Long = if (strictUnlock) STRICT_UNLOCK_HOLD_MS else COOL_UNLOCK_HOLD_MS

    /** Every signal we have is below the unlock line, and we have at least one. */
    private fun meetsCool(p: Profile = profile()): Boolean {
        val t = smoothTemp; val s = lastStatus
        if (t == null && s == null) return false
        if (rawTemp != null && rawTemp!! >= p.instantTemp) return false
        return (t == null || t < unlockTemp(p)) && (s == null || s < unlockMaxStatusExclusive(p))
    }

    private fun shouldUseStrict(now: Long): Boolean {
        val prev = lastResumedAt ?: return false
        return now >= prev && (now - prev) < RECURRENCE_WINDOW_MS
    }

    private fun stepSoftTiers(p: Profile, now: Long) {
        val t = smoothTemp; val s = lastStatus; val h = headroomEma
        val hasSignal = t != null || s != null
        val limitHot = (t != null && t >= p.limitTemp) || (s != null && s >= p.limitStatus) ||
            (p.limitHeadroom != null && h != null && h >= p.limitHeadroom)
        val limitCool = hasSignal && (t == null || t < p.limitTemp - SOFT_EXIT_MARGIN) &&
            (s == null || s < p.limitStatus) &&
            (p.limitHeadroom == null || h == null || h < p.limitHeadroom - HEADROOM_EXIT_MARGIN)
        val ocrHot = (t != null && t >= p.ocrTemp) || (s != null && s >= p.ocrStatus)
        val ocrCool = hasSignal && (t == null || t < p.ocrTemp - SOFT_EXIT_MARGIN) && (s == null || s < p.ocrStatus)
        val instant = instantCond(p)
        ocrTier.step(ocrHot, instant, ocrCool, p.ocrDwellMs, SOFT_EXIT_HOLD_MS, now)
        limitTier.step(limitHot, instant, limitCool, p.limitDwellMs, SOFT_EXIT_HOLD_MS, now)
    }

    private fun publish() {
        ocrPaused = locked || ocrTier.on
        limited = ocrPaused || limitTier.on
    }

    private fun unlock(now: Long) {
        locked = false
        strictUnlock = false
        coolSince = null
        credit = 0L
        lastResumedAt = now
        stopTier.force(false)
        // Come back throttled; the soft tiers clear by their own exit rules.
        ocrTier.force(false)
        limitTier.force(true)
    }

    /** Feed one reading. [headroom] may be null (unsupported / unavailable). */
    @Synchronized fun observe(temp: Int?, status: Int?, now: Long, headroom: Float? = null): Event {
        val dt = lastSampleAt?.let { now - it } ?: 0L
        lastSampleAt = now
        rawTemp = temp
        lastStatus = status
        tempEma = if (temp == null) null else ema(tempEma, temp.toDouble(), dt, TEMP_TAU_MS)
        val hr = headroom?.takeIf { it.isFinite() && it >= 0f }?.toDouble()
        headroomEma = if (hr == null) null else ema(headroomEma, hr, dt, HEADROOM_TAU_MS)
        return evaluate(now)
    }

    private fun evaluate(now: Long): Event {
        if (mode == Mode.OFF) {
            // No app-side throttling; warn once per entry into the zone where STANDARD would have stopped.
            val p = STANDARD
            val was = alertTier.on
            alertTier.step(stopCond(p), instantCond(p), !stopCond(p) && !instantCond(p), p.stopDwellMs, SOFT_EXIT_HOLD_MS, now)
            if (!was && alertTier.on) pendingDangerAlert = true
            limitTier.force(false); ocrTier.force(false); stopTier.force(false)
            locked = false
            publish()
            return Event.NONE
        }
        alertTier.force(false)
        pendingDangerAlert = false
        val p = profile()
        var event = Event.NONE
        if (!locked) {
            if (stopTier.arm(stopCond(p), instantCond(p), p.stopDwellMs, now)) {
                strictUnlock = shouldUseStrict(now)
                locked = true
                coolSince = null
                credit = 0L
                event = Event.TRIPPED
            }
        } else {
            if (isHot(p) || !meetsCool(p)) {
                coolSince = null
                if (isHot(p)) credit = 0L
            } else {
                if (coolSince == null) { coolSince = now - credit; credit = 0L }
                if (now - coolSince!! >= unlockHoldMs()) {
                    unlock(now)
                    event = Event.RECOVERED
                }
            }
        }
        stepSoftTiers(p, now)
        if (locked) { ocrTier.force(true); limitTier.force(true) }
        publish()
        return event
    }

    /** Returns true once each time the phone enters the danger zone while protection is [Mode.OFF]. */
    @Synchronized fun consumeDangerAlert(): Boolean {
        val hit = pendingDangerAlert
        pendingDangerAlert = false
        return hit
    }

    @Synchronized fun setMode(next: Mode, now: Long): ToggleResult {
        if (mode == next) return ToggleResult(unlocked = false, tripped = false)
        val wasLocked = locked
        mode = next
        stopTier.force(false); alertTier.force(false)
        pendingDangerAlert = false
        if (next == Mode.OFF) {
            locked = false
            strictUnlock = false
            coolSince = null
            credit = 0L
            limitTier.force(false); ocrTier.force(false)
            publish()
            return ToggleResult(unlocked = wasLocked, tripped = false)
        }
        if (!wasLocked) {
            // Coming back from OFF (or switching profile): start clean, extreme readings still act at once.
            limitTier.force(false); ocrTier.force(false)
        }
        val ev = evaluate(now)
        return ToggleResult(unlocked = ev == Event.RECOVERED, tripped = ev == Event.TRIPPED)
    }

    /** Legacy switch: on = default mode, off = OFF. */
    @Synchronized fun setHardStopEnabled(enabled: Boolean, now: Long): ToggleResult =
        setMode(if (enabled) DEFAULT_MODE else Mode.OFF, now)

    /** Deliberate resume by the user: allowed as soon as the readings are cool, without waiting for the hold. */
    @Synchronized fun resume(now: Long): Boolean {
        if (!locked) return true
        val p = profile()
        if (isHot(p) || !meetsCool(p)) return false
        unlock(now)
        publish()
        return true
    }

    @Synchronized fun snapshot(now: Long): Snapshot {
        val p = profile()
        val hold = unlockHoldMs()
        val phase: Phase
        val retryAfterS: Int?
        if (!locked) {
            phase = Phase.NORMAL
            retryAfterS = null
        } else if (isHot(p)) {
            phase = Phase.LOCKED_HOT
            retryAfterS = null
        } else {
            val since = coolSince
            if (since == null) {
                phase = Phase.COOLING
                retryAfterS = null
            } else {
                val remMs = (hold - (now - since)).coerceAtLeast(0L)
                if (remMs == 0L) {
                    phase = Phase.READY
                    retryAfterS = 0
                } else {
                    phase = Phase.COOLING
                    retryAfterS = ((remMs + 999L) / 1000L).toInt()
                }
            }
        }
        return Snapshot(
            locked = locked,
            limited = limited,
            ocrPaused = ocrPaused,
            hardStopEnabled = hardStopEnabled,
            phase = phase,
            strictUnlock = strictUnlock,
            tempTenths = rawTemp,
            status = lastStatus,
            unlockTempTenths = unlockTemp(p),
            unlockMaxStatusExclusive = unlockMaxStatusExclusive(p),
            holdMs = hold,
            retryAfterS = retryAfterS,
            mode = mode,
            headroom = headroomEma?.toFloat(),
        )
    }

    companion object {
        const val NONE_STATUS = 0
        const val MODERATE_STATUS = 2
        const val SEVERE_STATUS = 3
        const val CRITICAL_STATUS = 4
        const val EMERGENCY_STATUS = 5
        const val SHUTDOWN_STATUS = 6

        /** Default for new installs and for the legacy "auto-stop on" setting. */
        val DEFAULT_MODE = Mode.RELAXED

        /** Stricter: throttle on the system's own SEVERE point, stop only on CRITICAL or a genuinely hot battery. */
        val STANDARD = Profile(
            limitStatus = SEVERE_STATUS, limitHeadroom = 1.0f, limitTemp = 470, limitDwellMs = 30_000L,
            ocrStatus = CRITICAL_STATUS, ocrTemp = 500, ocrDwellMs = 30_000L,
            stopStatus = CRITICAL_STATUS, stopTemp = 520, stopDwellMs = 60_000L,
            instantStatus = EMERGENCY_STATUS, instantTemp = 550,
        )

        /** Default: act only near the platform's own limits (many ROMs report high thermal states early). */
        val RELAXED = Profile(
            limitStatus = CRITICAL_STATUS, limitHeadroom = null, limitTemp = 500, limitDwellMs = 60_000L,
            ocrStatus = CRITICAL_STATUS, ocrTemp = 520, ocrDwellMs = 60_000L,
            stopStatus = EMERGENCY_STATUS, stopTemp = 550, stopDwellMs = 60_000L,
            instantStatus = SHUTDOWN_STATUS, instantTemp = 580,
        )

        const val TEMP_TAU_MS = 20_000L
        const val HEADROOM_TAU_MS = 20_000L
        const val SOFT_EXIT_MARGIN = 20
        const val HEADROOM_EXIT_MARGIN = 0.15f
        const val SOFT_EXIT_HOLD_MS = 60_000L
        const val COOL_UNLOCK_MARGIN = 30
        const val COOL_UNLOCK_HOLD_MS = 60_000L
        const val STRICT_UNLOCK_MARGIN = 60
        const val STRICT_UNLOCK_HOLD_MS = 180_000L
        const val RECURRENCE_WINDOW_MS = 60 * 60_000L
    }
}

/** Budget actual injected wake keys across display instances and screen-on broadcasts. */
internal class WakeBudget(
    private val max: Int = 2,
    private val windowMs: Long = 120_000L,
    private val minGapMs: Long = 15_000L,
) {
    private val keys = ArrayDeque<Long>()
    @Synchronized fun allow(now: Long): Boolean {
        while (keys.isNotEmpty() && now - keys.first() >= windowMs) keys.removeFirst()
        if (keys.size >= max || keys.lastOrNull()?.let { now - it < minGapMs } == true) return false
        keys.addLast(now); return true
    }
    @Synchronized fun reset() { keys.clear() }
}
