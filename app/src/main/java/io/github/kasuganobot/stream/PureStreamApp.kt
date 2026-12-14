package io.github.kasuganobot.stream

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.bitmapFactoryMaxParallelism
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.memoryCacheMaxSizePercentWhileInBackground
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowHardware
import coil3.request.crossfade
import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.network.NetworkClientFactory
import io.github.kasuganobot.stream.di.RealStreamUiBridge

class PureStreamApp : Application(), SingletonImageLoader.Factory {

    lateinit var uiBridge: RealStreamUiBridge
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppLog.init(this)
        uiBridge = RealStreamUiBridge(this)
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        return ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { NetworkClientFactory.apiClient }))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(this@PureStreamApp, 0.14)
                    .build()
            }
            .memoryCacheMaxSizePercentWhileInBackground(0.20)
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(96L * 1024L * 1024L)
                    .build()
            }
            .allowHardware(true)
            .bitmapFactoryMaxParallelism(4)
            .crossfade(true)
            .build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val _ = runCatching {
            val cache = SingletonImageLoader.get(this).memoryCache
            if (cache != null) {
                @Suppress("DEPRECATION")
                when {
                    level >= TRIM_MEMORY_BACKGROUND ||
                        level == TRIM_MEMORY_RUNNING_CRITICAL -> {
                        cache.clear()
                    }
                    level >= TRIM_MEMORY_UI_HIDDEN ||
                        level >= TRIM_MEMORY_RUNNING_LOW -> {
                        cache.trimToSize(cache.size / 2)
                    }
                }
            }
        }
        if (::uiBridge.isInitialized) {
            uiBridge.onTrimMemory(level)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        val _ = runCatching {
            SingletonImageLoader.get(this).memoryCache?.clear()
        }
        if (::uiBridge.isInitialized) {
            @Suppress("DEPRECATION")
            uiBridge.onTrimMemory(TRIM_MEMORY_COMPLETE)
        }
    }

    companion object {
        lateinit var instance: PureStreamApp
            private set
    }
}
