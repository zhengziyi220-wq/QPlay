package com.shilapi.xcertplay.iap2

import com.shilapi.xcertplay.iap2.catalog.Iap2Endpoints
import com.shilapi.xcertplay.iap2.message.Iap2Messages
import com.shilapi.xcertplay.iap2.message.Iap2VehicleStatusMessages
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.vehicle.VehicleGear
import com.shilapi.xcertplay.vehicle.VehicleSignalSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class Iap2VehicleStatusMessagesTest {

    @Test
    fun `update encodes only requested reportable fields`() {
        val snapshot = VehicleSignalSnapshot(
            speedKmh = 60.0,
            gear = VehicleGear.DRIVE,
            outsideTemperatureCelsius = -3.6,
            rangeKm = 320,
            rangeWarning = false,
        )
        val frame = Iap2VehicleStatusMessages.vehicleStatusUpdate(
            snapshot,
            setOf(
                Iap2VehicleStatusMessages.PARAM_RANGE,
                Iap2VehicleStatusMessages.PARAM_OUTSIDE_TEMPERATURE,
                Iap2VehicleStatusMessages.PARAM_RANGE_WARNING,
            ),
        )
        assertNotNull(frame)
        assertEquals(0xa101, frame!!.messageId)
        val body = Iap2Messages.reader(frame)
        assertEquals(320, body.u16(3))
        assertEquals(-4, body.i16(4)) // 整 °C 四舍五入
        assertEquals(0, body.u8(5))
        // 车速/档位没有标准字段，绝不臆造 tag 发出：body 里只有 3/4/5。
        assertEquals(setOf(3, 4, 5), body.list().map { it.id }.toSet())
    }

    @Test
    fun `update respects requested subset and empty snapshot`() {
        val snapshot = VehicleSignalSnapshot(
            outsideTemperatureCelsius = 20.0,
            rangeKm = 100,
        )
        val frame = Iap2VehicleStatusMessages.vehicleStatusUpdate(
            snapshot,
            setOf(Iap2VehicleStatusMessages.PARAM_OUTSIDE_TEMPERATURE),
        )
        assertEquals(setOf(4), Iap2Messages.reader(frame!!).list().map { it.id }.toSet())

        assertNull(
            Iap2VehicleStatusMessages.vehicleStatusUpdate(
                VehicleSignalSnapshot(speedKmh = 10.0),
                setOf(3, 4, 5),
            ),
        )
        assertNull(
            Iap2VehicleStatusMessages.vehicleStatusUpdate(snapshot, emptySet()),
        )
    }

    @Test
    fun `requested parameters parse void ids and empty means all`() {
        val start = Iap2Messages.build(Iap2Endpoints.START_VEHICLE_STATUS_UPDATES) {
            void(4)
        }
        assertEquals(setOf(4), Iap2VehicleStatusMessages.requestedParameters(start))

        val empty = Iap2Frame(Iap2VehicleStatusMessages.START_VEHICLE_STATUS_UPDATES, ByteArray(0))
        assertEquals(setOf(3, 4, 5), Iap2VehicleStatusMessages.requestedParameters(empty))
    }

    @Test
    fun `catalog endpoints are typed and registered once`() {
        assertEquals(0xa100, Iap2Endpoints.START_VEHICLE_STATUS_UPDATES.id)
        assertEquals(0xa101, Iap2Endpoints.VEHICLE_STATUS_UPDATE.id)
        assertEquals(0xa102, Iap2Endpoints.STOP_VEHICLE_STATUS_UPDATES.id)
        assertEquals(1, Iap2Endpoints.ALL.count { it.id == 0xa101 })
        assertEquals(
            Iap2Endpoints.VEHICLE_STATUS_UPDATE,
            Iap2Endpoints.byId(0xa101),
        )
    }

    @Test
    fun `temperature encoding clamps`() {
        assertEquals(20, Iap2VehicleStatusMessages.encodeOutsideTemperature(20.4))
        assertEquals(21, Iap2VehicleStatusMessages.encodeOutsideTemperature(20.5))
        assertEquals(-60, Iap2VehicleStatusMessages.encodeOutsideTemperature(-100.0))
        assertEquals(80, Iap2VehicleStatusMessages.encodeOutsideTemperature(100.0))
    }
}
