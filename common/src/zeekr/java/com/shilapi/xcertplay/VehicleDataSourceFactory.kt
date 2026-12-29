package com.shilapi.xcertplay

import android.content.Context
import android.os.Build
import com.shilapi.xcertplay.airplay.CarClimateReading
import com.shilapi.xcertplay.airplay.CarClimateWriteBack
import com.shilapi.xcertplay.airplay.CarPlayVehicleProfile
import com.shilapi.xcertplay.airplay.UltraClimateDataSource

internal fun createVehicleDataSource(context: Context): VehicleDataSource? {
    val supported = ZeekrVehicleState.supported(Build.MODEL, Build.DISPLAY, Build.DEVICE)
    UltraDiagnostics.updateVehicle(supported = supported)
    return if (supported) ZeekrVehicleData(context.applicationContext) else null
}

internal fun createUltraClimateDataSource(context: Context): UltraClimateDataSource? {
    val supported = ZeekrVehicleState.supported(Build.MODEL, Build.DISPLAY, Build.DEVICE)
    UltraDiagnostics.updateClimate(supported = supported)
    if (!supported) return null
    val bridge = ZeekrClimateBridge(context.applicationContext)
    bridge.start()
    return object : UltraClimateDataSource {
        override fun profile(): CarPlayVehicleProfile = bridge.profile()
        override fun reading(): CarClimateReading? = bridge.reading()
        override fun writeBack(): CarClimateWriteBack = bridge
        override fun setOnChanged(listener: ((CarClimateReading) -> Unit)?) {
            bridge.onChanged = listener
        }
        override fun awaitReady(timeoutMs: Long) {
            bridge.awaitInitialRead(timeoutMs)
        }
    }
}

/** Ultra data wiring for the integration line: vehicle provider + climate probe, or null off-profile. */
internal class ZeekrUltraData(
    val vehicle: ZeekrUltraVehicleDataProvider,
    val climate: ZeekrClimateProbe,
)

/**
 * Builds the Ultra providers around the already-created [source] so the vehicle provider
 * shares its CarSensor connection instead of binding a second one. Null when [source] is
 * not the Zeekr source (unsupported profile): declare no vehicle/climate data then.
 * The climate probe is not started here; call probe()/refresh() off the main thread.
 */
internal fun createZeekrUltraData(context: Context, source: VehicleDataSource?): ZeekrUltraData? {
    val zeekr = source as? ZeekrVehicleData ?: return null
    return ZeekrUltraData(zeekr.ultraVehicleData(), ZeekrClimateProbe(context.applicationContext))
}
