package com.shilapi.xcertplay.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleSignalPolicyTest {

    @Test
    fun `car speed converts mps to kmh and rejects implausible`() {
        assertEquals(36.0, VehicleSignalPolicy.carSpeedKmh(10f)!!, 0.001)
        // 倒车负速度取绝对值，方向由档位表达。
        assertEquals(18.0, VehicleSignalPolicy.carSpeedKmh(-5f)!!, 0.001)
        assertNull(VehicleSignalPolicy.carSpeedKmh(null))
        assertNull(VehicleSignalPolicy.carSpeedKmh(Float.NaN))
        assertNull(VehicleSignalPolicy.carSpeedKmh(100f)) // 360 km/h 不合理
    }

    @Test
    fun `outside temperature domain filter`() {
        assertEquals(-12.5, VehicleSignalPolicy.outsideTemperatureCelsius(-12.5f)!!, 0.001)
        assertEquals(0.0, VehicleSignalPolicy.outsideTemperatureCelsius(0f)!!, 0.001)
        assertNull(VehicleSignalPolicy.outsideTemperatureCelsius(120f))
        assertNull(VehicleSignalPolicy.outsideTemperatureCelsius(-100f))
        assertNull(VehicleSignalPolicy.outsideTemperatureCelsius(null))
    }

    @Test
    fun `gear raw mapping`() {
        assertNull(VehicleSignalPolicy.gearFromRaw(null))
        assertNull(VehicleSignalPolicy.gearFromRaw(0))
        assertEquals(VehicleGear.NEUTRAL, VehicleSignalPolicy.gearFromRaw(1))
        assertEquals(VehicleGear.REVERSE, VehicleSignalPolicy.gearFromRaw(2))
        assertEquals(VehicleGear.PARK, VehicleSignalPolicy.gearFromRaw(4))
        assertEquals(VehicleGear.DRIVE, VehicleSignalPolicy.gearFromRaw(8))
        assertEquals(VehicleGear.MANUAL, VehicleSignalPolicy.gearFromRaw(16))
        assertEquals(VehicleGear.MANUAL, VehicleSignalPolicy.gearFromRaw(256))
    }

    @Test
    fun `gps speed weakening smooths and deadbands`() {
        // 无历史：36 km/h 直接过。
        val first = VehicleSignalPolicy.weakenedGpsSpeedKmh(
            VehicleSignalPolicy.GpsSpeedSample(10.0, 10.0, 0), null,
        )
        assertEquals(36.0, first!!, 0.001)
        // 有历史 36、新样本 0：EMA α=0.35 → 36 - 0.35*36 = 23.4，不跳变到 0。
        val second = VehicleSignalPolicy.weakenedGpsSpeedKmh(
            VehicleSignalPolicy.GpsSpeedSample(0.0, 10.0, 0), first,
        )
        assertEquals(23.4, second!!, 0.001)
        // 死区：停车漂移 0.3 m/s = 1.08 km/h → 0。
        val drift = VehicleSignalPolicy.weakenedGpsSpeedKmh(
            VehicleSignalPolicy.GpsSpeedSample(0.3, 10.0, 0), null,
        )
        assertEquals(0.0, drift!!, 0.001)
    }

    @Test
    fun `gps speed rejects stale inaccurate and missing`() {
        assertNull(
            VehicleSignalPolicy.weakenedGpsSpeedKmh(
                VehicleSignalPolicy.GpsSpeedSample(10.0, 10.0, 6_000), null,
            ),
        )
        assertNull(
            VehicleSignalPolicy.weakenedGpsSpeedKmh(
                VehicleSignalPolicy.GpsSpeedSample(10.0, 80.0, 0), null,
            ),
        )
        assertNull(
            VehicleSignalPolicy.weakenedGpsSpeedKmh(
                VehicleSignalPolicy.GpsSpeedSample(null, 10.0, 0), null,
            ),
        )
    }

    @Test
    fun `merge prefers car property and gps only fills gap`() {
        val gps = VehicleSignalPolicy.GpsSpeedSample(10.0, 10.0, 0)
        val (withCar, _) = VehicleSignalPolicy.merge(
            carSpeedMetersPerSecond = 5f,
            gearRaw = 8,
            outsideTemperatureRaw = 21f,
            gpsSample = gps,
            gpsFallbackEnabled = true,
            previousWeakenedGpsKmh = null,
            timestampMs = 100,
        )
        assertEquals(18.0, withCar.speedKmh!!, 0.001)
        assertEquals(VehicleSpeedSource.CAR_PROPERTY, withCar.speedSource)
        assertEquals(VehicleGear.DRIVE, withCar.gear)
        assertEquals(21.0, withCar.outsideTemperatureCelsius!!, 0.001)
        assertTrue(withCar.hasReportableField)

        val (gpsOnly, weakened) = VehicleSignalPolicy.merge(
            carSpeedMetersPerSecond = null,
            gearRaw = null,
            outsideTemperatureRaw = null,
            gpsSample = gps,
            gpsFallbackEnabled = true,
            previousWeakenedGpsKmh = null,
            timestampMs = 100,
        )
        assertEquals(36.0, gpsOnly.speedKmh!!, 0.001)
        assertEquals(VehicleSpeedSource.GPS_WEAKENED, gpsOnly.speedSource)
        assertEquals(36.0, weakened!!, 0.001)
        // 只有车速/档位时没有可上报字段（A101 无此字段）。
        assertFalse(gpsOnly.hasReportableField)

        val (fallbackOff, _) = VehicleSignalPolicy.merge(
            carSpeedMetersPerSecond = null,
            gearRaw = null,
            outsideTemperatureRaw = null,
            gpsSample = gps,
            gpsFallbackEnabled = false,
            previousWeakenedGpsKmh = null,
            timestampMs = 100,
        )
        assertNull(fallbackOff.speedKmh)
        assertEquals(VehicleSpeedSource.NONE, fallbackOff.speedSource)
    }

    @Test
    fun `send policy throttles and heartbeats`() {
        val base = VehicleSignalSnapshot(outsideTemperatureCelsius = 20.0)
        assertTrue(VehicleStatusSendPolicy.shouldSend(null, base, 0))
        // 无可上报字段永不发。
        assertFalse(
            VehicleStatusSendPolicy.shouldSend(
                null,
                VehicleSignalSnapshot(speedKmh = 50.0),
                Long.MAX_VALUE,
            ),
        )
        // 温度变化 <1°C 且未到心跳：不发。
        assertFalse(
            VehicleStatusSendPolicy.shouldSend(
                base,
                VehicleSignalSnapshot(outsideTemperatureCelsius = 20.5),
                5_000,
            ),
        )
        // 温度变化 >=1°C：发。
        assertTrue(
            VehicleStatusSendPolicy.shouldSend(
                base,
                VehicleSignalSnapshot(outsideTemperatureCelsius = 21.0),
                5_000,
            ),
        )
        // 心跳到点：发。
        assertTrue(
            VehicleStatusSendPolicy.shouldSend(base, base, VehicleStatusSendPolicy.HEARTBEAT_MS),
        )
    }

    @Test
    fun `suppressing provider hides snapshot only while suppressed`() {
        var suppressed = false
        val delegate = object : Iap2VehicleStatusProvider {
            override fun start() = true
            override fun stop() = Unit
            override fun latestSnapshot() =
                VehicleSignalSnapshot(outsideTemperatureCelsius = 20.0)
        }
        val provider = SuppressingVehicleStatusProvider(delegate) { suppressed }
        assertTrue(provider.latestSnapshot() != null)
        suppressed = true
        assertNull(provider.latestSnapshot())
    }
}
