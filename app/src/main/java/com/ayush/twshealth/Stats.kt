package com.ayush.twshealth

import kotlin.math.min
import kotlin.math.roundToInt

object Stats {
    data class Health(val pct: Int, val recent: Double, val base: Double, val n: Int, val best: Double)

    /** Battery % lost per hour (least-squares slope), or null if not dropping. */
    fun rate(p: List<Pair<Long, Int>>): Double? {
        if (p.size < 2) return null
        val t0 = p[0].first
        var sx = 0.0; var sy = 0.0; var sxy = 0.0; var sxx = 0.0
        for ((t, v) in p) {
            val x = (t - t0) / 3600000.0
            sx += x; sy += v; sxy += x * v; sxx += x * x
        }
        val n = p.size
        val d = n * sxx - sx * sx
        if (d == 0.0) return null
        val r = -(n * sxy - sx * sy) / d
        return if (r > 0 && r.isFinite()) r else null
    }

    fun drop(p: List<Pair<Long, Int>>): Int = if (p.isEmpty()) 0 else p.first().second - p.last().second

    fun dur(ms: Long): String {
        val m = ms / 60000
        val h = m / 60
        return if (h > 0) "${h}h ${m % 60}m" else "${m}m"
    }

    fun hrs(h: Double): String = dur((h * 3600000).toLong())

    /** Compares recent full-charge playback with the best (or the "when new" value). */
    fun health(all: List<Db.Sess>, rated: Double): Health? {
        val fulls = all.filter { it.t1 > 0 && drop(it.pts) >= 10 }
            .mapNotNull { s -> rate(s.pts)?.let { 100.0 / it } }
        if (fulls.isEmpty()) return null
        val best = fulls.maxOrNull() ?: return null
        val base = if (rated > 0) rated else best
        val recent = fulls.takeLast(3).average()
        return Health(min(100, (recent / base * 100).roundToInt()), recent, base, fulls.size, best)
    }
}
