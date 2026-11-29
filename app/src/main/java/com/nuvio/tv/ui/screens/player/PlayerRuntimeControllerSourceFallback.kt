package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.core.debrid.DirectDebridPlayableResult
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val SOURCE_FALLBACK_POLL_COUNT = 30
private const val SOURCE_FALLBACK_POLL_INTERVAL_MS = 500L

/**
 * Treats a source that shows no first frame within the configured start-up time as failed, so it
 * falls back to the next matching source. It has an effect only where that fallback applies. It
 * runs for both engines; the mpv startup watchdog keeps its own limits, so whichever fires first
 * starts the fallback.
 */
internal fun PlayerRuntimeController.scheduleSourceStartupTimeout() {
    sourceStartupTimeoutJob?.cancel()
    val url = currentStreamUrl
    sourceStartupTimeoutJob = scope.launch {
        val timeoutSeconds = streamAutoPlayFallbackStartupTimeoutSeconds
        delay(timeoutSeconds * 1_000L)
        if (hasRenderedFirstFrame || currentStreamUrl != url) return@launch
        if (_uiState.value.error != null || isInBackground) return@launch
        // The last source allowed keeps loading, as it would without the fallback.
        if (sourceFallbackAttempts >= streamAutoPlayFallbackMaxSources) return@launch
        val message = context.getString(R.string.player_error_source_startup_timeout, timeoutSeconds)
        if (tryFallbackToNextSourceAfterError(message)) {
            Log.w(PlayerRuntimeController.TAG, "Source showed no first frame in ${timeoutSeconds}s, falling back")
        }
    }
}

/**
 * Starts the fallback over for a stream that replaced the playing one in place, such as the next
 * episode. Only a stream auto source selection picked falls back, [autoSelection] then holds the
 * sources tried before it, and the count belongs to the episode the sources were tried for.
 */
internal fun PlayerRuntimeController.restartSourceFallback(
    playbackUrl: String,
    autoSelection: SourceFallbackHandoff.TriedSources?
) {
    sourceFallbackJob?.cancel()
    autoSelectedSourceUrl = playbackUrl.takeIf { url ->
        autoSelection != null && url.isNotBlank() && !url.startsWith("torrent://")
    }
    sourceFallbackAttempts = autoSelection?.attempts ?: 0
    sourceFallbackTriedKeys.clear()
    autoSelection?.let { tried -> sourceFallbackTriedKeys += tried.keys }
}

/** Shows [errorMessage] as the playback error unless the next matching source is tried instead. */
internal fun PlayerRuntimeController.showErrorUnlessSourceFallback(errorMessage: String) {
    if (tryFallbackToNextSourceAfterError(errorMessage)) return
    _uiState.update {
        it.copy(
            error = errorMessage,
            isBuffering = false,
            showLoadingOverlay = false,
            showPauseOverlay = false
        )
    }
}

/**
 * When the auto-selected source fails before playback starts, quietly plays the next source that
 * auto source selection would pick, up to the configured number of further sources. It never
 * applies to a source the user picked, and it excludes the engine switch on error.
 *
 * Returns `true` when a fallback was started and the error must not be shown yet.
 */
