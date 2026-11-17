package edu.msu.quello.mm

/**
 * Pure scheduling policy: (config, current context) -> what to run and how often.
 * No Android dependencies so it can be unit tested on the JVM.
 */

enum class Place { HOME, AWAY, UNKNOWN }
enum class Mobility { HOME_PARKED, AWAY_PARKED, MOVING }
enum class PowerMode { CHARGING, BATTERY, LOW, CRITICAL }

/** What to do when the phone is on a satellite (non-terrestrial) network. */
enum class SatelliteMode { SKIP, LATENCY_ONLY, LIGHT, ALL;
    companion object {
        fun parse(s: String?) = when (s?.lowercase()) {
            "skip" -> SKIP; "light" -> LIGHT; "all" -> ALL; else -> LATENCY_ONLY
        }
    }
}

data class Intervals(val lightMin: Double, val heavyMin: Double)

data class PolicyConfig(
    val schedule: Map<Mobility, Intervals>,
    val onBatteryScale: Double = 2.0,
    val lowPct: Int = 30,
    val lowScale: Double = 4.0,
    val criticalPct: Int = 15,
    val minPctHeavyUnplugged: Int = 60,
    val maxBatteryTempC: Double = 45.0,
    val satellite: SatelliteMode = SatelliteMode.LATENCY_ONLY,
    val ranIdleMinMoving: Double = 2.0,
    val ranIdleMinParked: Double = 30.0,
    val batteryLogChargingMin: Double = 5.0,
    val batteryLogUnpluggedMin: Double = 15.0,
    val heavyStopFrac: Double = 0.8,
)

data class StateInput(
    val place: Place,
    val moving: Boolean,
    val charging: Boolean,
    val batteryPct: Int,
    val batteryTempC: Double?,
    val ntn: Boolean,
    /** Fraction of this month's data budget already used by tests. */
    val dataUsedFrac: Double,
)

data class Plan(
    val mobility: Mobility,
    val power: PowerMode,
    /** null = light cycle disabled. A light cycle = latency1 (+ short throughput1 if [lightThroughput]). */
    val lightMin: Double?,
    val heavyMin: Double?,
    val lightThroughput: Boolean,
    val ranIdleMin: Double,
    val batteryLogMin: Double,
    val reasons: List<String>,
)

object Policy {
    fun powerMode(charging: Boolean, pct: Int, c: PolicyConfig) = when {
        charging -> PowerMode.CHARGING
        pct <= c.criticalPct -> PowerMode.CRITICAL
        pct <= c.lowPct -> PowerMode.LOW
        else -> PowerMode.BATTERY
    }

    fun mobility(place: Place, moving: Boolean) = when {
        moving -> Mobility.MOVING
        place == Place.HOME -> Mobility.HOME_PARKED
        else -> Mobility.AWAY_PARKED // unknown location: treat as away (more data, not less)
    }

    fun decide(c: PolicyConfig, s: StateInput): Plan {
        val reasons = mutableListOf<String>()
        val mob = mobility(s.place, s.moving)
        val power = powerMode(s.charging, s.batteryPct, c)
        val base = c.schedule[mob] ?: Intervals(30.0, 240.0)

        val scale = when (power) {
            PowerMode.CHARGING -> 1.0
            PowerMode.BATTERY -> c.onBatteryScale
            PowerMode.LOW, PowerMode.CRITICAL -> c.lowScale
        }
        var light: Double? = base.lightMin.takeIf { it > 0 }?.times(scale)
        var heavy: Double? = base.heavyMin.takeIf { it > 0 }?.times(scale)
        var lightTput = true

        when (power) {
            PowerMode.CRITICAL -> { light = null; heavy = null; reasons += "battery_critical" }
            PowerMode.LOW -> { heavy = null; reasons += "battery_low" }
            PowerMode.BATTERY -> if (s.batteryPct < c.minPctHeavyUnplugged) {
                heavy = null; reasons += "unplugged_below_heavy_threshold"
            }
            PowerMode.CHARGING -> {}
        }

        if (s.batteryTempC != null && s.batteryTempC >= c.maxBatteryTempC) {
            light = null; heavy = null; reasons += "battery_hot"
        }

        if (s.dataUsedFrac >= 1.0) {
            heavy = null; lightTput = false; reasons += "data_budget_exhausted"
        } else if (s.dataUsedFrac >= c.heavyStopFrac) {
            heavy = null; reasons += "data_budget_heavy_stop"
        }

        if (s.ntn) {
            reasons += "satellite_${c.satellite.name.lowercase()}"
            when (c.satellite) {
                SatelliteMode.SKIP -> { light = null; heavy = null }
                SatelliteMode.LATENCY_ONLY -> { heavy = null; lightTput = false }
                SatelliteMode.LIGHT -> heavy = null
                SatelliteMode.ALL -> {}
            }
        }

        val ranBase = if (mob == Mobility.MOVING) c.ranIdleMinMoving else c.ranIdleMinParked
        val ran = if (power == PowerMode.CRITICAL) maxOf(ranBase * scale, c.batteryLogUnpluggedMin) else ranBase * scale
        val batt = if (power == PowerMode.CHARGING) c.batteryLogChargingMin else c.batteryLogUnpluggedMin

        return Plan(mob, power, light, heavy, lightTput, ran, batt, reasons)
    }
}
