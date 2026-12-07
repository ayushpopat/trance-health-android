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

    private val poll = object : Runnable {
        override fun run() {
            dev?.let { readNow(it) }
            note()
            h.postDelayed(this, 60000)
        }
    }

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val a = target() ?: return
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
                    if (d?.address == a) record(i.getIntExtra(BATTERY_EXTRA, -1))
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
        val n = build("Waiting for earbuds")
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
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (!btOk()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (i?.action == ACTION_REFRESH) {
            note()
            dev?.let { readNow(it) }
        } else {
            sync(fromStartup = true)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        try { unregisterReceiver(rx) } catch (e: Exception) {}
        super.onDestroy()
    }

    private fun target(): String? = getSharedPreferences("p", 0).getString("addr", null)

    private fun adapter(): BluetoothAdapter? = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter

    @Suppress("DEPRECATION")
    private fun devOf(i: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    /** Finds out whether the chosen earbuds are already connected (e.g. after a restart or disconnect event). */
    @SuppressLint("MissingPermission")
    private fun sync(fromStartup: Boolean) {
        val a = target()
        if (a == null || !btOk()) {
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
        val ad = adapter() ?: return
        if (isConnected) {
            try {
                connected(ad.getRemoteDevice(a))
            } catch (e: Exception) {
                note()
            }
        } else {
            h.removeCallbacks(poll)
            dev = null
            val s = db.open()
            if (s != null) {
                val endTime = if (fromStartup) (s.pts.lastOrNull()?.first ?: s.t0) else System.currentTimeMillis()
                db.endSession(s.id, endTime)
            }
            note()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connected(d: BluetoothDevice?) {
        if (d == null) return
        dev = d
        if (db.open() == null) {
            val name = try { d.name ?: "Earbuds" } catch (e: Exception) { "Earbuds" }
            db.startSession(name, System.currentTimeMillis())
        }
        readNow(d)
        h.removeCallbacks(poll)
        h.postDelayed(poll, 8000)
        note()
    }

    private fun disconnected() {
        h.removeCallbacks(poll)
        dev = null
        val s = db.open()
        if (s != null) db.endSession(s.id, System.currentTimeMillis())
        note()
    }

    private fun readNow(d: BluetoothDevice) {
        var pct = -1
        try {
            val m = BluetoothDevice::class.java.getMethod("getBatteryLevel")
            pct = (m.invoke(d) as? Int) ?: -1
        } catch (e: Throwable) {
        }
        if (pct !in 0..100) {
            pct = readMetadataBattery(d)
        }
        if (pct in 0..100) record(pct)
    }

    private fun readMetadataBattery(d: BluetoothDevice): Int {
        if (Build.VERSION.SDK_INT < 29) return -1
        return try {
            val getMetadata = BluetoothDevice::class.java.getMethod("getMetadata", Int::class.javaPrimitiveType)
            fun keyPct(key: Int): Int? {
                val bytes = getMetadata.invoke(d, key) as? ByteArray ?: return null
                val v = String(bytes).trim().toIntOrNull() ?: return null
                return if (v in 0..100) v else null
            }
            keyPct(METADATA_MAIN_BATTERY)?.let { return it }
            val left = keyPct(METADATA_UNTETHERED_LEFT_BATTERY)
            val right = keyPct(METADATA_UNTETHERED_RIGHT_BATTERY)
            when {
                left != null && right != null -> min(left, right)
                left != null -> left
                right != null -> right
                else -> -1
            }
        } catch (e: Throwable) {
            -1
        }
    }

    private fun record(p: Int) {
        if (p < 0 || p > 100) return
        val s = db.open() ?: return
        val last = s.pts.lastOrNull()
        val now = System.currentTimeMillis()
        if (last == null || last.second != p || now - last.first >= 600000) db.addReading(s.id, now, p)
        note()
    }

    private fun note() {
        val s = db.open()
        val now = System.currentTimeMillis()
        val text = if (s == null) {
            "Waiting for earbuds"
        } else {
            val last = s.pts.lastOrNull()
            val cur = last?.second
            val r = Stats.rate(s.pts)
            var t = (if (cur != null) "$cur%" else "No reading yet") + "  ·  up " + Stats.dur(now - s.t0)
            if (last != null && r != null) {
                val leftHrs = max(0.0, last.second / r - (now - last.first) / 3600000.0)
                t += "  ·  ~" + Stats.hrs(leftHrs) + " left"
            }
            t
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(1, build(text))
    }

    private fun build(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "t")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Trance Health")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        const val BATTERY_ACTION = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        const val BATTERY_EXTRA = "android.bluetooth.device.extra.BATTERY_LEVEL"
        const val ACTION_REFRESH = "com.ayush.twshealth.ACTION_REFRESH"
        private const val METADATA_UNTETHERED_LEFT_BATTERY = 10
        private const val METADATA_UNTETHERED_RIGHT_BATTERY = 11
        private const val METADATA_MAIN_BATTERY = 18
    }
}