internal fun PlayerRuntimeController.tryFallbackToNextSourceAfterError(errorMessage: String): Boolean {
    if (sourceFallbackJob?.isActive == true) return true
    if (tryBeaconNextStream(errorMessage)) return true
    if (!streamAutoPlayFallbackActive || autoSwitchInternalPlayerOnErrorEnabled) return false
    if (hasRenderedFirstFrame && !tunneledFirstFrameAssumed) return false
    val failedUrl = currentStreamUrl
    if (failedUrl.isBlank() || failedUrl != autoSelectedSourceUrl) return false
    if (sourceFallbackAttempts >= streamAutoPlayFallbackMaxSources) {
        // The last source tried was saved for reuse when it started playing, but it failed.
        streamCacheKey?.let { key -> scope.launch { streamLinkCacheDataStore.remove(key) } }
        return false
    }
    val videoId = currentVideoId ?: contentId ?: return false

    val state = _uiState.value
    val failedAddonName = currentAddonName
    val failedInfoHash = state.currentStreamInfoHash ?: navigationArgs.infoHash
    sourceFallbackTriedKeys += "url:$failedUrl"
    val season = currentSeason
    val episode = currentEpisode

    sourceFallbackJob = scope.launch {
        showRecoveryOverlay()
        // Joins the shared source search, so results the stream screen already found are reused.
        loadSourceStreams(forceRefresh = false)
        val settings = playerSettingsDataStore.playerSettings.first()
        val installedAddonNames = streamAddonsFor(videoId).map { it.displayName }.toSet()

        var polls = 0
        while (sourceFallbackAttempts < streamAutoPlayFallbackMaxSources) {
            val sources = _uiState.value
            val next = nextSourceFallbackCandidate(
                streams = sources.sourceAllStreams,
                settings = settings,
                installedAddonNames = installedAddonNames,
                triedKeys = sourceFallbackTriedKeys,
                failedAddonName = failedAddonName,
                failedInfoHash = failedInfoHash
            )
            if (next == null) {
                val searchDone = !sources.isLoadingSourceStreams &&
                    (sources.sourceAllStreams.isNotEmpty() || sources.sourceStreamsError != null)
                if (searchDone || polls >= SOURCE_FALLBACK_POLL_COUNT) break
                delay(SOURCE_FALLBACK_POLL_INTERVAL_MS)
                polls++
                continue
            }
            sourceFallbackTriedKeys += next.sourceFallbackKey()
            sourceFallbackAttempts++

            val playable = (directDebridResolver.resolveToPlayableStream(next, season, episode)
                as? DirectDebridPlayableResult.Success)?.stream
            val url = playable?.getStreamUrl()
            if (playable == null || url.isNullOrBlank() || url == failedUrl) {
                Log.d(PlayerRuntimeController.TAG, "Fallback source from ${next.addonName} has no playable link, trying the next one")
                continue
            }
            Log.i(
                PlayerRuntimeController.TAG,
                "Source failed to start, falling back to ${playable.name ?: playable.addonName} from ${playable.addonName}"
            )
            switchToSourceStream(playable)
            autoSelectedSourceUrl = currentStreamUrl
            sourceFallbackTriedKeys += "url:$currentStreamUrl"
            return@launch
        }

        // The last source that failed may have been saved for reuse.
        streamCacheKey?.let { streamLinkCacheDataStore.remove(it) }
        _uiState.update {
            it.copy(
                error = errorMessage,
                isBuffering = false,
                showLoadingOverlay = false,
                showPauseOverlay = false
            )
        }
    }
    return true
}

/**
 * The best stream auto source selection would pick from [streams], leaving out the sources
 * already tried and other copies of the torrent that failed.
 */
internal fun nextSourceFallbackCandidate(
    streams: List<Stream>,
    settings: PlayerSettings,
    installedAddonNames: Set<String>,
    triedKeys: Set<String>,
    failedAddonName: String?,
    failedInfoHash: String?
): Stream? {
    val untried = streams.filterNot { stream ->
        stream.sourceFallbackKey() in triedKeys ||
            (failedInfoHash != null && stream.addonName == failedAddonName &&
                stream.getEffectiveInfoHash().equals(failedInfoHash, ignoreCase = true))
    }
    return StreamAutoPlaySelector.selectAutoPlayStream(
        streams = untried,
        mode = settings.streamAutoPlayMode,
        regexPattern = settings.streamAutoPlayRegex,
        source = settings.streamAutoPlaySource,
        installedAddonNames = installedAddonNames,
        selectedAddons = settings.streamAutoPlaySelectedAddons,
        selectedPlugins = settings.streamAutoPlaySelectedPlugins
    )
}

/** Identifies a source across fresh, prepared and resolved copies of the same stream. */
internal fun Stream.sourceFallbackKey(): String =
    getEffectiveInfoHash()?.lowercase()?.let { hash -> "torrent:$addonName:$hash:${getEffectiveFileIdx() ?: -1}" }
        ?: getStreamUrl()?.let { url -> "url:$url" }
        ?: "meta:$addonName:${name.orEmpty()}:${description.orEmpty()}"

private const val BEACON_NEXT_STREAM_MAX = 3

/**
 * Nuvio Beacon: when a stream can't start and switching player can't help (the video is beyond what this device
 * can decode, or the other engine has already been tried on it), plays the next stream in the list instead of
 * stopping on the error, up to [BEACON_NEXT_STREAM_MAX] streams per title. Unlike the auto source fallback above,
 * this also covers a stream the person picked, and works with the engine switch on error turned on.
 */
