package io.github.kasuganobot.stream.player

import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import io.github.kasuganobot.stream.BuildConfig
import io.github.kasuganobot.stream.MainActivity
import io.github.kasuganobot.stream.R
import io.github.kasuganobot.stream.core.log.AppLog
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * [ForwardingPlayer] adapter wrapping [StreamPlayerController]'s active [ExoPlayer] for
 * [MediaSession] and Android 13–17 System UI media controls:
 * - Routes `play()` / `pause()` / `setPlayWhenReady()` through [StreamPlayerController] so
 *   post-pause >= 4.5s live-edge resync and stall watchdogs remain 100% consistent.
 * - Routes `stop()` to [onCloseRoom] so dismissing/stopping the media card cleanly closes the room.
 * - Strips all `COMMAND_SEEK_*` commands so Android 13–17 renders a clean non-seekable Live card.
 */
@OptIn(UnstableApi::class)
class LiveSessionForwardingPlayer(
    val delegateExoPlayer: ExoPlayer,
    private val playerController: StreamPlayerController,
    private val onCloseRoom: () -> Unit
) : ForwardingPlayer(delegateExoPlayer) {

    private val sessionListeners = CopyOnWriteArraySet<Player.Listener>()

    override fun addListener(listener: Player.Listener) {
        sessionListeners.add(listener)
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        sessionListeners.remove(listener)
        super.removeListener(listener)
    }

    override fun play() {
        playerController.setPlaybackFromMediaControl(true)
    }

    override fun pause() {
        playerController.setPlaybackFromMediaControl(false)
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) {
            play()
        } else {
            pause()
        }
    }

    override fun stop() {
        onCloseRoom()
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        // Ignore external speed/pitch override requests; live-edge catch-up speed is owned internally.
    }

    override fun setPlaybackSpeed(speed: Float) {
        // Ignore external speed override requests; live-edge catch-up speed is owned internally.
    }

    override fun release() {
        // Underlying ExoPlayer lifecycle is owned exclusively by StreamPlayerController.
    }

    override fun getAvailableCommands(): Player.Commands {
        return super.getAvailableCommands()
            .buildUpon()
            .removeAll(
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SET_SPEED_AND_PITCH
            )
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_STOP,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_METADATA
            )
            .build()
    }

    override fun isCommandAvailable(command: Int): Boolean {
        return when (command) {
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SET_SPEED_AND_PITCH -> false
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_STOP -> true
            else -> super.isCommandAvailable(command)
        }
    }

    override fun isCurrentMediaItemSeekable(): Boolean = false

    override fun isCurrentMediaItemLive(): Boolean = true

    override fun getMediaMetadata(): MediaMetadata {
        return playerController.buildCurrentMediaMetadata()
    }

    override fun getCurrentMediaItem(): MediaItem? {
        val base = super.getCurrentMediaItem() ?: return null
        val metadata = playerController.buildCurrentMediaMetadata()
        return if (base.mediaMetadata == metadata) {
            base
        } else {
            base.buildUpon().setMediaMetadata(metadata).build()
        }
    }

    internal fun notifyMetadataChanged() {
        val metadata = getMediaMetadata()
        for (listener in sessionListeners) {
            listener.onMediaMetadataChanged(metadata)
        }
    }
}

/**
 * Coordinates Android 16/17 (`targetSdk = 37`) zero-crash lifecycle of [LivePlaybackService]:
 * - Starts FGS ONLY when `backgroundPlay && roomActive && exoPlayer != null && wantsActivePlayback && !isAudioFocusInterrupted`
 *   AND `playerController.isHostInForeground.value == true` (never calls `startForegroundService()` from background!).
 * - Keeps an already-started FGS & [MediaSession] alive across transient audio-focus interruptions
 *   (`isAudioFocusInterrupted`) and background pauses (`!isHostInForeground`) per [shouldKeepServiceRunning],
 *   including a short foreground resume window for headset controls. Explicit stop, leaving the
 *   room, disabling background playback, and task removal do not retain the service.
 */
