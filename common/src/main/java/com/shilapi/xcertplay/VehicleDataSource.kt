package com.shilapi.xcertplay

import com.shilapi.xcertplay.airplay.UltraVehicleDataSource
import com.shilapi.xcertplay.transport.VehicleSpeedSource
import com.shilapi.xcertplay.transport.VehicleStatusProvider

/** Vehicle-app line labels for the Ultra vehicle data, in the driver's language. */
internal data class UltraVehicleLabels(
    val battery: String,
    val range: String,
    val speed: String,
    val gear: String,
)

/** Optional edition-specific, read-only data. All accessors return cached data without vendor RPC. */
internal interface VehicleDataSource : AutoCloseable {
    fun speed(): VehicleSpeedSource
    val battery: VehicleStatusProvider
    fun warmUp()
    fun diagnostic(): String
    /** null means unknown/unavailable; callers must never turn it into parked=true. */
    fun parked(): Boolean?

    /**
     * Read-only vehicle data for the CarPlay Ultra experiment, sharing this source's
     * car connection. Null (the default) declares no Ultra vehicle data at all.
     */
    fun ultraVehicleData(labels: UltraVehicleLabels): UltraVehicleDataSource? = null
}
