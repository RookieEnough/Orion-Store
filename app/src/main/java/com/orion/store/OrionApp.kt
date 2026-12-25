package com.orion.store

import android.app.Application
import android.os.Build
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.memory.MemoryCache
import coil3.request.allowRgb565
import coil3.request.crossfade
import com.orion.store.data.Device
import com.orion.store.data.Net
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.orion.store.ui.Store
import java.util.concurrent.TimeUnit

class OrionApp : Application(), SingletonImageLoader.Factory {
    override fun onCreate() {
        super.onCreate()
        // Before anything can read them: after process death Android restores the activity with saved state, which skips
        // the code path that used to create them, and the first settings read on start crashed the launch
        Store.init(this); com.orion.store.platform.Downloads.attach(this)
        com.orion.store.platform.OrionSounds.init(this)
        Net.init(this)
        Device.isTv = getSystemService(android.app.UiModeManager::class.java)?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
        val am = getSystemService(android.app.ActivityManager::class.java)
        Device.lowEnd = am.isLowRamDevice || android.app.ActivityManager.MemoryInfo().also(am::getMemoryInfo).totalMem < 4L * 1024 * 1024 * 1024
    }

    /** Remote images fade in, except in Lite (which also enables RGB565 for opaque images to cut RAM). Applies on the next start. */
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        Store.init(this); val perf = Store.settings.value.perf
        return ImageLoader.Builder(context).crossfade(if (perf == "lite") 0 else 150)
            .allowRgb565(perf == "lite")
            .memoryCache { MemoryCache.Builder().maxSizePercent(context, when (perf) { "lite" -> .14; "boost" -> .32; else -> .24 }).build() }
            // Images go through Orion's DNS fallback with a browser User-Agent so CDNs do not reject default OkHttp requests
            .components {
                if (Build.VERSION.SDK_INT >= 28) {
                    add(AnimatedImageDecoder.Factory())
                } else {
                    add(GifDecoder.Factory())
                }
                val imageClient by lazy {
                    Net.client.newBuilder()
                        .callTimeout(0, TimeUnit.MILLISECONDS)
                        .readTimeout(20, TimeUnit.SECONDS)
                        .addInterceptor { chain ->
                            val req = if (chain.request().header("User-Agent") == null) {
                                chain.request().newBuilder().header("User-Agent", Net.BROWSER_UA).build()
                            } else chain.request()
                            chain.proceed(req)
                        }
                        .build()
                }
                add(OkHttpNetworkFetcherFactory(callFactory = { imageClient }))
            }.build()
    }
}
