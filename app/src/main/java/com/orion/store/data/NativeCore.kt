package com.orion.store.data

/** High-speed Rust NDK native bindings (`liborion_core.so`) for heavy computation routines.
 *  Includes automatic fallback to Kotlin if native loading is unavailable on an exotic target device or JVM test runner. */
object NativeCore {
    val isNativeLoaded: Boolean by lazy {
        try {
            System.loadLibrary("orion_core")
            isNativeAvailable()
        } catch (_: Throwable) {
            false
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
        } catch (_: Throwable) {
            fallback(url)
        }
    }

    /** Compares two version strings. Returns -1, 0, or 1. */
    fun compareVersionStrings(v1: String, v2: String, fallback: (String, String) -> Int): Int {
        if (!isNativeLoaded) return fallback(v1, v2)
        return try {
            compareVersions(v1, v2)
        } catch (_: Throwable) {
            fallback(v1, v2)
        }
    }
}
