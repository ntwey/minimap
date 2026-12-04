package com.ntwey.minimap.location

import com.ntwey.minimap.data.routing.LatLon
import com.ntwey.minimap.data.routing.WalkRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnNavigationEngineTest {

    @Test
    fun detectsRightTurnAndLeftTurnOnStreetRoute() {
        // Walk north 20 m, then turn 90 deg east (RIGHT)
        val rightRoute = WalkRoute(
            points = listOf(
                LatLon(46.94800, 7.44740),
                LatLon(46.94818, 7.44740),
                LatLon(46.94818, 7.44780),
            ),
            totalDistanceMeters = 50.0,
            isStreetRouted = true,
        )
        val rightCue = TurnNavigationEngine.detectUpcomingTurn(rightRoute)
        assertNotNull(rightCue)
        assertEquals(TurnDirection.RIGHT, rightCue!!.direction)
        assertTrue(rightCue.distanceMeters in 15.0..25.0)

        // Walk north 20 m, then turn 90 deg west (LEFT)
        val leftRoute = WalkRoute(
            points = listOf(
                LatLon(46.94800, 7.44740),
                LatLon(46.94818, 7.44740),
                LatLon(46.94818, 7.44700),
            ),
            totalDistanceMeters = 50.0,
            isStreetRouted = true,
        )
        val leftCue = TurnNavigationEngine.detectUpcomingTurn(leftRoute)
        assertNotNull(leftCue)
        assertEquals(TurnDirection.LEFT, leftCue!!.direction)
    }

    @Test
    fun detectsArrivedWhenWithin25Meters() {
        val arrivedRoute = WalkRoute(
            points = listOf(LatLon(46.94800, 7.44740), LatLon(46.94810, 7.44740)),
            totalDistanceMeters = 12.0,
            isStreetRouted = true,
        )
        val cue = TurnNavigationEngine.detectUpcomingTurn(arrivedRoute)
        assertNotNull(cue)
        assertEquals(TurnDirection.ARRIVED, cue!!.direction)
    }

    @Test
    fun deduplicatorFiresOncePerTurnVertexInsideTriggerZone() {
        val dedup = TurnHapticDeduplicator()
        val farTurn = TurnCue(TurnDirection.LEFT, 45.0, 46.94818, 7.44740)
        assertFalse(dedup.shouldAlert(farTurn))

        val nearTurn = TurnCue(TurnDirection.LEFT, 22.0, 46.94818, 7.44740)
        assertTrue(dedup.shouldAlert(nearTurn))
        // Repeated fix approaching the same corner does not vibrate again
        assertFalse(dedup.shouldAlert(nearTurn.copy(distanceMeters = 15.0)))

        // Next distinct corner alerts again
        val nextCorner = TurnCue(TurnDirection.RIGHT, 20.0, 46.94900, 7.44800)
        assertTrue(dedup.shouldAlert(nextCorner))
    }

    @Test
    fun proximitySonarPulsesFasterAsWalkerGetsCloser() {
        val sonar = ProximitySonarEngine()

        // Outside 150 m -> silent
        assertEquals(0f, sonar.intensityForDistance(180.0), 0.001f)
        assertNull(sonar.pollPulseIntensity(180.0, nowElapsedMs = 1_000L))

        // At 120 m -> fires once, then cools down for 10 s
        val warm1 = sonar.pollPulseIntensity(120.0, nowElapsedMs = 10_000L)
        assertNotNull(warm1)
        assertNull(sonar.pollPulseIntensity(120.0, nowElapsedMs = 15_000L))
        assertNotNull(sonar.pollPulseIntensity(120.0, nowElapsedMs = 20_500L))

        // At 50 m -> fires every 3 s with higher warmth intensity
        val hot = sonar.pollPulseIntensity(50.0, nowElapsedMs = 24_000L)
        assertNotNull(hot)
        assertTrue(hot!! > warm1!!)
    }
}
