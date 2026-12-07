package com.ayush.twshealth

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private const val FILE = "p"
    const val KEY_ADDR = "addr"
    const val KEY_NAME = "name"
    const val KEY_RATED = "rated"
    const val KEY_MONITORING = "monitoring_enabled"
    const val KEY_BATTERY_STATUS = "battery_status"
    const val KEY_BATTERY_SOURCE = "battery_source"

    const val STATUS_UNKNOWN = "unknown"
    const val STATUS_OK = "ok"
    const val STATUS_UNAVAILABLE = "unavailable"

    fun get(c: Context): SharedPreferences = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isMonitoringEnabled(c: Context): Boolean = get(c).getBoolean(KEY_MONITORING, false)

    fun setMonitoringEnabled(c: Context, enabled: Boolean) {
        get(c).edit().putBoolean(KEY_MONITORING, enabled).commit()
    }

    fun targetAddr(c: Context): String? = get(c).getString(KEY_ADDR, null)

    fun targetName(c: Context): String? = get(c).getString(KEY_NAME, null)

    fun setTarget(c: Context, addr: String, name: String) {
        get(c).edit().putString(KEY_ADDR, addr).putString(KEY_NAME, name).apply()
    }

    fun ratedHours(c: Context): Double = get(c).getFloat(KEY_RATED, 0f).toDouble()

    fun setRatedHours(c: Context, hours: Float) {
        get(c).edit().putFloat(KEY_RATED, hours).apply()
    }

    fun batteryStatus(c: Context): String = get(c).getString(KEY_BATTERY_STATUS, STATUS_UNKNOWN) ?: STATUS_UNKNOWN

    fun batterySource(c: Context): String = get(c).getString(KEY_BATTERY_SOURCE, "") ?: ""

    fun setBatteryAvailability(c: Context, status: String, source: String = "") {
        get(c).edit().putString(KEY_BATTERY_STATUS, status).putString(KEY_BATTERY_SOURCE, source).apply()
    }

    fun sourceLabel(src: String): String = when (src) {
        "broadcast" -> "Bluetooth broadcast"
        "hfp_level" -> "Bluetooth HFP"
        "metadata_main" -> "Bluetooth metadata"
        "metadata_left" -> "Bluetooth metadata (left bud)"
        "metadata_right" -> "Bluetooth metadata (right bud)"
        "metadata_lr_min" -> "Bluetooth metadata (L/R min)"
        "manual" -> "Manual entry"
        else -> "Bluetooth"
    }
}
