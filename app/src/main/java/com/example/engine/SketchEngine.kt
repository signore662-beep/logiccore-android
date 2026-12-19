package com.example.engine

import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt

data class StreamMetrics(
    val cardinalityEst: Double = 0.0,
    val fillFactor: Double = 0.0,
    val avgRank: Double = 0.0,
    val activeBuckets: Int = 0,
    val totalBuckets: Int = 65536,
    val standardErrorPct: Double = 0.41,
    val rankHistogram: List<Int> = emptyList(),
)

/**
 * Pure Kotlin port of the HyperLogLog + MinHash streaming sketch from logic_engine.py.
 * Matches the exact MurmurHash3 64-bit finalizer, precision (p=16, m=65536),
 * alpha correction factor, linear counting fallback, and 128-seed MinHash signature layout.
 */
class SketchEngine(
    val precision: Int = 16,
    val sigCount: Int = 128,
) {
    val m: Int = 1 shl precision
    private val horizon = ByteArray(m)
    private val signatures = ULongArray(sigCount) { ULong.MAX_VALUE }
    private val seeds: ULongArray = ULongArray(sigCount) { i ->
        if (sigCount == 1) {
            1UL
        } else {
            val maxSeed = 0xFFFFFFFFFFUL
            val step = (maxSeed - 1UL).toDouble() / (sigCount - 1).toDouble()
            1UL + (step * i.toDouble()).toULong()
        }
    }
    private val alpha: Double = 0.7213 / (1.0 + 1.079 / m.toDouble())
    private val pow2Inv: DoubleArray = DoubleArray(66) { i -> 2.0.pow(-i) }

    @Synchronized
    fun reset() {
        horizon.fill(0)
        signatures.fill(ULong.MAX_VALUE)
    }

    @Synchronized
    fun ingestTexts(texts: List<String>) {
        if (texts.isEmpty()) return
        val shift = 64 - precision
        for (text in texts) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            var h = 0UL
            for (b in bytes) {
                h = mix(h xor (b.toULong() and 0xFFUL))
            }
            val idx = (h shr shift).toInt()
            val w = (h shl precision) or 1UL
            val lz = w.countLeadingZeroBits()
            val rank = (lz + 1)
            val currentRank = horizon[idx].toInt() and 0xFF
            if (rank > currentRank) {
                horizon[idx] = rank.toByte()
            }
            val hMh = mix(h xor 0x9E3779B97F4A7C15UL)
            for (s in 0 until sigCount) {
                val sigVal = mix(hMh xor seeds[s])
                if (sigVal < signatures[s]) {
                    signatures[s] = sigVal
                }
            }
        }
    }

    @Synchronized
    fun estimateJaccard(other: SketchEngine): Double {
        if (sigCount != other.sigCount) return 0.0
        var matches = 0
        for (s in 0 until sigCount) {
            if (signatures[s] == other.signatures[s]) {
                matches++
            }
        }
        return matches.toDouble() / sigCount.toDouble()
    }

    @Synchronized
    fun mergeSketch(other: SketchEngine) {
        require(m == other.m && sigCount == other.sigCount) {
            "Cannot merge sketches with different precision or signature size."
        }
        for (i in 0 until m) {
            val a = horizon[i].toInt() and 0xFF
            val b = other.horizon[i].toInt() and 0xFF
            if (b > a) horizon[i] = b.toByte()
        }
        for (s in 0 until sigCount) {
            if (other.signatures[s] < signatures[s]) {
                signatures[s] = other.signatures[s]
            }
        }
    }

    @Synchronized
    fun getStreamMetrics(): StreamMetrics {
        var active = 0
        var rankSum = 0L
        var harmonicSum = 0.0
        var maxObservedRank = 1
        val bins = IntArray(16) // Ranks 1..15 and 16+

        for (i in 0 until m) {
            val r = horizon[i].toInt() and 0xFF
            harmonicSum += pow2Inv[r.coerceAtMost(65)]
            if (r > 0) {
                active++
                rankSum += r
                if (r > maxObservedRank) maxObservedRank = r
                val binIdx = (r - 1).coerceIn(0, 15)
                bins[binIdx]++
            }
        }

        val fill = active.toDouble() / m.toDouble()
        val avgRank = if (active > 0) rankSum.toDouble() / active.toDouble() else 0.0
        var est = alpha * (m.toDouble() * m.toDouble()) / harmonicSum
        if (est <= 2.5 * m.toDouble()) {
            val zeros = m - active
            if (zeros > 0) {
                est = m.toDouble() * ln(m.toDouble() / zeros.toDouble())
            }
        }
        if (active == 0) {
            est = 0.0
        }

        val stdErrPct = round((1.04 / sqrt(m.toDouble())) * 10000.0) / 100.0

        return StreamMetrics(
            cardinalityEst = round(est * 10.0) / 10.0,
            fillFactor = fill,
            avgRank = round(avgRank * 1000.0) / 1000.0,
            activeBuckets = active,
            totalBuckets = m,
            standardErrorPct = stdErrPct,
            rankHistogram = bins.toList(),
        )
    }

    companion object {
        private fun mix(input: ULong): ULong {
            var k = input
            k = k xor (k shr 33)
            k *= 0xff51afd7ed558ccdUL
            k = k xor (k shr 33)
            k *= 0xc4ceb9fe1a85ec53UL
            k = k xor (k shr 33)
            return k
        }
    }
}
