package com.ayush.twshealth

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class Db internal constructor(c: Context, dbName: String = DB_NAME) : SQLiteOpenHelper(c, dbName, null, DB_VERSION) {

    data class Sess(val id: Long, val device: String, val t0: Long, val t1: Long, val pts: List<Pair<Long, Int>>)
    data class Reading(val t: Long, val pct: Int, val src: String)
    data class Event(val id: Long, val t: Long, val kind: String, val detail: String)

    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, device TEXT, t0 INTEGER, t1 INTEGER)")
        d.execSQL("CREATE TABLE readings(id INTEGER PRIMARY KEY AUTOINCREMENT, sid INTEGER, t INTEGER, pct INTEGER, src TEXT DEFAULT 'unknown')")
        d.execSQL("CREATE INDEX IF NOT EXISTS idx_readings_sid_t ON readings(sid, t)")
        d.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER NOT NULL, kind TEXT NOT NULL, detail TEXT NOT NULL)")
        d.execSQL("CREATE INDEX IF NOT EXISTS idx_events_t ON events(t)")
    }

    override fun onUpgrade(d: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        d.beginTransaction()
        try {
            if (oldVersion < 2) {
                migrateV1ToV2(d)
            }
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    private fun migrateV1ToV2(d: SQLiteDatabase) {
        d.execSQL("CREATE INDEX IF NOT EXISTS idx_readings_sid_t ON readings(sid, t)")
        if (!hasColumn(d, "readings", "src")) {
            d.execSQL("ALTER TABLE readings ADD COLUMN src TEXT DEFAULT 'unknown'")
        }
        d.execSQL("CREATE TABLE IF NOT EXISTS events(id INTEGER PRIMARY KEY AUTOINCREMENT, t INTEGER NOT NULL, kind TEXT NOT NULL, detail TEXT NOT NULL)")
        d.execSQL("CREATE INDEX IF NOT EXISTS idx_events_t ON events(t)")
    }

    private fun hasColumn(d: SQLiteDatabase, table: String, column: String): Boolean {
        d.rawQuery("PRAGMA table_info($table)", null).use { cur ->
            val nameIdx = cur.getColumnIndex("name")
            while (cur.moveToNext()) {
                if (nameIdx >= 0 && cur.getString(nameIdx) == column) return true
            }
        }
        return false
    }

    @Synchronized
    fun startSession(device: String, t: Long): Long {
        val v = ContentValues()
        v.put("device", device)
        v.put("t0", t)
        v.put("t1", 0L)
        return writableDatabase.insert("sessions", null, v)
    }

    @Synchronized
    fun endSession(id: Long, t: Long) {
        val v = ContentValues()
        v.put("t1", t)
        writableDatabase.update("sessions", v, "id=?", arrayOf(id.toString()))
    }

    @Synchronized
    fun addReading(sid: Long, t: Long, pct: Int, src: String = "unknown") {
        val v = ContentValues()
        v.put("sid", sid)
        v.put("t", t)
        v.put("pct", pct)
        v.put("src", src)
        writableDatabase.insert("readings", null, v)
    }

    @Synchronized
    fun readings(sid: Long): List<Pair<Long, Int>> {
        val out = ArrayList<Pair<Long, Int>>()
        readableDatabase.rawQuery("SELECT t,pct FROM readings WHERE sid=? ORDER BY t", arrayOf(sid.toString())).use {
            while (it.moveToNext()) out.add(Pair(it.getLong(0), it.getInt(1)))
        }
        return out
    }

    @Synchronized
    fun readingsDetailed(sid: Long): List<Reading> {
        val out = ArrayList<Reading>()
        readableDatabase.rawQuery("SELECT t,pct,src FROM readings WHERE sid=? ORDER BY t", arrayOf(sid.toString())).use {
            while (it.moveToNext()) out.add(Reading(it.getLong(0), it.getInt(1), it.getString(2) ?: "unknown"))
        }
        return out
    }

    @Synchronized
    fun lastReadingDetailed(sid: Long): Reading? {
        readableDatabase.rawQuery(
            "SELECT t,pct,src FROM readings WHERE sid=? ORDER BY t DESC, id DESC LIMIT 1",
            arrayOf(sid.toString())
        ).use {
            if (it.moveToNext()) return Reading(it.getLong(0), it.getInt(1), it.getString(2) ?: "unknown")
        }
        return null
    }

    @Synchronized
    fun sessions(): List<Sess> {
        val rows = ArrayList<Sess>()
        readableDatabase.rawQuery("SELECT id,device,t0,t1 FROM sessions ORDER BY id", null).use {
            while (it.moveToNext()) rows.add(Sess(it.getLong(0), it.getString(1) ?: "", it.getLong(2), it.getLong(3), emptyList()))
        }
        return rows.map { it.copy(pts = readings(it.id)) }
    }

    @Synchronized
    fun open(): Sess? {
        var row: Sess? = null
        readableDatabase.rawQuery("SELECT id,device,t0,t1 FROM sessions WHERE t1=0 ORDER BY id DESC LIMIT 1", null).use {
            if (it.moveToNext()) row = Sess(it.getLong(0), it.getString(1) ?: "", it.getLong(2), it.getLong(3), emptyList())
        }
        return row?.let { it.copy(pts = readings(it.id)) }
    }

    @Synchronized
    fun logEvent(kind: String, detail: String = "", t: Long = System.currentTimeMillis()) {
        val v = ContentValues()
        v.put("t", t)
        v.put("kind", kind)
        v.put("detail", detail)
        writableDatabase.insert("events", null, v)
        writableDatabase.execSQL(
            "DELETE FROM events WHERE id NOT IN (SELECT id FROM events ORDER BY id DESC LIMIT 500)"
        )
    }

    @Synchronized
    fun events(limit: Int = 50): List<Event> {
        val out = ArrayList<Event>()
        readableDatabase.rawQuery(
            "SELECT id,t,kind,detail FROM events ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use {
            while (it.moveToNext()) out.add(Event(it.getLong(0), it.getLong(1), it.getString(2) ?: "", it.getString(3) ?: ""))
        }
        return out
    }

    @Synchronized
    fun delete(id: Long) {
        writableDatabase.delete("readings", "sid=?", arrayOf(id.toString()))
        writableDatabase.delete("sessions", "id=?", arrayOf(id.toString()))
    }

    @Synchronized
    fun clear() {
        writableDatabase.delete("readings", null, null)
        writableDatabase.delete("sessions", null, null)
        writableDatabase.delete("events", null, null)
    }

    companion object {
        const val DB_NAME = "tws.db"
        const val DB_VERSION = 2

        @Volatile private var inst: Db? = null
        fun get(c: Context): Db = inst ?: synchronized(this) {
            inst ?: Db(c.applicationContext).also { inst = it }
        }

        internal fun createForTest(c: Context, dbName: String = DB_NAME): Db = Db(c.applicationContext, dbName)

        internal fun resetForTest() = synchronized(this) {
            try { inst?.close() } catch (_: Exception) {}
            inst = null
        }
    }
}
