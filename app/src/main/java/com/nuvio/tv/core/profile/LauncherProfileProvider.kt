package com.nuvio.tv.core.profile

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileNotFoundException

/**
 * Read-only view of Nuvio's profiles for home-screen launchers, plus a `switch_profile` call.
 *
 * - `content://<applicationId>.launcher/profiles` — one row per profile: `_id`, `name`, `color`
 *   (`#RRGGBB`), `avatar_uri` (a `content://` image or null), `is_active`, `is_primary`, `has_pin`, `theme_color` (`#RRGGBB`, the accent of the profile's Nuvio theme).
 *   Observers are notified when the list or the active profile changes.
 * - `content://<applicationId>.launcher/avatar/<id>` — the avatar as a PNG.
 * - `call("switch_profile", "<id>", null)` — returns a Bundle with `result`: `ok`, `pin_required`,
 *   `not_found` or `failed`. PIN-protected profiles always return `pin_required`; open MainActivity
 *   with [LauncherProfileBridge.EXTRA_SHOW_PROFILES] so the PIN is entered in Nuvio.
 *
 * - `call("cw_refresh", null, null)` — asks for the home screen's Continue Watching to be brought up to
 *   date in the background (fresh progress for the active profile, then the row republished). Returns at
 *   once with `result` `ok`, or `recent` when one ran in the last few minutes (pass extra `force` to skip that;
 *   forced, the trackers are also asked afresh, past MDBList's and Simkl's 15-minute wait), or `signed_out` when
 *   this TV has no Nuvio account or tracker signed in yet (Nuvio installed but never set up), so nothing can come.
 *   With extra `wait` the refresh runs inside the call instead of as a job (Android may hold a job back for hours
 *   when Nuvio is rarely opened) and the call returns `done` when the row is republished, or `timeout`.
 *
 * - `call("collections", null, extras)` — the active profile's collections (names and folder artwork only) as JSON in
 *   `json`. Extra `pull` fetches them from the Nuvio account first (throttled; `force` skips the throttle).
 *   Open a folder with MainActivity extras `launchMode` = `folder`, `collectionId`, `folderId`.
 *
 * - `call("default_badges", "on" | "off", null)` — beacon's Screensaver > Badges switch: whether profiles without a
 *   badge link of their own show the bundled Slate badges (on until told otherwise). Returns `result` `ok`.
 *
 * - `call("ambient_slides", null, extras)` — beacon's screensaver: the titles Nuvio's own Ambient Mode shows (the
 *   active profile's chosen catalogs, or the hero catalogs), as JSON in `json`:
 *   `{"enabled":bool,"slides":[{"id","title","backdrop","logo","genres":[...]}]}`. Kept for 30 minutes; extra
 *   `force` loads afresh.
 *
 * Only names, colours and avatars are exposed: no account details, tokens or watch data.
 */
class LauncherProfileProvider : ContentProvider() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface BridgeEntryPoint {
        fun launcherProfileBridge(): LauncherProfileBridge
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface AmbientEntryPoint {
        fun ambientSlideLoader(): com.nuvio.tv.ui.screens.ambient.AmbientSlideLoader
        fun ambientModeDataStore(): com.nuvio.tv.data.local.AmbientModeDataStore
    }

    companion object {
        const val METHOD_AMBIENT = "ambient_slides"
        private const val AMBIENT_KEEP_MS = 30L * 60_000L
        @Volatile private var ambientCache: Triple<String, Long, String>? = null   // catalog keys + profile, time, json
        const val METHOD_SWITCH = "switch_profile"
        const val METHOD_CW_REMOVE = "cw_remove"
        const val METHOD_CW_WATCHED = "cw_mark_watched"
        const val METHOD_CW_REFRESH = "cw_refresh"
        const val METHOD_COLLECTIONS = "collections"
        const val METHOD_DEFAULT_BADGES = "default_badges"
        const val RESULT = "result"
        private const val WAIT_TIMEOUT_MS = 75_000L
        private const val PROFILES = 1
        private const val AVATAR = 2
        private val COLUMNS = arrayOf("_id", "name", "color", "avatar_uri", "is_active", "is_primary", "has_pin", "theme_color")
    }

