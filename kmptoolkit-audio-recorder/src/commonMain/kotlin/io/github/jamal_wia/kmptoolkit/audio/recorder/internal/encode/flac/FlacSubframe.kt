package io.github.jamal_wia.kmptoolkit.audio.recorder.internal.encode.flac

import kotlin.math.abs

/** How hard the encoder looks for a smaller subframe; level 0..8 of the codec. */
internal class FlacEffort(compressionLevel: Int) {
    val maxLpcOrder: Int = when (compressionLevel) {
        0, 1, 2 -> 0
        3, 4 -> 6
        5, 6 -> 8
        else -> 12
    }
    val maxPartitionOrder: Int = if (compressionLevel <= 2) 3 else 6
}

private const val PRECISION: Int = 12

/** A candidate subframe: the predictor, its residual and how the residual is Rice coded. */
private class Candidate(
    val type: Int,
    val order: Int,
    val coefficients: IntArray?,
    val shift: Int,
    val residual: IntArray,
    val rice: Rice,
    val bits: Long,
)

private class Rice(val partitionOrder: Int, val parameters: IntArray, val wide: Boolean, val bits: Long)

/**
 * Writes one subframe: constant, fixed or LPC predicted, or verbatim, whichever is smallest. Integer and plain
 * `Double` arithmetic only (no platform maths library), so that every platform writes the same bytes.
 */
internal fun writeSubframe(
    out: BitWriter,
    samples: IntArray,
    count: Int,
    bitsPerSample: Int,
    effort: FlacEffort,
) {
    var constant = true
    for (i in 1 until count) {
        if (samples[i] != samples[0]) {
            constant = false
            break
        }
    }
    if (constant) {
        out.write(0L, 8)
        out.write(samples[0].toLong(), bitsPerSample)
        return
    }
    var best: Candidate? = null
    for (order in 0..minOf(4, count - 1)) {
        val residual: IntArray = fixedResidual(samples, count, order)
        best = smaller(best, candidate(8 + order, order, null, 0, residual, count, bitsPerSample, effort))
    }
    val maxOrder: Int = minOf(effort.maxLpcOrder, count - 1)
    if (maxOrder > 0) {
        val coefficients: List<DoubleArray> = levinsonDurbin(autocorrelation(samples, count, maxOrder), maxOrder)
        for (order in setOf(2, 4, 6, 8, 10, 12).filter { it <= coefficients.size }) {
            val (quantised, shift) = quantise(coefficients[order - 1]) ?: continue
            val residual: IntArray = lpcResidual(samples, count, quantised, shift) ?: continue
            best = smaller(best, candidate(32 + order - 1, order, quantised, shift, residual, count, bitsPerSample, effort))
        }
    }
    val chosen: Candidate? = best
    if (chosen == null || chosen.bits >= count.toLong() * bitsPerSample) {
        out.write(1L shl 1, 8)
        for (i in 0 until count) out.write(samples[i].toLong(), bitsPerSample)
        return
    }
    out.write(chosen.type.toLong() shl 1, 8)
    for (i in 0 until chosen.order) out.write(samples[i].toLong(), bitsPerSample)
    val coefficients: IntArray? = chosen.coefficients
    if (coefficients != null) {
        out.write((PRECISION - 1).toLong(), 4)
        out.write(chosen.shift.toLong(), 5)
        for (value in coefficients) out.write(value.toLong(), PRECISION)
    }
    writeResidual(out, chosen.residual, count, chosen.order, chosen.rice)
}

private fun smaller(current: Candidate?, next: Candidate?): Candidate? =
    if (next != null && (current == null || next.bits < current.bits)) next else current

private fun candidate(
    type: Int,
    order: Int,
    coefficients: IntArray?,
    shift: Int,
    residual: IntArray,
    count: Int,
    bitsPerSample: Int,
    effort: FlacEffort,
): Candidate {
    val rice: Rice = bestRice(residual, count, order, effort.maxPartitionOrder)
    var bits: Long = order.toLong() * bitsPerSample + rice.bits
    if (coefficients != null) bits += 9 + order.toLong() * PRECISION
    return Candidate(type, order, coefficients, shift, residual, rice, bits)
}

/** Residual of the fixed predictor of [order], stored from index [order]. */
private fun fixedResidual(x: IntArray, count: Int, order: Int): IntArray {
    val residual = IntArray(count)
    for (i in order until count) {
        residual[i] = when (order) {
            0 -> x[i]
            1 -> x[i] - x[i - 1]
            2 -> x[i] - 2 * x[i - 1] + x[i - 2]
            3 -> x[i] - 3 * x[i - 1] + 3 * x[i - 2] - x[i - 3]
            else -> x[i] - 4 * x[i - 1] + 6 * x[i - 2] - 4 * x[i - 3] + x[i - 4]
        }
    }
    return residual
}

