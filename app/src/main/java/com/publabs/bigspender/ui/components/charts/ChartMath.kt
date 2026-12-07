package com.publabs.bigspender.ui.components.charts

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong

/** A value axis: [min]..[max] with evenly spaced round [ticks] (all in cents). Always includes zero. */
data class AxisScale(val min: Long, val max: Long, val ticks: List<Long>) {
    val span: Long get() = (max - min).coerceAtLeast(1)

    /** 0 at [min], 1 at [max]. */
    fun fraction(value: Long): Float = ((value - min).toDouble() / span).toFloat()
}

/** Round axis for values between [minValue] and [maxValue] cents, with about [targetTicks] steps. */
fun niceScale(minValue: Long, maxValue: Long, targetTicks: Int = 4): AxisScale {
    val lo = minOf(0L, minValue)
    val hi = maxOf(0L, maxValue)
    if (lo == hi) return AxisScale(0, 10_000, listOf(0, 5_000, 10_000)) // nothing to show: $0-$100
    val step = niceStep((hi - lo).toDouble() / targetTicks.coerceAtLeast(1))
    val first = floor(lo.toDouble() / step).toLong() * step
    val last = ceil(hi.toDouble() / step).toLong() * step
    val ticks = ArrayList<Long>()
    var t = first
    while (t <= last) {
        ticks += t
        t += step
    }
    return AxisScale(first, last, ticks)
}

/** The smallest of 1 / 2 / 5 x 10^n cents that is at least [raw] (never below one dollar). */
internal fun niceStep(raw: Double): Long {
    if (raw <= 100.0) return 100
    val magnitude = 10.0.pow(floor(log10(raw)))
    val fraction = raw / magnitude
    val nice = when {
        fraction <= 1.0 -> 1.0
        fraction <= 2.0 -> 2.0
        fraction <= 5.0 -> 5.0
        else -> 10.0
    }
    return (nice * magnitude).roundToLong().coerceAtLeast(100)
}

/**
 * Trailing mean for display smoothing: element i is the mean of the [window] values ending at i
 * (fewer at the very start of the list). The values themselves come from `ReportData` series.
 */
fun rollingMean(values: List<Long>, window: Int): List<Long> {
    if (window <= 1) return values
    val out = ArrayList<Long>(values.size)
    var sum = 0L
    for (i in values.indices) {
        sum += values[i]
        if (i >= window) sum -= values[i - window]
        val count = minOf(i + 1, window)
        out += Math.round(sum.toDouble() / count)
    }
    return out
}

/** Which x labels to draw so they do not collide: every [stride]-th, anchored on the last one. */
internal fun labelIndices(count: Int, stride: Int): List<Int> {
    if (count <= 0) return emptyList()
    val s = stride.coerceAtLeast(1)
    return (0 until count).filter { (count - 1 - it) % s == 0 }
}
