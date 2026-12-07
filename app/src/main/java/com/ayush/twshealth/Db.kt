package com.ayush.twshealth

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class Db private constructor(c: Context) : SQLiteOpenHelper(c, "tws.db", null, 1) {

    data class Sess(val id: Long, val device: String, val t0: Long, val t1: Long, val pts: List<Pair<Long, Int>>)

    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, device TEXT, t0 INTEGER, t1 INTEGER)")
        d.execSQL("CREATE TABLE readings(id INTEGER PRIMARY KEY AUTOINCREMENT, sid INTEGER, t INTEGER, pct INTEGER)")
    }

    override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {}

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
    fun addReading(sid: Long, t: Long, pct: Int) {
        val v = ContentValues()
        v.put("sid", sid)
        v.put("t", t)
        v.put("pct", pct)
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
    fun delete(id: Long) {
        writableDatabase.delete("readings", "sid=?", arrayOf(id.toString()))
        writableDatabase.delete("sessions", "id=?", arrayOf(id.toString()))
    }

    @Synchronized
    fun clear() {
        writableDatabase.delete("readings", null, null)
        writableDatabase.delete("sessions", null, null)
    }

    companion object {
        @Volatile private var inst: Db? = null
        fun get(c: Context): Db = inst ?: synchronized(this) {
            inst ?: Db(c.applicationContext).also { inst = it }
        }
    }
}