/** With a Welch window, which needs only the four operations. */
private fun autocorrelation(x: IntArray, count: Int, maxOrder: Int): DoubleArray {
    val half: Double = (count - 1) / 2.0
    val width: Double = (count + 1) / 2.0
    val windowed = DoubleArray(count) { i ->
        val t: Double = (i - half) / width
        x[i] * (1.0 - t * t)
    }
    return DoubleArray(maxOrder + 1) { lag ->
        var sum = 0.0
        for (i in lag until count) sum += windowed[i] * windowed[i - lag]
        sum
    }
}

/** The predictor coefficients of every order up to [maxOrder], as far as the signal supports them. */
private fun levinsonDurbin(r: DoubleArray, maxOrder: Int): List<DoubleArray> {
    val orders = mutableListOf<DoubleArray>()
    var error: Double = r[0]
    var previous = DoubleArray(0)
    for (order in 1..maxOrder) {
        if (error <= 0.0) break
        var acc: Double = r[order]
        for (j in 0 until order - 1) acc -= previous[j] * r[order - 1 - j]
        val k: Double = acc / error
        val next = DoubleArray(order)
        for (j in 0 until order - 1) next[j] = previous[j] - k * previous[order - 2 - j]
        next[order - 1] = k
        error *= 1.0 - k * k
        previous = next
        orders += next
    }
    return orders
}

/** Coefficients as [PRECISION]-bit integers and the shift that scales them back; null when they do not fit. */
private fun quantise(coefficients: DoubleArray): Pair<IntArray, Int>? {
    var largest = 0.0
    for (value in coefficients) largest = maxOf(largest, abs(value))
    if (!(largest > 0.0)) return null
    val limit: Int = (1 shl (PRECISION - 1)) - 1
    var shift = 0
    while (shift < 15 && largest * (1 shl (shift + 1)) <= limit) shift++
    if (largest > limit) return null
    var carried = 0.0
    val quantised = IntArray(coefficients.size) { i ->
        carried += coefficients[i] * (1 shl shift)
        val rounded: Int = (if (carried >= 0) (carried + 0.5).toInt() else -((-carried + 0.5).toInt()))
            .coerceIn(-limit - 1, limit)
        carried -= rounded
        rounded
    }
    return quantised to shift
}

private fun lpcResidual(x: IntArray, count: Int, coefficients: IntArray, shift: Int): IntArray? {
    val order: Int = coefficients.size
    val residual = IntArray(count)
    for (i in order until count) {
        var sum = 0L
        for (j in 0 until order) sum += coefficients[j].toLong() * x[i - 1 - j]
        val value: Long = x[i] - (sum shr shift)
        if (value <= -RESIDUAL_LIMIT || value >= RESIDUAL_LIMIT) return null
        residual[i] = value.toInt()
    }
    return residual
}

private const val RESIDUAL_LIMIT: Long = 1L shl 30

/** Signed to unsigned, small magnitudes first. */
private fun fold(value: Int): Long = if (value >= 0) value.toLong() shl 1 else (-(value.toLong()) shl 1) - 1

private fun bestRice(residual: IntArray, count: Int, order: Int, maxPartitionOrder: Int): Rice {
    var best: Rice? = null
    for (partitionOrder in 0..maxPartitionOrder) {
        val partitions: Int = 1 shl partitionOrder
        if (count % partitions != 0 || count / partitions <= order) break
        val parameters = IntArray(partitions)
        var bits = 6L
        var wide = false
        var from: Int = order
        for (partition in 0 until partitions) {
            val to: Int = (partition + 1) * (count / partitions)
            var sum = 0L
            for (i in from until to) sum += fold(residual[i])
            val length: Int = to - from
            var parameter = 0
            while (parameter < 30 && (length.toLong() shl (parameter + 1)) <= sum) parameter++
            var cost = 0L
            for (i in from until to) cost += (fold(residual[i]) shr parameter) + 1 + parameter
            parameters[partition] = parameter
            if (parameter > 14) wide = true
            bits += cost
            from = to
        }
        bits += partitions.toLong() * if (wide) 5 else 4
        if (best == null || bits < best.bits) best = Rice(partitionOrder, parameters, wide, bits)
    }
    return checkNotNull(best)
}

private fun writeResidual(out: BitWriter, residual: IntArray, count: Int, order: Int, rice: Rice) {
    out.write(if (rice.wide) 1L else 0L, 2)
    out.write(rice.partitionOrder.toLong(), 4)
    var from: Int = order
    val partitions: Int = 1 shl rice.partitionOrder
    for (partition in 0 until partitions) {
        val parameter: Int = rice.parameters[partition]
        out.write(parameter.toLong(), if (rice.wide) 5 else 4)
        val to: Int = (partition + 1) * (count / partitions)
        for (i in from until to) {
            val folded: Long = fold(residual[i])
            out.writeUnary(folded shr parameter)
            out.write(folded, parameter)
        }
        from = to
    }
}
