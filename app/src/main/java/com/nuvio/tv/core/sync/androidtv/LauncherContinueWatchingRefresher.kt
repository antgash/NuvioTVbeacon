package com.nuvio.tv.core.sync.androidtv

import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.sync.StartupSyncService
import com.nuvio.tv.core.tracking.TrackingProgressRefreshCoordinator
import com.nuvio.tv.core.tracking.TrackingRefreshIntent
import com.nuvio.tv.core.util.isEpisodeReleaseAired
import com.nuvio.tv.data.local.CachedInProgressItem
import com.nuvio.tv.data.local.CachedNextUpItem
import com.nuvio.tv.data.local.ContinueWatchingEnrichmentCache
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.TraktSettingsDataStore
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.ui.screens.home.CwMetaSummary
import com.nuvio.tv.ui.screens.home.resolveNextUpVideoFromMeta
import com.nuvio.tv.ui.screens.home.toCwSummary
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * beacon: brings the home screen's Continue Watching up to date without Nuvio's UI.
 *
 * The launcher row is published from the CW cache, which normally only Nuvio's Home screen writes.
 * So on a second TV the row kept showing what that TV last saw until Nuvio was opened. This pulls the
 * active profile's progress (Nuvio sync, or Trakt/Simkl when the profile uses them), rebuilds the
 * cache from it (in-progress items plus the next episode of series finished elsewhere) and republishes
 * the row. When Nuvio's Home is running it does all of this itself, so only the pull is done then.
 *
 * Runs as a one-off job ([TvChannelRefreshJobService]) when the launcher asks, after boot and after
 * an update. Nothing stays running.
 */
