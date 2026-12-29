package io.github.kasuganobot.stream.player

import android.annotation.SuppressLint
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
import kotlinx.coroutines.CoroutineDispatcher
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
        playerController.monitor?.mediaControl("sessionPlay")
        playerController.setPlaybackFromMediaControl(true)
    }

    override fun pause() {
        playerController.monitor?.mediaControl("sessionPause")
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
        playerController.monitor?.mediaControl("sessionStop")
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
 * A player callback can expose ENDED before the same callback has started its EOF retry.
 * A service lost here cannot be restarted from the background. Wait for the current main
 * thread callback to finish and re-read the live state instead of queuing a stop reason.
 */
internal class PlaybackServiceUpdates(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val applyCurrentState: () -> Unit
) {
    private var pending: Job? = null

    fun request() {
        if (pending?.isActive == true) return
        pending = scope.launch(dispatcher) {
            pending = null
            applyCurrentState()
        }
    }

    fun cancel() {
        pending?.cancel()
        pending = null
    }
}

/** A fresh start requires a visible host. The wider retention rules only apply to an existing service. */
internal data class PlaybackServiceState(
    val backgroundEnabled: Boolean,
    val roomActive: Boolean,
    val hasPlayer: Boolean,
    val wantsPlay: Boolean,
    val interrupted: Boolean,
    val awaitingFocus: Boolean,
    val awaitingNetwork: Boolean,
    val mediaResume: Boolean,
    val foreground: Boolean,
    val error: Boolean,
    val ended: Boolean
) {
    val stopCause: String? get() = when {
        !backgroundEnabled -> "disabled"
        !roomActive -> "roomClosed"
        !hasPlayer -> "playerReleased"
        error && !(awaitingNetwork && !foreground) -> "playbackFailed"
        ended && !awaitingNetwork && !awaitingFocus && !(interrupted && wantsPlay) -> "ended"
        foreground && !wantsPlay && !mediaResume && !interrupted && !awaitingFocus -> "paused"
        else -> null
    }

    val mayStart get() = foreground && wantsPlay && !interrupted && stopCause == null

    fun shouldPauseOnRejection(requestedRoom: Long?, currentRoom: Long) =
        requestedRoom == currentRoom && !foreground && stopCause == null && (wantsPlay || awaitingNetwork)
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
    scope: CoroutineScope? = null,
    private val roomSession: () -> Long = { 0L },
    private val reconcileBackgroundPlayback: () -> Unit = { playerController.pause() }
) {
    private val appContext: Context = context.applicationContext ?: context
    private val ownsScope: Boolean = scope == null
    private val controllerScope: CoroutineScope =
        scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _backgroundPlayEnabled = MutableStateFlow(initialBackgroundPlay)
    private val _roomActive = MutableStateFlow(initialRoomActive)
    @Volatile
    private var released: Boolean = false
    private var pendingRoom: Long? = null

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
            // Emissions are wake-ups, not a permission to launch. Read all current values together:
            // a queued foreground snapshot may arrive after Home, Stop, or a room switch.
            combine(
                _backgroundPlayEnabled, _roomActive, playerController.mediaResumeWindow,
                playerController.exoPlayer, playerController.wantsActivePlayback,
                playerController.isAudioFocusInterrupted, playerController.isAwaitingAudioFocusResume,
                playerController.isHostInForeground, playerController.playerError,
                playerController.isPlaying, playerController.isBuffering, playerController.isAwaitingNetworkRestore,
                playerController.currentStream
            ) { Unit }.collect { syncServiceLifecycle() }
        }
    }

    fun setBackgroundPlayEnabled(enabled: Boolean) {
        _backgroundPlayEnabled.value = enabled
    }

    fun setRoomActive(active: Boolean) {
        _roomActive.value = active
    }

    private fun state(): PlaybackServiceState {
        val pc = playerController
        val exo = pc.exoPlayer.value
        return PlaybackServiceState(
            backgroundEnabled = _backgroundPlayEnabled.value,
            roomActive = _roomActive.value,
            hasPlayer = exo != null,
            wantsPlay = pc.wantsActivePlayback.value,
            interrupted = pc.isAudioFocusInterrupted.value,
            awaitingFocus = pc.isAwaitingAudioFocusResume.value,
            awaitingNetwork = pc.isAwaitingNetworkRestore.value,
            mediaResume = pc.mediaResumeWindow.value,
            foreground = pc.isHostInForeground.value,
            error = pc.playerError.value != null,
            ended = exo?.playbackState == Player.STATE_ENDED && !pc.isBuffering.value && !pc.isPlaying.value
        )
    }

    internal fun stopCause(): String? = if (released) "released" else state().stopCause

    fun shouldKeepServiceRunning() = stopCause() == null

    /** Never lend an in-flight start for a different room to an invisible player. */
    internal fun ownsBackgroundPlayback(): Boolean =
        activeController === this && (LivePlaybackService.isForegroundActive || pendingRoom == roomSession()) &&
            !playerController.isHostInForeground.value && shouldKeepServiceRunning()

    internal fun onServiceEnteredForeground() {
        pendingRoom = null
        playerController.monitor?.service("serviceStarted")
    }

    internal fun onPromotionRejected() {
        val requested = pendingRoom
        pendingRoom = null
        if (released || activeController !== this) return
        val current = roomSession()
        if (requested != null && requested != current) {
            // A different visible room may have started while the old request was still pending.
            syncServiceLifecycle()
            return
        }
        playerController.monitor?.service("serviceRejected", "promotionRejected")
        val latest = state()
        if (latest.shouldPauseOnRejection(requested, current)) {
            // Home may have trusted this start while Android was still creating the service.
            reconcileBackgroundPlayback()
        }
    }

    internal fun closeRoomFromMediaControl() {
        playerController.monitor?.service("mediaStop", "mediaStop")
        onCloseRoom()
    }

    internal fun onTaskRemovedFromRecents() {
        _roomActive.value = false
        onCloseRoom()
    }

    private fun syncServiceLifecycle() {
        if (released || activeController !== this) return
        if (LivePlaybackService.isForegroundActive) {
            LivePlaybackService.activeInstance?.refreshSessionAndNotification()
            return
        }
        if (pendingRoom != null || !state().mayStart) return
        try {
            pendingRoom = roomSession()
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, LivePlaybackService::class.java)
            )
        } catch (e: RuntimeException) {
            pendingRoom = null
            val denied = e is IllegalStateException || e is SecurityException
            playerController.monitor?.service(
                if (denied) "serviceRejected" else "serviceFailed",
                if (denied) "startRejected" else "startFailed"
            )
            AppLog.w("LiveFGS", if (denied) "Service start rejected" else "Service start failed")
        }
    }

    fun release() {
        if (released) return
        released = true
        pendingRoom = null
        if (activeController === this) {
            if (LivePlaybackService.isForegroundActive) LivePlaybackService.activeInstance?.stopForegroundAndSelf("released")
            activeController = null
        }
        if (ownsScope) {
            controllerScope.cancel()
        }
    }

    companion object {
        @Volatile
        internal var activeController: LivePlaybackServiceController? = null
    }
}

