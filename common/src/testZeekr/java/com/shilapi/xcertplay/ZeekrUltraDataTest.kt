package com.shilapi.xcertplay

import com.shilapi.xcertplay.transport.VehicleGear
import org.junit.Assert.*
import org.junit.Test

class ZeekrUltraDataTest {
    @Test fun vehicleDeclaresOnlyFieldsTheCarHasActuallyGiven() {
        var snapshot: ZeekrVehicleSnapshot? = null
        val provider = ZeekrUltraVehicleDataProvider(snapshot = { snapshot })
        assertTrue(provider.declaredFields().isEmpty())
        assertNull(provider.reading()) // unhealthy connection: nothing declared, nothing invented

        snapshot = ZeekrVehicleSnapshot(VehicleGear.PARK, 0.0, 55.0, null)
        val reading = provider.reading()!!
        assertEquals(55.0, reading.batteryPercent!!, 0.0)
        assertNull(reading.rangeKm)
        assertEquals(
            setOf(
                ZeekrUltraVehicleField.BATTERY_PERCENT,
                ZeekrUltraVehicleField.SPEED_KMH,
                ZeekrUltraVehicleField.GEAR,
            ),
            provider.declaredFields(),
        )

        snapshot = ZeekrVehicleSnapshot(VehicleGear.DRIVE, 72.0, 54.0, 312)
        assertEquals(312.0, provider.reading()!!.rangeKm!!, 0.0)
        assertEquals(
            setOf(
                ZeekrUltraVehicleField.BATTERY_PERCENT,
                ZeekrUltraVehicleField.RANGE_KM,
                ZeekrUltraVehicleField.SPEED_KMH,
                ZeekrUltraVehicleField.GEAR,
            ),
            provider.declaredFields(),
        )
    }

    @Test fun warmUpObservationMakesFieldsDeclarableAndAdapterMapsOnlyThose() {
        var snapshot: ZeekrVehicleSnapshot? = null
        val provider = ZeekrUltraVehicleDataProvider(snapshot = { snapshot })
        val source = ZeekrUltraVehicleDataSource(provider,
            UltraVehicleLabels("Battery", "Range", "Speed", "Gear"))
        assertTrue(source.declaration().carData.isEmpty())
        assertTrue(source.declaration().settings.isEmpty())
        assertNull(source.reading())

        // The sensor worker observes a healthy warm-up snapshot before any iPhone
        // connects; only the fields in it become declarable (range was not reported).
        provider.observe(ZeekrVehicleSnapshot(VehicleGear.PARK, 0.0, 55.0, null))
        val declaration = source.declaration()
        assertEquals(
            setOf(
                com.shilapi.xcertplay.airplay.CarPlayVehicleState.CarData.FUEL_LEVEL,
                com.shilapi.xcertplay.airplay.CarPlayVehicleState.CarData.SPEED,
                com.shilapi.xcertplay.airplay.CarPlayVehicleState.CarData.GEAR,
            ),
            declaration.carData,
        )
        assertEquals(listOf("ZeePlayBattery", "ZeePlaySpeed", "ZeePlayGear"),
            declaration.settings.map { it.id })

        snapshot = ZeekrVehicleSnapshot(VehicleGear.DRIVE, 72.0, 54.0, 312)
        val reading = source.reading()!!
        assertEquals(54.0, reading.fuelPercent!!, 0.0)
        assertEquals(312.0, reading.rangeKm!!, 0.0)
        assertEquals(72.0, reading.speedKmh!!, 0.0)
        assertEquals(VehicleGear.DRIVE, reading.gear)
        // Range is declared from the next connection, now that the car reported it.
        assertTrue(com.shilapi.xcertplay.airplay.CarPlayVehicleState.CarData.RANGE in
            source.declaration().carData)
    }

    @Test fun radioStaysUndeclared() {
        assertFalse(ZeekrUltraRadio.DECLARED)
    }

    @Test fun climateSaneValueGatesDropSentinelsInsteadOfClamping() {
        assertEquals(22.5, ZeekrClimateProbe.temperatureValue(22.5f)!!, 0.0)
        assertNull(ZeekrClimateProbe.temperatureValue(0f))
        assertNull(ZeekrClimateProbe.temperatureValue(Float.NaN))
        assertNull(ZeekrClimateProbe.temperatureValue(null))
        assertEquals(3, ZeekrClimateProbe.fanValue(3))
        assertNull(ZeekrClimateProbe.fanValue(-1))
        assertNull(ZeekrClimateProbe.fanValue(2.5f))
        assertEquals(true, ZeekrClimateProbe.booleanValue(true))
        assertEquals(false, ZeekrClimateProbe.booleanValue(0))
        assertNull(ZeekrClimateProbe.booleanValue(7))
        assertNull(ZeekrClimateProbe.booleanValue("on"))
    }

    @Test fun climatePropertyIdsResolveByNameAndDegradeToEmpty() {
        val ids = ZeekrClimateProbe.resolvePropertyIds { name ->
            mapOf("HVAC_POWER_ON" to 11, "HVAC_TEMPERATURE_SET" to 22)[name]
        }
        assertEquals(
            mapOf(ZeekrClimateField.HVAC_ON to 11, ZeekrClimateField.DRIVER_TEMPERATURE_SET_C to 22),
            ids,
        )
        assertTrue(ZeekrClimateProbe.resolvePropertyIds { null }.isEmpty())
    }

    @Test fun climateReadingDeclaresExactlyWhatWasRead() {
        assertTrue(ZeekrClimateReading().given().isEmpty())
        assertEquals(
            setOf(ZeekrClimateField.HVAC_ON, ZeekrClimateField.FAN_LEVEL),
            ZeekrClimateReading(hvacOn = true, fanLevel = 2).given(),
        )
    }
}
