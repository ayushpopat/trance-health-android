package com.ayush.twshealth

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DbMigrationTest {

    private class LegacyV1Helper(c: Context, name: String) : SQLiteOpenHelper(c, name, null, 1) {
        override fun onCreate(d: SQLiteDatabase) {
            d.execSQL("CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, device TEXT, t0 INTEGER, t1 INTEGER)")
            d.execSQL("CREATE TABLE readings(id INTEGER PRIMARY KEY AUTOINCREMENT, sid INTEGER, t INTEGER, pct INTEGER)")
        }

        override fun onUpgrade(d: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }

    @Test
    fun upgradeFromV1ToV2PreservesAllDataAndCreatesCompositeIndex() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "migration_test_${System.nanoTime()}.db"

        // Step 1: Create legacy v1 database and populate sessions & readings
        val v1 = LegacyV1Helper(ctx, dbName)
        val w = v1.writableDatabase
        w.execSQL("INSERT INTO sessions(id, device, t0, t1) VALUES(1, 'Noise Buds Trance', 1000, 5000)")
        w.execSQL("INSERT INTO sessions(id, device, t0, t1) VALUES(2, 'Noise Buds Trance', 8000, 0)")
        w.execSQL("INSERT INTO readings(sid, t, pct) VALUES(1, 1100, 100)")
        w.execSQL("INSERT INTO readings(sid, t, pct) VALUES(1, 4900, 80)")
        w.execSQL("INSERT INTO readings(sid, t, pct) VALUES(2, 8100, 70)")
        w.close()
        v1.close()

        // Step 2: Open via Db v2 (triggers onUpgrade 1 -> 2)
        val v2 = Db.createForTest(ctx, dbName)
        val sessions = v2.sessions()
        assertEquals(2, sessions.size)
        assertEquals("Noise Buds Trance", sessions[0].device)
        assertEquals(1000L, sessions[0].t0)
        assertEquals(5000L, sessions[0].t1)
        assertEquals(listOf(1100L to 100, 4900L to 80), sessions[0].pts)

        val openSess = v2.open()
        assertEquals(2L, openSess?.id)
        assertEquals(listOf(8100L to 70), openSess?.pts)

        // Existing migrated readings retain default 'unknown' source
        val detailed = v2.readingsDetailed(1L)
        assertEquals("unknown", detailed[0].src)

        // Step 3: Verify idx_readings_sid_t exists and query planner uses it
        val rdb = v2.readableDatabase
        val hasIndex = rdb.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='index' AND name='idx_readings_sid_t'",
            null
        ).use { cur ->
            cur.moveToFirst()
        }
        assertTrue("Expected composite index idx_readings_sid_t", hasIndex)

        var plan = ""
        rdb.rawQuery(
            "EXPLAIN QUERY PLAN SELECT t,pct FROM readings WHERE sid=? ORDER BY t",
            arrayOf("1")
        ).use { cur ->
            while (cur.moveToNext()) {
                plan += cur.getString(cur.columnCount - 1) + " "
            }
        }
        assertTrue("Expected query plan to use idx_readings_sid_t, got: $plan", plan.contains("idx_readings_sid_t"))

        // Step 4: Verify new events table & reading src column work after upgrade
        v2.logEvent("TEST_EVENT", "migration verified", 9000L)
        val ev = v2.events(10)
        assertEquals(1, ev.size)
        assertEquals("TEST_EVENT", ev[0].kind)

        v2.addReading(2L, 8500L, 69, "hfp_level")
        val latest = v2.lastReadingDetailed(2L)
        assertEquals(69, latest?.pct)
        assertEquals("hfp_level", latest?.src)

        v2.close()
        ctx.deleteDatabase(dbName)
    }
}
