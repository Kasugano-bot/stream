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

private const val MIB = 1024L * 1024L

// A vendor may grant a 256 MiB heap even on a 1 GiB projector. An unknown size is not low RAM.
internal fun limitedTvMemory(lowRam: Boolean, totalBytes: Long): Boolean =
    lowRam || totalBytes in 1L..1024L * MIB

internal fun imageMemoryBudgetBytes(memoryClassMb: Int, isTv: Boolean, lowRam: Boolean): Long {
    val heap = memoryClassMb.coerceAtLeast(64).toLong() * MIB
    if (!isTv) return (heap * 5 / 100).coerceIn(4 * MIB, 8 * MIB)
    if (lowRam) return 2 * MIB
    return (heap * 3 / 100).coerceIn(2 * MIB, 4 * MIB)
}

class PureStreamApp : Application(), SingletonImageLoader.Factory {

    lateinit var uiBridge: RealStreamUiBridge
        private set

    // A deep link can start playback without ever showing a cover. Memory trim
    // callbacks must not initialize Coil and open its disk cache in that case.
    @Volatile private var coverCache: MemoryCache? = null

    internal val lowMemoryTv by lazy {
        if (!BuildConfig.IS_TV) return@lazy false
        val am = getSystemService(ActivityManager::class.java) ?: return@lazy false
        val totalBytes = runCatching { ActivityManager.MemoryInfo().also(am::getMemoryInfo).totalMem }.getOrDefault(0L)
        limitedTvMemory(am.isLowRamDevice, totalBytes)
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isIsolatedWebViewProcess()) {
            // Dedicated `:login` process hosts Chromium WebView completely outside the main
            // player process. Skip DataStore / AppLog / RealStreamUiBridge / Coil initialization
            // to guarantee zero multi-process lock conflicts and immediate teardown after exit.
            val _ = runCatching { WebView.setDataDirectorySuffix("login_isolated") }
            return
        }
        AppLog.init(this)
        uiBridge = RealStreamUiBridge(this)
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val am = getSystemService(ActivityManager::class.java)
        val memoryBudgetBytes = imageMemoryBudgetBytes(
            am?.memoryClass ?: 192, BuildConfig.IS_TV, BuildConfig.IS_TV && lowMemoryTv
        )
        return ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { NetworkClientFactory.imageClient }))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(memoryBudgetBytes)
                    .build()
            }
            .memoryCacheMaxSizePercentWhileInBackground(0.0)
            .diskCache {
                // Prefer reloading from flash to retaining cover textures during playback.
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(if (BuildConfig.IS_TV) 64 * MIB else 192 * MIB)
                    .build()
            }
            .allowHardware(true)
            .allowRgb565(true)
            .bitmapFactoryMaxParallelism(if (BuildConfig.IS_TV) 1 else 2)
            .crossfade(!BuildConfig.IS_TV)
            .build()
            .also { coverCache = it.memoryCache }
    }

    /**
     * Proactively trims or clears Coil's memory bitmap/AHardwareBuffer cache when entering a
     * live stream or fullscreen mode, reclaiming feed cover textures immediately.
     */
    fun trimImageMemoryCache(targetBytes: Long) {
        if (isIsolatedWebViewProcess()) return
        val _ = runCatching {
            val cache = coverCache ?: return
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
            val cache = coverCache
            if (cache != null) {
                @Suppress("DEPRECATION")
                if (level >= TRIM_MEMORY_RUNNING_LOW) {
                    cache.clear()
                } else {
                    cache.trimToSize(cache.size / 2)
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
            coverCache?.clear()
        }
        if (::uiBridge.isInitialized) {
            @Suppress("DEPRECATION")
            uiBridge.onTrimMemory(TRIM_MEMORY_COMPLETE)
        }
    }

    companion object {
        internal fun isIsolatedWebViewProcess(): Boolean =
            !BuildConfig.IS_TV && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && runCatching { Application.getProcessName() }
                .getOrDefault("")
                .endsWith(":login")
    }
}
