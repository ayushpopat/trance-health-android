package com.ayush.twshealth

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

class ChartView(c: android.content.Context) : View(c) {
    var vals: List<Double> = emptyList()
    var base = 0.0
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8B97FF.toInt(); strokeWidth = 6f; style = Paint.Style.STROKE }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8B97FF.toInt() }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8AA09B.toInt(); strokeWidth = 3f; pathEffect = DashPathEffect(floatArrayOf(14f, 14f), 0f) }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8AA09B.toInt()
        textSize = 12f * resources.displayMetrics.density
    }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), (170 * resources.displayMetrics.density).toInt())
    }

    override fun onDraw(cv: Canvas) {
        val pad = 16f * resources.displayMetrics.density
        if (vals.size < 2) {
            cv.drawText("Needs two completed sessions with ≥10% drop", pad, height / 2f, txt)
            return
        }
        val mx = max(vals.maxOrNull() ?: 1.0, base).coerceAtLeast(0.1) * 1.1
        fun x(i: Int) = pad + i * (width - pad * 2) / (vals.size - 1)
        fun y(v: Double) = (height - pad - v / mx * (height - pad * 2)).toFloat()
        val by = y(base)
        cv.drawLine(pad, by, width - pad, by, dash)
        for (i in 1 until vals.size) cv.drawLine(x(i - 1), y(vals[i - 1]), x(i), y(vals[i]), line)
        for (i in vals.indices) cv.drawCircle(x(i), y(vals[i]), 8f, dot)
        val labelY = if (by - txt.textSize > pad) by - 8f else by + txt.textSize + 4f
        cv.drawText(Stats.hrs(base), pad, labelY, txt)
    }
}

class MainActivity : Activity() {

    private val h = Handler(Looper.getMainLooper())
    private lateinit var db: Db
    private lateinit var col: LinearLayout
    private lateinit var status: TextView
    private lateinit var monitorSwitch: Switch
    private lateinit var monitorDesc: TextView
    private lateinit var pct: TextView
    private lateinit var note: TextView
    private lateinit var uptime: TextView
    private lateinit var rate: TextView
    private lateinit var left: TextView
    private lateinit var full: TextView
    private lateinit var hpct: TextView
    private lateinit var hnote: TextView
    private lateinit var tUp: TextView
    private lateinit var tN: TextView
    private lateinit var tRate: TextView
    private lateinit var tBest: TextView
    private lateinit var chart: ChartView
    private lateinit var hist: LinearLayout

    private var cache: List<Db.Sess> = emptyList()
    private var loadedAt = 0L
    private var sig = ""
    private var pendingEnableAfterPerm = false
    private var updatingSwitch = false

