package io.github.kasuganobot.stream

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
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
                    .maxSizePercent(context, 0.22)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(96L * 1024L * 1024L)
                    .build()
            }
            .crossfade(true)
            .build()
    }

    companion object {
        lateinit var instance: PureStreamApp
            private set
    }
}
