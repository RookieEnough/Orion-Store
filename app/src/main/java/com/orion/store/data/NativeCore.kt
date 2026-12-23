package com.orion.store.data

import android.util.Log

/** High-speed Rust NDK native bindings (`liborion_core.so`) for heavy computation routines.
 *  Includes automatic fallback to Kotlin if native loading is unavailable on an exotic target device. */
object NativeCore {
    private const val TAG = "OrionNativeCore"

    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    init {
        try {
            System.loadLibrary("orion_core")
            isNativeLoaded = isNativeAvailable()
            Log.i(TAG, "Native Rust core (liborion_core.so) successfully loaded. Native active: $isNativeLoaded")
        } catch (t: Throwable) {
            isNativeLoaded = false
            Log.w(TAG, "Native Rust library (liborion_core.so) unavailable on this device. Using Kotlin fallback.", t)
        }
    }

    @JvmStatic
    private external fun isNativeAvailable(): Boolean

    @JvmStatic
    private external fun explainRejectedImageLink(url: String?): String?

    @JvmStatic
    private external fun compareVersions(v1: String, v2: String): Int

    /** Validates an image or GIF URL. Uses compiled Rust engine if available, falling back to Kotlin logic. */
    fun validateImageLink(url: String?, fallback: (String?) -> String?): String? {
        if (!isNativeLoaded) return fallback(url)
        return try {
            explainRejectedImageLink(url)
        } catch (t: Throwable) {
            Log.w(TAG, "Native explainRejectedImageLink failed, falling back to Kotlin", t)
            fallback(url)
        }
    }

    /** Compares two version strings. Returns -1, 0, or 1. */
    fun compareVersionStrings(v1: String, v2: String, fallback: (String, String) -> Int): Int {
        if (!isNativeLoaded) return fallback(v1, v2)
        return try {
            compareVersions(v1, v2)
        } catch (t: Throwable) {
            Log.w(TAG, "Native compareVersions failed, falling back to Kotlin", t)
            fallback(v1, v2)
        }
    }
}
