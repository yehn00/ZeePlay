package com.shilapi.xcertplay.hud.zeekr

import android.os.Build
import android.os.Process

object HabProbe {
    @Volatile
    private var loaded = false

    @Synchronized
    fun probe(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "dl=skip reason=api_lt_29"
        if (!Process.is64Bit()) return "dl=skip reason=not_64bit"
        if ("arm64-v8a" !in Build.SUPPORTED_ABIS) return "dl=skip reason=not_arm64"
        if (!loaded) {
            try {
                System.loadLibrary("habprobe")
                loaded = true
            } catch (error: UnsatisfiedLinkError) {
                return "dl=load_err err=UnsatisfiedLinkError"
            } catch (error: Throwable) {
                return "dl=load_err err=${error.javaClass.simpleName}"
            }
        }
        return try {
            nativeProbe()
        } catch (error: UnsatisfiedLinkError) {
            "dl=call_err err=UnsatisfiedLinkError"
        } catch (error: Throwable) {
            "dl=call_err err=${error.javaClass.simpleName}"
        }
    }

    fun checkDimNaviService(): Int = try {
        val sm = Class.forName("android.os.ServiceManager")
        val getService = sm.getMethod("getService", String::class.java)
        if (getService.invoke(null, "DimNaviService") != null) 1 else 0
    } catch (_: Throwable) {
        -1
    }

    @JvmStatic
    private external fun nativeProbe(): String
}
