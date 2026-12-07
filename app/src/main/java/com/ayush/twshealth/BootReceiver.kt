package com.ayush.twshealth

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Prefs.isMonitoringEnabled(c)) return
        if (Build.VERSION.SDK_INT >= 31 &&
            c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
        try {
            Db.get(c).logEvent("BOOT_START", "Restarted monitoring after boot")
            c.startForegroundService(Intent(c, TrackerService::class.java))
        } catch (e: Exception) {
        }
    }
}
