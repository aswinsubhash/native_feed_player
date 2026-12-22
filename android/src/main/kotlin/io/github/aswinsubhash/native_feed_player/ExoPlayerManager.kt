package io.github.aswinsubhash.native_feed_player

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import java.util.ArrayDeque
import java.util.concurrent.Executor

/** Time-based adaptive policy that ignores isolated stalls and recovers only after stability. */
internal class AdaptivePreloadPolicy {
    private val recentRebuffersMs = ArrayDeque<Long>()
    private var stableSinceMs: Long? = null

    var scale: Double = 1.0
        private set

    fun recordRebuffer(nowMs: Long): Boolean {
        stableSinceMs = null
        while (recentRebuffersMs.isNotEmpty() &&
            nowMs - recentRebuffersMs.first() > REBUFFER_WINDOW_MS
        ) {
            recentRebuffersMs.removeFirst()
        }
        recentRebuffersMs.addLast(nowMs)
        if (recentRebuffersMs.size < REBUFFERS_BEFORE_DEGRADE) {
            return false
        }
        recentRebuffersMs.clear()
        val next = (scale / 2).coerceAtLeast(MIN_SCALE)
        if (next == scale) {
            return false
        }
        scale = next
        return true
    }

    fun recordSteadyPlayback(nowMs: Long): Boolean {
        val since = stableSinceMs
        if (since == null) {
            stableSinceMs = nowMs
            return false
        }
        if (scale >= 1.0 || nowMs - since < RECOVERY_INTERVAL_MS) {
            return false
        }
        scale = (scale * 2).coerceAtMost(1.0)
        stableSinceMs = nowMs
        recentRebuffersMs.clear()
        return true
    }

    fun forceMinimum(): Boolean {
        val changed = scale != MIN_SCALE
        scale = MIN_SCALE
        stableSinceMs = null
        recentRebuffersMs.clear()
        return changed
    }

    fun reset() {
        scale = 1.0
        stableSinceMs = null
        recentRebuffersMs.clear()
    }

    fun interruptPlayback() {
        stableSinceMs = null
    }

    internal companion object {
        const val REBUFFERS_BEFORE_DEGRADE = 3
        const val REBUFFER_WINDOW_MS = 30_000L
        const val RECOVERY_INTERVAL_MS = 30_000L
        const val MIN_SCALE = 0.25
    }
}

internal fun mapPlaybackStatus(
    playbackState: Int,
    isPlaying: Boolean,
    hasPlayerError: Boolean,
    hasEverPlayed: Boolean
): PlaybackStatusMessage = when {
    hasPlayerError -> PlaybackStatusMessage.ERROR
    playbackState == Player.STATE_IDLE -> PlaybackStatusMessage.IDLE
    playbackState == Player.STATE_BUFFERING -> PlaybackStatusMessage.BUFFERING
    playbackState == Player.STATE_ENDED -> PlaybackStatusMessage.COMPLETED
    playbackState == Player.STATE_READY && isPlaying -> PlaybackStatusMessage.PLAYING
    playbackState == Player.STATE_READY && hasEverPlayed -> PlaybackStatusMessage.PAUSED
    playbackState == Player.STATE_READY -> PlaybackStatusMessage.READY
    else -> PlaybackStatusMessage.IDLE
}

