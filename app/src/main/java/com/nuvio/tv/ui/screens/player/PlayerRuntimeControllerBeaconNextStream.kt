package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.core.debrid.DirectDebridPlayableResult
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Nuvio Beacon on Nuvio's stable releases, which don't have Nuvio's own source fallback yet.

private const val BEACON_NEXT_STREAM_MAX = 3
private const val BEACON_NEXT_STREAM_POLL_COUNT = 30
private const val BEACON_NEXT_STREAM_POLL_INTERVAL_MS = 500L

private fun Stream.beaconNextStreamKey(): String =
    getEffectiveInfoHash()?.lowercase()?.let { hash -> "torrent:$addonName:$hash:${getEffectiveFileIdx() ?: -1}" }
        ?: getStreamUrl()?.let { url -> "url:$url" }
        ?: "meta:$addonName:${name.orEmpty()}:${description.orEmpty()}"

/**
 * Nuvio Beacon: when a stream can't start and switching player can't help (the video is beyond what this device
 * can decode, or the other engine has already been tried on it), plays the next stream in the list instead of
 * stopping on the error, up to [BEACON_NEXT_STREAM_MAX] streams per title. Covers a stream the person picked too.
 *
 * Returns `true` when the next stream is being tried and the error must not be shown yet.
 */
internal fun PlayerRuntimeController.tryBeaconNextStream(errorMessage: String): Boolean {
    if (beaconNextStreamJob?.isActive == true) return true
    if (hasRenderedFirstFrame) return false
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
    if (!beyondDevice && !otherEngineTried && !alreadyMovingOn) return false
    if (beaconNextStreamAttempts >= BEACON_NEXT_STREAM_MAX) return false
    beaconNextStreamTried += "url:$failedUrl"
    val season = currentSeason
    val episode = currentEpisode

    beaconNextStreamJob = scope.launch {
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
                s.beaconNextStreamKey() !in beaconNextStreamTried && s.getStreamUrl() != failedUrl &&
                    !com.nuvio.tv.core.player.DeviceVideoCaps.isBeyondDevice(s)
            }
            if (next == null) {
                val searchDone = !sources.isLoadingSourceStreams &&
                    (all.isNotEmpty() || sources.sourceStreamsError != null)
                if (searchDone || polls >= BEACON_NEXT_STREAM_POLL_COUNT) break
                delay(BEACON_NEXT_STREAM_POLL_INTERVAL_MS)
                polls++
                continue
            }
            beaconNextStreamTried += next.beaconNextStreamKey()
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
