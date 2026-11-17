package edu.msu.quello.mm

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Provisioning identity + persisted scheduler state (survives restarts/reboots). */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("quello_mm", Context.MODE_PRIVATE)

    // ---- provisioning (set once by tools/provision-phone.sh via MainActivity extras)
    var deviceId: String
        get() = p.getString("device_id", "") ?: ""
        set(v) = p.edit().putString("device_id", v).apply()
    var token: String
        get() = p.getString("token", "") ?: ""
        set(v) = p.edit().putString("token", v).apply()
    var serverIp: String
        get() = p.getString("server_ip", "") ?: ""
        set(v) = p.edit().putString("server_ip", v).apply()
    var ingestPort: Int
        get() = p.getInt("ingest_port", 8443)
        set(v) = p.edit().putInt("ingest_port", v).apply()
    /** Comma-separated base64 SPKI SHA-256 pins (two allowed for key rotation). */
    var pins: String
        get() = p.getString("pins", "") ?: ""
        set(v) = p.edit().putString("pins", v).apply()

    val provisioned get() = deviceId.isNotEmpty() && token.isNotEmpty() && serverIp.isNotEmpty() && pins.isNotEmpty()

    // ---- scheduler bookkeeping (wall-clock epoch ms)
    fun lastRun(key: String) = p.getLong("last_$key", 0L)
    fun setLastRun(key: String, ms: Long) = p.edit().putLong("last_$key", ms).apply()

    var lastConfigEtag: String?
        get() = p.getString("config_etag", null)
        set(v) = p.edit().putString("config_etag", v).apply()

    // ---- last known fix, for displacement-based motion detection
    fun lastFix(): Triple<Double, Double, Long>? {
        val t = p.getLong("fix_t", 0L)
        if (t == 0L) return null
        return Triple(Double.fromBits(p.getLong("fix_lat", 0)), Double.fromBits(p.getLong("fix_lng", 0)), t)
    }
    fun setLastFix(lat: Double, lng: Double, t: Long) =
        p.edit().putLong("fix_lat", lat.toRawBits()).putLong("fix_lng", lng.toRawBits()).putLong("fix_t", t).apply()

    // ---- activity recognition (written by ActivityReceiver)
    var inVehicleSince: Long
        get() = p.getLong("veh_enter", 0L)
        set(v) = p.edit().putLong("veh_enter", v).apply()
    var vehicleExitAt: Long
        get() = p.getLong("veh_exit", 0L)
        set(v) = p.edit().putLong("veh_exit", v).apply()

    // ---- monthly data budget accounting (bytes moved by tests)
    fun dataUsedThisMonth(now: Long = System.currentTimeMillis()): Long {
        return if (p.getString("data_month", "") == month(now)) p.getLong("data_bytes", 0L) else 0L
    }
    fun addDataUsed(bytes: Long, now: Long = System.currentTimeMillis()) {
        val m = month(now)
        val cur = if (p.getString("data_month", "") == m) p.getLong("data_bytes", 0L) else 0L
        p.edit().putString("data_month", m).putLong("data_bytes", cur + bytes).apply()
    }

    var lastError: String?
        get() = p.getString("last_error", null)
        set(v) = p.edit().putString("last_error", v).apply()

    private fun month(ms: Long) = SimpleDateFormat("yyyy-MM", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))
}
