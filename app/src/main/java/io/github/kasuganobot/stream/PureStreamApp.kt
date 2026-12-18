package io.github.kasuganobot.stream

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.webkit.WebView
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
import coil3.request.allowRgb565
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
        if (isIsolatedWebViewProcess()) {
            // Dedicated `:login` process hosts Chromium WebView completely outside the main
            // player process. Skip DataStore / AppLog / RealStreamUiBridge / Coil initialization
            // to guarantee zero multi-process lock conflicts and immediate teardown after exit.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { WebView.setDataDirectorySuffix("login_isolated") }
            }
            return
        }
        AppLog.init(this)
        uiBridge = RealStreamUiBridge(this)
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val memoryBudgetBytes = computeCompactImageMemoryCacheBytes()
        return ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { NetworkClientFactory.apiClient }))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(memoryBudgetBytes)
                    .build()
            }
            .memoryCacheMaxSizePercentWhileInBackground(0.0)
            .diskCache {
                // Trade local disk cache (192 MiB) for tiny RAM residency: feed covers reload
                // from local flash in <10 ms after being trimmed during live playback.
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(IMAGE_DISK_CACHE_MAX_BYTES)
                    .build()
            }
            .allowHardware(true)
            .allowRgb565(true)
            .bitmapFactoryMaxParallelism(2)
            .crossfade(true)
            .build()
    }

    private fun computeCompactImageMemoryCacheBytes(): Long {
        val am = getSystemService(ActivityManager::class.java)
        val memClassMb = (am?.memoryClass ?: 192).coerceAtLeast(64)
        val fivePercent = memClassMb.toLong() * 1024L * 1024L * 5L / 100L
        return fivePercent.coerceIn(IMAGE_MEM_CACHE_MIN_BYTES, IMAGE_MEM_CACHE_MAX_BYTES)
    }

    /**
     * Proactively trims or clears Coil's memory bitmap/AHardwareBuffer cache when entering a
     * live stream or fullscreen mode, reclaiming feed cover textures immediately.
     */
    fun trimImageMemoryCache(targetBytes: Long) {
        if (isIsolatedWebViewProcess()) return
        runCatching {
            val cache = SingletonImageLoader.get(this).memoryCache ?: return
            if (targetBytes <= 0L) {
                cache.clear()
            } else {
                cache.trimToSize(targetBytes)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (isIsolatedWebViewProcess()) return
        val _ = runCatching {
            val cache = SingletonImageLoader.get(this).memoryCache
            if (cache != null) {
                @Suppress("DEPRECATION")
                when {
                    level >= TRIM_MEMORY_UI_HIDDEN ||
                        level >= TRIM_MEMORY_RUNNING_LOW -> {
                        cache.clear()
                    }
                    else -> {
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
        if (isIsolatedWebViewProcess()) return
        val _ = runCatching {
            SingletonImageLoader.get(this).memoryCache?.clear()
        }
        if (::uiBridge.isInitialized) {
            @Suppress("DEPRECATION")
            uiBridge.onTrimMemory(TRIM_MEMORY_COMPLETE)
        }
    }

    companion object {
        private const val IMAGE_MEM_CACHE_MIN_BYTES = 4L * 1024L * 1024L
        private const val IMAGE_MEM_CACHE_MAX_BYTES = 8L * 1024L * 1024L
        private const val IMAGE_DISK_CACHE_MAX_BYTES = 192L * 1024L * 1024L

        lateinit var instance: PureStreamApp
            private set

        internal fun isIsolatedWebViewProcess(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
            return runCatching { Application.getProcessName() }
                .getOrDefault("")
                .endsWith(":login")
        }
    }
}
