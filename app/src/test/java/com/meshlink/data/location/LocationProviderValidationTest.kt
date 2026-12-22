package com.meshlink.data.location

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationProviderValidationTest {

    @Test
    fun `isValidCoordinates accepts valid global coordinates`() {
        assertTrue(LocationProvider.isValidCoordinates(37.7749, -122.4194))
        assertTrue(LocationProvider.isValidCoordinates(0.0001, 0.0001))
        assertTrue(LocationProvider.isValidCoordinates(-90.0, 180.0))
        assertTrue(LocationProvider.isValidCoordinates(90.0, -180.0))
        assertTrue(LocationProvider.isValidCoordinates(12.9716, 77.5946)) // Bengaluru
    }

    @Test
    fun `isValidCoordinates rejects null island origin 0,0`() {
        assertFalse(LocationProvider.isValidCoordinates(0.0, 0.0))
    }

    @Test
    fun `isValidCoordinates rejects NaN and infinite values`() {
        assertFalse(LocationProvider.isValidCoordinates(Double.NaN, -122.0))
        assertFalse(LocationProvider.isValidCoordinates(37.0, Double.NaN))
        assertFalse(LocationProvider.isValidCoordinates(Double.POSITIVE_INFINITY, 0.0))
        assertFalse(LocationProvider.isValidCoordinates(0.0, Double.NEGATIVE_INFINITY))
    }

    @Test
    fun `isValidCoordinates rejects out-of-range coordinates`() {
        assertFalse(LocationProvider.isValidCoordinates(90.0001, 50.0))
        assertFalse(LocationProvider.isValidCoordinates(-90.0001, 50.0))
        assertFalse(LocationProvider.isValidCoordinates(45.0, 180.0001))
        assertFalse(LocationProvider.isValidCoordinates(45.0, -180.0001))
        assertFalse(LocationProvider.isValidCoordinates(999.0, 999.0))
    }

    @Test
    fun `device location preserves precision and attributes`() {
        val loc = LocationProvider.DeviceLocation(
            latitude = 37.7749295,
            longitude = -122.4194155,
            accuracy = 4.2f,
            batteryPercent = 88,
            timestamp = 1720000000000L,
            isFreshFix = true,
            provider = "gps"
        )

        org.junit.Assert.assertEquals(37.7749295, loc.latitude, 0.0000001)
        org.junit.Assert.assertEquals(-122.4194155, loc.longitude, 0.0000001)
        org.junit.Assert.assertEquals(4.2f, loc.accuracy, 0.001f)
        org.junit.Assert.assertEquals(88, loc.batteryPercent)
        assertTrue(loc.isFreshFix)
        org.junit.Assert.assertEquals("gps", loc.provider)
    }
}

