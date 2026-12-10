package com.dropline.core.engine

import kotlin.math.pow

/**
 * A parameter timeline with Web Audio `AudioParam` semantics (W3C spec + Chromium's ordering rules):
 *
 *  - events are kept sorted by time; an event inserted at a time that already has events goes after
 *    them; an event of the same type at exactly the same time replaces the old one (Chromium).
 *  - value between events: held, unless the next event is a linear/exponential ramp, which ramps from
 *    the previous event's (time, value) to the ramp's (time, value). An exponential ramp whose start
 *    and end values have different signs (or start at 0) holds the start value (spec).
 *  - a ramp with no earlier event starts at the time/value the param had when it was scheduled
 *    (Chromium inserts an implicit setValue at the current time).
 *  - [cancelScheduledValues] removes events with time >= t; [cancelAndHoldAtTime] follows the spec
 *    algorithm (a ramp in flight at t is truncated to end at t with the value it had there).
 *
 * Mutated on the control thread, evaluated on the audio thread; the engine lock guards both.
 * Rendering evaluates at sub-block boundaries ([valueAt]) and calls [prune] to drop finished events,
 * like Chromium discards past events. No allocation except when the event arrays grow (control side).
 */
class Automation(initial: Double) {
    private var type = IntArray(16)
    private var time = DoubleArray(16)
    private var value = DoubleArray(16)
    private var head = 0
    private var size = 0

    /** Intrinsic value (Web Audio `defaultValue` / value when no events apply). */
    private var intrinsic = initial

    /** Time/value of the last evaluation by the renderer (Web Audio `currentTime` / computed value). */
    var lastTime = 0.0
        private set
    var lastValue = initial
        private set

    val eventCount: Int get() = size - head

    /** JS `param.value = v`: sets the intrinsic value if nothing is scheduled, else setValueAtTime(v, now). */
    fun setValue(v: Double) {
        if (size == head) { intrinsic = v; lastValue = v } else setValueAtTime(v, lastTime)
    }

    fun setValueAtTime(v: Double, t: Double) = insert(SET, t, v)

    fun linearRampToValueAtTime(v: Double, t: Double) {
        ensureStart(t)
        insert(LIN, t, v)
    }

    fun exponentialRampToValueAtTime(v: Double, t: Double) {
        require(v != 0.0) { "exponentialRampToValueAtTime: value must be non-zero" }
        ensureStart(t)
        insert(EXP, t, v)
    }

    /** Removes every event with time >= t. */
    fun cancelScheduledValues(t: Double) {
        var n = head
        while (n < size && time[n] < t) n++
        size = n
        if (size == head) { intrinsic = lastValue }
    }

    /** Spec `cancelAndHoldAtTime(tc)`. */
    fun cancelAndHoldAtTime(tc: Double) {
        // E1: last event with time <= tc, E2: first event with time > tc
        var i2 = head
        while (i2 < size && time[i2] <= tc) i2++
        val i1 = i2 - 1
        if (i2 < size && (type[i2] == LIN || type[i2] == EXP)) {
            val v = valueAt(tc)
            // rewrite E2 as the same kind of ramp ending at tc with the value it would have had there
            time[i2] = tc
            value[i2] = v
            if (type[i2] == EXP && (v == 0.0 || (i1 >= head && value[i1] * v <= 0.0))) type[i2] = LIN
            size = i2 + 1
            return
        }
        // (no setTarget / setValueCurve events are supported, so step 4 is a no-op)
        size = i2
    }

    /** Value at time t (no side effects). */
    fun valueAt(t: Double): Double {
        if (size == head) return intrinsic
        // k = last event with time <= t
        var k = head - 1
        while (k + 1 < size && time[k + 1] <= t) k++
        val next = k + 1
        if (k < head) {
            // before the first event: intrinsic value (first event is never a ramp - see ensureStart)
            return intrinsic
        }
        if (next < size) {
            val ty = type[next]
            if (ty == LIN) {
                val t0 = time[k]; val v0 = value[k]; val t1 = time[next]; val v1 = value[next]
                return v0 + (v1 - v0) * ((t - t0) / (t1 - t0))
            }
            if (ty == EXP) {
                val t0 = time[k]; val v0 = value[k]; val t1 = time[next]; val v1 = value[next]
                if (v0 == 0.0 || v0 * v1 < 0) return v0
                return v0 * (v1 / v0).pow((t - t0) / (t1 - t0))
            }
        }
        return value[k]
    }

    /** Renderer: evaluate at t and remember it as the current value. */
    fun render(t: Double): Double {
        val v = valueAt(t)
        lastTime = t
        lastValue = v
        return v
    }

    /** True if the value is constant from t onward (no events after t, nothing ramping). */
    fun isStaticAfter(t: Double): Boolean = size == head || time[size - 1] <= t

    /** Renderer: remember the value at t as current and drop events that are over. */
    fun advance(t: Double) {
        render(t)
        prune(t)
    }

    /** Drop events that can no longer influence values at times >= t (keeps the last one <= t). */
    fun prune(t: Double) {
        while (head + 1 < size && time[head + 1] <= t) head++
    }

    fun clear(v: Double) {
        head = 0; size = 0; intrinsic = v; lastValue = v
    }

    // ------------------------------------------------------------------------------------------
    private fun ensureStart(t: Double) {
        // a ramp with no earlier event starts from the current time and value
        var hasPrev = false
        var i = head
        while (i < size) { if (time[i] <= t) { hasPrev = true; break }; i++ }
        if (!hasPrev) insert(SET, minOf(lastTime, t), valueAt(lastTime))
    }

    private fun insert(ty: Int, t: Double, v: Double) {
        require(t.isFinite() && v.isFinite()) { "non-finite automation event ($t, $v)" }
        var i = head
        while (i < size) {
            if (type[i] == ty && time[i] == t) { value[i] = v; return }
            if (time[i] > t) break
            i++
        }
        if (head > 0) { // compact
            val n = size - head
            System.arraycopy(type, head, type, 0, n)
            System.arraycopy(time, head, time, 0, n)
            System.arraycopy(value, head, value, 0, n)
            i -= head; size = n; head = 0
        }
        if (size == type.size) {
            type = type.copyOf(size * 2); time = time.copyOf(size * 2); value = value.copyOf(size * 2)
        }
        System.arraycopy(type, i, type, i + 1, size - i)
        System.arraycopy(time, i, time, i + 1, size - i)
        System.arraycopy(value, i, value, i + 1, size - i)
        type[i] = ty; time[i] = t; value[i] = v
        size++
    }

    private companion object {
        const val SET = 0
        const val LIN = 1
        const val EXP = 2
    }
}