class LivePlaybackServiceController(
    context: Context,
    val playerController: StreamPlayerController,
    backgroundPlayFlow: Flow<Boolean>? = null,
    roomActiveFlow: Flow<Boolean>? = null,
    initialBackgroundPlay: Boolean = true,
    initialRoomActive: Boolean = false,
    private val onCloseRoom: () -> Unit = { playerController.stop() },
    scope: CoroutineScope? = null
) {
    private val appContext: Context = context.applicationContext ?: context
    private val ownsScope: Boolean = scope == null
    private val controllerScope: CoroutineScope =
        scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _backgroundPlayEnabled = MutableStateFlow(initialBackgroundPlay)
    private val _roomActive = MutableStateFlow(initialRoomActive)
    @Volatile
    private var released: Boolean = false

    init {
        activeController = this

        if (backgroundPlayFlow != null) {
            controllerScope.launch {
                backgroundPlayFlow.collect { enabled ->
                    _backgroundPlayEnabled.value = enabled
                }
            }
        }
        if (roomActiveFlow != null) {
            controllerScope.launch {
                roomActiveFlow.collect { active ->
                    _roomActive.value = active
                }
            }
        }

        controllerScope.launch {
            combine(
                combine(_backgroundPlayEnabled, _roomActive, playerController.mediaResumeWindow) { bg, room, _ ->
                    bg to room
                },
                combine(
                    playerController.exoPlayer,
                    playerController.wantsActivePlayback,
                    playerController.isAudioFocusInterrupted,
                    playerController.isAwaitingAudioFocusResume
                ) { exo, wantsPlay, interrupted, awaitingFocusResume ->
                    PlayerFocusSnapshot(
                        exo = exo,
                        wantsPlay = wantsPlay,
                        interrupted = interrupted,
                        awaitingFocusResume = awaitingFocusResume
                    )
                },
                combine(
                    playerController.isHostInForeground,
                    playerController.playerError,
                    playerController.isPlaying,
                    playerController.isBuffering,
                    playerController.isAwaitingNetworkRestore
                ) { hostInForeground, playerError, isPlaying, isBuffering, awaitingNetworkRestore ->
                    PlayerRuntimeSnapshot(
                        hostInForeground = hostInForeground,
                        hasError = playerError != null,
                        isPlaying = isPlaying,
                        isBuffering = isBuffering,
                        awaitingNetworkRestore = awaitingNetworkRestore
                    )
                }
            ) { (bg, room), focus, runtime ->
                val exo = focus.exo
                val awaitingFocusResume = focus.awaitingFocusResume || (focus.interrupted && focus.wantsPlay)
                val awaitingNetworkRestore = runtime.awaitingNetworkRestore
                val isEndedWithoutRecovery = exo != null &&
                    exo.playbackState == Player.STATE_ENDED &&
                    !runtime.isBuffering &&
                    !runtime.isPlaying &&
                    !awaitingFocusResume &&
                    !awaitingNetworkRestore
                ServiceStateSnapshot(
                    bg = bg,
                    room = room,
                    hasExo = exo != null,
                    wantsPlay = focus.wantsPlay,
                    interrupted = focus.interrupted,
                    hostInForeground = runtime.hostInForeground,
                    hasError = runtime.hasError,
                    isEndedWithoutRecovery = isEndedWithoutRecovery
                )
            }.collect { snap ->
                syncServiceLifecycle(snap)
            }
        }
    }

    private data class PlayerFocusSnapshot(
        val exo: ExoPlayer?,
        val wantsPlay: Boolean,
        val interrupted: Boolean,
        val awaitingFocusResume: Boolean
    )

    private data class PlayerRuntimeSnapshot(
        val hostInForeground: Boolean,
        val hasError: Boolean,
        val isPlaying: Boolean,
        val isBuffering: Boolean,
        val awaitingNetworkRestore: Boolean
    )

    private data class ServiceStateSnapshot(
        val bg: Boolean,
        val room: Boolean,
        val hasExo: Boolean,
        val wantsPlay: Boolean,
        val interrupted: Boolean,
        val hostInForeground: Boolean,
        val hasError: Boolean,
        val isEndedWithoutRecovery: Boolean
    )

    fun setBackgroundPlayEnabled(enabled: Boolean) {
        _backgroundPlayEnabled.value = enabled
    }

    fun setRoomActive(active: Boolean) {
        _roomActive.value = active
    }

    private fun isEndedWithoutActiveRecovery(exo: ExoPlayer?): Boolean {
        val state = exo?.playbackState ?: return false
        val awaitingFocusResume = playerController.isAwaitingAudioFocusResume.value ||
            (playerController.isAudioFocusInterrupted.value && playerController.wantsActivePlayback.value)
        val awaitingNetworkRestore = playerController.isAwaitingNetworkRestore.value
        return state == Player.STATE_ENDED &&
            !playerController.isBuffering.value &&
            !playerController.isPlaying.value &&
            !awaitingFocusResume &&
            !awaitingNetworkRestore
    }

    fun shouldKeepServiceRunning(): Boolean {
        val exo = playerController.exoPlayer.value
        val awaitingNetworkRestore = playerController.isAwaitingNetworkRestore.value
        val keepForBackgroundNetworkRestore =
            awaitingNetworkRestore && !playerController.isHostInForeground.value
        if (released ||
            !_backgroundPlayEnabled.value ||
            !_roomActive.value ||
            exo == null ||
            (playerController.playerError.value != null && !keepForBackgroundNetworkRestore) ||
            isEndedWithoutActiveRecovery(exo)
        ) {
            return false
        }
        // Keep an already-started FGS & MediaSession alive across transient audio-focus interruptions
        // (phone calls / notification chimes, including mid-call live EOF awaiting focus gain),
        // recoverable background network outages awaiting connectivity restore, and background
        // lockscreen/Bluetooth headset pauses so post-call / post-outage / Bluetooth resume works
        // while screen-off under Android 16/17 FGS rules.
        return playerController.wantsActivePlayback.value ||
            playerController.mediaResumeWindow.value ||
            playerController.isAudioFocusInterrupted.value ||
            playerController.isAwaitingAudioFocusResume.value ||
            keepForBackgroundNetworkRestore ||
            !playerController.isHostInForeground.value
    }

    /** Destruction of a stopped window is distinct from a user closing the task or PiP. */
    internal fun ownsBackgroundPlayback(): Boolean =
        activeController === this && (LivePlaybackService.isForegroundActive || serviceStartInFlight) &&
            !playerController.isHostInForeground.value && shouldKeepServiceRunning()

    internal fun closeRoomFromMediaControl() {
        playerController.monitor?.service("mediaStop")
        onCloseRoom()
    }

    internal fun onTaskRemovedFromRecents() {
        _roomActive.value = false
        onCloseRoom()
    }

    private fun syncServiceLifecycle(snap: ServiceStateSnapshot) {
        if (released) return
        val isActiveOrStarting = serviceRunning || serviceStartInFlight
        if (isActiveOrStarting) {
            // Use the same current values as the service observer. Pausing updates several
            // flows together, and an intermediate combined snapshot can otherwise stop it.
            if (shouldKeepServiceRunning()) {
                LivePlaybackService.activeInstance?.refreshSessionAndNotification()
            } else {
                stopServiceIfActive()
            }
            return
        }

        val shouldStartFresh = snap.bg &&
            snap.room &&
            snap.hasExo &&
            !snap.hasError &&
            !snap.isEndedWithoutRecovery &&
            snap.wantsPlay &&
            !snap.interrupted
        if (!shouldStartFresh) return
        if (!snap.hostInForeground) {
            // Android 12-17 FGS safety: never attempt startForegroundService() while host is in background
            return
        }
        try {
            serviceStartInFlight = true
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, LivePlaybackService::class.java)
            )
        } catch (e: IllegalStateException) {
            playerController.monitor?.service("serviceRejected")
            serviceStartInFlight = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                AppLog.w("LiveFGS", "FGS start disallowed by OS background policy: ${e.message}")
            } else {
                AppLog.w("LiveFGS", "IllegalStateException starting LivePlaybackService: ${e.message}")
            }
        } catch (t: Throwable) {
            playerController.monitor?.service("serviceFailed")
            serviceStartInFlight = false
            AppLog.w("LiveFGS", "Failed to start LivePlaybackService: ${t.message}")
        }
    }

    private fun stopServiceIfActive() {
        if (serviceStartInFlight && !LivePlaybackService.isForegroundActive) {
            // Let pending onStartCommand complete its mandatory synchronous ServiceCompat.startForeground(...)
            // first; it immediately checks shouldKeepServiceRunning() == false and stops cleanly without FGS crash.
            return
        }
        if (serviceRunning || LivePlaybackService.activeInstance != null) {
            playerController.monitor?.service("serviceStopRequested")
            serviceRunning = false
            serviceStartInFlight = false
            LivePlaybackService.activeInstance?.let { svc ->
                try {
                    ServiceCompat.stopForeground(svc, ServiceCompat.STOP_FOREGROUND_REMOVE)
                } catch (_: Throwable) {
                }
            }
            try {
                appContext.stopService(Intent(appContext, LivePlaybackService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        stopServiceIfActive()
        if (activeController === this) {
            activeController = null
        }
        if (ownsScope) {
            controllerScope.cancel()
        }
    }

    companion object {
        @Volatile
        internal var activeController: LivePlaybackServiceController? = null

        @Volatile
        private var serviceStartInFlight: Boolean = false

        @Volatile
        private var serviceRunning: Boolean = false

        internal fun onServiceEnteredForeground() {
            serviceStartInFlight = false
            serviceRunning = true
        }

        internal fun onServiceDestroyed() {
            serviceStartInFlight = false
            serviceRunning = false
        }
    }
}

/**
 * Android 16/17 (`targetSdk = 37`) `mediaPlayback` Foreground Service hosting PureStream's
 * [MediaSession] and `MediaStyle` transport notification for background / screen-off live audio.
 */
@OptIn(UnstableApi::class)
class LivePlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var observedController: StreamPlayerController? = null
    private var mediaSession: MediaSession? = null
    private var forwardingPlayer: LiveSessionForwardingPlayer? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeInstance = this
        ensureNotificationChannel()
        syncMediaSessionWithCurrentPlayer()

        // Android 12-17 strict FGS contract: unconditionally promote to foreground synchronously
        // on the very first execution path BEFORE checking stop conditions or handling actions!
        val foregroundServiceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildPlaybackNotification(),
            foregroundServiceType
        )
        isForegroundActive = true
        LivePlaybackServiceController.onServiceEnteredForeground()

        val controller = LivePlaybackServiceController.activeController
        controller?.playerController?.monitor?.service("serviceStarted")
        when (intent?.action) {
            ACTION_PLAY -> controller?.playerController?.setPlaybackFromMediaControl(true)
            ACTION_PAUSE -> controller?.playerController?.setPlaybackFromMediaControl(false)
            ACTION_STOP_CLOSE_ROOM -> controller?.closeRoomFromMediaControl()
        }

        if (controller == null || !controller.shouldKeepServiceRunning()) {
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }

        ensureStateObservers(controller)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        LivePlaybackServiceController.activeController?.playerController?.monitor?.service("serviceTimeout")
        AppLog.w("LiveFGS", "LivePlaybackService onTimeout(startId=$startId)")
        stopForegroundAndSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        LivePlaybackServiceController.activeController?.playerController?.monitor?.service("serviceTimeout")
        AppLog.w("LiveFGS", "LivePlaybackService onTimeout(startId=$startId, fgsType=$fgsType)")
        stopForegroundAndSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        AppLog.i("LiveFGS", "App task swiped from Recents; stopping background live stream")
        LivePlaybackServiceController.activeController?.playerController?.monitor?.service("taskRemoved")
        LivePlaybackServiceController.activeController?.onTaskRemovedFromRecents()
        stopForegroundAndSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isForegroundActive = false
        LivePlaybackServiceController.activeController?.playerController?.monitor?.service("serviceDestroyed")
        observerJob?.cancel()
        observerJob = null
        observedController = null
        serviceScope.cancel()
        releaseMediaSession()
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        if (activeInstance === this) {
            activeInstance = null
        }
        LivePlaybackServiceController.onServiceDestroyed()
        super.onDestroy()
    }

    internal fun refreshSessionAndNotification() {
        if (!isForegroundActive) return
        val controller = LivePlaybackServiceController.activeController
        if (controller == null || !controller.shouldKeepServiceRunning()) {
            stopForegroundAndSelf()
            return
        }
        syncMediaSessionWithCurrentPlayer()
        updateForegroundNotification()
    }

    private fun ensureStateObservers(controller: LivePlaybackServiceController) {
        val pc = controller.playerController
        if (observerJob?.isActive == true && observedController === pc) return
        observerJob?.cancel()
        observedController = pc
        observerJob = serviceScope.launch {
            launch {
                pc.exoPlayer.collect { exo ->
                    if (!controller.shouldKeepServiceRunning() || exo == null) {
                        stopForegroundAndSelf()
                    } else {
                        syncMediaSessionWithCurrentPlayer()
                        updateForegroundNotification()
                    }
                }
            }
            launch {
                pc.roomMetadata.collect {
                    forwardingPlayer?.notifyMetadataChanged()
                    if (isForegroundActive && controller.shouldKeepServiceRunning()) {
                        updateForegroundNotification()
                    }
                }
            }
            launch {
                combine(
                    combine(
                        pc.isPlaying,
                        pc.isBuffering,
                        pc.currentStream,
                        pc.playerError
                    ) { _, _, _, _ -> Unit },
                    combine(
                        pc.wantsActivePlayback,
                        pc.isAudioFocusInterrupted,
                        pc.isAwaitingAudioFocusResume,
                        pc.isAwaitingNetworkRestore,
                        pc.isHostInForeground
                    ) { _, _, _, _, _ -> Unit }
                ) { _, _ -> Unit }.collect {
                    if (!controller.shouldKeepServiceRunning()) {
                        stopForegroundAndSelf()
                    } else if (isForegroundActive) {
                        updateForegroundNotification()
                    }
                }
            }
        }
    }

    private fun syncMediaSessionWithCurrentPlayer() {
        val controller = LivePlaybackServiceController.activeController ?: return
        val pc = controller.playerController
        val currentExo = pc.exoPlayer.value ?: return

        val existingWrapper = forwardingPlayer
        val existingSession = mediaSession
        if (existingSession != null && existingWrapper != null && existingWrapper.delegateExoPlayer === currentExo) {
            return
        }

        val nextWrapper = LiveSessionForwardingPlayer(
            delegateExoPlayer = currentExo,
            playerController = pc,
            onCloseRoom = { controller.closeRoomFromMediaControl() }
        )
        forwardingPlayer = nextWrapper

        if (existingSession == null) {
            mediaSession = MediaSession.Builder(this, nextWrapper)
                .setId("purestream_live_${SESSION_ID_SEQ.incrementAndGet()}")
                .setSessionActivity(buildContentPendingIntent())
                .build()
        } else {
            existingSession.player = nextWrapper
        }
    }

    private fun releaseMediaSession() {
        forwardingPlayer = null
        val oldSession = mediaSession
        mediaSession = null
        if (oldSession != null) {
            try {
                oldSession.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun stopForegroundAndSelf() {
        isForegroundActive = false
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    // Only the phone manifest registers this media-session service and declares the permission.
    @SuppressLint("NotificationPermission")
    private fun updateForegroundNotification() {
        if (BuildConfig.IS_TV || !isForegroundActive) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        try {
            nm.notify(NOTIFICATION_ID, buildPlaybackNotification())
        } catch (_: Throwable) {
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "直播后台播放",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持直播间后台与熄屏音频持续播放"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildContentPendingIntent(): PendingIntent {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildServiceActionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val actionIntent = Intent(this, LivePlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            actionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildPlaybackNotification(): Notification {
        val controller = LivePlaybackServiceController.activeController
        val pc = controller?.playerController
        val meta = pc?.roomMetadata?.value
        val stream = pc?.currentStream?.value
        val appLabel = getString(R.string.app_name)

        val title = meta?.title?.takeIf { it.isNotBlank() }
            ?: stream?.let { "${it.platform.shortName} 直播间 #${it.roomId}" }
            ?: appLabel
        val subtitle = meta?.subtitle?.takeIf { it.isNotBlank() }
            ?: stream?.let { "${it.platform.displayName} · ${it.currentQuality.name}" }
            ?: "直播后台播放中"

        val isActive = computeNotificationPlaybackActive(pc)

        val playPauseAction = if (isActive) {
            NotificationCompat.Action.Builder(
                android.R.drawable.ic_media_pause,
                "暂停",
                buildServiceActionPendingIntent(ACTION_PAUSE, REQUEST_CODE_PAUSE)
            ).build()
        } else {
            NotificationCompat.Action.Builder(
                android.R.drawable.ic_media_play,
                "播放",
                buildServiceActionPendingIntent(ACTION_PLAY, REQUEST_CODE_PLAY)
            ).build()
        }

        val closeAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            "关闭",
            buildServiceActionPendingIntent(ACTION_STOP_CLOSE_ROOM, REQUEST_CODE_CLOSE)
        ).build()

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_live)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(buildContentPendingIntent())
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(isActive)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(playPauseAction)
            .addAction(closeAction)

        mediaSession?.let { session ->
            builder.setStyle(
                MediaStyleNotificationHelper.MediaStyle(session)
                    .setShowActionsInCompactView(0, 1)
            )
        }

        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "purestream_live_playback"
        const val NOTIFICATION_ID = 1001
        const val ACTION_PLAY = "io.github.kasuganobot.stream.action.LIVE_PLAY"
        const val ACTION_PAUSE = "io.github.kasuganobot.stream.action.LIVE_PAUSE"
        const val ACTION_STOP_CLOSE_ROOM = "io.github.kasuganobot.stream.action.LIVE_CLOSE_ROOM"

        private const val REQUEST_CODE_OPEN_APP = 2001
        private const val REQUEST_CODE_PLAY = 2002
        private const val REQUEST_CODE_PAUSE = 2003
        private const val REQUEST_CODE_CLOSE = 2004

        private val SESSION_ID_SEQ = AtomicLong(0L)

        @Volatile
        internal var activeInstance: LivePlaybackService? = null

        @Volatile
        internal var isForegroundActive: Boolean = false

        internal fun computeNotificationPlaybackActive(pc: StreamPlayerController?): Boolean {
            if (pc == null) return false
            val wantsPlay = pc.wantsActivePlayback.value
            val interrupted = pc.isAudioFocusInterrupted.value
            val exoState = pc.exoPlayer.value?.playbackState ?: Player.STATE_IDLE
            return wantsPlay &&
                !interrupted &&
                !pc.isAwaitingNetworkRestore.value &&
                pc.playerError.value == null &&
                (pc.isPlaying.value ||
                    pc.isBuffering.value ||
                    exoState == Player.STATE_READY ||
                    exoState == Player.STATE_BUFFERING)
        }
    }
}
