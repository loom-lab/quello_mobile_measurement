package edu.msu.quello.mm

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

data class HomeBase(val lat: Double, val lng: Double, val radiusM: Double)

data class TputParams(
    val streams: Int, val durationS: Int, val cc: String,
    val download: Boolean, val upload: Boolean,
)

/**
 * A measurement path: which network the test must run over. Today only
 * "cellular". A future LEO CPE reached over Wi-Fi is added purely in config:
 *   {"label": "leo_cpe", "transport": "wifi", "ssid": "LEO-CPE"}
 * The bundled msak binary uses the phone's *default* network, so a path only
 * runs when the default network matches it (see NetworkInfo.matchPath).
 */
data class PathSpec(val label: String, val transport: String, val ssid: String?)

data class Config(
    val version: String,
    val home: HomeBase,
    val msakHost: String?,
    val msakWsPort: Int,
    val msakWssPort: Int,
    val msakUdpPort: Int,
    val msakScheme: String,
    val heavy: TputParams,
    val light: TputParams,
    val latencyDurationS: Int,
    val policy: PolicyConfig,
    val paths: List<PathSpec>,
    val ranDuringTestMs: Long,
    val movingSpeedMps: Double,
    val movingDisplacementM: Double,
    val vehicleActivityValidMin: Double,
    val uploadMinIntervalMin: Double,
    val rotateKb: Int,
    val keepSentDays: Int,
    val monthlyBudgetMb: Double,
    val configRefreshMin: Double,
    val raw: JSONObject,
) {
    companion object {
        fun parse(j: JSONObject): Config {
            val home = j.optJSONObject("home_base") ?: JSONObject()
            val msak = j.optJSONObject("msak") ?: JSONObject()
            val sched = j.optJSONObject("schedule") ?: JSONObject()
            val tests = j.optJSONObject("tests") ?: JSONObject()
            val power = j.optJSONObject("power") ?: JSONObject()
            val ran = j.optJSONObject("ran") ?: JSONObject()
            val batt = j.optJSONObject("battery_log") ?: JSONObject()
            val motion = j.optJSONObject("motion") ?: JSONObject()
            val up = j.optJSONObject("upload") ?: JSONObject()
            val budget = j.optJSONObject("data_budget") ?: JSONObject()

            fun intervals(key: String, l: Double, h: Double): Intervals {
                val o = sched.optJSONObject(key) ?: JSONObject()
                return Intervals(o.optDouble("light_min", l), o.optDouble("heavy_min", h))
            }
            fun tput(key: String, streams: Int, dur: Int): TputParams {
                val o = tests.optJSONObject(key) ?: JSONObject()
                return TputParams(
                    o.optInt("streams", streams).coerceIn(1, 4), o.optInt("duration_s", dur),
                    o.optString("cc", "bbr"), o.optBoolean("download", true), o.optBoolean("upload", true),
                )
            }
            val paths = mutableListOf<PathSpec>()
            j.optJSONArray("paths")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    paths += PathSpec(
                        p.optString("label", "path$i"), p.optString("transport", "cellular"),
                        p.optString("ssid", "").ifEmpty { null },
                    )
                }
            }
            if (paths.isEmpty()) paths += PathSpec("cellular", "cellular", null)

            val policy = PolicyConfig(
                schedule = mapOf(
                    Mobility.HOME_PARKED to intervals("home_parked", 120.0, 1440.0),
                    Mobility.AWAY_PARKED to intervals("away_parked", 30.0, 240.0),
                    Mobility.MOVING to intervals("moving", 10.0, 90.0),
                ),
                onBatteryScale = power.optDouble("on_battery_scale", 2.0),
                lowPct = power.optInt("low_pct", 30),
                lowScale = power.optDouble("low_scale", 4.0),
                criticalPct = power.optInt("critical_pct", 15),
                minPctHeavyUnplugged = power.optInt("min_pct_heavy_unplugged", 60),
                maxBatteryTempC = power.optDouble("max_battery_temp_c", 45.0),
                satellite = SatelliteMode.parse(j.optJSONObject("satellite")?.optString("on_ntn")),
                ranIdleMinMoving = ran.optDouble("idle_min_moving", 2.0),
                ranIdleMinParked = ran.optDouble("idle_min_parked", 30.0),
                batteryLogChargingMin = batt.optDouble("charging_min", 5.0),
                batteryLogUnpluggedMin = batt.optDouble("unplugged_min", 15.0),
                heavyStopFrac = budget.optDouble("heavy_stop_frac", 0.8),
            )
            return Config(
                version = j.optString("config_version", "unknown"),
                home = HomeBase(home.optDouble("lat", 0.0), home.optDouble("lng", 0.0), home.optDouble("radius_m", 300.0)),
                msakHost = if (msak.isNull("host")) null else msak.optString("host").ifEmpty { null },
                msakWsPort = msak.optInt("ws_port", 8080),
                msakWssPort = msak.optInt("wss_port", 4443),
                msakUdpPort = msak.optInt("udp_port", 1053),
                msakScheme = msak.optString("scheme", "ws"),
                heavy = tput("heavy", 4, 10),
                light = tput("light", 1, 3),
                latencyDurationS = tests.optJSONObject("latency")?.optInt("duration_s", 5) ?: 5,
                policy = policy,
                paths = paths,
                ranDuringTestMs = ran.optLong("during_test_ms", 1000),
                movingSpeedMps = motion.optDouble("moving_speed_mps", 3.0),
                movingDisplacementM = motion.optDouble("moving_displacement_m", 250.0),
                vehicleActivityValidMin = motion.optDouble("vehicle_activity_valid_min", 10.0),
                uploadMinIntervalMin = up.optDouble("min_interval_min", 30.0),
                rotateKb = up.optInt("rotate_kb", 2048),
                keepSentDays = up.optInt("keep_sent_days", 30),
                monthlyBudgetMb = budget.optDouble("monthly_mb", 20000.0),
                configRefreshMin = j.optDouble("config_refresh_min", 360.0),
                raw = j,
            )
        }
    }
}

/**
 * Config precedence: last config fetched from the server (cached on disk) >
 * bundled assets/default.json (the same file as repo config/default.json).
 */
class ConfigRepo(private val ctx: Context) {
    private val cache = File(ctx.filesDir, "config_cache.json")
    @Volatile private var current: Config? = null

    fun get(): Config = current ?: load().also { current = it }

    private fun load(): Config {
        runCatching { if (cache.exists()) return Config.parse(JSONObject(cache.readText())) }
            .onFailure { Log.w(TAG, "bad cached config", it) }
        val bundled = ctx.assets.open("default.json").bufferedReader().use { it.readText() }
        return Config.parse(JSONObject(bundled))
    }

    /** Store a config fetched from the server. Returns true if it changed. */
    fun update(json: String): Boolean {
        val parsed = Config.parse(JSONObject(json)) // throws if invalid: keep old
        val changed = parsed.raw.toString() != current?.raw?.toString()
        val tmp = File(ctx.filesDir, "config_cache.json.tmp")
        tmp.writeText(json)
        tmp.renameTo(cache)
        current = parsed
        return changed
    }

    companion object { private const val TAG = "ConfigRepo" }
}
