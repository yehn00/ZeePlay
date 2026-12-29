/*
 * DiPlay — Zeekr adaptation. GPLv3 (see LICENSE).
 *
 * The HAB frame region pushed to the windshield HUD on the Zeekr 001:
 * a 780x244 buffer. This is the buffer the vendor HUD channel accepts, not the
 * HUD display resolution (that is ZeekrDisplays.HUD_*).
 *
 * Geometry and channel verified against the shipped xcertplay 8295 build:
 *   setImageInfo(0x30c, 0xf4, 1)  -> 780 x 244
 *   hab_camera_open(0x6a6)        -> 1702
 */
package com.shilapi.xcertplay.hud.zeekr

object ZeekrHudRegion {
    const val WIDTH = 780           // 0x30c
    const val HEIGHT = 244          // 0xf4
    // x, y, w, h of the active area inside the buffer (full frame on the 001).
    val PROFILE = intArrayOf(0, 0, WIDTH, HEIGHT)

    /**
     * The value the vendor library forwards to hab_camera_open after habCreate.
     * The shipped 8295 client passes the constant 0 (the library picks the HUD
     * channel itself); 0x6a6 is what the library hard-codes internally.
     */
    const val HAB_CHANNEL_ARGUMENT = 0
    const val VENDOR_CHANNEL_HINT = 1702  // 0x6a6, diagnostic only
}