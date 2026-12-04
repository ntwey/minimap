package com.ntwey.minimap.data.tiles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MercatorMathTest {

    @Test
    fun latLonToTile_matchesPythonToolForZurich() {
        val tile = MercatorMath.latLonToTile(47.3769, 8.5417, 14)
        assertEquals(8580, tile.x)
        assertEquals(5737, tile.y)
    }

    @Test
    fun xyzToTms_flipsRowCorrectly() {
        assertEquals(65535 - 22938, MercatorMath.xyzToTms(16, 22938))
        assertEquals(0, MercatorMath.xyzToTms(0, 0))
    }

    @Test
    fun normRoundTrip_isAccurate() {
        val norm = MercatorMath.latLonToNorm(47.3729, 8.5408)
        val (lat, lon) = MercatorMath.normToLatLon(norm.nx, norm.ny)
        assertEquals(47.3729, lat, 1e-6)
        assertEquals(8.5408, lon, 1e-6)
    }

    @Test
    fun haversineAndBearing_knownValues() {
        // ~1111.9 m north along meridian from equator
        val dist = MercatorMath.haversineMeters(0.0, 0.0, 0.01, 0.0)
        assertEquals(1111.9, dist, 5.0)

        val northBearing = MercatorMath.bearingDegrees(47.37, 8.54, 47.38, 8.54)
        assertEquals(0f, northBearing, 0.5f)

        val eastBearing = MercatorMath.bearingDegrees(0.0, 0.0, 0.0, 0.01)
        assertEquals(90f, eastBearing, 0.5f)
    }

    @Test
    fun fogCells_packUniquelyAndQuantizeNearbyPoints() {
        val c1 = MercatorMath.latLonToFogCell(47.372900, 8.540800)
        val c2 = MercatorMath.latLonToFogCell(47.372905, 8.540805)
        val cFar = MercatorMath.latLonToFogCell(47.374000, 8.542000)

        assertEquals(c1, c2)
        assertNotEquals(c1.pack(), cFar.pack())
        assertTrue(MercatorMath.metersPerPixel(47.37, 16.0) in 1.0..2.5)
    }
}
