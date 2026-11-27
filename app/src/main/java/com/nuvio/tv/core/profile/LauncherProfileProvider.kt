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
 * Only names, colours and avatars are exposed: no account details, tokens or watch data.
 */
class LauncherProfileProvider : ContentProvider() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface BridgeEntryPoint {
        fun launcherProfileBridge(): LauncherProfileBridge
    }

    companion object {
        const val METHOD_SWITCH = "switch_profile"
        const val RESULT = "result"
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

    override fun getType(uri: Uri): String? = when (matcher.match(uri)) {
        PROFILES -> "vnd.android.cursor.dir/vnd.nuvio.profile"
        AVATAR -> "image/png"
        else -> null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
