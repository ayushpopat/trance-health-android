package com.ayush.twshealth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsTest {

    @Test
    fun rateRejectsShortSpansAndNonDroppingCurves() {
        val t0 = 1_000_000L
        assertNull(Stats.rate(emptyList()))
        assertNull(Stats.rate(listOf(t0 to 90)))
        // 10 seconds apart (< 60s minimum span) -> rejected to avoid false spike
        assertNull(Stats.rate(listOf(t0 to 90, t0 + 10_000L to 89)))
        // Steady 90% over 1h -> not dropping
        assertNull(Stats.rate(listOf(t0 to 90, t0 + 3_600_000L to 90)))
        // Rising % (case recharge) -> not dropping
        assertNull(Stats.rate(listOf(t0 to 50, t0 + 3_600_000L to 80)))
    }

    @Test
    fun rateComputesExactLinearSlope() {
        val t0 = 1_000_000L
        // 10%/h drop across 2 hours: 100 -> 90 -> 80
        val pts = listOf(
            t0 to 100,
            t0 + 3_600_000L to 90,
            t0 + 7_200_000L to 80
        )
        val r = Stats.rate(pts)
        assertNotNull(r)
        assertEquals(10.0, r!!, 1e-6)
    }

    @Test
    fun estimateFiltersNonQualifyingAndTracksConfidenceAndBaseline() {
        val t0 = 10_000_000L
        // Open session (t1 == 0) should be excluded
        val openSess = Db.Sess(1, "Trance", t0, 0L, listOf(t0 to 100, t0 + 3_600_000L to 80))
        // Too small drop (< 10%) should be excluded
        val smallDrop = Db.Sess(2, "Trance", t0, t0 + 3_600_000L, listOf(t0 to 100, t0 + 3_600_000L to 95))
        // Too short span (< 5 min) should be excluded
        val tooShort = Db.Sess(3, "Trance", t0, t0 + 120_000L, listOf(t0 to 100, t0 + 120_000L to 85))

        assertNull(Stats.estimate(listOf(openSess, smallDrop, tooShort), 0.0))

        // Qualifying 1: 10%/h => 10.0h full playback
        val q1 = Db.Sess(4, "Trance", t0, t0 + 7_200_000L, listOf(t0 to 100, t0 + 7_200_000L to 80))
        val est1 = Stats.estimate(listOf(q1), 0.0)!!
        assertEquals(1, est1.sampleCount)
        assertEquals("Low", est1.confidence)
        assertFalse(est1.usesUserBaseline)
        assertEquals(100, est1.pct)
        assertEquals("Good", est1.tier)

        // Qualifying 2 & 3: 12.5%/h => 8.0h each; avg of 3 = (10 + 8 + 8)/3 = 8.6667h vs best 10.0h = 87% Good
        val q2Exact = Db.Sess(5, "Trance", t0, t0 + 7_200_000L, listOf(t0 to 100, t0 + 7_200_000L to 75))
        val q3Exact = Db.Sess(6, "Trance", t0, t0 + 7_200_000L, listOf(t0 to 100, t0 + 7_200_000L to 75))
        val est3 = Stats.estimate(listOf(q1, q2Exact, q3Exact), 0.0)!!
        assertEquals(3, est3.sampleCount)
        assertEquals("Moderate", est3.confidence)
        assertEquals(87, est3.pct)
        assertEquals("Good", est3.tier)

        // With user "when new" rating of 12.0h: 8.6667 / 12.0 = 72% Fair
        val estRated = Stats.estimate(listOf(q1, q2Exact, q3Exact), 12.0)!!
        assertTrue(estRated.usesUserBaseline)
        assertEquals(72, estRated.pct)
        assertEquals("Fair", estRated.tier)

        // 4th qualifying session drops confidence to Higher and Weak if baseline 16h
        val q4 = Db.Sess(7, "Trance", t0, t0 + 7_200_000L, listOf(t0 to 100, t0 + 7_200_000L to 75))
        val est4 = Stats.estimate(listOf(q1, q2Exact, q3Exact, q4), 16.0)!!
        assertEquals(4, est4.sampleCount)
        assertEquals("Higher", est4.confidence)
        assertEquals("Weak", est4.tier)
        assertEquals(50, est4.pct)
    }
}
