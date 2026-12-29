/*
 * ZeePlay — process-wide handle on the live CarPlay controller. GPLv3 (see LICENSE).
 *
 * Background components (the Zeekr media-centre service, a media key receiver) need
 * the controller that the activity owns, but they must not hold a strong reference
 * to it: the controller outlives activities but not the process, and a stale handle
 * would keep a torn-down session alive.
 *
 * The activity installs and clears the handle; everyone else reads it through a weak
 * reference and treats "gone" as "no session".
 */
package com.shilapi.xcertplay.orchestration

import java.lang.ref.WeakReference

object CarPlayHostBridge {

    @Volatile
    private var reference: WeakReference<CarPlayController>? = null

    /** Called when a controller starts serving a session. */
    fun install(controller: CarPlayController?) {
        reference = controller?.let { WeakReference(it) }
    }

    /** The controller if one is still alive, otherwise null. */
    fun controller(): CarPlayController? = reference?.get()
}
