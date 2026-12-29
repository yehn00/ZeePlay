package com.shilapi.xcertplay

import com.shilapi.xcertplay.transport.VehicleGear
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeekrVehicleTelemetryPipelineTest {
    private class FakeChannel(
        override val name: String,
        override val isNative: Boolean,
        var ready: Boolean = false,
        var sample: VehicleTelemetrySample? = null,
    ) : TelemetryChannel {
        var starts = 0
        var polls = 0
        var stops = 0

        override fun start(): Boolean {
            starts++
            return ready
        }

        override fun isReady(): Boolean = ready

        override fun poll(nowNs: Long): VehicleTelemetrySample? {
            polls++
            return sample?.copy(timestampNs = nowNs)
        }

        override fun stop() {
            stops++
        }
    }

    @Test fun channelPriorityPrefersBinderOverEcarxOverSensorOverAaos() {
        val clock = AtomicLong(10_000_000_000L)
        val binder = FakeChannel(
            CHANNEL_BINDER, true, ready = true,
            sample = VehicleTelemetrySample(CHANNEL_BINDER, 0L, speedKmh = 60.0, gear = VehicleGear.DRIVE, batteryPercent = 80.0),
        )
        val ecarx = FakeChannel(
            CHANNEL_ECARX, true, ready = true,
            sample = VehicleTelemetrySample(CHANNEL_ECARX, 0L, speedKmh = 55.0, gear = VehicleGear.REVERSE, rangeKm = 320),
        )
        val sensor = FakeChannel(
            CHANNEL_SENSOR, true, ready = true,
            sample = VehicleTelemetrySample(CHANNEL_SENSOR, 0L, speedKmh = 50.0, odometerKm = 1234.0, cabinTemperatureC = 22.5),
        )
        val aaos = FakeChannel(
            CHANNEL_AAOS, false, ready = true,
            sample = VehicleTelemetrySample(CHANNEL_AAOS, 0L, speedKmh = 999.0, tyrePressureKpa = listOf(200, 200, 200, 200)),
        )

        val pipeline = ZeekrVehicleTelemetryPipeline(listOf(binder, ecarx, sensor, aaos), clock::get)
        pipeline.start()
        assertEquals(0, aaos.starts)

        val first = pipeline.poll()!!
        assertEquals(CHANNEL_BINDER, pipeline.activeChannel())
        assertEquals(60.0, first.speedKmh!!, 0.0)
        assertEquals(VehicleGear.DRIVE, first.gear)
        assertEquals(80.0, first.batteryPercent!!, 0.0)
        assertEquals(320, first.rangeKm)
        assertEquals(1234.0, first.odometerKm!!, 0.0)
        assertEquals(22.5, first.cabinTemperatureC!!, 0.0)
        assertTrue(first.tyrePressureKpa.isEmpty())
        assertEquals(0, aaos.polls)

        binder.ready = false
        val second = pipeline.poll()!!
        assertEquals(CHANNEL_ECARX, pipeline.activeChannel())
        assertEquals(55.0, second.speedKmh!!, 0.0)
        assertEquals(VehicleGear.REVERSE, second.gear)
        assertEquals(0, aaos.polls)

        ecarx.ready = false
        val third = pipeline.poll()!!
        assertEquals(CHANNEL_SENSOR, pipeline.activeChannel())
        assertEquals(50.0, third.speedKmh!!, 0.0)
        assertEquals(0, aaos.polls)

        sensor.ready = false
        val fourth = pipeline.poll()!!
        assertEquals(CHANNEL_AAOS, pipeline.activeChannel())
        assertEquals(1, aaos.polls)
        assertEquals(listOf(200, 200, 200, 200), fourth.tyrePressureKpa)

        pipeline.stop()
        assertEquals(CHANNEL_NONE, pipeline.activeChannel())
        assertNull(pipeline.latest())
        assertEquals(1, binder.stops)
        assertEquals(1, aaos.stops)
    }

    @Test fun aaosFallbackIsStrictlySkippedEvenWhenReadyNativeChannelReturnsNull() {
        val binder = FakeChannel(CHANNEL_BINDER, true, ready = true, sample = null)
        val aaos = FakeChannel(
            CHANNEL_AAOS, false, ready = true,
            sample = VehicleTelemetrySample(CHANNEL_AAOS, 0L, tyrePressureKpa = listOf(200, 200, 200, 200)),
        )
        val pipeline = ZeekrVehicleTelemetryPipeline(listOf(binder, aaos)) { 1_000L }
        pipeline.start()
        val result = pipeline.poll()
        assertNull(result)
        assertEquals(CHANNEL_NONE, pipeline.activeChannel())
        assertEquals(0, aaos.polls)
        assertEquals(0, aaos.starts)
    }

    @Test fun wireFrameCodecRoundTripsVarintAndFixed32LittleEndian() {
        val varintBytes = WireFrameCodec.encodeIntField1(ECARX_SENSOR_GEAR)
        assertEquals(ECARX_SENSOR_GEAR, WireFrameCodec.decodeIntField1(varintBytes))
        assertEquals(ECARX_SENSOR_GEAR.toLong(), WireFrameCodec.decodeVarintField1(varintBytes))

        val floatBytes = WireFrameCodec.encodeFloatField1(73.25f)
        // tag = (1 << 3) | 5 = 0x0D, followed by IEEE-754 little-endian bytes
        assertEquals(5, floatBytes.size)
        assertEquals(0x0D.toByte(), floatBytes[0])
        assertEquals(73.25f, WireFrameCodec.decodeFloatField1(floatBytes)!!, 0.0001f)

        // Malformed / truncated buffers fail closed to null.
        assertNull(WireFrameCodec.decodeFloatField1(byteArrayOf(0x0D, 0x01, 0x02)))
        assertNull(WireFrameCodec.decodeIntField1(byteArrayOf(0x08)))
        assertNull(WireFrameCodec.decodeFloatField1(byteArrayOf(0x0A, 0x05, 0x01)))
    }

    @Test fun tyrePressureNormalizationDropsSleepSentinelAndConvertsBarToKpa() {
        assertNull(ZeekrExtendedVehicleReader.sanitizeTyrePressureKpa(-2.0))
        assertNull(ZeekrExtendedVehicleReader.sanitizeTyrePressureKpa(0.4))
        assertEquals(50, ZeekrExtendedVehicleReader.sanitizeTyrePressureKpa(0.5))
        assertEquals(240, ZeekrExtendedVehicleReader.sanitizeTyrePressureKpa(2.4))
        assertEquals(255, ZeekrExtendedVehicleReader.sanitizeTyrePressureKpa(2.55))
        assertEquals(500, ZeekrExtendedVehicleReader.sanitizeTyrePressureKpa(5.0))
        assertNull(ZeekrExtendedVehicleReader.sanitizeTyrePressureKpa(6.5))
        assertEquals(
            listOf(240, null, 250, 245),
            ZeekrExtendedVehicleReader.sanitizeTyrePressuresKpa(listOf(2.4, -2.0, 250.0, 2.45)),
        )
        // Already-integer kPa values must not be falsely multiplied as bar.
        assertEquals(
            listOf(null, 240, null, 250),
            ZeekrExtendedVehicleReader.sanitizeTyrePressureInts(listOf(2, 240, -2, 250)),
        )
        // ExtendedReading backward compatibility with optional cabinTemperatureC.
        val legacy = ZeekrExtendedVehicleReader.ExtendedReading(odometerKm = 100.0)
        assertNull(legacy.cabinTemperatureC)
        val withCabin = ZeekrExtendedVehicleReader.ExtendedReading(odometerKm = 100.0, cabinTemperatureC = 21.5)
        assertEquals(21.5, withCabin.cabinTemperatureC!!, 0.0)
    }

    @Test fun gearMappingsKeepZeekrEcarxAndAaosEnumsSeparate() {
        assertEquals(VehicleGear.PARK, mapZeekrGear(0))
        assertEquals(VehicleGear.REVERSE, mapZeekrGear(1))
        assertEquals(VehicleGear.NEUTRAL, mapZeekrGear(2))
        assertEquals(VehicleGear.DRIVE, mapZeekrGear(3))
        assertNull(mapZeekrGear(4))

        assertEquals(VehicleGear.PARK, mapEcarxGear(ECARX_GEAR_PARK))
        assertEquals(VehicleGear.REVERSE, mapEcarxGear(ECARX_GEAR_REVERSE))
        assertEquals(VehicleGear.NEUTRAL, mapEcarxGear(ECARX_GEAR_NEUTRAL))
        assertEquals(VehicleGear.DRIVE, mapEcarxGear(ECARX_GEAR_DRIVE))
        assertEquals(VehicleGear.DRIVE, mapEcarxGear(2097665))
        assertNull(mapEcarxGear(0))

        assertEquals(VehicleGear.PARK, mapAaosGear(4))
        assertEquals(VehicleGear.REVERSE, mapAaosGear(2))
        assertEquals(VehicleGear.NEUTRAL, mapAaosGear(1))
        assertEquals(VehicleGear.DRIVE, mapAaosGear(8))
        assertNull(mapAaosGear(0))
        assertNull(mapAaosGear(3))
    }

    @Test fun unregisterPrefersTwoArgOverloadAndFallsBackToOneArgOnlyWhenAbsent() {
        val listener = Any()
        val twoArgCalls = mutableListOf<Pair<Any, Int>>()
        var oneArgOnTwoArgMgr = 0
        val twoArgMgr = object {
            @Suppress("unused")
            fun unregisterListener(l: Any) {
                oneArgOnTwoArgMgr++
            }

            @Suppress("unused")
            fun unregisterListener(l: Any, sensorId: Int) {
                twoArgCalls += l to sensorId
            }
        }
        assertTrue(unregisterSensorListener(twoArgMgr, listener, listOf(0x11600207, 0x6000002C)))
        assertEquals(0, oneArgOnTwoArgMgr)
        assertEquals(listOf(listener to 0x11600207, listener to 0x6000002C), twoArgCalls)

        val oneArgCalls = mutableListOf<Any>()
        val oneArgOnlyMgr = object {
            @Suppress("unused")
            fun unregisterListener(l: Any) {
                oneArgCalls += l
            }
        }
        assertFalse(unregisterSensorListener(oneArgOnlyMgr, listener, listOf(0x11600207)))
        assertEquals(listOf(listener), oneArgCalls)
    }
}