/** Owns ExoPlayer instances, preload scheduling, and eviction. */
@OptIn(UnstableApi::class)
internal class ExoPlayerManager(
    context: Context,
    private val onState: (controllerId: Int, status: PlaybackStatusMessage, error: PlaybackErrorMessage?) -> Unit,
    private val onReleased: (controllerId: Int, reason: ReleaseReasonMessage) -> Unit,
    private val onPosition: (event: PositionEvent) -> Unit,
    private val onMetrics: (event: MetricsEvent) -> Unit,
    private val onVideoSize: (event: VideoSizeEvent) -> Unit,
    /** Runs cache disk work off the main thread; direct in tests. */
    private val cacheExecutor: Executor = Executor { it.run() }
) {
    private companion object {
        const val TAG = "NativeFeedPlayer"
    }

    private class ManagedPlayer(
        val player: ExoPlayer,
        val listener: Player.Listener,
        val analyticsListener: AnalyticsListener,
        val sourceId: String,
        val sourceIdentity: String,
        val sourceKind: FeedMediaKindMessage,
        var targetVolume: Float,
        var isMuted: Boolean,
        /** Creation-time visibility generation used to defer eviction. */
        val createdAtVisibleGeneration: Long
    )

    private class PlaybackMetrics {
        val createdAtMs: Long = SystemClock.elapsedRealtime()
        var firstFrameLatencyMs: Long? = null
        var rebufferCount: Int = 0
        var droppedFrames: Int = 0
        var hasBeenReady: Boolean = false
        var hasEverPlayed: Boolean = false
    }

    private val appContext = context.applicationContext
    private val registry = FeedSourceRegistry()
    private val managedPlayers = mutableMapOf<Int, ManagedPlayer>()
    private val creationOrder = ArrayDeque<Int>()
    private val recycledPlayers = ArrayDeque<ExoPlayer>()

    /** Players built by the current preload manager's shared builder. */
    private val playersFromPreloadManager = mutableSetOf<ExoPlayer>()
    private var preloadManager: FeedPreloadManager? = null

    /** Invalidates deferred preload-manager builds across sessions. */
    private var preloadManagerGeneration = 0
    private val attachedTextureByController = mutableMapOf<Int, TextureView>()
    private val surfaceByController = mutableMapOf<Int, Surface>()
    private val metricsByController = mutableMapOf<Int, PlaybackMetrics>()
    private val handler = Handler(Looper.getMainLooper())

    private var maxActivePlayers = 3
    private var preloadAhead = 2
    private var preloadBehind = 1
    private var maxConcurrentPreloads = 2
    private var positionIntervalMs = 200L
    private var muted = false
    private var volume = 1.0f
    private var handleAudioFocus = true
    private var cacheEnabled = false
    private val mediaAudioAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .setUsage(C.USAGE_MEDIA)
        .build()

    /** Test seam: observes audio-focus decisions without a platform audio manager. */
    @VisibleForTesting
    internal var applyAudioAttributes: (ExoPlayer, AudioAttributes, Boolean) -> Unit =
        { player, attributes, handleFocus -> player.setAudioAttributes(attributes, handleFocus) }

    /** Test seam: observes every player handed to a controller attempt. */
    @VisibleForTesting
    internal var onPlayerObtained: ((ExoPlayer) -> Unit)? = null

    /** Controllers paused by backgrounding, to be resumed on return. */
    private val autoPausedControllerIds = mutableSetOf<Int>()
    private var isAppBackgrounded = false
    private var visibleGeneration = 0L
    private var preloadGeneration = 0
    private var preloadsSuspended = false
    private var tickerRunning = false

    /** Preload-window multiplier reduced under clustered stalls or memory pressure. */
    private val adaptivePreloadPolicy = AdaptivePreloadPolicy()

    /** Maximum combined active and recycled player count. */
    private var maxTotalPlayers = 6

    private fun totalLivePlayers(): Int = managedPlayers.size + recycledPlayers.size

    @VisibleForTesting
    internal fun activeControllerCount(): Int = managedPlayers.size

    @VisibleForTesting
    internal fun playerCameFromPreloadManager(controllerId: Int): Boolean =
        managedPlayers[controllerId]?.player?.let(playersFromPreloadManager::contains) == true

    @VisibleForTesting
    internal fun playerFor(controllerId: Int): ExoPlayer? =
        managedPlayers[controllerId]?.player

    fun hasController(controllerId: Int): Boolean = managedPlayers.containsKey(controllerId)

    @VisibleForTesting
    internal fun scheduledPreloadCount(): Int = preloadManager?.sourceCount() ?: 0

    @VisibleForTesting
    internal fun pooledPlayerCount(): Int = recycledPlayers.size

    @VisibleForTesting
    internal fun trackedPreloadPlayerCount(): Int = playersFromPreloadManager.size

    @VisibleForTesting
    internal fun preloadManagerUsesCache(): Boolean? = preloadManager?.usesCache

    private val positionTicker = object : Runnable {
        override fun run() {
            emitPositions()
            if (managedPlayers.isNotEmpty()) {
                handler.postDelayed(this, positionIntervalMs)
            } else {
                tickerRunning = false
            }
        }
    }

    fun initialize(config: FeedPlayerConfigMessage) {
        resetSession(ReleaseReasonMessage.DISPOSED, keepCache = config.cache.enabled)
        maxActivePlayers = maxOf(1, config.maxActivePlayers.toInt())
        preloadAhead = maxOf(0, config.preloadAhead.toInt())
        preloadBehind = maxOf(0, config.preloadBehind.toInt())
        maxConcurrentPreloads = maxOf(1, config.maxConcurrentPreloads.toInt())
        positionIntervalMs = maxOf(50L, config.positionUpdateIntervalMs)
        applyAudioPolicy(config.audio)
        // Preloading does not retain players.
        maxTotalPlayers = maxActivePlayers * 2
        if (config.cache.enabled) {
            if (!cacheEnabled) {
                MediaCache.retain()
                cacheEnabled = true
            }
            MediaCache.configure(appContext, config.cache.maxBytes, cacheExecutor)
        }

        // Rebuild shared Media3 components for the new configuration. The
        // Enabled sessions wait for the final cache state; disabled sessions
        // can build independently of another session's cache opening.
        releaseAllPooledPlayers()
        preloadManager?.release()
        preloadManager = null
        preloadManagerGeneration += 1
        val managerGeneration = preloadManagerGeneration
        fun scheduleManagerBuild() {
            handler.post {
                if (managerGeneration != preloadManagerGeneration || preloadManager != null) {
                    return@post
                }
                preloadManager = FeedPreloadManager(appContext, cacheEnabled)
                    .apply {
                        setMaxPreloadDistance(maxOf(preloadAhead, preloadBehind))
                        onSourceFailed = { source, error ->
                            Log.w(
                                TAG,
                                "Skipping unplayable preload source ${source.id}.",
                                error
                            )
                        }
                    }
                // Players pooled before the shared builder existed must not be
                // paired with its preloaded sources.
                shrinkPooledPlayers(targetSize = 0)
                enforceVisibleWindowEviction()
                schedulePreloadWindow()
            }
        }
        if (cacheEnabled) {
            MediaCache.onReady(cacheExecutor) { _ -> scheduleManagerBuild() }
        } else {
            scheduleManagerBuild()
        }

        enforceVisibleWindowEviction()
        schedulePreloadWindow()
    }

    fun setSources(sources: List<RegisteredSource>) {
        registry.replaceAll(sources)
        val orphanedControllerIds = managedPlayers.filterValues { managed ->
            registry.isOrphaned(managed.sourceId, managed.sourceIdentity, managed.sourceKind)
        }.keys.toList()
        for (controllerId in orphanedControllerIds) {
            releaseController(controllerId, ReleaseReasonMessage.DISPOSED)
        }
        preloadManager?.reset()
        enforceVisibleWindowEviction()
        schedulePreloadWindow(resume = true)
    }

    fun appendSources(sources: List<RegisteredSource>) {
        registry.append(sources)
        schedulePreloadWindow(resume = true)
    }

    fun removeSources(sourceIds: List<String>) {
        registry.remove(sourceIds)
        for (sourceId in sourceIds) {
            val controllerIds = managedPlayers
                .filterValues { it.sourceId == sourceId }
                .keys
                .toList()
            for (controllerId in controllerIds) {
                releaseController(controllerId, ReleaseReasonMessage.DISPOSED)
            }
        }
        schedulePreloadWindow(resume = true)
    }

    fun createController(
        controllerId: Int,
        sourceId: String,
        autoPlay: Boolean,
        looping: Boolean
    ) {
        val source = registry.source(sourceId)
            ?: throw FlutterError(
                "source_not_found",
                "No registered source with id=$sourceId. Call setSources first.",
                null
            )

        evictToActiveLimit(protectedSourceId = sourceId)

        val player = obtainPlayerFor(source)
        metricsByController[controllerId] = PlaybackMetrics()
        val listener = playerListener(controllerId)
        val analyticsListener = analyticsListener(controllerId)
        player.addListener(listener)
        player.addAnalyticsListener(analyticsListener)
        player.repeatMode = if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF

        val managed = ManagedPlayer(
            player = player,
            listener = listener,
            analyticsListener = analyticsListener,
            sourceId = sourceId,
            sourceIdentity = source.requestIdentity,
            sourceKind = source.kind,
            targetVolume = volume,
            isMuted = muted,
            createdAtVisibleGeneration = visibleGeneration
        )
        applyAudio(managed)
        managedPlayers[controllerId] = managed
        creationOrder.addLast(controllerId)
        attachedTextureByController[controllerId]?.let { player.setVideoTextureView(it) }
        surfaceByController[controllerId]?.let { player.setVideoSurface(it) }

        if (player.playbackState == Player.STATE_IDLE) {
            onState(controllerId, PlaybackStatusMessage.PREPARING, null)
            player.prepare()
        } else {
            emitCurrentPlaybackState(controllerId, player)
        }

        if (autoPlay) {
            play(controllerId)
        }

        emitMetrics(controllerId)
        startTickerIfNeeded()
        // Apply eviction after controller registration.
        enforceVisibleWindowEviction()
        enforceTotalPlayerBudget(protectedControllerId = controllerId)
        schedulePreloadWindow(resume = true)
    }

    fun play(controllerId: Int) {
        val player = managedPlayers[controllerId]?.player ?: return
        if (isAppBackgrounded) {
            autoPausedControllerIds.add(controllerId)
            player.pause()
        } else {
            autoPausedControllerIds.remove(controllerId)
            player.play()
        }
    }

    fun setVolume(controllerId: Int, value: Double) {
        val managed = managedPlayers[controllerId] ?: return
        managed.targetVolume = value.toFloat().coerceIn(0f, 1f)
        managed.player.volume = if (managed.isMuted) 0f else managed.targetVolume
    }

    fun setMuted(controllerId: Int, value: Boolean) {
        val managed = managedPlayers[controllerId] ?: return
        managed.isMuted = value
        applyAudio(managed)
    }

    fun setPlaybackSpeed(controllerId: Int, speed: Double) {
        val clamped = speed.toFloat().coerceIn(0.25f, 4f)
        managedPlayers[controllerId]?.player?.setPlaybackSpeed(clamped)
    }

    fun setLooping(controllerId: Int, looping: Boolean) {
        managedPlayers[controllerId]?.player?.repeatMode =
            if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    /** Applies audio policy to current and future players. */
    fun applyAudioPolicy(policy: AudioPolicyMessage) {
        muted = policy.muted
        volume = policy.volume.toFloat().coerceIn(0f, 1f)
        handleAudioFocus = policy.handleAudioFocus

        for (managed in managedPlayers.values) {
            managed.targetVolume = volume
            managed.isMuted = muted
            applyAudio(managed)
        }
    }

    /** Muted controllers never hold audio focus; audible ones follow the requested policy. */
    private fun applyAudio(managed: ManagedPlayer) {
        val player = managed.player
        applyAudioAttributes(player, mediaAudioAttributes, handleAudioFocus && !managed.isMuted)
        player.volume = if (managed.isMuted) 0f else managed.targetVolume
        // Keep the CPU awake only for audible playback.
        player.setWakeMode(if (managed.isMuted) C.WAKE_MODE_NONE else C.WAKE_MODE_NETWORK)
    }

    /** Pauses active players until the app returns to the foreground. */
    fun onAppBackgrounded() {
        isAppBackgrounded = true
        adaptivePreloadPolicy.interruptPlayback()
        for ((controllerId, managed) in managedPlayers) {
            if (managed.player.playWhenReady) {
                autoPausedControllerIds.add(controllerId)
                managed.player.pause()
            }
        }
    }

    fun onAppForegrounded() {
        isAppBackgrounded = false
        for (controllerId in autoPausedControllerIds.toList()) {
            managedPlayers[controllerId]?.player?.play()
        }
        autoPausedControllerIds.clear()
    }

    fun pause(controllerId: Int) {
        autoPausedControllerIds.remove(controllerId)
        managedPlayers[controllerId]?.player?.pause()
        if (managedPlayers.values.none { it.player.isPlaying }) {
            adaptivePreloadPolicy.interruptPlayback()
        }
    }

    fun seekTo(controllerId: Int, positionMs: Long) {
        managedPlayers[controllerId]?.player?.seekTo(positionMs.coerceAtLeast(0L))
    }

    fun disposeController(controllerId: Int) {
        releaseController(controllerId, ReleaseReasonMessage.DISPOSED)
        schedulePreloadWindow()
    }

    fun setVisibleSource(sourceId: String) {
        if (!registry.setVisible(sourceId)) {
            return
        }
        visibleGeneration += 1
        enforceVisibleWindowEviction()
        enforceTotalPlayerBudget()
        schedulePreloadWindow(resume = true)
    }

    fun attachControllerToView(controllerId: Int, textureView: TextureView) {
        attachedTextureByController[controllerId] = textureView
        managedPlayers[controllerId]?.player?.setVideoTextureView(textureView)
    }

    fun detachControllerFromView(controllerId: Int) {
        val textureView = attachedTextureByController.remove(controllerId) ?: return
        managedPlayers[controllerId]?.player?.clearVideoTextureView(textureView)
    }

    fun bindSurface(controllerId: Int, surface: Surface) {
        surfaceByController[controllerId] = surface
        managedPlayers[controllerId]?.player?.setVideoSurface(surface)
    }

    fun unbindSurface(controllerId: Int) {
        surfaceByController.remove(controllerId)
        managedPlayers[controllerId]?.player?.setVideoSurface(null)
    }

    /** True when the controller has any video output bound. */
    private fun hasVideoOutput(controllerId: Int): Boolean =
        attachedTextureByController.containsKey(controllerId) ||
            surfaceByController.containsKey(controllerId)

    /** Maps non-severity-ordered trim levels to explicit pressure responses. */
    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int) {
        when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> handleCriticalMemoryPressure()

            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE -> handleModerateMemoryPressure()
        }
    }

    fun onLowMemory() {
        handleCriticalMemoryPressure()
    }

    fun disposeAll(reason: ReleaseReasonMessage = ReleaseReasonMessage.ENGINE_DETACHED) {
        resetSession(reason)
    }

    private fun resetSession(reason: ReleaseReasonMessage, keepCache: Boolean = false) {
        preloadsSuspended = false
        preloadGeneration += 1
        preloadManagerGeneration += 1
        // Release shared preload components before their players.
        preloadManager?.release()
        preloadManager = null
        for (id in managedPlayers.keys.toList()) {
            releaseController(id, reason)
        }
        attachedTextureByController.clear()
        surfaceByController.clear()
        metricsByController.clear()
        releaseAllPooledPlayers()
        playersFromPreloadManager.clear()
        registry.clear()
        creationOrder.clear()
        autoPausedControllerIds.clear()
        visibleGeneration = 0
        adaptivePreloadPolicy.reset()
        handler.removeCallbacks(positionTicker)
        tickerRunning = false
        if (cacheEnabled && !keepCache) {
            cacheEnabled = false
            MediaCache.release()
        }
    }

    fun cacheIdentities(sourceIds: List<String>): List<String> = sourceIds.mapNotNull { sourceId ->
        registry.source(sourceId)?.cacheIdentity
    }.distinct()

    fun cacheIdentity(sourceId: String): String? = registry.source(sourceId)?.cacheIdentity

    internal data class CacheStatusSnapshot(
        val sourceIdentity: String,
        val isProgressive: Boolean,
        val rootCacheKey: String
    )

    fun cacheStatusSnapshot(sourceId: String): CacheStatusSnapshot? = registry.source(sourceId)?.let {
        CacheStatusSnapshot(it.cacheIdentity, it.isProgressive, CacheIdentity.cacheKey(it, it.uri))
    }

    fun cacheStatus(sourceId: String, snapshot: CacheStatusSnapshot?): CacheStatusMessage {
        if (snapshot == null) {
            return CacheStatusMessage(
                sourceId = sourceId,
                cachedBytes = 0,
                totalBytes = 0,
                isComplete = false
            )
        }
        val root = if (snapshot.isProgressive) MediaCache.rootStatus(snapshot.rootCacheKey) else null
        return CacheStatusMessage(
            sourceId = sourceId,
            cachedBytes = root?.cachedBytes ?: MediaCache.cachedBytes(snapshot.sourceIdentity),
            totalBytes = root?.totalBytes ?: MediaCache.contentLength(snapshot.sourceIdentity),
            isComplete = root?.isComplete ?: false
        )
    }

    /** Reduces the preload window only after stalls cluster in a bounded interval. */
    private fun noteRebuffer() {
        if (adaptivePreloadPolicy.recordRebuffer(SystemClock.elapsedRealtime())) {
            schedulePreloadWindow()
        }
    }

    /** Restores one step only after a full stable-playback interval. */
    private fun noteSteadyPlayback() {
        if (adaptivePreloadPolicy.recordSteadyPlayback(SystemClock.elapsedRealtime())) {
            schedulePreloadWindow(resume = true)
        }
    }

    private fun handleModerateMemoryPressure() {
        preloadGeneration += 1
        preloadManager?.reset()
        shrinkPooledPlayers(targetSize = 0)
        enforceVisibleWindowEviction()
        schedulePreloadWindow()
    }

    private fun handleCriticalMemoryPressure() {
        preloadsSuspended = true
        preloadGeneration += 1
        adaptivePreloadPolicy.forceMinimum()
        preloadManager?.reset()
        enforceVisibleWindowEviction(forceAggressive = true)
        shrinkPooledPlayers(targetSize = 0)
    }

    /** Coalesces preload-window updates on the main looper. */
    private fun schedulePreloadWindow(resume: Boolean = false) {
        if (resume) preloadsSuspended = false
        if (preloadsSuspended) return
        preloadGeneration += 1
        val generation = preloadGeneration

        handler.post {
            try {
                if (generation != preloadGeneration) {
                    return@post
                }
                val manager = preloadManager ?: return@post
                val visibleRank = registry.visibleRank() ?: return@post
                val window = registry.preloadWindow(
                    ahead = preloadAhead,
                    behind = preloadBehind,
                    scale = adaptivePreloadPolicy.scale
                ).take(maxConcurrentPreloads + 1)

                manager.setMaxPreloadDistance(maxOf(preloadAhead, preloadBehind))
                manager.sync(window = window, visibleRank = visibleRank)
            } catch (error: Throwable) {
                // A looper callback crash would kill the process; preload
                // failures are reported through onSourceFailed instead.
                Log.w(TAG, "Preload window sync failed.", error)
            }
        }
    }

    private fun enforceVisibleWindowEviction(forceAggressive: Boolean = false) {
        if (managedPlayers.isEmpty()) {
            return
        }

        val (keepAhead, keepBehind) = if (forceAggressive) 0 to 0
            else registry.windowBudgets(preloadAhead, preloadBehind)
        val visibleRank = registry.visibleRank() ?: return

        val toEvict = managedPlayers.filterValues { managed ->
            val rank = registry.source(managed.sourceId)?.rank
            val outsideWindow = rank == null || (rank - visibleRank) !in -keepBehind..keepAhead
            // Defer eviction until the next visibility generation.
            val measurable = forceAggressive ||
                managed.createdAtVisibleGeneration != visibleGeneration
            outsideWindow && measurable
        }.keys.toList()

        for (controllerId in toEvict) {
            releaseController(controllerId, ReleaseReasonMessage.EVICTED)
        }
    }

    /**
     * Defensive guard on the combined active + recycled player count. Under
     * the current invariants (active ≤ maxActivePlayers, pool ≤
     * maxActivePlayers, maxTotalPlayers = 2 × maxActivePlayers) this never
     * trips; it exists so a future change to those limits cannot silently
     * exceed the budget.
     */
    private fun enforceTotalPlayerBudget(protectedControllerId: Int? = null) {
        while (totalLivePlayers() > maxTotalPlayers && recycledPlayers.isNotEmpty()) {
            val player = recycledPlayers.removeFirst()
            playersFromPreloadManager.remove(player)
            player.release()
        }

        val visibleSourceId = registry.visibleSourceId
        while (totalLivePlayers() > maxTotalPlayers) {
            val candidate = managedPlayers.keys
                .filter {
                    it != protectedControllerId &&
                        managedPlayers[it]?.sourceId != visibleSourceId
                }
                .maxByOrNull { distanceOrFar(managedPlayers[it]?.sourceId) }
            // When every live controller plays the visible source, the budget
            // still has to hold: evict the oldest one.
                ?: creationOrder.firstOrNull {
                    it != protectedControllerId && managedPlayers.containsKey(it)
                }
                ?: break
            releaseController(candidate, ReleaseReasonMessage.EVICTED)
        }
    }

    private fun evictToActiveLimit(protectedSourceId: String?) {
        while (managedPlayers.size >= maxActivePlayers) {
            val candidate = evictionCandidate(protectedSourceId) ?: break
            releaseController(candidate, ReleaseReasonMessage.EVICTED)
        }
    }

    /** Selects the furthest controller outside [protectedSourceId]. */
    private fun evictionCandidate(protectedSourceId: String?): Int? {
        val eligible = managedPlayers.filterValues { it.sourceId != protectedSourceId }
        if (eligible.isEmpty()) {
            // Every live controller plays the protected source; evict the
            // oldest one so repeated createController calls cannot exceed the
            // active-player budget.
            return creationOrder.firstOrNull { managedPlayers.containsKey(it) }
        }
        return eligible.keys.maxByOrNull { distanceOrFar(eligible[it]?.sourceId) }
            ?: creationOrder.firstOrNull { managedPlayers[it]?.sourceId != protectedSourceId }
    }

    private fun distanceOrFar(sourceId: String?): Int {
        if (sourceId == null) {
            return Int.MAX_VALUE / 4
        }
        return registry.distanceFromVisible(sourceId) ?: (Int.MAX_VALUE / 4)
    }

    /** Uses preloaded media with a player from the same preload manager. */
    private fun obtainPlayerFor(source: RegisteredSource): ExoPlayer {
        val player = obtainReusablePlayer()
        onPlayerObtained?.invoke(player)
        try {
            // Media3 requires preloaded sources and their players to share one
            // builder, so preloaded sources are only used with players the
            // preload manager built.
            val preloadedSource = if (playersFromPreloadManager.contains(player)) {
                preloadManager?.mediaSourceFor(source)
            } else {
                null
            }
            player.setMediaSource(
                preloadedSource ?: MediaCache.createMediaSource(source, cacheEnabled)
            )
        } catch (error: Throwable) {
            // The player belongs to no controller or pool yet; release it so a
            // failed attempt cannot leak decoder and network resources.
            playersFromPreloadManager.remove(player)
            runCatching { player.release() }
            throw error
        }
        return player
    }

    private fun obtainReusablePlayer(): ExoPlayer {
        if (recycledPlayers.isNotEmpty()) {
            return recycledPlayers.removeFirst()
        }
        return preloadManager?.buildPlayer().also { player ->
            if (player != null) {
                playersFromPreloadManager.add(player)
            }
        } ?: createFallbackPlayer()
    }

    private fun emitCurrentPlaybackState(controllerId: Int, player: ExoPlayer) {
        val error = player.playerError
        val status = mapPlaybackStatus(
            playbackState = player.playbackState,
            isPlaying = player.isPlaying,
            hasPlayerError = error != null,
            hasEverPlayed = metricsByController[controllerId]?.hasEverPlayed == true
        )
        onState(controllerId, status, error?.let(PlaybackErrorMapper::map))
    }

    private fun playerListener(controllerId: Int): Player.Listener {
        return object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val metrics = metricsByController[controllerId]
                if (playbackState == Player.STATE_BUFFERING && metrics?.hasBeenReady == true) {
                    metrics.rebufferCount += 1
                    noteRebuffer()
                    emitMetrics(controllerId)
                } else if (playbackState == Player.STATE_READY) {
                    metrics?.hasBeenReady = true
                    emitMetrics(controllerId)
                }
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (!events.containsAny(
                        Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_PLAYER_ERROR
                    )
                ) {
                    return
                }
                if (player.isPlaying) {
                    metricsByController[controllerId]?.hasEverPlayed = true
                }
                if (managedPlayers.values.any { it.player.isPlaying }) {
                    noteSteadyPlayback()
                } else {
                    adaptivePreloadPolicy.interruptPlayback()
                }
                val error = player.playerError
                val status = mapPlaybackStatus(
                    playbackState = player.playbackState,
                    isPlaying = player.isPlaying,
                    hasPlayerError = error != null,
                    hasEverPlayed = metricsByController[controllerId]?.hasEverPlayed == true
                )
                onState(controllerId, status, error?.let(PlaybackErrorMapper::map))
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width <= 0 || videoSize.height <= 0) {
                    return
                }
                // Media3 reports display-oriented dimensions.
                onVideoSize(
                    VideoSizeEvent(
                        controllerId = controllerId.toLong(),
                        width = videoSize.width.toLong(),
                        height = videoSize.height.toLong(),
                        rotationDegrees = 0
                    )
                )
            }

            override fun onRenderedFirstFrame() {
                val metrics = metricsByController[controllerId] ?: return
                if (metrics.firstFrameLatencyMs == null) {
                    metrics.firstFrameLatencyMs =
                        (SystemClock.elapsedRealtime() - metrics.createdAtMs).coerceAtLeast(0L)
                    emitMetrics(controllerId)
                }
            }
        }
    }

    private fun analyticsListener(controllerId: Int): AnalyticsListener {
        return object : AnalyticsListener {
            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                if (droppedFrames <= 0) {
                    return
                }
                val metrics = metricsByController[controllerId] ?: return
                // Match the iOS lifetime total.
                metrics.droppedFrames += droppedFrames
                emitMetrics(controllerId)
            }
        }
    }

    private fun emitMetrics(controllerId: Int) {
        val metrics = metricsByController[controllerId] ?: return
        onMetrics(
            MetricsEvent(
                controllerId = controllerId.toLong(),
                rebufferCount = metrics.rebufferCount.toLong(),
                droppedFrames = metrics.droppedFrames.toLong(),
                timestampMs = System.currentTimeMillis(),
                firstFrameLatencyMs = metrics.firstFrameLatencyMs
            )
        )
    }

    private fun emitPositions() {
        if (managedPlayers.values.any { it.player.isPlaying }) {
            noteSteadyPlayback()
        } else {
            adaptivePreloadPolicy.interruptPlayback()
        }
        for ((controllerId, managed) in managedPlayers) {
            val player = managed.player
            if (player.playbackState == Player.STATE_IDLE) {
                continue
            }
            // Skip position updates for idle offscreen players.
            val isRendering = hasVideoOutput(controllerId)
            if (!isRendering && !player.isPlaying) {
                continue
            }
            val duration = player.duration
            onPosition(
                PositionEvent(
                    controllerId = controllerId.toLong(),
                    positionMs = player.currentPosition.coerceAtLeast(0L),
                    bufferedPositionMs = player.bufferedPosition.coerceAtLeast(0L),
                    durationMs = if (duration > 0) duration else null
                )
            )
        }
    }

    private fun startTickerIfNeeded() {
        if (tickerRunning) {
            return
        }
        tickerRunning = true
        handler.post(positionTicker)
    }

    /** Creates a player before shared preload components are initialized. */
    private fun createFallbackPlayer(): ExoPlayer = ExoPlayer.Builder(appContext).build()

    private fun releaseController(controllerId: Int, reason: ReleaseReasonMessage) {
        val managed = managedPlayers.remove(controllerId) ?: return
        creationOrder.remove(controllerId)
        managed.player.removeListener(managed.listener)
        managed.player.removeAnalyticsListener(managed.analyticsListener)
        attachedTextureByController.remove(controllerId)?.let { texture ->
            managed.player.clearVideoTextureView(texture)
        }
        if (surfaceByController.remove(controllerId) != null) {
            managed.player.setVideoSurface(null)
        }
        metricsByController.remove(controllerId)
        autoPausedControllerIds.remove(controllerId)
        recycleOrReleasePlayer(managed.player)
        if (managedPlayers.values.none { it.player.isPlaying }) {
            adaptivePreloadPolicy.interruptPlayback()
        }
        onReleased(controllerId, reason)
    }

    private fun recycleOrReleasePlayer(player: ExoPlayer) {
        player.stop()
        player.clearMediaItems()
        player.playWhenReady = false
        player.repeatMode = Player.REPEAT_MODE_OFF
        // Reset player-global state so a recycled player cannot leak the
        // previous controller's rate or volume into the next one.
        player.setPlaybackSpeed(1f)
        player.volume = 1f
        if (recycledPlayers.size < maxActivePlayers) {
            // Pooled players keep their builder pairing so preloaded sources
            // can be reused with them.
            recycledPlayers.addLast(player)
        } else {
            playersFromPreloadManager.remove(player)
            player.release()
        }
    }

    private fun shrinkPooledPlayers(targetSize: Int) {
        while (recycledPlayers.size > targetSize) {
            val player = recycledPlayers.removeFirst()
            playersFromPreloadManager.remove(player)
            player.release()
        }
    }

    private fun releaseAllPooledPlayers() {
        shrinkPooledPlayers(targetSize = 0)
    }
}
