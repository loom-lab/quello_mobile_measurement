package edu.msu.quello.mm

import android.location.Location
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * One "tick" = wake up, sense context, decide, run whatever is due, and return
 * how long to sleep until the next tick. Called from MeasurementService on
 * every alarm, power change and vehicle-activity transition.
 */
class Scheduler(private val g: Graph) {
    @Volatile var lastPlan: Plan? = null; private set
    @Volatile var lastSummary: String = "not run yet"; private set

    enum class Force { NONE, LIGHT, HEAVY }

    suspend fun tick(trigger: String, force: Force = Force.NONE): Long {
        val cfg = g.config.get()
        val now = System.currentTimeMillis()
        val power = Power.read(g.ctx)

        // Cheap fix for state estimation; GNSS only when on car power.
        val loc = g.locator.fix(highAccuracy = power.pluggedIn, maxAgeMs = 60_000, timeoutMs = 20_000)
        val place = placeOf(cfg, loc)
        val moving = isMoving(cfg, loc, now)
        val net = NetInfo.current(g.ctx)
        val ntn = g.radio.isNtn() == true || net.satellite
        val budgetFrac = g.prefs.dataUsedThisMonth() / (cfg.monthlyBudgetMb * 1e6).coerceAtLeast(1.0)

        val plan = Policy.decide(cfg.policy, StateInput(place, moving, power.pluggedIn, power.pct, power.tempC, ntn, budgetFrac))
        val prev = lastPlan
        if (prev == null || prev.mobility != plan.mobility || prev.power != plan.power || prev.reasons != plan.reasons) {
            g.events.record("state", planJson(plan).put("trigger", trigger)
                .put("prev_mobility", prev?.mobility?.name ?: JSONObject.NULL)
                .put("prev_power", prev?.power?.name ?: JSONObject.NULL))
        }
        lastPlan = plan

        // ---- periodic logs (cheap)
        if (due("battery", plan.batteryLogMin, now) || trigger.startsWith("power")) {
            g.store.append(g.events.envelope("battery")
                .put("battery", power.toJson())
                .put("plan", planJson(plan))
                .put("location", Locator.toJson(loc))
                .put("network", net.json)
                .put("status", statusJson()))
            g.prefs.setLastRun("battery", now)
        }
        if (due("ran", plan.ranIdleMin, now)) {
            g.store.append(g.events.envelope("ran")
                .put("radio", g.radio.sample(fresh = true))
                .put("location", Locator.toJson(loc))
                .put("network", net.json)
                .put("mobility", plan.mobility.name))
            g.prefs.setLastRun("ran", now)
        }

        // ---- measurements (at most one cycle per tick)
        val heavyDue = force == Force.HEAVY || (plan.heavyMin != null && due("heavy", plan.heavyMin, now))
        val lightDue = force == Force.LIGHT || (plan.lightMin != null && due("light", plan.lightMin, now))
        var ranTest = false
        if (heavyDue || lightDue) {
            if (!g.prefs.provisioned) {
                lastSummary = "not provisioned"
            } else {
                val heavy = heavyDue
                runCycle(if (heavy) "heavy" else "light", cfg, plan, trigger)
                g.prefs.setLastRun("light", System.currentTimeMillis())
                if (heavy) g.prefs.setLastRun("heavy", System.currentTimeMillis())
                ranTest = true
            }
        }

        g.store.sealIfLarge(cfg.rotateKb)
        if (ranTest || due("upload", cfg.uploadMinIntervalMin, now)) Uploader.enqueue(g.ctx)

        return nextDelayMs(cfg, plan, System.currentTimeMillis())
    }

    private fun due(key: String, intervalMin: Double, now: Long) =
        now - g.prefs.lastRun(key) >= (intervalMin * 60_000).toLong()

    private fun nextDelayMs(cfg: Config, p: Plan, now: Long): Long {
        fun at(key: String, min: Double?) = min?.let { g.prefs.lastRun(key) + (it * 60_000).toLong() }
        val next = listOfNotNull(
            at("battery", p.batteryLogMin), at("ran", p.ranIdleMin),
            at("light", p.lightMin), at("heavy", p.heavyMin),
            at("upload", cfg.uploadMinIntervalMin),
        ).minOrNull() ?: (now + 3_600_000)
        return (next - now).coerceIn(60_000, 3_600_000)
    }

    private fun placeOf(cfg: Config, loc: Location?): Place {
        if (loc == null || (cfg.home.lat == 0.0 && cfg.home.lng == 0.0)) return Place.UNKNOWN
        val d = Locator.distanceM(loc.latitude, loc.longitude, cfg.home.lat, cfg.home.lng)
        // Don't trust a fix whose uncertainty exceeds the geofence.
        if (loc.hasAccuracy() && loc.accuracy > cfg.home.radiusM && d < cfg.home.radiusM + loc.accuracy) return Place.UNKNOWN
        return if (d <= cfg.home.radiusM) Place.HOME else Place.AWAY
    }

    /** Moving if Activity Recognition says IN_VEHICLE, or speed/displacement say so. */
    private fun isMoving(cfg: Config, loc: Location?, now: Long): Boolean {
        val inVehicle = g.prefs.inVehicleSince > g.prefs.vehicleExitAt ||
            now - g.prefs.vehicleExitAt < cfg.vehicleActivityValidMin * 60_000
        var fast = false
        var displaced = false
        if (loc != null) {
            val ageMs = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000
            fast = loc.hasSpeed() && loc.speed >= cfg.movingSpeedMps && ageMs < 120_000
            g.prefs.lastFix()?.let { (lat, lng, t) ->
                displaced = now - t < 30 * 60_000 &&
                    Locator.distanceM(lat, lng, loc.latitude, loc.longitude) >= cfg.movingDisplacementM
            }
            g.prefs.setLastFix(loc.latitude, loc.longitude, now)
        }
        return inVehicle || fast || displaced
    }

