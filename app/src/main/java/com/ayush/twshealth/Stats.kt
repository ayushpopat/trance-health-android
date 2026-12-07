package com.ayush.twshealth

import kotlin.math.min
import kotlin.math.roundToInt

object Stats {
    data class PerformanceEstimate(
        val pct: Int,
        val tier: String,
        val recentHours: Double,
        val baseHours: Double,
        val bestHours: Double,
        val sampleCount: Int,
        val confidence: String,
        val usesUserBaseline: Boolean
    )

    const val MIN_RATE_SPAN_MS = 60_000L
    const val MIN_QUALIFYING_DROP = 10
    const val MIN_QUALIFYING_SPAN_MS = 300_000L

    /** Battery % lost per hour (least-squares slope), or null if span is too short or not dropping. */
    fun rate(p: List<Pair<Long, Int>>): Double? {
        if (p.size < 2) return null
        val t0 = p.first().first
        val tLast = p.last().first
        if (tLast - t0 < MIN_RATE_SPAN_MS) return null
        var sx = 0.0; var sy = 0.0; var sxy = 0.0; var sxx = 0.0
        for ((t, v) in p) {
            val x = (t - t0) / 3600000.0
            sx += x; sy += v; sxy += x * v; sxx += x * x
        }
        val n = p.size
        val d = n * sxx - sx * sx
        if (d <= 0.0) return null
        val r = -(n * sxy - sx * sy) / d
        return if (r > 0 && r.isFinite()) r else null
    }

    fun drop(p: List<Pair<Long, Int>>): Int = if (p.isEmpty()) 0 else p.first().second - p.last().second

    fun isQualifyingSession(s: Db.Sess): Boolean {
        if (s.t1 <= 0 || s.pts.size < 2) return false
        if (drop(s.pts) < MIN_QUALIFYING_DROP) return false
        return s.pts.last().first - s.pts.first().first >= MIN_QUALIFYING_SPAN_MS
    }

    fun dur(ms: Long): String {
        val m = (ms.coerceAtLeast(0L)) / 60000
        val h = m / 60
        return if (h > 0) "${h}h ${m % 60}m" else "${m}m"
    }

    fun hrs(h: Double): String = dur((h.coerceAtLeast(0.0) * 3600000).toLong())

    /**
     * Estimates relative runtime performance by comparing recent full-charge runtime
     * (last 3 completed sessions with >= 10% drop and >= 5m span) against either the
     * user's "when new" hours or the best observed session. Does not measure cell chemistry.
     */
    fun estimate(all: List<Db.Sess>, rated: Double): PerformanceEstimate? {
        val fulls = all.filter { isQualifyingSession(it) }
            .mapNotNull { s -> rate(s.pts)?.let { 100.0 / it } }
        if (fulls.isEmpty()) return null
        val best = fulls.maxOrNull() ?: return null
        val usesUserBaseline = rated > 0
        val base = if (usesUserBaseline) rated else best
        val recent = fulls.takeLast(3).average()
        val pct = min(100, (recent / base * 100).roundToInt()).coerceAtLeast(0)
        val tier = when {
            pct >= 85 -> "Good"
            pct >= 70 -> "Fair"
            else -> "Weak"
        }
        val confidence = when {
            fulls.size >= 4 -> "Higher"
            fulls.size >= 2 -> "Moderate"
            else -> "Low"
        }
        return PerformanceEstimate(
            pct = pct,
            tier = tier,
            recentHours = recent,
            baseHours = base,
            bestHours = best,
            sampleCount = fulls.size,
            confidence = confidence,
            usesUserBaseline = usesUserBaseline
        )
    }
}