/**
 * Android 16/17 (`targetSdk = 37`) `mediaPlayback` Foreground Service hosting PureStream's
 * [MediaSession] and `MediaStyle` transport notification for background / screen-off live audio.
 */
@OptIn(UnstableApi::class)
class LivePlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val updates = PlaybackServiceUpdates(serviceScope) { applyCurrentState() }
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

        val controller = LivePlaybackServiceController.activeController
        // A start already accepted by startForegroundService() still needs synchronous promotion.
        // A transport command delivered to a running service should not promote it again.
        if (!isForegroundActive) {
            val foregroundServiceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
            val notification = buildPlaybackNotification()
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundServiceType)
            } catch (e: RuntimeException) {
                if (e !is SecurityException && e !is IllegalStateException) throw e
                AppLog.w("LiveFGS", "Foreground promotion rejected")
                // Stop only this launch. A room switch may already have queued a newer start.
                stopSelf(startId)
                releaseMediaSession()
                if (intent?.action == ACTION_STOP_CLOSE_ROOM) {
                    controller?.playerController?.monitor?.mediaControl("notificationStop")
                    controller?.closeRoomFromMediaControl()
                }
                controller?.onPromotionRejected()
                return START_NOT_STICKY
            }
            isForegroundActive = true
            controller?.onServiceEnteredForeground()
        }

        val pc = controller?.playerController
        when (intent?.action) {
            ACTION_PLAY -> {
                pc?.monitor?.mediaControl("notificationPlay")
                pc?.setPlaybackFromMediaControl(true)
            }
            ACTION_PAUSE -> {
                pc?.monitor?.mediaControl("notificationPause")
                pc?.setPlaybackFromMediaControl(false)
            }
            ACTION_STOP_CLOSE_ROOM -> {
                pc?.monitor?.mediaControl("notificationStop")
                controller?.closeRoomFromMediaControl()
            }
        }

        val cause = controller?.stopCause()
        if (controller == null || cause != null) {
            stopForegroundAndSelf(cause ?: "noController")
            return START_NOT_STICKY
        }

        ensureStateObservers(controller)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        LivePlaybackServiceController.activeController?.playerController?.monitor?.service("serviceTimeout")
        AppLog.w("LiveFGS", "LivePlaybackService onTimeout(startId=$startId)")
        stopForegroundAndSelf("timeout")
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        LivePlaybackServiceController.activeController?.playerController?.monitor?.service("serviceTimeout")
        AppLog.w("LiveFGS", "LivePlaybackService onTimeout(startId=$startId, fgsType=$fgsType)")
        stopForegroundAndSelf("timeout")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        AppLog.i("LiveFGS", "App task swiped from Recents; stopping background live stream")
        LivePlaybackServiceController.activeController?.playerController?.monitor?.service("taskRemoved", "taskRemoved")
        LivePlaybackServiceController.activeController?.onTaskRemovedFromRecents()
        stopForegroundAndSelf("taskRemoved")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        updates.cancel()
        if (activeInstance === this) {
            isForegroundActive = false
            LivePlaybackServiceController.activeController?.playerController?.monitor?.service("serviceDestroyed")
        }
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
        super.onDestroy()
    }

    internal fun refreshSessionAndNotification() {
        if (isForegroundActive && activeInstance === this) updates.request()
    }

    private fun applyCurrentState() {
        if (!isForegroundActive || activeInstance !== this) return
        val controller = LivePlaybackServiceController.activeController
        val cause = controller?.stopCause()
        if (controller == null || cause != null) {
            stopForegroundAndSelf(cause ?: "noController")
            return
        }
        ensureStateObservers(controller)
        syncMediaSessionWithCurrentPlayer()
        updateForegroundNotification()
    }

    private fun ensureStateObservers(controller: LivePlaybackServiceController) {
        val pc = controller.playerController
        if (observerJob?.isActive == true && observedController === pc) return
        observerJob?.cancel()
        observedController = pc
        // The controller already observes all lifecycle inputs, including player replacement.
        observerJob = serviceScope.launch {
            pc.roomMetadata.collect {
                if (activeInstance === this@LivePlaybackService && isForegroundActive &&
                    LivePlaybackServiceController.activeController === controller
                ) {
                    forwardingPlayer?.notifyMetadataChanged()
                    refreshSessionAndNotification()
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

    internal fun stopForegroundAndSelf(cause: String) {
        if (!isForegroundActive || activeInstance !== this) return
        isForegroundActive = false
        updates.cancel()
        observerJob?.cancel()
        observerJob = null
        LivePlaybackServiceController.activeController?.playerController?.monitor?.service("serviceStopRequested", cause)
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