    // ------------------------------------------------------------------ test cycles

    /** light = latency1 + short single-stream throughput1; heavy = latency1 + multistream throughput1. */
    private suspend fun runCycle(kind: String, cfg: Config, plan: Plan, trigger: String) = Locks.net.withLock {
        val cycleId = UUID.randomUUID().toString()
        val net = NetInfo.current(g.ctx)
        val path = NetInfo.matchPath(cfg.paths, net)
        if (path == null) {
            g.events.record("test_skipped", JSONObject().put("reason", "no_matching_path")
                .put("kind", kind).put("network", net.json))
            lastSummary = "skipped: default network is ${net.transport}"
            return@withLock
        }
        val host = cfg.msakHost ?: g.prefs.serverIp
        val results = mutableListOf<String>()

        val lat = runOne("latency", cycleId, kind, path, cfg, plan, trigger,
            MsakRunner.latencyArgs(host, cfg.msakWsPort, cfg.msakUdpPort, cfg.latencyDurationS, UUID.randomUUID().toString()),
            timeoutMs = (cfg.latencyDurationS + 30) * 1000L)
        results += "lat:" + (lat.optString("status"))

        val tput: TputParams? = when {
            kind == "heavy" -> cfg.heavy
            plan.lightThroughput -> cfg.light
            else -> null
        }
        if (tput != null) {
            val scheme = cfg.msakScheme
            val port = if (scheme == "wss") cfg.msakWssPort else cfg.msakWsPort
            val type = if (kind == "heavy") "heavy_tcp" else "light_tcp"
            val r = runOne(type, cycleId, kind, path, cfg, plan, trigger,
                MsakRunner.throughputArgs(host, port, scheme, tput, UUID.randomUUID().toString()),
                timeoutMs = MsakRunner.throughputTimeoutMs(tput))
            val sub = r.optJSONObject("result")?.optJSONArray("subtests")
            val mbps = (0 until (sub?.length() ?: 0)).joinToString("/") {
                "%.1f".format(sub!!.getJSONObject(it).optDouble("goodput_bps", 0.0) / 1e6)
            }
            results += "$type:${r.optString("status")} $mbps Mb/s"
        }
        lastSummary = "${java.text.DateFormat.getTimeInstance().format(java.util.Date())} ${path.label} ${results.joinToString(", ")}"
    }

    private suspend fun runOne(
        type: String, cycleId: String, kind: String, path: PathSpec, cfg: Config, plan: Plan,
        trigger: String, args: List<String>, timeoutMs: Long,
    ): JSONObject = coroutineScope {
        val start = snapshot()
        val t0 = Traffic.read()
        val samples = JSONArray()
        val sampler = launch {
            while (isActive) {
                runCatching { samples.put(g.radio.sample(fresh = false)) }
                delay(cfg.ranDuringTestMs)
            }
        }
        val out = g.runner.run(args, timeoutMs)
        sampler.cancelAndJoin()
        val t1 = Traffic.read()
        val end = snapshot()
        g.prefs.addDataUsed(t0.appBytesTo(t1))

        val rec = g.events.envelope(type)
            .put("test", JSONObject()
                .put("cycle_id", cycleId).put("cycle_kind", kind).put("trigger", trigger)
                .put("path_label", path.label).put("path_transport", path.transport)
                .put("mid", out.json?.optString("mid") ?: JSONObject.NULL)
                .put("wall_ms", out.wallMs).put("exit_code", out.exitCode ?: JSONObject.NULL))
            .put("plan", planJson(plan))
            .put("status", if (out.error == null) "ok" else "error")
            .put("error", out.error ?: JSONObject.NULL)
            .put("start", start)
            .put("end", end)
            .put("result", out.json ?: JSONObject.NULL)
            .put("ran_samples", samples)
            .put("traffic", t0.delta(t1))
        g.store.append(rec, durable = true)
        if (out.error != null) Log.w(TAG, "$type failed: ${out.error}")
        rec
    }

    /** Context at test start/end: fresh GNSS fix, battery, network path, full RAN snapshot. */
    private suspend fun snapshot(): JSONObject {
        val loc = g.locator.fix(highAccuracy = true, maxAgeMs = 5_000, timeoutMs = 15_000)
        return JSONObject()
            .put("ts_ms", System.currentTimeMillis())
            .put("location", Locator.toJson(loc))
            .put("battery", Power.read(g.ctx).toJson())
            .put("network", NetInfo.current(g.ctx).json)
            .put("radio", g.radio.sample(fresh = true))
    }

    private fun planJson(p: Plan) = JSONObject()
        .put("mobility", p.mobility.name).put("power", p.power.name)
        .put("light_min", p.lightMin ?: JSONObject.NULL).put("heavy_min", p.heavyMin ?: JSONObject.NULL)
        .put("light_throughput", p.lightThroughput).put("reasons", JSONArray(p.reasons))

    fun statusJson(): JSONObject = g.store.stats()
        .put("provisioned", g.prefs.provisioned)
        .put("binary_present", g.runner.available())
        .put("uptime_ms", SystemClock.elapsedRealtime())
        .put("data_used_month_mb", g.prefs.dataUsedThisMonth() / 1e6)
        .put("last_upload_ms", g.prefs.lastRun("upload"))
        .put("last_error", g.prefs.lastError ?: JSONObject.NULL)

    companion object { private const val TAG = "Scheduler" }
}
