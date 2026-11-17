package edu.msu.quello.mm

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

// ------------------------------------------------------------------ battery / power

data class PowerSnapshot(
    val pct: Int, val pluggedIn: Boolean, val plugged: String, val status: String,
    val tempC: Double?, val voltageMv: Int, val currentUa: Int?, val chargeCounterUah: Int?,
    val thermalStatus: Int, val powerSave: Boolean, val deviceIdle: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("pct", pct).put("charging", pluggedIn).put("plugged", plugged).put("status", status)
        .put("temp_c", tempC ?: JSONObject.NULL).put("voltage_mv", voltageMv)
        .put("current_ua", currentUa ?: JSONObject.NULL)
        .put("charge_counter_uah", chargeCounterUah ?: JSONObject.NULL)
        .put("thermal_status", thermalStatus).put("power_save", powerSave).put("doze", deviceIdle)
}

object Power {
    fun read(ctx: Context): PowerSnapshot {
        val i: Intent? = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pluggedRaw = i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val statusRaw = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val temp = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val pm = ctx.getSystemService(PowerManager::class.java)
        fun prop(id: Int) = bm.getIntProperty(id).takeIf { it != Int.MIN_VALUE && it != 0 }
        return PowerSnapshot(
            pct = if (level >= 0 && scale > 0) level * 100 / scale else -1,
            // "Plugged in" (car power present) is what matters for policy; status can
            // read NOT_CHARGING when full or when the OS limits charge to protect the battery.
            pluggedIn = pluggedRaw != 0,
            plugged = when (pluggedRaw) {
                BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                BatteryManager.BATTERY_PLUGGED_DOCK -> "dock"
                0 -> "none"; else -> "other_$pluggedRaw"
            },
            status = when (statusRaw) {
                BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
                BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
                BatteryManager.BATTERY_STATUS_FULL -> "full"
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
                else -> "unknown"
            },
            tempC = if (temp == Int.MIN_VALUE) null else temp / 10.0,
            voltageMv = i?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1,
            currentUa = prop(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            chargeCounterUah = prop(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
            thermalStatus = pm.currentThermalStatus,
            powerSave = pm.isPowerSaveMode,
            deviceIdle = pm.isDeviceIdleMode,
        )
    }
}

// ------------------------------------------------------------------ traffic counters

data class Traffic(val uidRx: Long, val uidTx: Long, val mobileRx: Long, val mobileTx: Long, val totalRx: Long, val totalTx: Long) {
    companion object {
        fun read(): Traffic {
            val uid = Process.myUid()
            return Traffic(
                TrafficStats.getUidRxBytes(uid), TrafficStats.getUidTxBytes(uid),
                TrafficStats.getMobileRxBytes(), TrafficStats.getMobileTxBytes(),
                TrafficStats.getTotalRxBytes(), TrafficStats.getTotalTxBytes(),
            )
        }
    }
    /** Deltas. other_* = traffic by everything else on the phone during the test (contamination check). */
    fun delta(end: Traffic): JSONObject {
        val uRx = end.uidRx - uidRx; val uTx = end.uidTx - uidTx
        val tRx = end.totalRx - totalRx; val tTx = end.totalTx - totalTx
        return JSONObject()
            .put("app_rx_bytes", uRx).put("app_tx_bytes", uTx)
            .put("mobile_rx_bytes", end.mobileRx - mobileRx).put("mobile_tx_bytes", end.mobileTx - mobileTx)
            .put("other_rx_bytes", tRx - uRx).put("other_tx_bytes", tTx - uTx)
    }
    fun appBytesTo(end: Traffic) = (end.uidRx - uidRx) + (end.uidTx - uidTx)
}

// ------------------------------------------------------------------ network path

data class NetPath(
    val transport: String,          // cellular | wifi | satellite | ethernet | vpn | none
    val satellite: Boolean,
    val ssid: String?, val bssid: String?, val wifiRssi: Int?, val wifiFreqMhz: Int?,
    val json: JSONObject,
)

object NetInfo {
    private const val TRANSPORT_SATELLITE = 10 // NetworkCapabilities.TRANSPORT_SATELLITE (API 35)

    @SuppressLint("MissingPermission")
    fun current(ctx: Context): NetPath {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork
        val caps = net?.let { cm.getNetworkCapabilities(it) }
        val j = JSONObject()
        if (caps == null) {
            return NetPath("none", false, null, null, null, null, j.put("transport", "none"))
        }
        val transports = JSONArray()
        for (t in 0..TRANSPORT_SATELLITE) if (caps.hasTransport(t)) transports.put(t)
        val satellite = Build.VERSION.SDK_INT >= 35 && caps.hasTransport(TRANSPORT_SATELLITE)
        val transport = when {
            satellite -> "satellite"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        var ssid: String? = null; var bssid: String? = null; var rssi: Int? = null; var freq: Int? = null
        if (transport == "wifi") {
            // getNetworkCapabilities() redacts SSID; WifiManager still reports it with location permission.
            @Suppress("DEPRECATION")
            val wi = ctx.applicationContext.getSystemService(WifiManager::class.java).connectionInfo
            ssid = wi?.ssid?.trim('"')?.takeIf { it != "<unknown ssid>" }
            bssid = wi?.bssid; rssi = wi?.rssi; freq = wi?.frequency
        }
        j.put("transport", transport).put("transports_raw", transports)
            .put("satellite_transport", satellite)
            .put("validated", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            .put("not_metered", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            .put("not_roaming", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING))
            .put("capabilities_raw", JSONArray(caps.capabilities.toList()))
            .put("link_down_kbps", caps.linkDownstreamBandwidthKbps)
            .put("link_up_kbps", caps.linkUpstreamBandwidthKbps)
            .put("signal_strength", caps.signalStrength)
        if (transport == "wifi") {
            j.put("wifi", JSONObject().put("ssid", ssid ?: JSONObject.NULL).put("bssid", bssid ?: JSONObject.NULL)
                .put("rssi", rssi ?: JSONObject.NULL).put("freq_mhz", freq ?: JSONObject.NULL))
        }
        cm.getLinkProperties(net)?.let { lp ->
            j.put("iface", lp.interfaceName ?: JSONObject.NULL)
            j.put("mtu", lp.mtu)
        }
        return NetPath(transport, satellite, ssid, bssid, rssi, freq, j)
    }

    /**
     * Which configured path (if any) the current default network satisfies.
     * "cellular" accepts terrestrial cellular and satellite-to-phone (NTN) links.
     * "wifi" optionally requires an SSID (e.g. a future LEO CPE).
     */
    fun matchPath(paths: List<PathSpec>, cur: NetPath): PathSpec? = paths.firstOrNull { p ->
        when (p.transport) {
            "cellular" -> cur.transport == "cellular" || cur.transport == "satellite"
            "wifi" -> cur.transport == "wifi" && (p.ssid == null || p.ssid == cur.ssid)
            "any" -> cur.transport != "none"
            else -> p.transport == cur.transport
        }
    }
}

// ------------------------------------------------------------------ location

class Locator(ctx: Context) {
    private val client = LocationServices.getFusedLocationProviderClient(ctx)

    /**
     * One-shot fix. highAccuracy = GNSS (test start/end); otherwise balanced
     * (Wi-Fi/cell, far cheaper) for routine ticks. Returns null on timeout or
     * missing permission. maxAgeMs lets a recent fix be reused for free.
     */
    @SuppressLint("MissingPermission")
    suspend fun fix(highAccuracy: Boolean, maxAgeMs: Long, timeoutMs: Long): Location? = try {
        val req = CurrentLocationRequest.Builder()
            .setPriority(if (highAccuracy) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY)
            .setMaxUpdateAgeMillis(maxAgeMs)
            .setDurationMillis(timeoutMs)
            .build()
        val cts = CancellationTokenSource()
        val loc = withTimeoutOrNull(timeoutMs + 2_000) { client.getCurrentLocation(req, cts.token).await() }
        if (loc != null) loc else {
            cts.cancel()
            client.lastLocation.await()
        }
    } catch (e: SecurityException) {
        null
    } catch (e: Exception) {
        null
    }

    companion object {
        fun toJson(l: Location?): Any {
            if (l == null) return JSONObject.NULL
            val ageMs = (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000
            return JSONObject()
                .put("lat", l.latitude).put("lng", l.longitude)
                .put("acc_m", if (l.hasAccuracy()) l.accuracy.toDouble() else JSONObject.NULL)
                .put("alt_m", if (l.hasAltitude()) l.altitude else JSONObject.NULL)
                .put("vacc_m", if (l.hasVerticalAccuracy()) l.verticalAccuracyMeters.toDouble() else JSONObject.NULL)
                .put("speed_mps", if (l.hasSpeed()) l.speed.toDouble() else JSONObject.NULL)
                .put("speed_acc_mps", if (l.hasSpeedAccuracy()) l.speedAccuracyMetersPerSecond.toDouble() else JSONObject.NULL)
                .put("bearing_deg", if (l.hasBearing()) l.bearing.toDouble() else JSONObject.NULL)
                .put("fix_time_ms", l.time)
                .put("fix_age_ms", ageMs)
                .put("provider", l.provider ?: JSONObject.NULL)
                .put("mock", l.isMock)
        }

        fun distanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
            val out = FloatArray(1)
            Location.distanceBetween(lat1, lng1, lat2, lng2, out)
            return out[0].toDouble()
        }
    }
}