@Singleton
class LauncherContinueWatchingRefresher @Inject constructor(
    private val profileManager: ProfileManager,
    private val startupSyncService: StartupSyncService,
    private val trackingRefresh: TrackingProgressRefreshCoordinator,
    private val watchProgressRepository: WatchProgressRepository,
    private val traktSettingsDataStore: TraktSettingsDataStore,
    private val layoutPreferenceDataStore: LayoutPreferenceDataStore,
    private val metaRepository: MetaRepository,
    private val cwEnrichmentCache: ContinueWatchingEnrichmentCache,
    private val channelSyncService: Lazy<AndroidTvChannelSyncService>,
    private val traktProgress: com.nuvio.tv.data.repository.TraktProgressService,
    private val authManager: com.nuvio.tv.core.auth.AuthManager,
    private val trackingProviders: com.nuvio.tv.core.tracking.TrackingProgressProviderRegistry
) {
    companion object {
        private const val TAG = "LauncherCwRefresh"
        /** Launcher requests closer together than this are answered by the last refresh. */
        const val MIN_INTERVAL_MS = 3 * 60_000L
        private const val MAX_NEXT_UP_LOOKUPS = 8
        private const val META_TIMEOUT_MS = 6_000L

        private val homePipelines = AtomicInteger(0)
        @Volatile private var lastRequestAtMs = 0L

        /** Called by Nuvio's Home when its Continue Watching pipeline starts. */
        fun trackHomePipeline(job: Job?) {
            if (job == null) return
            homePipelines.incrementAndGet()
            job.invokeOnCompletion { homePipelines.decrementAndGet() }
        }

        /** True when a launcher request should start a refresh (not throttled); records the request. */
        fun shouldRefresh(force: Boolean): Boolean {
            val now = SystemClock.elapsedRealtime()
            synchronized(this) {
                if (!force && lastRequestAtMs != 0L && now - lastRequestAtMs < MIN_INTERVAL_MS) return false
                lastRequestAtMs = now
            }
            return true
        }
    }

    private val mutex = Mutex()

    /**
     * False only when this TV has neither a Nuvio account nor a tracker (Trakt, Simkl, MDBList) signed in, as on
     * a TV where Nuvio has been installed but never opened: there is then nowhere to fetch progress from.
     * Still unsure after a few seconds counts as signed in, so the launcher is never told so wrongly.
     */
    suspend fun hasSignIn(): Boolean {
        val state = withTimeoutOrNull(3_000L) {
            authManager.authState.first { it !is com.nuvio.tv.domain.model.AuthState.Loading }
        } ?: return true
        if (state is com.nuvio.tv.domain.model.AuthState.FullAccount) return true
        return runCatching {
            trackingProviders.providers().any { withTimeoutOrNull(1_000L) { it.isAuthenticated.first() } == true }
        }.getOrDefault(true)
    }

    suspend fun refreshNow(reason: String, force: Boolean = false) {
        // One already on its way answers an ordinary request; a forced one (the TV just woke) waits
        // for it and then runs, since the one running may have skipped the trackers' checks.
        if (!force && mutex.isLocked) return
        mutex.withLock {
            try {
                refresh(reason, force)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Refresh failed ($reason)", e)
            }
        }
    }

    private suspend fun traktSourced(profileId: Int): Boolean = runCatching {
        traktSettingsDataStore.getWatchProgressSource(profileId) ==
            com.nuvio.tv.data.local.WatchProgressSource.TRAKT
    }.getOrDefault(false)

    private suspend fun refresh(reason: String, force: Boolean) {
        withTimeoutOrNull(5_000L) { profileManager.activeProfileReady.first { it } } ?: return
        val profileId = profileManager.activeProfileId.value
        Log.d(TAG, "Refreshing launcher Continue Watching for profile $profileId ($reason)")

        // 1. Fresh progress from wherever this profile keeps it.
        val pulled = runCatching { startupSyncService.pullWatchStateNow() }.getOrDefault(false)
        // Forced (beacon saw the TV wake): ask the trackers afresh, past MDBList's and Simkl's
        // 15-minute wait for automatic checks, so progress from another TV shows straight away.
        val intent = if (force) TrackingRefreshIntent.USER_INITIATED else TrackingRefreshIntent.AUTOMATIC
        // Trakt's refresh only signals its poll loop and returns before anything is fetched, so wait
        // for that fetch to finish; otherwise the row is rebuilt from the progress it had before.
        val traktDoneBefore = traktProgress.refreshesDone.value
        runCatching { trackingRefresh.refreshConnected(intent) }
        if (traktSourced(profileId)) {
            val done = withTimeoutOrNull(15_000L) { traktProgress.refreshesDone.first { it > traktDoneBefore } }
            Log.d(TAG, "Trakt fetch ${if (done != null) "finished" else "still running after 15s"}")
        }
        val loaded = withTimeoutOrNull(20_000L) {
            watchProgressRepository.observeRemoteProgressLoaded().first { it }
        } ?: false
        Log.d(TAG, "Pulled=$pulled providerLoaded=$loaded")

        if (profileManager.activeProfileId.value != profileId) return
        if (homePipelines.get() > 0) {
            // Nuvio's Home is alive and rebuilds the cache from the pulled data on its own.
            Log.d(TAG, "Home pipeline running; leaving the cache to it")
            return
        }

        // 2. Rebuild the cache the launcher row is published from.
        val items = withTimeoutOrNull(10_000L) { watchProgressRepository.allProgress.first() } ?: return
        val seeds = withTimeoutOrNull(10_000L) { watchProgressRepository.observeNextUpSeeds().first() } ?: emptyList()
        val daysCap = traktSettingsDataStore.continueWatchingDaysCap.first()
        val dismissed = traktSettingsDataStore.dismissedNextUpKeys.first().mapTo(mutableSetOf()) { it.trim() }
        val showUnaired = layoutPreferenceDataStore.showUnairedNextUp.first()
        val cutoffMs = watchProgressRepository.activeProviderContinueWatchingCutoffEpochMs(
            daysCap = daysCap,
            nowEpochMs = System.currentTimeMillis()
        )
        fun recent(p: WatchProgress) = cutoffMs == null || p.lastWatched >= cutoffMs

        val oldInProgress = runCatching { cwEnrichmentCache.getInProgressSnapshot() }.getOrDefault(emptyList())
        val oldNextUp = runCatching { cwEnrichmentCache.getNextUpSnapshot() }.getOrDefault(emptyList())

        // Latest in-progress entry per title.
        val inProgress = items.asSequence()
            .filter { it.isInProgress() && recent(it) }
            .sortedByDescending { it.lastWatched }
            .distinctBy { it.contentId }
            .toList()

        // Latest finished episode per series: what "next episode" is worked out from.
        val latestSeeds = seeds.asSequence()
            .filter { isSeries(it.contentType) && it.season != null && it.episode != null && recent(it) }
            .filter { it.contentId.trim() !in dismissed }
            .sortedByDescending { it.lastWatched }
            .distinctBy { it.contentId }
            .toList()

        // A series finished more recently than its in-progress episode shows its next episode instead.
        val seedByContent = latestSeeds.associateBy { it.contentId }
        val keptInProgress = inProgress.filter { p ->
            val seed = seedByContent[p.contentId]
            seed == null || !isSeries(p.contentType) || p.lastWatched >= seed.lastWatched
        }
        val inProgressIds = keptInProgress.mapTo(mutableSetOf()) { it.contentId }

        val oldNextUpByContent = oldNextUp.associateBy { it.contentId }
        val newNextUp = mutableListOf<CachedNextUpItem>()
        var lookups = 0

        val newInProgress = keptInProgress.map { p ->
            val cached = p.toCached(oldInProgress)
            if (realTitleOrNull(cached.name, p.contentId) != null) return@map cached
            // The tracker only knew the ID: use the title shown before, else ask the add-ons.
            val title = oldInProgress.firstOrNull { it.contentId == p.contentId }
                ?.let { realTitleOrNull(it.name, p.contentId) }
                ?: oldNextUpByContent[p.contentId]?.let { realTitleOrNull(it.name, p.contentId) }
                ?: if (lookups < MAX_NEXT_UP_LOOKUPS) {
                    lookups++
                    resolveMeta(p)?.let { realTitleOrNull(it.name, p.contentId) }
                } else null
            if (title != null) cached.copy(name = title) else cached
        }

        for (seed in latestSeeds) {
            if (seed.contentId in inProgressIds) continue
            val old = oldNextUpByContent[seed.contentId]
            // A card saved with an ID for a title is looked up again, so it doesn't stay that way.
            if (old != null && old.seedSeason == seed.season && old.seedEpisode == seed.episode &&
                realTitleOrNull(old.name, seed.contentId) != null
            ) {
                newNextUp += old   // same episode as before, nothing to look up
                continue
            }
            if (lookups >= MAX_NEXT_UP_LOOKUPS) {
                old?.let { newNextUp += it }
                continue
            }
            lookups++
            val meta = resolveMeta(seed)
            val built = meta?.let { buildNextUp(seed, it, showUnaired) }
            when {
                built != null -> newNextUp += built
                // Details couldn't be fetched: keep what was there rather than dropping the series.
                // (With details but no next episode, the series is caught up and the card goes.)
                meta == null && old != null -> newNextUp += old
            }
        }
        // Next-up cards whose series has no seed any more (e.g. unmarked) go only once progress is in.
        if (!loaded) {
            val have = newNextUp.mapTo(mutableSetOf()) { it.contentId } + inProgressIds
            oldNextUp.filter { it.contentId !in have && it.contentId.trim() !in dismissed }.forEach { newNextUp += it }
        }

        if (profileManager.activeProfileId.value != profileId || homePipelines.get() > 0) return
        cwEnrichmentCache.saveInProgressSnapshot(newInProgress, force = true)
        cwEnrichmentCache.saveNextUpSnapshot(newNextUp, force = true)
        channelSyncService.get().reconcileFromCache()
        Log.d(TAG, "Launcher row rebuilt: ${newInProgress.size} in progress, ${newNextUp.size} next up ($lookups looked up)")
    }

    private fun buildNextUp(seed: WatchProgress, meta: CwMetaSummary, showUnaired: Boolean): CachedNextUpItem? {
        val next = resolveNextUpVideoFromMeta(seed, meta, showUnaired) ?: return null
        val season = next.season ?: return null
        val episode = next.episode ?: return null
        val released = next.released?.trim()?.takeIf { it.isNotBlank() }
        val hasAired = isEpisodeReleaseAired(released) ?: true
        return CachedNextUpItem(
            contentId = seed.contentId,
            contentType = seed.contentType,
            name = realTitleOrNull(seed.name, seed.contentId) ?: meta.name.takeIf { it.isNotBlank() } ?: seed.contentId,
            poster = seed.poster ?: meta.poster,
            backdrop = seed.backdrop ?: meta.backdropUrl,
            logo = seed.logo ?: meta.logo,
            videoId = next.id.takeIf { it.isNotBlank() } ?: "${seed.contentId}:$season:$episode",
            season = season,
            episode = episode,
            episodeTitle = next.title?.takeIf { it.isNotBlank() },
            episodeDescription = next.overview,
            thumbnail = next.thumbnail,
            released = released,
            hasAired = hasAired,
            lastWatched = seed.lastWatched,
            genres = meta.genres,
            releaseInfo = meta.releaseInfo,
            sortTimestamp = seed.lastWatched,
            seedSeason = seed.season,
            seedEpisode = seed.episode
        )
    }

    private suspend fun resolveMeta(progress: WatchProgress): CwMetaSummary? {
        val ids = buildList {
            add(progress.contentId)
            if (progress.contentId.startsWith("tmdb:")) add(progress.contentId.substringAfter(':'))
        }.distinct()
        val types = listOf(progress.contentType, "series", "tv").distinct()
        for (allAddons in listOf(false, true)) {
            for (type in types) for (id in ids) {
                val result = withTimeoutOrNull(META_TIMEOUT_MS) {
                    val flow = if (allAddons) metaRepository.getMetaFromAllAddons(type = type, id = id)
                    else metaRepository.getMetaFromPrimaryAddon(type = type, id = id)
                    flow.first { it !is NetworkResult.Loading }
                }
                val meta = (result as? NetworkResult.Success<*>)?.data as? Meta
                if (meta != null) return meta.toCwSummary()
            }
        }
        return null
    }

    /** Keeps the artwork and details Nuvio's Home added last time, when it's still the same episode. */
    private fun WatchProgress.toCached(old: List<CachedInProgressItem>): CachedInProgressItem {
        val prev = old.firstOrNull { it.contentId == contentId && it.videoId == videoId }
        return CachedInProgressItem(
            contentId = contentId,
            contentType = contentType,
            name = name.ifBlank { prev?.name ?: name },
            poster = poster ?: prev?.poster,
            backdrop = backdrop ?: prev?.backdrop,
            logo = logo ?: prev?.logo,
            videoId = videoId,
            season = season,
            episode = episode,
            episodeTitle = episodeTitle ?: prev?.episodeTitle,
            position = position,
            duration = duration,
            lastWatched = lastWatched,
            progressPercent = progressPercent,
            episodeThumbnail = prev?.episodeThumbnail,
            episodeDescription = prev?.episodeDescription,
            episodeImdbRating = prev?.episodeImdbRating,
            genres = prev?.genres ?: emptyList(),
            releaseInfo = prev?.releaseInfo,
            contentLanguage = prev?.contentLanguage,
            ratingVisible = prev?.ratingVisible ?: true
        )
    }

    private fun isSeries(type: String?): Boolean =
        type == "series" || type == "tv" || type == "anime"
}
