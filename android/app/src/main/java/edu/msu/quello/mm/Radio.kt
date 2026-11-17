package edu.msu.quello.mm

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrength
import android.telephony.CellSignalStrengthGsm
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.CellSignalStrengthWcdma
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * RAN-layer metrics from public Android telephony APIs (no root/privileged perms):
 * serving + neighbor cells (LTE/NR/WCDMA/GSM identity and signal), the 5G NSA
 * "display" override, service state (bandwidths, NTN/satellite flag), carrier.
 */
class Radio(private val ctx: Context) {
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var displayInfo: TelephonyDisplayInfo? = null
    @Volatile private var serviceState: ServiceState? = null
    private var callback: TelephonyCallback? = null
    private var subId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
    private var tm: TelephonyManager = ctx.getSystemService(TelephonyManager::class.java)

    private inner class Cb : TelephonyCallback(), TelephonyCallback.DisplayInfoListener,
        TelephonyCallback.ServiceStateListener {
        override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) { displayInfo = info }
        override fun onServiceStateChanged(ss: ServiceState) { serviceState = ss }
    }

    /** Bind to the current default-data SIM (re-run if the data SIM changes). */
    @SuppressLint("MissingPermission")
    @Synchronized fun start() {
        val dataSub = SubscriptionManager.getDefaultDataSubscriptionId()
        if (callback != null && dataSub == subId) return
        stop()
        subId = dataSub
        val base = ctx.getSystemService(TelephonyManager::class.java)
        tm = if (dataSub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) base.createForSubscriptionId(dataSub) else base
        try {
            val cb = Cb()
            tm.registerTelephonyCallback(executor, cb)
            callback = cb
        } catch (e: SecurityException) {
            Log.w(TAG, "telephony callback not permitted", e)
        }
    }

    @Synchronized fun stop() {
        callback?.let { runCatching { tm.unregisterTelephonyCallback(it) } }
        callback = null
    }

    /** True / false when the platform can tell us, null when it can't (pre-Android 15). */
    fun isNtn(): Boolean? {
        val ss = serviceState ?: runCatching { readServiceState() }.getOrNull() ?: return null
        return ntnOf(ss)
    }

    @SuppressLint("MissingPermission")
    private fun readServiceState(): ServiceState? = tm.serviceState

    private fun ntnOf(ss: ServiceState): Boolean? = try {
        // ServiceState.isUsingNonTerrestrialNetwork() — Android 15+. Reflection keeps
        // this compiling against SDKs where the method is flag-gated.
        ss.javaClass.getMethod("isUsingNonTerrestrialNetwork").invoke(ss) as? Boolean
    } catch (e: Exception) { null }

    @SuppressLint("MissingPermission")
    private suspend fun freshCells(): List<CellInfo>? = withTimeoutOrNull(4_000) {
        suspendCancellableCoroutine { cont ->
            try {
                tm.requestCellInfoUpdate(executor, object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(cells: MutableList<CellInfo>) { if (cont.isActive) cont.resume(cells) }
                    override fun onError(errorCode: Int, detail: Throwable?) { if (cont.isActive) cont.resume(null) }
                })
            } catch (e: SecurityException) { if (cont.isActive) cont.resume(null) }
        }
    }

    /**
     * Full RAN snapshot. fresh=true asks the modem for a new scan (test start/end,
     * idle samples); fresh=false uses the cached cell list (1 Hz during tests).
     */
    @SuppressLint("MissingPermission")
    suspend fun sample(fresh: Boolean): JSONObject {
        start()
        val o = JSONObject().put("ts_ms", System.currentTimeMillis()).put("fresh", fresh)
        val cells: List<CellInfo>? = try {
            (if (fresh) freshCells() else null) ?: tm.allCellInfo
        } catch (e: SecurityException) { null }

        if (fresh) o.put("carrier", carrierJson())
        o.put("data_network_type", safe { netTypeName(tm.dataNetworkType) })
        displayInfo?.let {
            o.put("display", JSONObject()
                .put("network_type", netTypeName(it.networkType))
                .put("override", overrideName(it.overrideNetworkType)))
        }
        val ss = serviceState ?: safe { tm.serviceState }
        o.put("ntn", ss?.let { ntnOf(it) } ?: JSONObject.NULL)
        if (ss != null && fresh) o.put("service", serviceJson(ss))
        else if (ss != null) o.put("cell_bandwidths_khz", JSONArray(ss.cellBandwidths.toList()))

        safe { tm.signalStrength }?.let { sig ->
            o.put("signal", JSONObject().put("level", sig.level)
                .put("strengths", JSONArray().apply { sig.cellSignalStrengths.forEach { put(signalJson(it)) } }))
        }
        val arr = JSONArray()
        cells?.forEach { c -> if (fresh || c.isRegistered) arr.put(cellJson(c)) } // neighbors only on fresh samples
        o.put("cells", arr)
        return o
    }

    @SuppressLint("MissingPermission")
    private fun carrierJson(): JSONObject = JSONObject()
        .put("sub_id", subId)
        .put("sim_operator", tm.simOperator ?: "")                   // MCC+MNC of SIM
        .put("sim_operator_name", tm.simOperatorName ?: "")
        .put("sim_carrier_id", tm.simCarrierId)
        .put("sim_carrier_name", tm.simCarrierIdName?.toString() ?: "")
        .put("network_operator", tm.networkOperator ?: "")           // MCC+MNC registered to
        .put("network_operator_name", tm.networkOperatorName ?: "")
        .put("network_country", tm.networkCountryIso ?: "")
        .put("roaming", tm.isNetworkRoaming)

    private fun serviceJson(ss: ServiceState): JSONObject {
        val o = JSONObject()
            .put("state", ss.state)                     // 0 in service, 1 out, 2 emergency only, 3 power off
            .put("roaming", ss.roaming)
            .put("operator", ss.operatorAlphaLong ?: JSONObject.NULL)
            .put("operator_numeric", ss.operatorNumeric ?: JSONObject.NULL)
            .put("channel_number", ss.channelNumber)
            .put("duplex_mode", ss.duplexMode)
            .put("cell_bandwidths_khz", JSONArray(ss.cellBandwidths.toList()))
            .put("manual_selection", ss.isManualSelection)
            .put("ntn", ntnOf(ss) ?: JSONObject.NULL)
        val regs = JSONArray()
        ss.networkRegistrationInfoList.forEach { r ->
            regs.put(JSONObject()
                .put("domain", r.domain)                  // 1 CS, 2 PS
                .put("transport", r.transportType)        // 1 WWAN, 2 WLAN
                .put("rat", netTypeName(r.accessNetworkTechnology))
                .put("registered", r.isRegistered)
                .put("roaming", r.isRoaming)
                .put("services", JSONArray(r.availableServices)))
        }
        o.put("registrations", regs)
        return o
    }

    companion object {
        private const val TAG = "Radio"
        private const val UNAVAIL = CellInfo.UNAVAILABLE
        private const val UNAVAIL_L = CellInfo.UNAVAILABLE_LONG

        private inline fun <T> safe(f: () -> T): T? = try { f() } catch (e: Exception) { null }

        private fun JSONObject.i(k: String, v: Int): JSONObject = put(k, if (v == UNAVAIL) JSONObject.NULL else v)
        private fun JSONObject.l(k: String, v: Long): JSONObject = put(k, if (v == UNAVAIL_L) JSONObject.NULL else v)

        fun netTypeName(t: Int) = when (t) {
            TelephonyManager.NETWORK_TYPE_NR -> "NR"
            TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
            TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
            TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPAP"
            TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"
            TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
            TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
            TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
            TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
            TelephonyManager.NETWORK_TYPE_UNKNOWN -> "UNKNOWN"
            else -> "TYPE_$t"
        }

        fun overrideName(t: Int) = when (t) {
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE -> "NONE"
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA -> "LTE_CA"
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO -> "LTE_ADVANCED_PRO"
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA -> "NR_NSA"
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED -> "NR_ADVANCED"
            else -> "OVERRIDE_$t"
        }

        fun signalJson(s: CellSignalStrength): JSONObject {
            val o = JSONObject().put("level", s.level).i("dbm", s.dbm)
            when (s) {
                is CellSignalStrengthLte -> o.put("rat", "LTE").i("rsrp", s.rsrp).i("rsrq", s.rsrq)
                    .i("rssnr", s.rssnr).i("rssi", s.rssi).i("cqi", s.cqi).i("ta", s.timingAdvance)
                is CellSignalStrengthNr -> o.put("rat", "NR").i("ss_rsrp", s.ssRsrp).i("ss_rsrq", s.ssRsrq)
                    .i("ss_sinr", s.ssSinr).i("csi_rsrp", s.csiRsrp).i("csi_rsrq", s.csiRsrq)
                    .i("csi_sinr", s.csiSinr).put("csi_cqi", JSONArray(s.csiCqiReport))
                    .i("ta_us", s.timingAdvanceMicros)
                is CellSignalStrengthWcdma -> o.put("rat", "WCDMA").i("ecno", s.ecNo)
                is CellSignalStrengthGsm -> o.put("rat", "GSM").i("rssi", s.rssi).i("ta", s.timingAdvance)
                else -> o.put("rat", s.javaClass.simpleName)
            }
            return o
        }

        fun cellJson(c: CellInfo): JSONObject {
            val o = JSONObject()
                .put("registered", c.isRegistered)
                .put("conn_status", c.cellConnectionStatus) // 1 primary serving, 2 secondary (CA/EN-DC)
                .put("age_ms", SystemClock.elapsedRealtime() - c.timestampMillis)
            when (c) {
                is CellInfoLte -> {
                    val id = c.cellIdentity
                    o.put("rat", "LTE").i("ci", id.ci).i("pci", id.pci).i("tac", id.tac).i("earfcn", id.earfcn)
                        .put("bands", JSONArray(id.bands)).i("bw_khz", id.bandwidth)
                        .put("mcc", id.mccString ?: JSONObject.NULL).put("mnc", id.mncString ?: JSONObject.NULL)
                    o.put("sig", signalJson(c.cellSignalStrength))
                }
                is CellInfoNr -> {
                    val id = c.cellIdentity as CellIdentityNr
                    o.put("rat", "NR").l("nci", id.nci).i("pci", id.pci).i("tac", id.tac).i("nrarfcn", id.nrarfcn)
                        .put("bands", JSONArray(id.bands))
                        .put("mcc", id.mccString ?: JSONObject.NULL).put("mnc", id.mncString ?: JSONObject.NULL)
                    o.put("sig", signalJson(c.cellSignalStrength))
                }
                is CellInfoWcdma -> {
                    val id = c.cellIdentity
                    o.put("rat", "WCDMA").i("cid", id.cid).i("lac", id.lac).i("psc", id.psc).i("uarfcn", id.uarfcn)
                    o.put("sig", signalJson(c.cellSignalStrength))
                }
                is CellInfoGsm -> {
                    val id = c.cellIdentity
                    o.put("rat", "GSM").i("cid", id.cid).i("lac", id.lac).i("arfcn", id.arfcn).i("bsic", id.bsic)
                    o.put("sig", signalJson(c.cellSignalStrength))
                }
                else -> o.put("rat", c.javaClass.simpleName)
            }
            return o
        }
    }
}
