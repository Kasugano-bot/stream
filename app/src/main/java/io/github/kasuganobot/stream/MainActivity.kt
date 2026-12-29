package io.github.kasuganobot.stream

import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Rational
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.RoomInputParser
import io.github.kasuganobot.stream.di.RealStreamUiBridge
import io.github.kasuganobot.stream.ui.DisplayRefreshPolicy
import io.github.kasuganobot.stream.ui.ForegroundActivationGate
import io.github.kasuganobot.stream.ui.PiPLifecycleAction
import io.github.kasuganobot.stream.ui.PiPLifecycleTracker
import io.github.kasuganobot.stream.ui.PiPPlaybackAction
import io.github.kasuganobot.stream.ui.PureStreamRootApp
import io.github.kasuganobot.stream.ui.pipPlaybackAction
import kotlin.math.abs
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val bridge: RealStreamUiBridge
        get() = (application as PureStreamApp).uiBridge

    private data class PiPParamsSnapshot(
        val shouldAutoEnter: Boolean,
        val videoSize: Pair<Int, Int>,
        val sourceRectHint: Rect?,
        val playbackAction: PiPPlaybackAction?,
        val roomSession: Long
    )

    private companion object {
        const val PIP_PLAY = "io.github.kasuganobot.stream.pip.PLAY"
        const val PIP_STOP = "io.github.kasuganobot.stream.pip.STOP"
        const val PIP_SESSION = "room_session"
    }

    // Activity-owned actions keep working after Stop releases the player and media service.
    private val pipPlaybackReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!isInPictureInPictureMode || bridge.readWindowBrightness !== brightnessReader) return
            if (intent.getLongExtra(PIP_SESSION, -1L) != bridge.activeRoomSessionToken) return
            val action = when (intent.action) {
                PIP_PLAY -> PiPPlaybackAction.PLAY
                PIP_STOP -> PiPPlaybackAction.STOP
                else -> return
            }
            val state = bridge.liveRoomState.value
            // A delayed or repeated system button press must never invert the new state.
            if (!state.isInPictureInPicture ||
                action != state.pipPlaybackAction(bridge.playerController.wantsActivePlayback.value)
            ) return
            bridge.playerController.monitor?.mediaControl(if (action == PiPPlaybackAction.PLAY) "pipPlay" else "pipStop")
            if (action == PiPPlaybackAction.PLAY && state.errorMessage != null) {
                bridge.reloadStream()
            } else {
                bridge.togglePlayStop()
            }
        }
    }

    private var lastAppliedPiPSnapshot: PiPParamsSnapshot? = null
    private val pipTracker = PiPLifecycleTracker()
    private val foregroundGate = ForegroundActivationGate()
    private val brightnessReader: () -> Float = { window.attributes.screenBrightness }
    private var userPresentReceiverRegistered: Boolean = false
    private val userPresentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT) {
                maybeActivateDeferredForeground()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        if (isInPictureInPictureMode) {
            dispatchPiPAction(
                pipTracker.onPictureInPictureModeChanged(
                    isInPiP = true,
                    lifecycleState = lifecycle.currentState,
                    isChangingConfigurations = false
                )
            )
        }

        ContextCompat.registerReceiver(
            this,
            pipPlaybackReceiver,
            IntentFilter(PIP_PLAY).apply { addAction(PIP_STOP) },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        bridge.readWindowBrightness = brightnessReader
        bridge.onEnterPiP = {
            enterLivePictureInPicture()
        }
        bridge.onLaunchIntent = { installIntent ->
            startActivity(installIntent)
        }

        // Reactively apply 3-state adaptive LTPO refresh rate policy only while visible
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                bridge.displayRefreshPolicy.collectLatest { policy ->
                    applyDisplayRefreshPolicy(policy)
                }
            }
        }

        // Keep Android 12-17 Auto-PiP PictureInPictureParams synced strictly on distinct playback/geometry changes
        // (eliminating Binder IPC when stopped or from chat & popularity ticks)
        lifecycleScope.launch {
            val autoPiPFlow = bridge.preferences
                .map { it.autoPiP }
                .distinctUntilChanged()
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    autoPiPFlow,
                    bridge.liveRoomState,
                    bridge.playerController.wantsActivePlayback,
                    bridge.videoBoundsInWindow
                ) { autoPiP, state, wantsPlayback, bounds ->
                    PiPParamsSnapshot(
                        shouldAutoEnter = autoPiP && state.canEnterPiP,
                        videoSize = state.videoSize,
                        sourceRectHint = bounds?.takeIf { state.canEnterPiP && !it.isEmpty },
                        playbackAction = state.pipPlaybackAction(wantsPlayback),
                        roomSession = bridge.activeRoomSessionToken
                    )
                }
                    .distinctUntilChanged()
                    .collectLatest { snapshot ->
                        if (snapshot != lastAppliedPiPSnapshot) {
                            try {
                                setPictureInPictureParams(buildPiPParams(snapshot))
                                lastAppliedPiPSnapshot = snapshot
                            } catch (_: IllegalStateException) {
                                // PiP can be unavailable on the current device or display.
                            } catch (_: IllegalArgumentException) {
                                // Window geometry can become stale during rotation.
                            }
                        }
                    }
            }
        }

        // Navigation restores the saved route. Consuming the original Intent again would
        // restart playback (or reopen a room the user has since left).
        if (savedInstanceState == null) handleDeepLinkIntent(intent)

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

    // Only gesture boundaries matter. Touching the portrait chat also cancels a pending step-down.
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> bridge.onWindowTouch(true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> bridge.onWindowTouch(false)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (bridge.readWindowBrightness === brightnessReader) bridge.playerController.monitor?.activity("userLeaveHint")
        val state = bridge.liveRoomState.value
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            bridge.preferences.value.autoPiP &&
            state.canEnterPiP
        ) {
            enterLivePictureInPicture()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (bridge.readWindowBrightness !== brightnessReader) return
        dispatchPiPAction(
            pipTracker.onPictureInPictureModeChanged(
                isInPiP = isInPictureInPictureMode,
                lifecycleState = lifecycle.currentState,
                isChangingConfigurations = isChangingConfigurations
            )
        )
    }

    override fun onStart() {
        super.onStart()
        val activateNow = foregroundGate.onStart(
            isInPiP = isInPictureInPictureMode,
            isInteractive = isDeviceInteractive(),
            isKeyguardLocked = isKeyguardLocked()
        )
        if (activateNow) {
            unregisterUserPresentReceiver()
            bridge.onAppForegrounded()
        } else if (foregroundGate.isActivationDeferred) {
            registerUserPresentReceiver()
        }
    }

    override fun onResume() {
        super.onResume()
        if (bridge.readWindowBrightness === brightnessReader) bridge.playerController.monitor?.activity("activityResume")
        maybeActivateDeferredForeground()
        dispatchPiPAction(pipTracker.onResume(isInPictureInPictureMode))
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            maybeActivateDeferredForeground()
        }
    }

    override fun onStop() {
        super.onStop()
        unregisterUserPresentReceiver()
        if (bridge.readWindowBrightness !== brightnessReader) return
        bridge.playerController.monitor?.activity(when {
            isChangingConfigurations -> "activityRecreating"
            isFinishing -> "activityFinishing"
            isInPictureInPictureMode -> "activityPipStop"
            else -> "activityStop"
        })
        bridge.onWindowTouch(false)
        val shouldNotifyBackground = foregroundGate.onStop(isChangingConfigurations)
        val action = pipTracker.onStop(isInPictureInPictureMode, isChangingConfigurations)
        if (action == PiPLifecycleAction.PIP_DISMISSED) {
            dispatchPiPAction(action)
        } else if (!isChangingConfigurations && (shouldNotifyBackground || isInPictureInPictureMode)) {
            bridge.onAppBackgrounded(inPiP = isInPictureInPictureMode && isDeviceInteractive())
            if (pipTracker.inPiPSession || pipTracker.pendingExitResolution) {
                window.decorView.post {
                    if (bridge.readWindowBrightness !== brightnessReader) return@post
                    dispatchPiPAction(
                        pipTracker.onPostStopSettleCheck(
                            isInPictureInPictureMode,
                            lifecycle.currentState,
                            isChangingConfigurations
                        )
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        unregisterReceiver(pipPlaybackReceiver)
        unregisterUserPresentReceiver()
        // An outgoing window must not detach a replacement Activity's callbacks.
        if (bridge.readWindowBrightness === brightnessReader) {
            bridge.onHostDestroyed(
                changingConfiguration = isChangingConfigurations,
                finishing = isFinishing,
                inPiP = isInPictureInPictureMode || pipTracker.inPiPSession || pipTracker.pendingExitResolution
            )
            bridge.readWindowBrightness = null
            bridge.onEnterPiP = null
            bridge.onLaunchIntent = null
        }
        pipTracker.reset()
        foregroundGate.reset()
        super.onDestroy()
    }

    private fun dispatchPiPAction(action: PiPLifecycleAction) {
        when (action) {
            PiPLifecycleAction.ENTERED_PIP -> bridge.onPictureInPictureEntered(isDeviceInteractive())
            PiPLifecycleAction.PIP_UI_EXITED_PENDING -> bridge.onPictureInPictureUiExitedPending()
            PiPLifecycleAction.PIP_EXPANDED -> {
                if (isDeviceInteractive()) bridge.onPictureInPictureExpanded()
                else bridge.onPictureInPictureUiExitedPending()
            }
            PiPLifecycleAction.PIP_DISMISSED -> {
                bridge.playerController.monitor?.activity("pipDismissed")
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                WindowCompat.getInsetsController(window, window.decorView)
                    .show(WindowInsetsCompat.Type.systemBars())
                bridge.onPictureInPictureDismissed()
            }
            PiPLifecycleAction.NONE -> Unit
        }
    }

    private fun maybeActivateDeferredForeground() {
        if (foregroundGate.onInteractiveSignal(
                isInPiP = isInPictureInPictureMode,
                isInteractive = isDeviceInteractive(),
                isKeyguardLocked = isKeyguardLocked()
            )
        ) {
            unregisterUserPresentReceiver()
            bridge.onAppForegrounded()
        }
    }

    private fun registerUserPresentReceiver() {
        if (userPresentReceiverRegistered) return
        val registered = runCatching {
            ContextCompat.registerReceiver(
                this,
                userPresentReceiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            true
        }.getOrDefault(false)
        userPresentReceiverRegistered = registered
    }

    private fun unregisterUserPresentReceiver() {
        if (!userPresentReceiverRegistered) return
        userPresentReceiverRegistered = false
        val _ = runCatching { unregisterReceiver(userPresentReceiver) }
    }

    private fun isDeviceInteractive(): Boolean {
        return getSystemService(PowerManager::class.java)?.isInteractive ?: true
    }

    private fun isKeyguardLocked(): Boolean {
        return getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: false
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

    private fun buildPiPParams(snapshot: PiPParamsSnapshot): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(buildPiPRational(snapshot.videoSize))
        snapshot.sourceRectHint?.let { builder.setSourceRectHint(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(snapshot.shouldAutoEnter)
            builder.setSeamlessResizeEnabled(true)
        }

        val action = snapshot.playbackAction?.let { command ->
            val play = command == PiPPlaybackAction.PLAY
            val icon = Icon.createWithResource(this, if (play) R.drawable.ic_pip_play else R.drawable.ic_pip_stop)
            val label = getString(if (play) R.string.pip_play else R.string.pip_stop)
            val intent = Intent(if (play) PIP_PLAY else PIP_STOP)
                .setPackage(packageName)
                .putExtra(PIP_SESSION, snapshot.roomSession)
            val pending = PendingIntent.getBroadcast(
                this, snapshot.roomSession.toInt(), intent, PendingIntent.FLAG_IMMUTABLE
            )
            RemoteAction(icon, label, label, pending)
        }
        val actions = listOfNotNull(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2
        ) {
            builder.setActions(actions, action)
        } else {
            builder.setActions(actions)
        }
        return builder.build()
    }

    private fun enterLivePictureInPicture() {
        val state = bridge.liveRoomState.value
        if (!state.canEnterPiP) return
        val action = state.pipPlaybackAction(bridge.playerController.wantsActivePlayback.value) ?: return
        val snapshot = PiPParamsSnapshot(
            shouldAutoEnter = bridge.preferences.value.autoPiP && state.canEnterPiP,
            videoSize = state.videoSize,
            sourceRectHint = bridge.videoBoundsInWindow.value?.takeUnless { it.isEmpty },
            playbackAction = action,
            roomSession = bridge.activeRoomSessionToken
        )
        try {
            enterPictureInPictureMode(buildPiPParams(snapshot))
        } catch (_: Exception) {
        }
    }

    /**
     * Applies the 3-state adaptive LTPO refresh rate policy:
     * - [DisplayRefreshPolicy.HIGH_120HZ]: Selects highest same-resolution display mode (120Hz / 144Hz / 165Hz).
     * - [DisplayRefreshPolicy.ADAPTIVE_VIDEO_60HZ]: 100% seamless-only LTPO step-down — ONLY switches
     *   `preferredDisplayModeId` if API 31+ `active.alternativeRefreshRates` confirms seamless switching
     *   (zero black blink on non-seamless dual-mode OLEDs!); otherwise keeps `preferredDisplayModeId = 0`
     *   and votes `preferredRefreshRate = 60f` for hardware VRR panels.
     * - [DisplayRefreshPolicy.SAVER_60HZ]: Explicit user 60Hz power-saving setting.
     */
    fun applyDisplayRefreshPolicy(policy: DisplayRefreshPolicy) {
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

        val targetModeId: Int
        val targetRefreshRate: Float

        when (policy) {
            DisplayRefreshPolicy.HIGH_120HZ -> {
                val highest = sameResModes.maxByOrNull { it.refreshRate } ?: active
                targetModeId = highest.modeId
                targetRefreshRate = highest.refreshRate
            }

            DisplayRefreshPolicy.ADAPTIVE_VIDEO_60HZ -> {
                val sixtyHzMode = sameResModes
                    .filter { it.refreshRate in 58f..62f }
                    .maxByOrNull { it.refreshRate }
                if (sixtyHzMode != null &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (sixtyHzMode.modeId == active.modeId ||
                        active.alternativeRefreshRates.any { abs(it - sixtyHzMode.refreshRate) < 1.0f })
                ) {
                    targetModeId = sixtyHzMode.modeId
                    targetRefreshRate = sixtyHzMode.refreshRate
                } else {
                    // Single-mode LTPO VRR panel OR non-seamless dual-mode OLED:
                    // never switch physical modeId (zero black blink), vote 60fps render rate instead.
                    targetModeId = 0
                    targetRefreshRate = 60f
                }
            }

            DisplayRefreshPolicy.SAVER_60HZ -> {
                val sixtyHzMode = sameResModes
                    .filter { it.refreshRate in 50f..62f }
                    .maxByOrNull { it.refreshRate }
                if (sixtyHzMode != null) {
                    targetModeId = sixtyHzMode.modeId
                    targetRefreshRate = sixtyHzMode.refreshRate
                } else {
                    targetModeId = 0
                    targetRefreshRate = 60f
                }
            }
        }

        val params = window.attributes
        if (params.preferredDisplayModeId != targetModeId ||
            abs(params.preferredRefreshRate - targetRefreshRate) > 0.05f
        ) {
            params.preferredDisplayModeId = targetModeId
            params.preferredRefreshRate = targetRefreshRate
            window.attributes = params
        }
    }
}
