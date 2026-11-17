package edu.msu.quello.mm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyTest {
    private val cfg = PolicyConfig(
        schedule = mapOf(
            Mobility.HOME_PARKED to Intervals(120.0, 1440.0),
            Mobility.AWAY_PARKED to Intervals(30.0, 240.0),
            Mobility.MOVING to Intervals(10.0, 90.0),
        )
    )

    private fun s(
        place: Place = Place.AWAY, moving: Boolean = false, charging: Boolean = true,
        pct: Int = 90, temp: Double? = 30.0, ntn: Boolean = false, data: Double = 0.0,
    ) = StateInput(place, moving, charging, pct, temp, ntn, data)

    @Test fun movingAndChargingIsMostFrequent() {
        val p = Policy.decide(cfg, s(moving = true))
        assertEquals(Mobility.MOVING, p.mobility)
        assertEquals(10.0, p.lightMin!!, 0.0)
        assertEquals(90.0, p.heavyMin!!, 0.0)
        assertTrue(p.lightThroughput)
    }

    @Test fun homeParkedIsLeastFrequent() {
        val p = Policy.decide(cfg, s(place = Place.HOME))
        assertEquals(Mobility.HOME_PARKED, p.mobility)
        assertEquals(120.0, p.lightMin!!, 0.0)
    }

    @Test fun movingWinsOverHome() {
        assertEquals(Mobility.MOVING, Policy.decide(cfg, s(place = Place.HOME, moving = true)).mobility)
    }

    @Test fun unpluggedScalesAndGatesHeavy() {
        val p = Policy.decide(cfg, s(charging = false, pct = 50))
        assertEquals(60.0, p.lightMin!!, 0.0)
        assertNull(p.heavyMin) // below min_pct_heavy_unplugged
        val q = Policy.decide(cfg, s(charging = false, pct = 80))
        assertEquals(480.0, q.heavyMin!!, 0.0)
    }

    @Test fun lowAndCritical() {
        val low = Policy.decide(cfg, s(charging = false, pct = 25))
        assertEquals(PowerMode.LOW, low.power)
        assertEquals(120.0, low.lightMin!!, 0.0)
        assertNull(low.heavyMin)
        val crit = Policy.decide(cfg, s(charging = false, pct = 10))
        assertNull(crit.lightMin); assertNull(crit.heavyMin)
    }

    @Test fun hotPhoneStopsTests() {
        val p = Policy.decide(cfg, s(temp = 47.0))
        assertNull(p.lightMin); assertNull(p.heavyMin)
        assertTrue("battery_hot" in p.reasons)
    }

    @Test fun satelliteLatencyOnly() {
        val p = Policy.decide(cfg, s(ntn = true))
        assertNull(p.heavyMin)
        assertFalse(p.lightThroughput)
        assertEquals(30.0, p.lightMin!!, 0.0)
    }

    @Test fun dataBudget() {
        assertNull(Policy.decide(cfg, s(data = 0.85)).heavyMin)
        val over = Policy.decide(cfg, s(data = 1.2))
        assertFalse(over.lightThroughput)
        assertEquals(30.0, over.lightMin!!, 0.0) // latency still runs
    }
}
