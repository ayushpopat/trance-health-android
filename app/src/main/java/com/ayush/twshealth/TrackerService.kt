package com.ayush.twshealth

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlin.math.max
import kotlin.math.min

class TrackerService : Service() {

    private val h = Handler(Looper.getMainLooper())
    private lateinit var db: Db
    private var dev: BluetoothDevice? = null
    private var sawBroadcast = false
    private var loggedUnavailable = false
    private var receiverRegistered = false
    internal var pollScheduled = false
        private set

    private val poll = object : Runnable {
        override fun run() {
            pollScheduled = false
            val d = dev
            if (d == null || !Prefs.isMonitoringEnabled(this@TrackerService)) return
            readNow(d)
            scheduleNextPoll()
        }
    }

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (!Prefs.isMonitoringEnabled(this@TrackerService)) return
            val a = Prefs.targetAddr(this@TrackerService) ?: return
            when (i.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val d = devOf(i)
                    if (d?.address == a) connected(d)
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val d = devOf(i)
                    if (d?.address == a) sync(fromStartup = false)
                }
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                    val d = devOf(i)
                    if (d?.address == a) {
                        when (i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                            BluetoothProfile.STATE_CONNECTED -> connected(d)
                            BluetoothProfile.STATE_DISCONNECTED -> sync(fromStartup = false)
                        }
                    }
                }
                BATTERY_ACTION -> {
                    val d = devOf(i)
                    if (d?.address == a) record(i.getIntExtra(BATTERY_EXTRA, -1), "broadcast")
                }
                BluetoothAdapter.ACTION_STATE_CHANGED ->
                    if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_OFF) disconnected()
            }
        }
    }

    override fun onBind(i: Intent?): IBinder? = null

    private fun btOk(): Boolean = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    override fun onCreate() {
        super.onCreate()
        db = Db.get(this)
        val ch = NotificationChannel("t", "Earbud tracking", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        val n = build(waitingText(), null)
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(1, n)
        } catch (e: SecurityException) {
            stopSelf()
            return
        }
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BATTERY_ACTION)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(rx, f, Context.RECEIVER_EXPORTED) else registerReceiver(rx, f)
        receiverRegistered = true
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == ACTION_STOP) {
            stopMonitoringAndSelf(clearPref = true)
            return START_NOT_STICKY
        }
        if (!Prefs.isMonitoringEnabled(this) || !btOk()) {
            stopMonitoringAndSelf(clearPref = false)
            return START_NOT_STICKY
        }
        when (i?.action) {
            ACTION_REFRESH -> {
                note()
                dev?.let { readNow(it) }
            }
            else -> sync(fromStartup = true)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        cancelPoll()
        dev = null
        if (receiverRegistered) {
            try { unregisterReceiver(rx) } catch (e: Exception) {}
            receiverRegistered = false
        }
        super.onDestroy()
    }

    private fun stopMonitoringAndSelf(clearPref: Boolean) {
        cancelPoll()
        dev = null
        sawBroadcast = false
        loggedUnavailable = false
        if (clearPref) {
            Prefs.setMonitoringEnabled(this, false)
            db.open()?.let {
                db.endSession(it.id, System.currentTimeMillis())
                db.logEvent("DISCONNECTED", "${it.device} (monitoring stopped)")
            }
            db.logEvent("MONITORING_OFF", "Stopped by user")
        }
        Prefs.setBatteryAvailability(this, Prefs.STATUS_UNKNOWN, "")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cancelPoll() {
        h.removeCallbacks(poll)
        pollScheduled = false
    }

    private fun scheduleNextPoll() {
        cancelPoll()
        if (dev == null || !Prefs.isMonitoringEnabled(this)) return
        val s = db.open() ?: return
        val delayMs = when {
            s.pts.isEmpty() -> INITIAL_FOLLOWUP_MS
            sawBroadcast -> FALLBACK_POLL_WITH_EVENTS_MS
            else -> FALLBACK_POLL_NO_EVENTS_MS
        }
        pollScheduled = h.postDelayed(poll, delayMs)
    }

    private fun adapter(): BluetoothAdapter? = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter

    @Suppress("DEPRECATION")
    private fun devOf(i: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    /** Finds out whether the chosen earbuds are already connected (e.g. after a restart or disconnect event). */
    @SuppressLint("MissingPermission")
    private fun sync(fromStartup: Boolean) {
        val a = Prefs.targetAddr(this)
        if (a == null || !btOk() || !Prefs.isMonitoringEnabled(this)) {
            note()
            return
        }
        val ad = adapter()
        if (ad == null || !ad.isEnabled) {
            onSynced(a, false, fromStartup)
            return
        }
        val found = HashSet<String>()
        var pending = 2
        fun finishOne() {
            pending--
            if (pending == 0) onSynced(a, found.contains(a), fromStartup)
        }
        for (profile in intArrayOf(BluetoothProfile.HEADSET, BluetoothProfile.A2DP)) {
            try {
                val ok = ad.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(p: Int, proxy: BluetoothProfile) {
                        val addrs = try { proxy.connectedDevices.map { it.address } } catch (e: Exception) { emptyList() }
                        try { ad.closeProfileProxy(p, proxy) } catch (e: Exception) {}
                        h.post {
                            found.addAll(addrs)
                            finishOne()
                        }
                    }
                    override fun onServiceDisconnected(p: Int) {}
                }, profile)
                if (!ok) h.post { finishOne() }
            } catch (e: Exception) {
                h.post { finishOne() }
            }
        }
    }

    private fun onSynced(a: String, isConnected: Boolean, fromStartup: Boolean) {
        if (!Prefs.isMonitoringEnabled(this)) return
        val ad = adapter() ?: return
        if (isConnected) {
            try {
                connected(ad.getRemoteDevice(a))
            } catch (e: Exception) {
                note()
            }
        } else {
            cancelPoll()
            dev = null
            sawBroadcast = false
            loggedUnavailable = false
            Prefs.setBatteryAvailability(this, Prefs.STATUS_UNKNOWN, "")
            val s = db.open()
            if (s != null) {
                val endTime = if (fromStartup) (s.pts.lastOrNull()?.first ?: s.t0) else System.currentTimeMillis()
                db.endSession(s.id, endTime)
                db.logEvent("DISCONNECTED", s.device)
            }
            note()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connected(d: BluetoothDevice?) {
        if (d == null || !Prefs.isMonitoringEnabled(this)) return
        val alreadyOpen = db.open()
        dev = d
        if (alreadyOpen == null) {
            sawBroadcast = false
            loggedUnavailable = false
            val name = try { d.name ?: "Earbuds" } catch (e: Exception) { "Earbuds" }
            db.startSession(name, System.currentTimeMillis())
            db.logEvent("CONNECTED", name)
            Prefs.setBatteryAvailability(this, Prefs.STATUS_UNKNOWN, "")
        }
        readNow(d)
        scheduleNextPoll()
        note()
    }

    private fun disconnected() {
        cancelPoll()
        dev = null
        sawBroadcast = false
        loggedUnavailable = false
        Prefs.setBatteryAvailability(this, Prefs.STATUS_UNKNOWN, "")
        val s = db.open()
        if (s != null) {
            db.endSession(s.id, System.currentTimeMillis())
            db.logEvent("DISCONNECTED", s.device)
        }
        note()
    }

    private fun readNow(d: BluetoothDevice) {
        val result = readBatteryWithSource(d)
        if (result != null) {
            record(result.first, result.second)
            return
        }
        val s = db.open()
        if (s != null && s.pts.isEmpty()) {
            Prefs.setBatteryAvailability(this, Prefs.STATUS_UNAVAILABLE, "")
            if (!loggedUnavailable) {
                loggedUnavailable = true
                db.logEvent("SOURCE_UNAVAILABLE", "No battery % exposed by Bluetooth")
            }
            note()
        }
    }

    internal fun readBatteryWithSource(d: BluetoothDevice): Pair<Int, String>? {
        try {
            val m = BluetoothDevice::class.java.getMethod("getBatteryLevel")
            val pct = (m.invoke(d) as? Int) ?: -1
            if (pct in 0..100) return pct to "hfp_level"
        } catch (e: Throwable) {
        }
        return readMetadataBattery(d)
    }

    private fun readMetadataBattery(d: BluetoothDevice): Pair<Int, String>? {
        if (Build.VERSION.SDK_INT < 29) return null
        return try {
            val getMetadata = BluetoothDevice::class.java.getMethod("getMetadata", Int::class.javaPrimitiveType)
            fun keyPct(key: Int): Int? {
                val bytes = getMetadata.invoke(d, key) as? ByteArray ?: return null
                val v = String(bytes).trim().toIntOrNull() ?: return null
                return if (v in 0..100) v else null
            }
            keyPct(METADATA_MAIN_BATTERY)?.let { return it to "metadata_main" }
            val left = keyPct(METADATA_UNTETHERED_LEFT_BATTERY)
            val right = keyPct(METADATA_UNTETHERED_RIGHT_BATTERY)
            when {
                left != null && right != null -> min(left, right) to "metadata_lr_min"
                left != null -> left to "metadata_left"
                right != null -> right to "metadata_right"
                else -> null
            }
        } catch (e: Throwable) {
            null
        }
    }

    private fun record(p: Int, src: String) {
        if (p !in 0..100) return
        val s = db.open() ?: return
        if (src == "broadcast") sawBroadcast = true
        Prefs.setBatteryAvailability(this, Prefs.STATUS_OK, src)
        val last = s.pts.lastOrNull()
        val now = System.currentTimeMillis()
        if (last == null || last.second != p || now - last.first >= LOG_HEARTBEAT_MS) {
            db.addReading(s.id, now, p, src)
        }
        note()
    }

    private fun waitingText(): String {
        val name = Prefs.targetName(this)
        return if (name.isNullOrBlank()) "Monitoring on · Waiting for earbuds"
        else "Monitoring on · Waiting for $name"
    }

    private fun note() {
        val s = db.open()
        val now = System.currentTimeMillis()
        val text = if (s == null) {
            waitingText()
        } else {
            val last = db.lastReadingDetailed(s.id)
            val r = Stats.rate(s.pts)
            when {
                last != null && r != null -> {
                    val leftHrs = max(0.0, last.pct / r - (now - last.t) / 3600000.0)
                    "${last.pct}% · ~${Stats.hrs(leftHrs)} left · ${Prefs.sourceLabel(last.src)}"
                }
                last != null -> "${last.pct}% · ${Prefs.sourceLabel(last.src)}"
                Prefs.batteryStatus(this) == Prefs.STATUS_UNAVAILABLE -> "Battery % unavailable · tap to log manually"
                else -> "Connected · checking battery…"
            }
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(1, build(text, s?.t0))
    }

    private fun build(text: String, sessionStartMs: Long?): Notification {
        val openPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this,
            1,
            Intent(this, TrackerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Stop",
            stopPi
        ).build()
        val b = Notification.Builder(this, "t")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Trance Health")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(stopAction)
        if (sessionStartMs != null) {
            b.setWhen(sessionStartMs).setShowWhen(true).setUsesChronometer(true)
        } else {
            b.setShowWhen(false).setUsesChronometer(false)
        }
        return b.build()
    }

    companion object {
        const val BATTERY_ACTION = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        const val BATTERY_EXTRA = "android.bluetooth.device.extra.BATTERY_LEVEL"
        const val ACTION_REFRESH = "com.ayush.twshealth.ACTION_REFRESH"
        const val ACTION_STOP = "com.ayush.twshealth.ACTION_STOP"
        const val INITIAL_FOLLOWUP_MS = 10_000L
        const val FALLBACK_POLL_NO_EVENTS_MS = 120_000L
        const val FALLBACK_POLL_WITH_EVENTS_MS = 300_000L
        const val LOG_HEARTBEAT_MS = 600_000L
        private const val METADATA_UNTETHERED_LEFT_BATTERY = 10
        private const val METADATA_UNTETHERED_RIGHT_BATTERY = 11
        private const val METADATA_MAIN_BATTERY = 18
    }
}
