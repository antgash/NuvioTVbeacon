package com.nuvio.tv.core.profile

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Size
import coil3.toBitmap
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.sync.ProfileSyncService
import com.nuvio.tv.core.sync.StartupSyncService
import com.nuvio.tv.core.sync.androidtv.AndroidTvChannelSyncService
import com.nuvio.tv.data.local.ProfileDataStore
import com.nuvio.tv.data.local.ProfileLockStateDataStore
import com.nuvio.tv.data.remote.supabase.AvatarRepository
import com.nuvio.tv.data.repository.MemberAccessRepository
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.CosmeticEntitlement
import com.nuvio.tv.domain.model.UserProfile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lets a home-screen launcher show Nuvio's profiles and switch between them.
 *
 * The launcher reads [LauncherProfileProvider] (`content://<applicationId>.launcher/profiles`),
 * watches it for changes, and calls `switch_profile` on it. Profiles protected by a PIN are never
 * switched from outside: the launcher is told `pin_required` and opens Nuvio's own profile screen
 * with [EXTRA_SHOW_PROFILES] instead, so the PIN is still entered inside Nuvio.
 */
@Singleton
class LauncherProfileBridge @Inject constructor(
    @ApplicationContext private val context: Context,
    private val profileManager: ProfileManager,
    private val profileDataStore: ProfileDataStore,
    private val profileLockStateDataStore: ProfileLockStateDataStore,
    private val profileSyncService: ProfileSyncService,
    private val startupSyncService: StartupSyncService,
    private val authManager: AuthManager,
    private val avatarRepository: AvatarRepository,
    private val memberAccessRepository: MemberAccessRepository,
    private val themeDataStore: com.nuvio.tv.data.local.ThemeDataStore,
    private val watchProgressRepository: com.nuvio.tv.domain.repository.WatchProgressRepository,
    private val traktSettingsDataStore: com.nuvio.tv.data.local.TraktSettingsDataStore,
    private val channelSyncService: dagger.Lazy<AndroidTvChannelSyncService>,
    private val collectionsDataStore: dagger.Lazy<com.nuvio.tv.data.local.CollectionsDataStore>,
    private val collectionSyncService: dagger.Lazy<com.nuvio.tv.core.sync.CollectionSyncService>
) {
    companion object {
        private const val TAG = "LauncherProfileBridge"
        private const val PREFS = "launcher_profile_bridge"
        private const val KEY_LAUNCHER_PROFILE = "launcher_profile_id"

        /** Intent extra on MainActivity: show the profile picker (used for PIN-protected profiles). */
        const val EXTRA_SHOW_PROFILES = "com.nuvio.tv.extra.SHOW_PROFILES"

        /**
         * Intent extra on anything a launcher opens in Nuvio (a title, Continue watching): go straight into the
         * profile that is already active instead of asking who's watching. Ignored for PIN-protected profiles.
         */
        const val EXTRA_USE_ACTIVE_PROFILE = "com.nuvio.tv.extra.USE_ACTIVE_PROFILE"

        fun authority(context: Context) = "${context.packageName}.launcher"
        fun profilesUri(context: Context): Uri = Uri.parse("content://${authority(context)}/profiles")
        fun avatarUri(context: Context, profileId: Int, version: String): Uri =
            Uri.parse("content://${authority(context)}/avatar/$profileId?v=$version")
    }

    enum class SwitchResult(val code: String) {
        OK("ok"), PIN_REQUIRED("pin_required"), NOT_FOUND("not_found"), FAILED("failed")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _launcherProfileId = MutableStateFlow(prefs.getInt(KEY_LAUNCHER_PROFILE, 0).takeIf { it > 0 })

    /**
     * The profile a launcher last switched to (kept across restarts). While it is still the active profile,
     * MainActivity treats it as already chosen, so opening Nuvio (or a title from the launcher) goes straight
     * into it instead of the profile picker. Choosing a profile inside Nuvio makes it stop matching.
     */
    val launcherProfileId: StateFlow<Int?> = _launcherProfileId.asStateFlow()

    private val _showPickerRequested = MutableStateFlow(false)

    /** True when a launcher asked Nuvio to show its profile picker; MainActivity consumes it. */
    val showPickerRequested: StateFlow<Boolean> = _showPickerRequested.asStateFlow()

    /**
     * The accent colour of a profile's Nuvio theme (what Nuvio uses for highlights), as "#RRGGBB", or null when it can't be read.
     * Resolved the same way Nuvio does, so a theme the account hasn't unlocked shows as White, as it does in Nuvio.
     */
    suspend fun themeAccentHex(profileId: Int): String? = try {
        val access = memberAccessRepository.access.value
        val selection = themeDataStore.selectionFor(profileId)
        val theme = com.nuvio.tv.domain.model.resolveAppTheme(selection.theme, access.entitlements)
        val custom = com.nuvio.tv.domain.model.resolveCustomThemeColors(selection.customColors, access.tier)
        val argb = com.nuvio.tv.ui.theme.ThemeColors.getColorPalette(theme, custom).secondary.toArgb()
        String.format("#%06X", argb and 0xFFFFFF)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "themeAccentHex", e)
        null
    }

    @Volatile private var lastCollectionsPull = 0L

    /**
     * The active profile's collections for a launcher, as JSON:
     * `{"profile":<id>,"collections":[{"id","title","folders":[{"id","title","cover","gif","emoji","shape","hide_title","backdrop","logo"}]}]}`.
     * Only names and artwork links: the folders' sources (addons, TMDB, Trakt lists) stay inside Nuvio.
     * [pull] first fetches the profile's collections from the Nuvio account (at most every 3 minutes unless [force]),
     * so changes made on another device show up without opening Nuvio.
     */
    suspend fun collectionsJson(pull: Boolean, force: Boolean): String {
        withTimeoutOrNull(5_000L) { profileManager.activeProfileReady.first { it } }
        val now = System.currentTimeMillis()
        if (pull && (force || now - lastCollectionsPull > 3 * 60_000L)) {
            lastCollectionsPull = now
            try {
                withTimeoutOrNull(8_000L) {
                    val state = authManager.authState.first { it !is AuthState.Loading }
                    if (state is AuthState.FullAccount) collectionSyncService.get().pullFromRemote()
                    Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "collections pull", e)
            }
        }
        val list = collectionsDataStore.get().getCurrentCollections()
        val out = org.json.JSONArray()
        list.forEach { c ->
            val folders = org.json.JSONArray()
            c.folders.forEach { f ->
                folders.put(org.json.JSONObject().apply {
                    put("id", f.id)
                    put("title", f.title)
                    f.coverImageUrl?.takeIf { it.isNotBlank() }?.let { put("cover", it) }
                    if (f.focusGifEnabled) f.focusGifUrl?.takeIf { it.isNotBlank() }?.let { put("gif", it) }
                    f.coverEmoji?.takeIf { it.isNotBlank() }?.let { put("emoji", it) }
                    put("shape", f.tileShape.name.lowercase())
                    put("hide_title", f.hideTitle)
                    f.heroBackdropUrl?.takeIf { it.isNotBlank() }?.let { put("backdrop", it) }
                    f.titleLogoUrl?.takeIf { it.isNotBlank() }?.let { put("logo", it) }
                })
            }
            out.put(org.json.JSONObject().apply {
                put("id", c.id)
                put("title", c.title)
                put("folders", folders)
            })
        }
        return org.json.JSONObject().apply {
            put("profile", profileManager.activeProfileId.value)
            put("collections", out)
        }.toString()
    }

    /**
     * Continue Watching actions for the launcher's long-press menu, the same ones Nuvio's own row offers.
     * [nextUp] marks a "next episode" card, which is dismissed rather than having progress removed.
     */
    suspend fun removeContinueWatching(contentId: String, season: Int?, episode: Int?, nextUp: Boolean): Boolean = try {
        // The launcher's "Continue watching" row mixes in-progress items and next-up cards, so decide here
        // (as Nuvio's own Home does) from what is actually in progress, not from the launcher's flag.
        val inProgress = watchProgressRepository.continueWatching.first().any { it.contentId == contentId }
        if (inProgress || !nextUp) {
            watchProgressRepository.removeProgress(contentId = contentId, season = null, episode = null)
        } else {
            traktSettingsDataStore.addDismissedNextUpKey(contentId.trim())
        }
        runCatching { channelSyncService.get().reconcileFromCache() }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "removeContinueWatching", e)
        false
    }

    suspend fun markContinueWatchingWatched(
        contentId: String, contentType: String, name: String, videoId: String,
        season: Int?, episode: Int?, episodeTitle: String?, poster: String?, backdrop: String?, logo: String?
    ): Boolean = try {
        watchProgressRepository.markAsCompleted(
            com.nuvio.tv.domain.model.WatchProgress(
                contentId = contentId, contentType = contentType, name = name,
                poster = poster, backdrop = backdrop, logo = logo, videoId = videoId,
                season = season, episode = episode, episodeTitle = episodeTitle,
                position = 1L, duration = 1L, lastWatched = System.currentTimeMillis(), progressPercent = 100f
            )
        )
        runCatching { channelSyncService.get().reconcileFromCache() }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "markContinueWatchingWatched", e)
        false
    }

    fun start() {
        // The launcher follows the active profile's theme colour, so tell it when that changes.
        scope.launch {
            combine(themeDataStore.themeSelection, memberAccessRepository.access) { s, a -> s to a.entitlements }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    runCatching { context.contentResolver.notifyChange(profilesUri(context), null) }
                }
        }
        scope.launch {
            combine(
                profileManager.profiles,
                profileManager.activeProfileId,
                profileLockStateDataStore.pinEnabled
            ) { profiles, active, pins -> Triple(profiles, active, pins) }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    runCatching { context.contentResolver.notifyChange(profilesUri(context), null) }
                }
        }
    }

    /**
     * A launcher opened something and wants the active profile used: treat it as the launcher's choice (so the
     * picker is skipped), unless that profile has a PIN. Lock states are checked as for a switch (fails closed).
     */
    fun adoptActiveProfile() {
        scope.launch {
            runCatching {
                val id = profileDataStore.activeProfileId.first()
                if (profileDataStore.profilesList.first().none { it.id == id }) return@runCatching
                if (pinRequired(id)) return@runCatching
                prefs.edit().putInt(KEY_LAUNCHER_PROFILE, id).apply()
                _launcherProfileId.value = id
            }
        }
    }

    /** Forget the launcher's choice (the person asked for Nuvio's own picker). */
    fun clearLauncherProfile() {
        _launcherProfileId.value = null
        prefs.edit().remove(KEY_LAUNCHER_PROFILE).apply()
    }

    fun requestShowPicker() {
        _showPickerRequested.value = true
    }

    fun consumeShowPicker() {
        _showPickerRequested.value = false
    }

    data class Snapshot(val profiles: List<UserProfile>, val activeId: Int, val pins: Map<Int, Boolean>)

    /** Reads straight from storage, so it is right even when the process has only just started. */
    suspend fun snapshot(): Snapshot = Snapshot(
        profiles = profileDataStore.profilesList.first(),
        activeId = profileDataStore.activeProfileId.first(),
        pins = profileLockStateDataStore.pinEnabled.first()
    )

    suspend fun switchTo(profileId: Int): SwitchResult {
        return try {
            if (profileDataStore.profilesList.first().none { it.id == profileId }) return SwitchResult.NOT_FOUND
            if (pinRequired(profileId)) return SwitchResult.PIN_REQUIRED
            if (profileDataStore.activeProfileId.first() != profileId) {
                // ProfileManager only switches to profiles it has loaded; wait for that after a cold start.
                withTimeoutOrNull(5_000) { profileManager.profiles.first { list -> list.any { it.id == profileId } } }
                    ?: return SwitchResult.FAILED
                profileManager.setActiveProfile(profileId)
                withTimeoutOrNull(3_000) { profileManager.activeProfileId.first { it == profileId } }
                // Publish the new profile's saved Continue Watching to the home screen right away, instead of
                // waiting for the sync below and the channel's 2 s debounce. Fresher data follows when it lands.
                withTimeoutOrNull(4_000) { runCatching { channelSyncService.get().reconcileFromCache() } }
                if (authManager.authState.value is AuthState.FullAccount) {
                    startupSyncService.requestSyncNow()
                }
            }
            prefs.edit().putInt(KEY_LAUNCHER_PROFILE, profileId).apply()
            _launcherProfileId.value = profileId
            SwitchResult.OK
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Launcher profile switch failed", error)
            SwitchResult.FAILED
        }
    }

    /** Checks the server's lock states when signed in, so a stale local cache can't skip a PIN. */
    private suspend fun pinRequired(profileId: Int): Boolean {
        if (authManager.authState.value is AuthState.FullAccount) {
            val fresh = profileSyncService.pullProfileLockStates().getOrNull() ?: return true
            profileLockStateDataStore.replaceAll(fresh)
            return fresh[profileId] == true
        }
        return profileLockStateDataStore.pinEnabled.first()[profileId] == true
    }

    fun avatarVersion(profile: UserProfile): String? {
        val source = profile.avatarUrl?.takeIf { it.isNotBlank() } ?: profile.avatarId ?: return null
        return Integer.toHexString(source.hashCode())
    }

    /** Renders the profile's avatar to a small PNG in the cache and returns it, or null if it has none. */
    suspend fun avatarFile(profileId: Int): File? {
        val profile = profileDataStore.profilesList.first().firstOrNull { it.id == profileId } ?: return null
        val version = avatarVersion(profile) ?: return null
        val dir = File(context.cacheDir, "launcher_avatars").apply { mkdirs() }
        val file = File(dir, "${profileId}_$version.png")
        if (file.isFile && file.length() > 0) return file
        val url = resolveAvatarUrl(profile) ?: return null
        val request = ImageRequest.Builder(context)
            .data(url)
            .size(Size(256, 256))
            .allowHardware(false)
            .build()
        val result = context.imageLoader.execute(request) as? SuccessResult ?: return null
        val bitmap = result.image.toBitmap()
        dir.listFiles()?.forEach { if (it.name.startsWith("${profileId}_")) it.delete() }
        val tmp = File(dir, "${file.name}.tmp")
        tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return if (tmp.renameTo(file)) file else null
    }

    private suspend fun resolveAvatarUrl(profile: UserProfile): String? {
        profile.avatarUrl?.takeIf { it.isNotBlank() }?.let { return it }
        val avatarId = profile.avatarId ?: return null
        val memberAccess = memberAccessRepository.access.value.entitlements
            .includes(CosmeticEntitlement.PROFILE_AVATARS)
        val catalog = runCatching { avatarRepository.getAvatarCatalog(memberAccess) }.getOrDefault(emptyList())
        return avatarRepository.getAvatarImageUrl(avatarId, catalog)
    }
}
