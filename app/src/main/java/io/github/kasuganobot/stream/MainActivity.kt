package io.github.kasuganobot.stream

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RoomInputParser
import io.github.kasuganobot.stream.di.RealStreamUiBridge
import io.github.kasuganobot.stream.ui.PureStreamRootApp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val bridge: RealStreamUiBridge
        get() = (application as PureStreamApp).uiBridge

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        bridge.onApplyHighRefreshRate = { enabled ->
            applyPreferredHighRefreshRate(enabled)
        }
        bridge.onEnterPiP = {
            enterLivePictureInPicture()
        }
        bridge.onLaunchIntent = { installIntent ->
            startActivity(installIntent)
        }

        applyPreferredHighRefreshRate(bridge.preferences.value.highRefreshRate)

        // Keep Android 12-17 Auto-PiP PictureInPictureParams synced with active playback state
        lifecycleScope.launch {
            bridge.liveRoomState.collectLatest { state ->
                updateAutoPiPParams(
                    shouldAutoEnter = bridge.preferences.value.autoPiP &&
                        state.room != null &&
                        (state.isPlaying || state.isBuffering),
                    videoSize = state.videoSize
                )
            }
        }

        handleDeepLinkIntent(intent)

        setContent {
            PureStreamRootApp(bridge = bridge)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLinkIntent(intent)
    }

    private fun handleDeepLinkIntent(incoming: Intent?) {
        if (incoming == null) return
        val explicitPlatform = incoming.getStringExtra("platform")?.let { Platform.fromId(it) }
        val explicitRoomId = incoming.getStringExtra("room_id")
        if (explicitPlatform != null && !explicitRoomId.isNullOrBlank()) {
            bridge.requestExternalRoomNavigation(explicitPlatform, explicitRoomId)
            return
        }
        val dataString = incoming.dataString ?: incoming.getStringExtra(Intent.EXTRA_TEXT)
        if (!dataString.isNullOrBlank()) {
            RoomInputParser.parseUrlOrPrefixed(dataString)?.let { target ->
                bridge.requestExternalRoomNavigation(target.platform, target.roomId)
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val state = bridge.liveRoomState.value
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            bridge.preferences.value.autoPiP &&
            state.room != null &&
            (state.isPlaying || state.isBuffering)
        ) {
            enterLivePictureInPicture()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        bridge.setPictureInPictureState(isInPictureInPictureMode)
    }

    override fun onStart() {
        super.onStart()
        bridge.onAppForegrounded()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            bridge.onAppBackgrounded(inPiP = isInPictureInPictureMode)
        }
    }

    override fun onDestroy() {
        if (bridge.onApplyHighRefreshRate != null && !isChangingConfigurations) {
            bridge.onApplyHighRefreshRate = null
            bridge.onEnterPiP = null
            bridge.onLaunchIntent = null
        }
        super.onDestroy()
    }

    private fun buildPiPRational(videoSize: Pair<Int, Int>): Rational {
        val (w, h) = videoSize
        if (w > 0 && h > 0) {
            val ratio = w.toFloat() / h.toFloat()
            val clamped = ratio.coerceIn(0.42f, 2.38f)
            val num = (clamped * 1000f).toInt().coerceAtLeast(100)
            return Rational(num, 1000)
        }
        return Rational(16, 9)
    }

    private fun updateAutoPiPParams(shouldAutoEnter: Boolean, videoSize: Pair<Int, Int>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val builder = PictureInPictureParams.Builder()
                    .setAspectRatio(buildPiPRational(videoSize))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    builder.setAutoEnterEnabled(shouldAutoEnter)
                    builder.setSeamlessResizeEnabled(true)
                }
                setPictureInPictureParams(builder.build())
            } catch (_: Throwable) {
            }
        }
    }

    private fun enterLivePictureInPicture() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val state = bridge.liveRoomState.value
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(buildPiPRational(state.videoSize))
                    .apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            setSeamlessResizeEnabled(true)
                        }
                    }
                    .build()
                enterPictureInPictureMode(params)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Votes for the highest display refresh rate (120Hz / 144Hz / 165Hz) on Android 17 LTPO & multi-mode screens,
     * or drops back to 60Hz power-saving rate when toggled off (including single-physical-mode LTPO panels).
     */
    fun applyPreferredHighRefreshRate(enabled: Boolean) {
        val currentDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return

        val modes = currentDisplay.supportedModes
        val active = currentDisplay.mode
        val sameResModes = modes.filter {
            it.physicalWidth == active.physicalWidth && it.physicalHeight == active.physicalHeight
        }

        val params = window.attributes
        if (enabled) {
            val highest = sameResModes.maxByOrNull { it.refreshRate } ?: active
            params.preferredDisplayModeId = highest.modeId
            params.preferredRefreshRate = highest.refreshRate
        } else {
            val sixtyHzMode = sameResModes
                .filter { it.refreshRate <= 62f }
                .maxByOrNull { it.refreshRate }
            if (sixtyHzMode != null) {
                params.preferredDisplayModeId = sixtyHzMode.modeId
                params.preferredRefreshRate = sixtyHzMode.refreshRate
            } else {
                // Single physical LTPO mode (e.g. Android 17 120Hz panel supporting [120, 60, 40, 30, 24] render rates)
                params.preferredDisplayModeId = 0
                params.preferredRefreshRate = 60f
            }
        }
        window.attributes = params
    }
}
