package io.github.kasuganobot.stream.ui.webview

import android.os.Handler
import android.os.Looper
import android.os.Process
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates lifecycle of activities running in the dedicated `android:process=":login"`
 * isolated WebView process. Once the last isolated activity finishes and IPC result delivery
 * settles, terminates the isolated process so 100% of Chromium/Blink/V8/Skia RAM (40–90 MiB)
 * is immediately returned to the OS while keeping the main player process completely WebView-free.
 */
internal object IsolatedProcessLifecycle {
    private const val PROCESS_EXIT_DELAY_MS = 350L
    private val activeActivities = AtomicInteger(0)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val killRunnable = Runnable {
        if (activeActivities.get() <= 0) {
            Process.killProcess(Process.myPid())
        }
    }

    fun onActivityCreated() {
        activeActivities.incrementAndGet()
        mainHandler.removeCallbacks(killRunnable)
    }

    fun onActivityDestroyed() {
        val remaining = activeActivities.updateAndGet { (it - 1).coerceAtLeast(0) }
        if (remaining == 0) {
            mainHandler.removeCallbacks(killRunnable)
            mainHandler.postDelayed(killRunnable, PROCESS_EXIT_DELAY_MS)
        }
    }
}
