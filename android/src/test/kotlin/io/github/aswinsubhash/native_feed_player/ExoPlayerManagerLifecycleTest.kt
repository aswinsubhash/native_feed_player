package io.github.aswinsubhash.native_feed_player

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class ExoPlayerManagerLifecycleTest {
    private val managers = mutableListOf<ExoPlayerManager>()

    private fun config(
        maxActivePlayers: Int = 3,
        preloadAhead: Int = 2,
        preloadBehind: Int = 1,
        audio: AudioPolicyMessage = audioPolicy(muted = true, handleAudioFocus = false)
    ) = FeedPlayerConfigMessage(
        maxActivePlayers = maxActivePlayers.toLong(),
        preloadAhead = preloadAhead.toLong(),
        preloadBehind = preloadBehind.toLong(),
        maxConcurrentPreloads = 2,
        positionUpdateIntervalMs = 200,
        renderMode = RenderModeMessage.PLATFORM_VIEW,
        cache = CachePolicyMessage(enabled = false, maxBytes = 0),
        audio = audio
    )

    private fun audioPolicy(muted: Boolean, handleAudioFocus: Boolean, volume: Double = 1.0) =
        AudioPolicyMessage(
            muted = muted,
            volume = volume,
            handleAudioFocus = handleAudioFocus,
            manageAudioSession = true
        )

    private fun manager(
        onReleased: (controllerId: Int, reason: ReleaseReasonMessage) -> Unit = { _, _ -> }
    ): ExoPlayerManager {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return ExoPlayerManager(
            context = context,
            onState = { _, _, _ -> },
            onReleased = onReleased,
            onPosition = { _ -> },
            onMetrics = { _ -> },
            onVideoSize = { _ -> }
        ).also(managers::add)
    }

    private fun source(id: String, rank: Int) = RegisteredSource(
        id = id,
        uri = "file:///dev/null/$id.mp4",
        rank = rank,
        kind = FeedMediaKindMessage.PROGRESSIVE,
        headers = emptyMap()
    )

    @After
    fun tearDown() {
        for (manager in managers) {
            manager.disposeAll()
        }
        managers.clear()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun initialize_replacesPreviousSession_andReleasesControllers() {
        val released = mutableListOf<Pair<Int, ReleaseReasonMessage>>()
        val manager = manager { id, reason -> released.add(id to reason) }
        manager.initialize(config())
        manager.setSources(listOf(source("a", 0)))
        manager.createController(controllerId = 1, sourceId = "a", autoPlay = false, looping = false)

        manager.initialize(config())

        assertEquals(listOf(1 to ReleaseReasonMessage.DISPOSED), released)
        assertEquals(0, manager.activeControllerCount())
        assertEquals(0, manager.scheduledPreloadCount())
        assertNull(manager.cacheIdentity("a"))
    }

    @Test
    fun audioFocus_followsEachControllersMuteState_underTheRequestedPolicy() {
        val manager = manager()
        val focusByPlayer = mutableMapOf<androidx.media3.exoplayer.ExoPlayer, Boolean>()
        manager.applyAudioAttributes = { player, _, handleFocus -> focusByPlayer[player] = handleFocus }
        manager.initialize(config(audio = audioPolicy(muted = true, handleAudioFocus = true)))
        manager.setSources(listOf(source("a", 0), source("b", 1)))
        manager.createController(1, "a", autoPlay = false, looping = false)
        val player = assertNotNull(manager.playerFor(1))
        assertEquals(false, focusByPlayer[player], "a muted controller must not hold focus")

        manager.setMuted(1, false)
        assertEquals(true, focusByPlayer[player], "unmuting must request focus")
        assertEquals(1f, player.volume)
        manager.setMuted(1, true)
        assertEquals(false, focusByPlayer[player])
        assertEquals(0f, player.volume)

        manager.applyAudioPolicy(audioPolicy(muted = false, handleAudioFocus = true, volume = 0.5))
        assertEquals(true, focusByPlayer[player])
        assertEquals(0.5f, player.volume)
        manager.applyAudioPolicy(audioPolicy(muted = false, handleAudioFocus = false))
        assertEquals(false, focusByPlayer[player], "a disabled policy never requests focus")
        manager.setMuted(1, false)
        assertEquals(false, focusByPlayer[player])

        manager.applyAudioPolicy(audioPolicy(muted = true, handleAudioFocus = true))
        manager.disposeController(1)
        manager.applyAudioPolicy(audioPolicy(muted = false, handleAudioFocus = true))
        manager.createController(2, "b", autoPlay = false, looping = false)
        val pooled = assertNotNull(manager.playerFor(2))
        assertTrue(pooled === player, "the recycled player is reused")
        assertEquals(true, focusByPlayer[pooled])
        assertEquals(1f, pooled.volume)
    }

    @Test
    fun setSources_rotatingSignedUriWithStableCacheKey_releasesNativeController() {
        val released = mutableListOf<Pair<Int, ReleaseReasonMessage>>()
        val manager = manager { id, reason -> released.add(id to reason) }
        val original = source("a", 0).copy(cacheKey = "stable")
        manager.initialize(config())
        manager.setSources(listOf(original))
        manager.createController(1, "a", autoPlay = false, looping = false)
        val diskIdentity = manager.cacheIdentity("a")

        manager.setSources(listOf(original.copy(uri = "${original.uri}?sig=new")))

        assertEquals(diskIdentity, manager.cacheIdentity("a"))
        assertEquals(listOf(1 to ReleaseReasonMessage.DISPOSED), released)
        assertNull(manager.playerFor(1))
    }

    @Test
    fun setSources_headerSpellingChange_releasesControllerButPreservesDiskIdentity() {
        val released = mutableListOf<Pair<Int, ReleaseReasonMessage>>()
        val manager = manager { id, reason -> released.add(id to reason) }
        val original = source("a", 0).copy(headers = mapOf("Authorization" to "Bearer one"), cacheKey = "stable")
        val updated = original.copy(headers = mapOf("authorization" to "Bearer one"))
        manager.initialize(config())
        manager.setSources(listOf(original))
        manager.createController(1, "a", autoPlay = false, looping = false)
        assertNotNull(manager.playerFor(1))
        val diskIdentity = assertNotNull(manager.cacheIdentity("a"))

        manager.setSources(listOf(updated))

        assertEquals(diskIdentity, manager.cacheIdentity("a"))
        assertEquals(listOf(1 to ReleaseReasonMessage.DISPOSED), released)
        assertNull(manager.playerFor(1))
        assertEquals(0, manager.activeControllerCount())

        manager.createController(2, "a", autoPlay = false, looping = false)
        val replacement = assertNotNull(manager.playerFor(2))
        manager.setSources(listOf(updated))
        assertTrue(replacement === manager.playerFor(2))
        assertNull(manager.playerFor(1))
        assertEquals(1, manager.activeControllerCount())
        assertEquals(listOf(1 to ReleaseReasonMessage.DISPOSED), released)
    }

    @Test
    fun setSources_cacheKeyChange_releasesControllerAndChangesDiskIdentity() {
        val released = mutableListOf<Pair<Int, ReleaseReasonMessage>>()
        val manager = manager { id, reason -> released.add(id to reason) }
        val original = source("a", 0).copy(headers = mapOf("Authorization" to "Bearer one"), cacheKey = "stable")
        manager.initialize(config())
        manager.setSources(listOf(original))
        manager.createController(1, "a", autoPlay = false, looping = false)
        assertNotNull(manager.playerFor(1))
        val diskIdentity = assertNotNull(manager.cacheIdentity("a"))

        manager.setSources(listOf(original.copy(cacheKey = "replacement")))

        assertNotEquals(diskIdentity, assertNotNull(manager.cacheIdentity("a")))
        assertEquals(listOf(1 to ReleaseReasonMessage.DISPOSED), released)
        assertNull(manager.playerFor(1))
        assertEquals(0, manager.activeControllerCount())
    }

    @Test
    fun background_pausesBufferingIntent_andRepeatedNotificationsPreserveResumeIntent() {
        val manager = manager()
        manager.initialize(config())
        manager.setSources(listOf(source("a", 0)))
        manager.createController(1, "a", autoPlay = true, looping = false)
        val player = assertNotNull(manager.playerFor(1))
        assertEquals(Player.STATE_BUFFERING, player.playbackState)
        assertFalse(player.isPlaying)
        assertTrue(player.playWhenReady)

        manager.onAppBackgrounded()
        assertFalse(player.playWhenReady)
        manager.onAppBackgrounded()
        manager.onAppForegrounded()
        assertTrue(player.playWhenReady)
    }

    @Test
    fun background_createAndPlayDeferIntent_andPauseCancelsResume() {
        val manager = manager()
        manager.initialize(config())
        manager.setSources(listOf(source("a", 0)))
        manager.onAppBackgrounded()
        manager.createController(1, "a", autoPlay = true, looping = false)
        manager.createController(2, "a", autoPlay = false, looping = false)
        manager.createController(3, "a", autoPlay = false, looping = false)
        val autoplay = assertNotNull(manager.playerFor(1))
        val requested = assertNotNull(manager.playerFor(2))
        val paused = assertNotNull(manager.playerFor(3))
        manager.play(2)
        manager.pause(1)
        assertFalse(autoplay.playWhenReady)
        assertFalse(requested.playWhenReady)
        assertFalse(paused.playWhenReady)

        manager.onAppForegrounded()
        assertFalse(autoplay.playWhenReady)
        assertTrue(requested.playWhenReady)
        assertFalse(paused.playWhenReady)
    }

    @Test
    fun background_autoplayResumesButDisposedIntentDoesNotSurviveControllerReuse() {
        val manager = manager()
        manager.initialize(config())
        manager.setSources(listOf(source("a", 0)))
        manager.onAppBackgrounded()
        manager.createController(1, "a", autoPlay = true, looping = false)
        manager.createController(2, "a", autoPlay = true, looping = false)
        manager.disposeController(2)
        manager.createController(2, "a", autoPlay = false, looping = false)
        assertFalse(assertNotNull(manager.playerFor(1)).playWhenReady)

        manager.onAppForegrounded()
        assertTrue(assertNotNull(manager.playerFor(1)).playWhenReady)
        assertFalse(assertNotNull(manager.playerFor(2)).playWhenReady)
    }

    @Test
    fun initializeWhileBackgrounded_doesNotEnableAutoplay() {
        val manager = manager()
        manager.onAppBackgrounded()
        manager.initialize(config())
        manager.setSources(listOf(source("a", 0)))
        manager.createController(1, "a", autoPlay = true, looping = false)
        assertFalse(assertNotNull(manager.playerFor(1)).playWhenReady)
        manager.onAppForegrounded()
        assertTrue(assertNotNull(manager.playerFor(1)).playWhenReady)
    }

    @Test
    fun duplicateSourceCreation_evictsOldestWithinBudget() {
        val released = mutableListOf<Pair<Int, ReleaseReasonMessage>>()
        val manager = manager { id, reason -> released.add(id to reason) }
        manager.initialize(config(maxActivePlayers = 2, preloadAhead = 0, preloadBehind = 0))
        manager.setSources(listOf(source("only", 0)))

        manager.createController(controllerId = 1, sourceId = "only", autoPlay = false, looping = false)
        manager.createController(controllerId = 2, sourceId = "only", autoPlay = false, looping = false)
        manager.createController(controllerId = 3, sourceId = "only", autoPlay = false, looping = false)

        assertEquals(2, manager.activeControllerCount())
        assertEquals(listOf(1 to ReleaseReasonMessage.EVICTED), released)
    }

    @Test
    fun criticalMemoryPressure_clearsPreloads_andRecoversOnNextInteraction() {
        val manager = manager()
        manager.initialize(config(preloadAhead = 2, preloadBehind = 1))
        manager.setSources(
            listOf(
                source("visible", 0),
                source("next", 1),
                source("far", 2)
            )
        )
        manager.setVisibleSource("visible")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(manager.scheduledPreloadCount() > 0)

        manager.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)

        assertEquals(0, manager.scheduledPreloadCount())
        manager.setVisibleSource("next")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(manager.scheduledPreloadCount() > 0)
    }

    @Test
    fun criticalPressureDrainsPlayersEvictedFromTheActiveWindow() {
        val manager = manager()
        manager.initialize(config(maxActivePlayers = 2))
        manager.setSources(listOf(source("visible", 0), source("next", 1)))
        manager.setVisibleSource("visible")
        manager.createController(1, "visible", false, false)
        manager.createController(2, "next", false, false)
        manager.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        assertNotNull(manager.playerFor(1))
        assertNull(manager.playerFor(2))
        assertEquals(0, manager.pooledPlayerCount())
    }

    @Test
    fun reverseWindowRetainsBackwardNeighbourAndEvictsForwardNeighbour() {
        val manager = manager()
        manager.initialize(config(maxActivePlayers = 3, preloadAhead = 2, preloadBehind = 0))
        val sources = (0..6).map { source("s$it", it) }
        manager.setSources(sources)
        manager.setVisibleSource("s5")
        manager.createController(1, "s3", false, false)
        manager.createController(2, "s5", false, false)
        manager.setVisibleSource("s4")
        assertNotNull(manager.playerFor(1))
        assertNull(manager.playerFor(2))
        manager.setSources(sources.dropLast(1))
        assertNotNull(manager.playerFor(1))
    }

    @Test
    fun disabledPreloadingDoesNotWaitForAnotherEngineToOpenCache() {
        var open: Runnable? = null
        MediaCache.retain()
        try {
            val context = ApplicationProvider.getApplicationContext<Application>()
            MediaCache.configure(context, 1048576L) { open = it }
            assertNotNull(open)
            val manager = manager()
            manager.initialize(config())
            manager.setSources((0..3).map { source("s$it", it) })
            manager.setVisibleSource("s1")
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(manager.scheduledPreloadCount() > 0)
            assertEquals(false, manager.preloadManagerUsesCache())
            open!!.run()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(false, manager.preloadManagerUsesCache())
        } finally {
            MediaCache.release()
        }
    }

    @Test
    fun explicitHostDisposalReportsDisposed() {
        val released = mutableListOf<ReleaseReasonMessage>()
        val manager = manager { _, reason -> released.add(reason) }
        manager.initialize(config())
        manager.setSources(listOf(source("a", 0)))
        manager.createController(1, "a", false, false)
        val plugin = NativeFeedPlayerPlugin()
        NativeFeedPlayerPlugin::class.java.getDeclaredField("exoPlayerManager")
            .apply { isAccessible = true }.set(plugin, manager)
        plugin.disposeAll()
        assertEquals(listOf(ReleaseReasonMessage.DISPOSED), released)
    }

    @Test
    fun criticalPressurePreventsDeferredCacheReadyFromRestartingPreloads() {
        val manager = manager()
        manager.initialize(config(preloadAhead = 2, preloadBehind = 1))
        manager.setSources((0..2).map { source("s$it", it) })
        manager.setVisibleSource("s0")
        manager.onLowMemory()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, manager.scheduledPreloadCount())
        manager.setVisibleSource("s1")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(manager.scheduledPreloadCount() > 0)
    }

    @Test
    fun cacheOwnershipFollowsEnabledSessions() {
        val first = manager()
        val second = manager()
        val enabled = config().copy(cache = CachePolicyMessage(enabled = true, maxBytes = 2_097_152))
        val reduced = config().copy(cache = CachePolicyMessage(enabled = true, maxBytes = 1_048_576))
        val disabled = config()
        first.initialize(enabled)
        assertTrue(MediaCache.isReady)
        val firstCache = MediaCache.activeCache()
        first.initialize(enabled)
        assertTrue(MediaCache.activeCache() === firstCache)
        second.initialize(disabled)
        assertTrue(MediaCache.activeCache() === firstCache)
        first.initialize(reduced)
        val original = assertNotNull(MediaCache.activeCache())
        assertTrue(original !== firstCache)
        assertEquals(1_048_576L, MediaCache.configuredMaxBytesForTesting())
        second.initialize(enabled)
        assertTrue(MediaCache.activeCache() === original)
        assertEquals(1_048_576L, MediaCache.configuredMaxBytesForTesting())
        first.disposeAll()
        assertTrue(MediaCache.activeCache() === original)
        second.initialize(disabled)
        assertFalse(MediaCache.isReady)
        second.initialize(enabled)
        assertTrue(MediaCache.isReady)
        assertTrue(MediaCache.activeCache() !== original)
        assertEquals(2_097_152L, MediaCache.configuredMaxBytesForTesting())
        second.disposeAll()
        assertFalse(MediaCache.isReady)
    }

    @Test
    fun reinitializingEnabledSessionRetriesFailedCacheOpen() {
        val manager = manager()
        val enabled = config().copy(cache = CachePolicyMessage(enabled = true, maxBytes = 1_048_576))
        var attempts = 0
        MediaCache.cacheFactory = { directory, evictor, provider ->
            attempts++
            if (attempts == 1) throw IllegalStateException("cache open failed")
            SimpleCache(directory, evictor, provider)
        }
        try {
            manager.initialize(enabled)
            assertFalse(MediaCache.isReady)
            manager.initialize(enabled)
            assertEquals(2, attempts)
            assertTrue(MediaCache.isReady)
            manager.disposeAll()
            assertFalse(MediaCache.isReady)
        } finally {
            MediaCache.cacheFactory = null
            manager.disposeAll()
        }
    }

    @Test
    fun disposeAll_releasesEveryControllerWithEngineDetachedReason() {
        val released = mutableListOf<Pair<Int, ReleaseReasonMessage>>()
        val manager = manager { id, reason -> released.add(id to reason) }
        manager.initialize(config())
        manager.setSources(listOf(source("a", 0), source("b", 1)))
        manager.createController(controllerId = 1, sourceId = "a", autoPlay = false, looping = false)
        manager.createController(controllerId = 2, sourceId = "b", autoPlay = false, looping = false)

        manager.disposeAll()

        assertEquals(
            setOf(1 to ReleaseReasonMessage.ENGINE_DETACHED, 2 to ReleaseReasonMessage.ENGINE_DETACHED),
            released.toSet()
        )
        assertEquals(0, manager.activeControllerCount())
    }
}