internal fun PlayerRuntimeController.tryBeaconNextStream(errorMessage: String): Boolean {
    if (hasRenderedFirstFrame && !tunneledFirstFrameAssumed) return false
    val failedUrl = currentStreamUrl
    if (failedUrl.isBlank()) return false
    val videoId = currentVideoId ?: contentId ?: return false
    if (beaconNextStreamVideo != videoId) {
        beaconNextStreamVideo = videoId
        beaconNextStreamAttempts = 0
        beaconNextStreamTried.clear()
    }
    val beyondDevice = errorMessage.contains("EXCEEDS_CAPABILITIES", ignoreCase = true)
    val otherEngineTried = engineSwitchedForUrl == failedUrl
    val alreadyMovingOn = beaconNextStreamAttempts > 0
    // The device's decoder can't play this video, but mpv can decode it in software: try mpv on it first, even with
    // "switch player on error" off, unless the picture is too big for software decoding (4K, 8K), where the next
    // stream is the better bet.
    val decoderFailure = beyondDevice || errorMessage.contains("ERROR_CODE_DECOD", ignoreCase = true)
    if (decoderFailure && !otherEngineTried && currentInternalPlayerEngine != InternalPlayerEngine.MVP_PLAYER &&
        !tooBigForSoftwareDecoding(errorMessage) &&
        maybeAutoSwitchInternalPlayerOnStartupError(errorMessage, allowEngineFailover = true, force = true)
    ) {
        Log.i(PlayerRuntimeController.TAG, "Decoder can't play this stream, trying it in mpv: ${errorMessage.take(80)}")
        return true
    }
    if (!beyondDevice && !otherEngineTried && !alreadyMovingOn) return false
    if (beaconNextStreamAttempts >= BEACON_NEXT_STREAM_MAX) return false
    beaconNextStreamTried += "url:$failedUrl"
    val season = currentSeason
    val episode = currentEpisode

    sourceFallbackJob = scope.launch {
        showRecoveryOverlay()
        loadSourceStreams(forceRefresh = false)
        var polls = 0
        while (beaconNextStreamAttempts < BEACON_NEXT_STREAM_MAX) {
            val sources = _uiState.value
            val all = sources.sourceAllStreams
            // The stream after the one that failed, wrapping round; never one already tried.
            val failedAt = all.indexOfFirst { it.getStreamUrl() == failedUrl }
            val ordered = if (failedAt >= 0) all.drop(failedAt + 1) + all.take(failedAt) else all
            val next = ordered.firstOrNull { s ->
                s.sourceFallbackKey() !in beaconNextStreamTried && s.getStreamUrl() != failedUrl &&
                    !com.nuvio.tv.core.player.DeviceVideoCaps.isBeyondDevice(s)
            }
            if (next == null) {
                val searchDone = !sources.isLoadingSourceStreams &&
                    (all.isNotEmpty() || sources.sourceStreamsError != null)
                if (searchDone || polls >= SOURCE_FALLBACK_POLL_COUNT) break
                delay(SOURCE_FALLBACK_POLL_INTERVAL_MS)
                polls++
                continue
            }
            beaconNextStreamTried += next.sourceFallbackKey()
            beaconNextStreamAttempts++
            val playable = (directDebridResolver.resolveToPlayableStream(next, season, episode)
                as? DirectDebridPlayableResult.Success)?.stream
            val url = playable?.getStreamUrl()
            if (playable == null || url.isNullOrBlank() || url == failedUrl) continue
            Log.i(
                PlayerRuntimeController.TAG,
                "Stream can't play here (${errorMessage.take(80)}), trying the next one: ${playable.name ?: playable.addonName}"
            )
            switchToSourceStream(playable)
            beaconNextStreamTried += "url:$currentStreamUrl"
            return@launch
        }
        cancelNextEpisodeAutoPlayOnFatalError()
        // No other stream to move on to: still offer the other player, which is all that's left to try.
        val canStillTryMpv = currentInternalPlayerEngine != InternalPlayerEngine.MVP_PLAYER &&
            engineSwitchedForUrl != currentStreamUrl
        _uiState.update {
            it.copy(
                error = errorMessage,
                showSwitchToMpvErrorAction = canStillTryMpv,
                isBuffering = false,
                showLoadingOverlay = false,
                showPauseOverlay = false
            )
        }
    }
    return true
}

private val VIDEO_SIZE_IN_FORMAT = Regex("""\[(\d{3,5}), (\d{3,5}),""")

/** Whether the video in a decoder error is bigger than 1080p, too much for mpv's software decoding on a TV box. */
private fun tooBigForSoftwareDecoding(errorMessage: String): Boolean {
    val size = VIDEO_SIZE_IN_FORMAT.find(errorMessage) ?: return false
    val width = size.groupValues[1].toIntOrNull() ?: return false
    val height = size.groupValues[2].toIntOrNull() ?: return false
    return width.toLong() * height > 1920L * 1088L
}
