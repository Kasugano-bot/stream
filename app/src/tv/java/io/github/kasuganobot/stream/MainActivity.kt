package io.github.kasuganobot.stream

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RoomInputParser
import io.github.kasuganobot.stream.tv.TvApp

/** Separate window policy for TV. Keep the shared notification target and deep links. */
class MainActivity : ComponentActivity() {
    private val bridge get() = (application as PureStreamApp).uiBridge
    private val brightnessReader: () -> Float = { window.attributes.screenBrightness }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        bridge.readWindowBrightness = brightnessReader
        if (savedInstanceState == null) handleIntent(intent)
        setContent { TvApp(bridge, onExit = ::finish) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        val platform = intent.getStringExtra("platform")?.let(Platform::fromId)
        val id = intent.getStringExtra("room_id")?.trim()
        if (platform != null && !id.isNullOrEmpty()) {
            bridge.requestExternalRoomNavigation(platform, id)
            return
        }
        val link = intent.dataString ?: intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        RoomInputParser.parseUrlOrPrefixed(link)?.let {
            bridge.requestExternalRoomNavigation(it.platform, it.roomId)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            WindowCompat.getInsetsController(window, window.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    override fun onStart() {
        super.onStart()
        bridge.onAppForegrounded()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && bridge.readWindowBrightness === brightnessReader) {
            bridge.onAppBackgrounded(inPiP = false)
        }
    }

    override fun onDestroy() {
        if (bridge.readWindowBrightness === brightnessReader) {
            bridge.onHostDestroyed(isChangingConfigurations, isFinishing, inPiP = false)
            bridge.readWindowBrightness = null
        }
        super.onDestroy()
    }
}