    private lateinit var matcher: UriMatcher

    private val entryPoint: BridgeEntryPoint by lazy {
        EntryPointAccessors.fromApplication(requireNotNull(context).applicationContext, BridgeEntryPoint::class.java)
    }

    override fun onCreate(): Boolean {
        val authority = LauncherProfileBridge.authority(requireNotNull(context))
        matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(authority, "profiles", PROFILES)
            addURI(authority, "avatar/#", AVATAR)
        }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        if (matcher.match(uri) != PROFILES) return null
        val ctx = requireNotNull(context)
        val bridge = entryPoint.launcherProfileBridge()
        val snapshot = runBlocking { bridge.snapshot() }
        val cursor = MatrixCursor(COLUMNS)
        snapshot.profiles.forEach { profile ->
            val avatar = bridge.avatarVersion(profile)?.let {
                LauncherProfileBridge.avatarUri(ctx, profile.id, it).toString()
            }
            cursor.addRow(arrayOf<Any?>(
                profile.id,
                profile.name,
                profile.avatarColorHex,
                avatar,
                if (profile.id == snapshot.activeId) 1 else 0,
                if (profile.isPrimary) 1 else 0,
                if (snapshot.pins[profile.id] == true) 1 else 0,
                runBlocking { bridge.themeAccentHex(profile.id) }
            ))
        }
        cursor.setNotificationUri(ctx.contentResolver, LauncherProfileBridge.profilesUri(ctx))
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (matcher.match(uri) != AVATAR || mode != "r") throw FileNotFoundException(uri.toString())
        val id = uri.lastPathSegment?.toIntOrNull() ?: throw FileNotFoundException(uri.toString())
        val file = runBlocking {
            withTimeoutOrNull(15_000) { entryPoint.launcherProfileBridge().avatarFile(id) }
        } ?: throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == METHOD_DEFAULT_BADGES) {
            val on = when (arg) { "on" -> true; "off" -> false; else -> null }
            if (on != null) com.nuvio.tv.data.local.StreamBadgeSettingsDataStore.setBeaconDefaultBadgesOn(requireNotNull(context), on)
            return Bundle().apply { putString(RESULT, if (on != null) "ok" else "failed") }
        }
        if (method == METHOD_CW_REFRESH) {
            // beacon: a TV where Nuvio was installed but never signed in has nothing to fetch; say so, so the
            // launcher can ask for a sign-in instead of waiting for a row that can't come.
            val ctx = requireNotNull(context)
            val signedIn = runBlocking {
                withTimeoutOrNull(5_000) {
                    EntryPointAccessors.fromApplication(
                        ctx.applicationContext,
                        com.nuvio.tv.core.sync.androidtv.TvChannelRefreshJobService.TvChannelJobEntryPoint::class.java
                    ).launcherRefresher().hasSignIn()
                }
            } ?: true
            if (!signedIn) return Bundle().apply { putString(RESULT, "signed_out") }
            val force = extras?.getBoolean("force", false) == true
            val start = com.nuvio.tv.core.sync.androidtv.LauncherContinueWatchingRefresher
                .shouldRefresh(force = force)
            if (start && extras?.getBoolean("wait", false) == true) {
                // The launcher waits on this call, which keeps this app at the launcher's priority while it runs.
                // A job could instead be held back for hours by Android's app standby when Nuvio is rarely
                // opened on this TV (seen on an onn stick), so do the refresh right here.
                val done = runBlocking {
                    withTimeoutOrNull(WAIT_TIMEOUT_MS) {
                        com.nuvio.tv.core.sync.androidtv.TvChannelRefreshJobService.runRefresh(ctx, force)
                        true
                    }
                } ?: false
                return Bundle().apply { putString(RESULT, if (done) "done" else "timeout") }
            }
            if (start) {
                com.nuvio.tv.core.sync.androidtv.TvChannelRefreshJobService.scheduleImmediate(ctx, force)
            }
            return Bundle().apply { putString(RESULT, if (start) "ok" else "recent") }
        }
        if (method == METHOD_AMBIENT) {
            val json = runBlocking { withTimeoutOrNull(30_000) { ambientJson(extras?.getBoolean("force", false) == true) } }
            return Bundle().apply {
                putString(RESULT, if (json != null) "ok" else "failed")
                if (json != null) putString("json", json)
            }
        }
        if (method == METHOD_COLLECTIONS) {
            val json = runBlocking {
                withTimeoutOrNull(15_000) {
                    entryPoint.launcherProfileBridge().collectionsJson(
                        pull = extras?.getBoolean("pull", false) == true,
                        force = extras?.getBoolean("force", false) == true
                    )
                }
            }
            return Bundle().apply {
                putString(RESULT, if (json != null) "ok" else "failed")
                if (json != null) putString("json", json)
            }
        }
        if (method == METHOD_CW_REMOVE || method == METHOD_CW_WATCHED) return continueWatchingAction(method, arg, extras)
        if (method != METHOD_SWITCH) return null
        val id = arg?.toIntOrNull()
        val result = if (id == null) {
            LauncherProfileBridge.SwitchResult.NOT_FOUND
        } else {
            runBlocking {
                withTimeoutOrNull(20_000) { entryPoint.launcherProfileBridge().switchTo(id) }
            } ?: LauncherProfileBridge.SwitchResult.FAILED
        }
        return Bundle().apply { putString(RESULT, result.code) }
    }

    /** Long-press actions on a Continue Watching item (`arg` is the content id; the rest is in `extras`). */
    private fun continueWatchingAction(method: String, arg: String?, extras: Bundle?): Bundle {
        val contentId = arg?.takeIf { it.isNotBlank() }
        val ok = if (contentId == null || extras == null) false else runBlocking {
            withTimeoutOrNull(15_000) {
                val bridge = entryPoint.launcherProfileBridge()
                val season = extras.getInt("season", -1).takeIf { it >= 0 }
                val episode = extras.getInt("episode", -1).takeIf { it >= 0 }
                if (method == METHOD_CW_REMOVE) {
                    bridge.removeContinueWatching(contentId, season, episode, extras.getBoolean("next_up", false))
                } else {
                    bridge.markContinueWatchingWatched(
                        contentId = contentId,
                        contentType = extras.getString("content_type") ?: "movie",
                        name = extras.getString("name") ?: "",
                        videoId = extras.getString("video_id") ?: contentId,
                        season = season, episode = episode,
                        episodeTitle = extras.getString("episode_title"),
                        poster = extras.getString("poster"), backdrop = extras.getString("backdrop"), logo = extras.getString("logo")
                    )
                }
            }
        } ?: false
        return Bundle().apply { putString(RESULT, if (ok) "ok" else "failed") }
    }

    override fun getType(uri: Uri): String? = when (matcher.match(uri)) {
        PROFILES -> "vnd.android.cursor.dir/vnd.nuvio.profile"
        AVATAR -> "image/png"
        else -> null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    /** beacon: Nuvio's Ambient Mode titles for the active profile (see the class comment). */
    private suspend fun ambientJson(force: Boolean): String {
        val ep = EntryPointAccessors.fromApplication(requireNotNull(context).applicationContext, AmbientEntryPoint::class.java)
        val settings = ep.ambientModeDataStore().settings.first()
        val sig = settings.catalogKeys.joinToString(",") + "|" + entryPoint.launcherProfileBridge().snapshot().activeId
        val cached = ambientCache
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && cached != null && cached.first == sig && now - cached.second < AMBIENT_KEEP_MS) return cached.third
        val slides = ep.ambientSlideLoader().load(settings.catalogKeys)
        val arr = org.json.JSONArray()
        for (s in slides) arr.put(org.json.JSONObject().apply {
            put("id", s.id)
            put("title", s.title)
            put("backdrop", s.backdropUrl)
            s.logoUrl?.let { put("logo", it) }
            put("genres", org.json.JSONArray(s.genres))
        })
        val json = org.json.JSONObject().apply {
            put("enabled", settings.enabled)
            put("slides", arr)
        }.toString()
        if (slides.isNotEmpty()) ambientCache = Triple(sig, now, json)
        return json
    }
}