    private val BG = 0xFF0D1514.toInt()
    private val CARD = 0xFF14201E.toInt()
    private val TXT = 0xFFE6F0EE.toInt()
    private val MUTE = 0xFF8AA09B.toInt()
    private val ACC = 0xFF8B97FF.toInt()

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            h.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        db = Db.get(this)
        build()
        requestNeededPerms(enableMonitoringAfter = false)
    }

    override fun onResume() {
        super.onResume()
        loadedAt = 0L
        syncSwitchUi()
        if (Prefs.isMonitoringEnabled(this) && btOk()) {
            ensureDefault()
        }
        h.post(tick)
    }

    override fun onPause() {
        h.removeCallbacks(tick)
        super.onPause()
    }

    // ---------- permissions and service ----------

    private fun btOk() = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun requestNeededPerms(enableMonitoringAfter: Boolean) {
        val want = ArrayList<String>()
        if (!btOk()) want.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            want.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (want.isEmpty()) {
            ensureDefault()
            if (enableMonitoringAfter) enableMonitoring()
            else if (Prefs.isMonitoringEnabled(this)) startTracking()
        } else {
            pendingEnableAfterPerm = enableMonitoringAfter
            requestPermissions(want.toTypedArray(), 1)
        }
    }

    override fun onRequestPermissionsResult(rc: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(rc, perms, res)
        val shouldEnable = pendingEnableAfterPerm
        pendingEnableAfterPerm = false
        if (btOk()) {
            ensureDefault()
            if (shouldEnable) enableMonitoring()
            else if (Prefs.isMonitoringEnabled(this)) startTracking()
        } else {
            Prefs.setMonitoringEnabled(this, false)
            syncSwitchUi()
            Toast.makeText(this, "Bluetooth permission is needed to track your earbuds", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableMonitoring() {
        if (!btOk()) {
            requestNeededPerms(enableMonitoringAfter = true)
            return
        }
        ensureDefault()
        Prefs.setMonitoringEnabled(this, true)
        db.logEvent("MONITORING_ON", Prefs.targetName(this) ?: "No device chosen yet")
        syncSwitchUi()
        startTracking()
        loadedAt = 0L
    }

    private fun disableMonitoring() {
        Prefs.setMonitoringEnabled(this, false)
        db.open()?.let {
            db.endSession(it.id, System.currentTimeMillis())
            db.logEvent("DISCONNECTED", "${it.device} (monitoring turned off)")
        }
        db.logEvent("MONITORING_OFF", "Disabled in app")
        Prefs.setBatteryAvailability(this, Prefs.STATUS_UNKNOWN, "")
        try {
            stopService(Intent(this, TrackerService::class.java))
        } catch (e: Exception) {
        }
        syncSwitchUi()
        loadedAt = 0L
    }

    private fun startTracking() {
        if (!btOk() || !Prefs.isMonitoringEnabled(this)) return
        ensureDefault()
        try {
            startForegroundService(Intent(this, TrackerService::class.java))
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn’t start tracking: " + e.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun syncSwitchUi() {
        val enabled = Prefs.isMonitoringEnabled(this)
        updatingSwitch = true
        monitorSwitch.isChecked = enabled
        updatingSwitch = false
        monitorDesc.text = if (enabled) {
            "On · service watches Bluetooth connection events; polling stops when disconnected"
        } else {
            "Off · no background service or battery polling running"
        }
    }

    @SuppressLint("MissingPermission")
    private fun bonded() = try {
        (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bondedDevices?.toList() ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    @SuppressLint("MissingPermission")
    private fun ensureDefault() {
        if (!btOk() || Prefs.targetAddr(this) != null) return
        val d = bonded().firstOrNull { (it.name ?: "").contains("trance", true) } ?: return
        Prefs.setTarget(this, d.address, d.name ?: d.address)
    }

    @SuppressLint("MissingPermission")
    private fun chooseDevice() {
        if (!btOk()) { requestNeededPerms(enableMonitoringAfter = false); return }
        val list = bonded()
        if (list.isEmpty()) {
            Toast.makeText(this, "Pair your earbuds in Bluetooth settings first", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this).setTitle("Choose your earbuds")
            .setItems(list.map { it.name ?: it.address }.toTypedArray()) { _, i ->
                val chosen = list[i]
                val prevAddr = Prefs.targetAddr(this)
                if (prevAddr != null && prevAddr != chosen.address) {
                    db.open()?.let { db.endSession(it.id, System.currentTimeMillis()) }
                }
                val chosenName = chosen.name ?: chosen.address
                Prefs.setTarget(this, chosen.address, chosenName)
                if (Prefs.isMonitoringEnabled(this)) {
                    startTracking()
                } else {
                    Toast.makeText(this, "Selected $chosenName. Turn on Background monitoring to track.", Toast.LENGTH_LONG).show()
                }
                loadedAt = 0L
            }.show()
    }

    private fun notifyServiceRefresh() {
        if (!btOk() || !Prefs.isMonitoringEnabled(this)) return
        try {
            startForegroundService(Intent(this, TrackerService::class.java).setAction(TrackerService.ACTION_REFRESH))
        } catch (e: Exception) {
        }
    }

    // ---------- dialogs ----------

    private fun askNumber(title: String, decimal: Boolean, ok: (String) -> Unit) {
        val et = EditText(this)
        et.inputType = if (decimal) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL else InputType.TYPE_CLASS_NUMBER
        AlertDialog.Builder(this).setTitle(title).setView(et)
            .setPositiveButton("Save") { _, _ -> ok(et.text.toString()) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun manual() {
        val s = db.open()
        if (s == null) {
            Toast.makeText(this, "Start monitoring and connect earbuds to log into an active session", Toast.LENGTH_LONG).show()
            return
        }
        askNumber("Battery % now", false) {
            val v = it.toIntOrNull()
            if (v != null && v in 0..100) {
                db.addReading(s.id, System.currentTimeMillis(), v, "manual")
                db.logEvent("MANUAL_READING", "$v%")
                Prefs.setBatteryAvailability(this, Prefs.STATUS_OK, "manual")
                loadedAt = 0L
                notifyServiceRefresh()
            } else {
                Toast.makeText(this, "Enter a whole number from 0 to 100", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setRated() {
        askNumber("Playback hours when new (0 to clear)", true) {
            Prefs.setRatedHours(this, (it.toFloatOrNull() ?: 0f).coerceAtLeast(0f))
            loadedAt = 0L
        }
    }

    private fun confirm(msg: String, yes: () -> Unit) {
        AlertDialog.Builder(this).setMessage(msg)
            .setPositiveButton("Delete") { _, _ -> yes(); loadedAt = 0L }
            .setNegativeButton("Cancel", null).show()
    }

    // ---------- UI ----------

    private fun tv(t: String, sp: Float, color: Int = TXT, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = sp; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun btn(t: String, f: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false
        setOnClickListener { f() }
    }

    private fun section(t: String) {
        col.addView(tv(t, 17f, ACC, true).apply { setPadding(0, dp(24), 0, dp(6)) })
    }

    private fun row(label: String): TextView {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        r.setPadding(0, dp(6), 0, dp(6))
        val l = tv(label, 14f, MUTE)
        l.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        val v = tv("--", 16f, TXT, true)
        v.gravity = Gravity.END
        r.addView(l); r.addView(v)
        col.addView(r)
        return v
    }

    private fun build() {
        val sv = ScrollView(this)
        sv.setBackgroundColor(BG)
        col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(20), dp(40), dp(20), dp(40))
        sv.addView(col)
        setContentView(sv)

        col.addView(tv("Trance Health", 26f, TXT, true))
        status = tv("", 14f, MUTE); col.addView(status)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14); bottomMargin = dp(8) }
        }
        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val switchLabel = tv("Background monitoring", 16f, TXT, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        monitorSwitch = Switch(this).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (updatingSwitch) return@setOnCheckedChangeListener
                if (isChecked) enableMonitoring() else disableMonitoring()
            }
        }
        switchRow.addView(switchLabel)
        switchRow.addView(monitorSwitch)
        monitorDesc = tv("", 12f, MUTE).apply { setPadding(0, dp(4), 0, 0) }
        card.addView(switchRow)
        card.addView(monitorDesc)
        col.addView(card)

        pct = tv("--", 72f, TXT, true); col.addView(pct)
        note = tv("", 13f, MUTE); col.addView(note)

        section("This session")
        uptime = row("Uptime")
        rate = row("Drain per hour")
        left = row("Time left at this rate")
        full = row("Est. full-charge playback")

        section("Estimated battery performance")
        col.addView(tv("Runtime estimate vs. baseline (not direct cell capacity or chemical ageing).", 12f, MUTE).apply {
            setPadding(0, 0, 0, dp(6))
        })
        hpct = tv("--", 34f, TXT, true); col.addView(hpct)
        hnote = tv("", 13f, MUTE); col.addView(hnote)

        section("Lifetime")
        tUp = row("Total uptime")
        tN = row("Sessions")
        tRate = row("Average drain per hour")
        tBest = row("Best full-charge playback")

        section("Playback trend")
        chart = ChartView(this); col.addView(chart)

        section("Actions")
        col.addView(btn("Choose earbuds") { chooseDevice() })
        col.addView(btn("Log battery % manually") { manual() })
        col.addView(btn("Set playback hours when new") { setRated() })
        col.addView(btn("Clear all data") { confirm("Delete every session, reading, and event?") { db.clear(); notifyServiceRefresh() } })

        section("Sessions (long-press to delete)")
        hist = LinearLayout(this); hist.orientation = LinearLayout.VERTICAL
        col.addView(hist)
    }

    private fun refresh() {
        val now = System.currentTimeMillis()
        if (now - loadedAt > 3000) { cache = db.sessions(); loadedAt = now }
        val all = cache
        val act = all.lastOrNull { it.t1 == 0L }
        val name = Prefs.targetName(this)
        val addr = Prefs.targetAddr(this)
        val monitoringOn = Prefs.isMonitoringEnabled(this)
        if (monitorSwitch.isChecked != monitoringOn) syncSwitchUi()

        status.text = when {
            addr == null -> "Choose your earbuds to prepare tracking"
            !monitoringOn -> "Selected: $name · monitoring is OFF"
            act != null -> "Connected to $name · tracking automatically"
            else -> "Monitoring ON · waiting for $name to connect"
        }

        if (act != null) {
            val pts = act.pts
            val lastDet = db.lastReadingDetailed(act.id)
            uptime.text = Stats.dur(now - act.t0)
            if (lastDet == null) {
                pct.text = "--"
                note.text = if (Prefs.batteryStatus(this) == Prefs.STATUS_UNAVAILABLE) {
                    "Battery percentage unavailable from Bluetooth on this phone/earbuds. Use “Log battery % manually”."
                } else {
                    "Connected — checking Bluetooth battery level…"
                }
                rate.text = "--"; left.text = "--"; full.text = "--"
            } else {
                val r = Stats.rate(pts)
                pct.text = "${lastDet.pct}%"
                note.text = "Last reading " + Stats.dur(now - lastDet.t) + " ago · " + Prefs.sourceLabel(lastDet.src)
                rate.text = if (r != null) String.format(Locale.getDefault(), "%.1f%%", r) else "--"
                left.text = if (r != null) Stats.hrs(max(0.0, lastDet.pct / r - (now - lastDet.t) / 3600000.0)) else "--"
                full.text = if (r != null) Stats.hrs(100 / r) + (if (Stats.drop(pts) < 5) " (rough)" else "") else "--"
            }
        } else {
            pct.text = "--"
            note.text = if (monitoringOn) "" else "Turn on Background monitoring above to auto-track when earbuds connect."
            uptime.text = "0m"; rate.text = "--"; left.text = "--"; full.text = "--"
        }

        val rated = Prefs.ratedHours(this)
        val est = Stats.estimate(all, rated)
        if (est != null) {
            val color = when (est.tier) {
                "Good" -> 0xFF48C78E.toInt()
                "Fair" -> 0xFFE8A43A.toInt()
                else -> 0xFFEF6A62.toInt()
            }
            hpct.text = "${est.pct}%  ${est.tier} (est.)"
            hpct.setTextColor(color)
            val baseDesc = if (est.usesUserBaseline) "user \"when new\" rating" else "best observed session"
            hnote.text = "Recent avg ${Stats.hrs(est.recentHours)} vs ${Stats.hrs(est.baseHours)} ($baseDesc) · Samples: ${est.sampleCount} · Confidence: ${est.confidence}"
        } else {
            hpct.text = "--"; hpct.setTextColor(TXT)
            hnote.text = "Needs at least 1 completed session with ≥10% battery drop (≥5m span). Compares recent runtime against a baseline."
        }

        val total = all.sumOf { (if (it.t1 > 0) it.t1 else now) - it.t0 }
        val rs = all.mapNotNull { Stats.rate(it.pts) }
        tUp.text = Stats.dur(total)
        tN.text = all.size.toString()
        tRate.text = if (rs.isNotEmpty()) String.format(Locale.getDefault(), "%.1f%%", rs.average()) else "--"
        tBest.text = if (est != null) Stats.hrs(est.bestHours) else "--"

        val ptsSum = all.sumOf { it.pts.size }
        val lastPt = all.lastOrNull()?.pts?.lastOrNull()?.first ?: 0L
        val activeMin = if (act != null) now / 60000 else 0L
        val s = "${all.size}:$ptsSum:${all.lastOrNull()?.id}:${all.lastOrNull()?.t1}:$lastPt:$activeMin:$rated"
        if (s != sig) { sig = s; drawStatic(all, est) }
    }

    private fun drawStatic(all: List<Db.Sess>, est: Stats.PerformanceEstimate?) {
        val fulls = all.filter { Stats.isQualifyingSession(it) }.mapNotNull { x -> Stats.rate(x.pts)?.let { 100.0 / it } }
        chart.vals = fulls
        chart.base = est?.baseHours ?: 0.0
        chart.invalidate()

        hist.removeAllViews()
        val f = SimpleDateFormat("d MMM HH:mm", Locale.getDefault())
        if (all.isEmpty()) hist.addView(tv("Nothing yet. Enable monitoring and connect your earbuds.", 14f, MUTE))
        for (x in all.reversed().take(20)) {
            val r = Stats.rate(x.pts)
            val end = if (x.t1 > 0) x.t1 else System.currentTimeMillis()
            var t = f.format(Date(x.t0)) + "  ·  " + Stats.dur(end - x.t0)
            if (x.pts.isNotEmpty()) t += "  ·  " + x.pts.first().second + "% to " + x.pts.last().second + "%"
            if (r != null) t += "  ·  " + String.format(Locale.getDefault(), "%.1f%%/h", r) + "  ·  full ≈ " + Stats.hrs(100 / r)
            if (x.t1 == 0L) t += "  (running)"
            hist.addView(tv(t, 14f).apply {
                setPadding(0, dp(8), 0, dp(8))
                setOnLongClickListener { confirm("Delete this session?") { db.delete(x.id); notifyServiceRefresh() }; true }
            })
        }
    }
}
