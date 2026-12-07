package com.ayush.twshealth

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Context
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
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

class ChartView(c: Context) : View(c) {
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
            cv.drawText("Needs two sessions that dropped at least 10%", pad, height / 2f, txt)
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

    private val BG = 0xFF0D1514.toInt()
    private val TXT = 0xFFE6F0EE.toInt()
    private val MUTE = 0xFF8AA09B.toInt()
    private val ACC = 0xFF8B97FF.toInt()

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            h.postDelayed(this, 1000)
        }
    }

    private fun prefs() = getSharedPreferences("p", 0)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        db = Db.get(this)
        build()
        needPerms()
    }

    override fun onResume() {
        super.onResume()
        loadedAt = 0L
        h.post(tick)
    }

    override fun onPause() {
        h.removeCallbacks(tick)
        super.onPause()
    }

    // ---------- permissions and service ----------

    private fun btOk() = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun needPerms() {
        val want = ArrayList<String>()
        if (!btOk()) want.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            want.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (want.isEmpty()) startTracking() else requestPermissions(want.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(rc: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(rc, perms, res)
        if (btOk()) startTracking() else Toast.makeText(this, "Bluetooth permission is needed to track your earbuds", Toast.LENGTH_LONG).show()
    }

    private fun startTracking() {
        if (!btOk()) return
        ensureDefault()
        try {
            startForegroundService(Intent(this, TrackerService::class.java))
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn’t start tracking: " + e.message, Toast.LENGTH_LONG).show()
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
        if (prefs().getString("addr", null) != null) return
        val d = bonded().firstOrNull { (it.name ?: "").contains("trance", true) } ?: return
        prefs().edit().putString("addr", d.address).putString("name", d.name).apply()
    }

    @SuppressLint("MissingPermission")
    private fun chooseDevice() {
        if (!btOk()) { needPerms(); return }
        val list = bonded()
        if (list.isEmpty()) {
            Toast.makeText(this, "Pair your earbuds in Bluetooth settings first", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this).setTitle("Choose your earbuds")
            .setItems(list.map { it.name ?: it.address }.toTypedArray()) { _, i ->
                val chosen = list[i]
                val prevAddr = prefs().getString("addr", null)
                if (prevAddr != null && prevAddr != chosen.address) {
                    db.open()?.let { db.endSession(it.id, System.currentTimeMillis()) }
                }
                prefs().edit().putString("addr", chosen.address).putString("name", chosen.name ?: chosen.address).apply()
                startTracking()
                loadedAt = 0L
            }.show()
    }

    private fun notifyServiceRefresh() {
        if (!btOk()) return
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
            Toast.makeText(this, "Tracking starts when your earbuds connect", Toast.LENGTH_LONG).show()
            return
        }
        askNumber("Battery % now", false) {
            val v = it.toIntOrNull()
            if (v != null && v in 0..100) {
                db.addReading(s.id, System.currentTimeMillis(), v)
                loadedAt = 0L
                notifyServiceRefresh()
            }
        }
    }

    private fun setRated() {
        askNumber("Playback hours when new", true) {
            prefs().edit().putFloat("rated", it.toFloatOrNull() ?: 0f).apply()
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
        pct = tv("--", 72f, TXT, true); col.addView(pct)
        note = tv("", 13f, MUTE); col.addView(note)

        section("This session")
        uptime = row("Uptime")
        rate = row("Drain per hour")
        left = row("Time left at this rate")
        full = row("Est. full-charge playback")

        section("Battery health")
        hpct = tv("--", 40f, TXT, true); col.addView(hpct)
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
        col.addView(btn("Clear all data") { confirm("Delete every session and reading?") { db.clear(); notifyServiceRefresh() } })

        section("Sessions (long-press to delete)")
        hist = LinearLayout(this); hist.orientation = LinearLayout.VERTICAL
        col.addView(hist)
    }

    private fun refresh() {
        val now = System.currentTimeMillis()
        if (now - loadedAt > 3000) { cache = db.sessions(); loadedAt = now }
        val all = cache
        val act = all.lastOrNull { it.t1 == 0L }
        val name = prefs().getString("name", null)

        status.text = when {
            prefs().getString("addr", null) == null -> "Choose your earbuds to start tracking"
            act != null -> "Connected to $name. Tracking automatically"
            else -> "Waiting for $name to connect"
        }

        if (act != null) {
            val pts = act.pts
            val cur = pts.lastOrNull()?.second
            uptime.text = Stats.dur(now - act.t0)
            if (cur == null) {
                pct.text = "--"
                note.text = "Connected, but no battery reading yet. If this stays empty, your phone isn’t receiving the battery level from these earbuds. Use “Log battery % manually”."
                rate.text = "--"; left.text = "--"; full.text = "--"
            } else {
                val r = Stats.rate(pts)
                pct.text = "$cur%"
                note.text = "Last reading " + Stats.dur(now - pts.last().first) + " ago"
                rate.text = if (r != null) String.format(Locale.getDefault(), "%.1f%%", r) else "--"
                left.text = if (r != null) Stats.hrs(max(0.0, cur / r - (now - pts.last().first) / 3600000.0)) else "--"
                full.text = if (r != null) Stats.hrs(100 / r) + (if (Stats.drop(pts) < 5) " (rough)" else "") else "--"
            }
        } else {
            pct.text = "--"; note.text = ""
            uptime.text = "0m"; rate.text = "--"; left.text = "--"; full.text = "--"
        }

        val rated = prefs().getFloat("rated", 0f).toDouble()
        val hl = Stats.health(all, rated)
        if (hl != null) {
            val g = when { hl.pct >= 85 -> "Good" to 0xFF48C78E.toInt(); hl.pct >= 70 -> "Fair" to 0xFFE8A43A.toInt(); else -> "Weak" to 0xFFEF6A62.toInt() }
            hpct.text = "${hl.pct}%  ${g.first}"
            hpct.setTextColor(g.second)
            hnote.text = "Recent full-charge playback " + Stats.hrs(hl.recent) + " vs " + Stats.hrs(hl.base) + (if (rated > 0) " when new." else " at your best.")
        } else {
            hpct.text = "--"; hpct.setTextColor(TXT)
            hnote.text = "Use the earbuds until the battery has dropped at least 10% in one session. Health compares your current full-charge playback with your best."
        }

        val total = all.sumOf { (if (it.t1 > 0) it.t1 else now) - it.t0 }
        val rs = all.mapNotNull { Stats.rate(it.pts) }
        tUp.text = Stats.dur(total)
        tN.text = all.size.toString()
        tRate.text = if (rs.isNotEmpty()) String.format(Locale.getDefault(), "%.1f%%", rs.average()) else "--"
        tBest.text = if (hl != null) Stats.hrs(hl.best) else "--"

        val ptsSum = all.sumOf { it.pts.size }
        val lastPt = all.lastOrNull()?.pts?.lastOrNull()?.first ?: 0L
        val activeMin = if (act != null) now / 60000 else 0L
        val s = "${all.size}:$ptsSum:${all.lastOrNull()?.id}:${all.lastOrNull()?.t1}:$lastPt:$activeMin:$rated"
        if (s != sig) { sig = s; drawStatic(all, hl) }
    }

    private fun drawStatic(all: List<Db.Sess>, hl: Stats.Health?) {
        val fulls = all.filter { it.t1 > 0 && Stats.drop(it.pts) >= 10 }.mapNotNull { x -> Stats.rate(x.pts)?.let { 100.0 / it } }
        chart.vals = fulls
        chart.base = hl?.base ?: 0.0
        chart.invalidate()

        hist.removeAllViews()
        val f = SimpleDateFormat("d MMM HH:mm", Locale.getDefault())
        if (all.isEmpty()) hist.addView(tv("Nothing yet. Connect your earbuds and it starts on its own.", 14f, MUTE))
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
