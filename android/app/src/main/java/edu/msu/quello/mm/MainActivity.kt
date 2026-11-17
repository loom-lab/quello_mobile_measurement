package edu.msu.quello.mm

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/**
 * Minimal status / setup screen. Provisioning is normally done from a laptop by
 * tools/provision-phone.sh, which launches this activity with extras:
 *   device_id, token, server_ip, ingest_port, pin
 */
class MainActivity : Activity() {
    private lateinit var g: Graph
    private lateinit var status: TextView
    private val ui = Handler(Looper.getMainLooper())
    private val refresher = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 5_000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        g = Graph.get(this)
        provisionFrom(intent)

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 60, 40, 40) }
        status = TextView(this).apply { textSize = 13f; setTextIsSelectable(true) }
        fun button(label: String, onClick: () -> Unit) = col.addView(Button(this).apply {
            text = label; setOnClickListener { onClick() }
        })
        button("1. Grant permissions") { requestForegroundPerms() }
        button("2. Allow background location (\"Allow all the time\")") { requestBackgroundLocation() }
        button("3. Disable battery optimization") { requestBatteryExemption() }
        button("4. Allow exact alarms") { startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName"))) }
        button("Start / restart service") { MeasurementService.start(this, trigger = "ui") }
        button("Run light test now") { MeasurementService.start(this, MeasurementService.ACTION_RUN_LIGHT) }
        button("Run heavy test now") { MeasurementService.start(this, MeasurementService.ACTION_RUN_HEAVY) }
        button("Upload now") { Uploader.enqueue(this) }
        col.addView(status)
        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        provisionFrom(intent)
    }

    override fun onResume() { super.onResume(); ui.post(refresher) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(refresher) }

    private fun provisionFrom(i: Intent?) {
        val e = i?.extras ?: return
        if (!e.containsKey("device_id")) return
        g.prefs.deviceId = e.getString("device_id", "")
        g.prefs.token = e.getString("token", "")
        g.prefs.serverIp = e.getString("server_ip", "")
        g.prefs.ingestPort = e.getString("ingest_port", "8443").toIntOrNull() ?: 8443
        g.prefs.pins = e.getString("pin", "")
        g.events.record("provisioned", JSONObject().put("server_ip", g.prefs.serverIp).put("ingest_port", g.prefs.ingestPort))
        if (missingPerms().isEmpty()) MeasurementService.start(this, trigger = "provisioned")
    }

    private val fgPerms = arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.READ_PHONE_STATE, Manifest.permission.ACTIVITY_RECOGNITION,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private fun missingPerms() = (fgPerms + Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    private fun requestForegroundPerms() = requestPermissions(fgPerms, 1)
    private fun requestBackgroundLocation() = requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2)

    @SuppressLint("BatteryLife") // dedicated measurement device: exemption is the point
    private fun requestBatteryExemption() =
        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))

    private fun refresh() {
        val pm = getSystemService(PowerManager::class.java)
        val am = getSystemService(AlarmManager::class.java)
        val cfg = g.config.get()
        val p = g.scheduler.lastPlan
        status.text = buildString {
            appendLine("Device: ${g.prefs.deviceId.ifEmpty { "(not provisioned)" }}")
            appendLine("Server: ${g.prefs.serverIp}:${g.prefs.ingestPort}  pin set: ${g.prefs.pins.isNotEmpty()}")
            appendLine("Config: ${cfg.version}   home: ${cfg.home.lat},${cfg.home.lng} r=${cfg.home.radiusM}m")
            appendLine("qmsak binary: ${if (g.runner.available()) "OK" else "MISSING — run tools/build-probe.sh"}")
            appendLine()
            appendLine("Missing permissions: ${missingPerms().map { it.substringAfterLast('.') }.ifEmpty { listOf("none") }}")
            appendLine("Battery optimization exempt: ${pm.isIgnoringBatteryOptimizations(packageName)}")
            appendLine("Exact alarms allowed: ${am.canScheduleExactAlarms()}")
            appendLine()
            appendLine("State: ${p?.mobility ?: "?"} / ${p?.power ?: "?"} ${p?.reasons ?: ""}")
            appendLine("Intervals (min): light=${p?.lightMin} heavy=${p?.heavyMin} ran=${p?.ranIdleMin}")
            appendLine("Last: ${g.scheduler.lastSummary}")
            appendLine("Storage: ${g.scheduler.statusJson().toString(1)}")
        }
    }
}
