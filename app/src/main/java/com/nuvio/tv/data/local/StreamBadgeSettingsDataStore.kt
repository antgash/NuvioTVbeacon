package com.nuvio.tv.data.local

import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.streams.StreamBadgeFilter
import com.nuvio.tv.core.streams.StreamBadgeGroup
import com.nuvio.tv.core.streams.StreamBadgeImport
import com.nuvio.tv.core.streams.StreamBadgePlacement
import com.nuvio.tv.core.streams.StreamBadgeRules
import com.nuvio.tv.core.streams.StreamBadgeRulesParser
import dagger.hilt.android.qualifiers.ApplicationContext
import com.nuvio.tv.core.streams.StreamBadgeSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class StreamBadgeSettingsDataStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    companion object {
        const val FEATURE = "stream_badge_settings"
        private const val LEGACY_DEBRID_FEATURE = "debrid_settings"

        // beacon: built-in default badge pack (antgash/Slate-Badges). Shown whenever a
        // profile has no badge link of its own (including after the link is cleared),
        // unless beacon's Screensaver > Badges switch is off.
        private const val BEACON_DEFAULT_BADGES_URL =
            "https://raw.githubusercontent.com/antgash/Slate-Badges/main/badges-slate.json"
        private const val BEACON_DEFAULT_BADGES_ASSET = "beacon/slate-badges.json"

        // beacon's Screensaver > Badges switch (device-wide, on by default), set through LauncherProfileProvider.
        private const val BEACON_PREFS = "beacon_default_badges"
        private const val KEY_BEACON_BADGES_ON = "on"

        fun setBeaconDefaultBadgesOn(context: Context, on: Boolean) {
            context.getSharedPreferences(BEACON_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_BEACON_BADGES_ON, on).apply()
        }
    }

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    private fun legacyDebridStore(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, LEGACY_DEBRID_FEATURE)

    private val streamBadgeRulesKey = stringPreferencesKey("stream_badge_rules")
    private val showFileSizeBadgesKey = booleanPreferencesKey("show_file_size_badges")
    private val showAddonLogoKey = booleanPreferencesKey("show_addon_logo")
    private val streamBadgePlacementKey = stringPreferencesKey("stream_badge_placement")
    private val showInPlayerKey = booleanPreferencesKey("show_badges_in_player")
    private val playerBadgeSourceKey = stringPreferencesKey("player_badge_source")
    private val legacyDebridStreamBadgeRulesKey = stringPreferencesKey("debrid_stream_badge_rules")

    /**
     * beacon: the bundled Slate badges stand in for a missing or empty badge link at
     * read time. Nothing is written, so the profile's synced settings stay untouched and
     * a link set later (here or on the Nuvio website) takes over straight away.
     */
    private val beaconDefaultBadges: StreamBadgeRules? by lazy { loadBeaconDefaultBadges() }

    private val beaconDefaultBadgesOn: Flow<Boolean> = callbackFlow {
        val prefs = context.getSharedPreferences(BEACON_PREFS, Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
            if (key == KEY_BEACON_BADGES_ON) trySend(p.getBoolean(KEY_BEACON_BADGES_ON, true))
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(prefs.getBoolean(KEY_BEACON_BADGES_ON, true))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Shared so the badge rules JSON is decoded once per change, not on every
    // read: the stream screens read these settings for each batch of streams.
    val settings: Flow<StreamBadgeSettings> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.onStart { migrateProfile(pid) }
    }.combine(beaconDefaultBadgesOn) { prefs, defaultOn ->
        StreamBadgeSettings(
            rules = parseStreamBadgeRules(prefs[streamBadgeRulesKey])?.takeIf { it.hasImport }
                ?: beaconDefaultBadges?.takeIf { defaultOn }
                ?: StreamBadgeRules(),
            showFileSizeBadges = prefs[showFileSizeBadgesKey] ?: true,
            showAddonLogo = prefs[showAddonLogoKey] ?: true,
            badgePlacement = prefs[streamBadgePlacementKey].toStreamBadgePlacement(),
            showInPlayer = prefs[showInPlayerKey] ?: false,
            playerBadgeSource = prefs[playerBadgeSourceKey].orEmpty()
        )
    }.shareIn(scope, SharingStarted.Eagerly, replay = 1)

    suspend fun setStreamBadgeRules(rules: StreamBadgeRules) {
        store().edit {
            val normalized = rules.normalized()
            if (normalized.hasImport) {
                it[streamBadgeRulesKey] = json.encodeToString(normalized)
            } else {
                it.remove(streamBadgeRulesKey)
            }
        }
    }

    suspend fun setShowFileSizeBadges(enabled: Boolean) {
        store().edit { it[showFileSizeBadgesKey] = enabled }
    }

    suspend fun setShowAddonLogo(enabled: Boolean) {
        store().edit { it[showAddonLogoKey] = enabled }
    }

    suspend fun setStreamBadgePlacement(placement: StreamBadgePlacement) {
        store().edit { it[streamBadgePlacementKey] = placement.name }
    }

    suspend fun setShowInPlayer(enabled: Boolean) {
        store().edit { it[showInPlayerKey] = enabled }
    }

    suspend fun setPlayerBadgeSource(source: String) {
        store().edit { it[playerBadgeSourceKey] = source }
    }

    suspend fun setSettings(settings: StreamBadgeSettings) {
        store().edit {
            val normalized = settings.rules.normalized()
            if (normalized.hasImport) {
                it[streamBadgeRulesKey] = json.encodeToString(normalized)
            } else {
                it.remove(streamBadgeRulesKey)
            }
            it[showFileSizeBadgesKey] = settings.showFileSizeBadges
            it[showAddonLogoKey] = settings.showAddonLogo
            it[streamBadgePlacementKey] = settings.badgePlacement.name
            it[showInPlayerKey] = settings.showInPlayer
            it[playerBadgeSourceKey] = settings.playerBadgeSource
        }
    }

    private suspend fun migrateProfile(profileId: Int) {
        val currentPrefs = store(profileId).data.first()
        if (currentPrefs[streamBadgeRulesKey] != null) return
        val legacyPrefs = legacyDebridStore(profileId).data.first()
        val legacyRules = parseStreamBadgeRules(legacyPrefs[legacyDebridStreamBadgeRulesKey]) ?: return
        store(profileId).edit {
            if (it[streamBadgeRulesKey] == null) {
                it[streamBadgeRulesKey] = json.encodeToString(legacyRules.normalized())
            }
        }
        legacyDebridStore(profileId).edit { it.remove(legacyDebridStreamBadgeRulesKey) }
    }

    private fun loadBeaconDefaultBadges(): StreamBadgeRules? = try {
        val payload = context.assets.open(BEACON_DEFAULT_BADGES_ASSET).bufferedReader().use { it.readText() }
        StreamBadgeRules(imports = listOf(StreamBadgeRulesParser.parse(BEACON_DEFAULT_BADGES_URL, payload)))
            .normalized()
            .takeIf { it.hasImport }
    } catch (_: Exception) {
        null
    }

    private fun parseStreamBadgeRules(value: String?): StreamBadgeRules? {
        if (value.isNullOrBlank()) return null
        val decodedRules = try {
            json.decodeFromString<StreamBadgeRules>(value).normalized()
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        if (decodedRules?.hasImport == true) return decodedRules

        val legacyRules = try {
            json.decodeFromString<LegacyStreamBadgeRules>(value)
                .toBadgeRules()
                .normalized()
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return legacyRules?.takeIf { it.hasImport } ?: decodedRules
    }

    private fun String?.toStreamBadgePlacement(): StreamBadgePlacement =
        StreamBadgePlacement.entries.firstOrNull { placement ->
            placement.name.equals(this, ignoreCase = true)
        } ?: StreamBadgePlacement.BOTTOM
}

@Serializable
private data class LegacyStreamBadgeRules(
    val sourceUrl: String = "",
    val filters: List<StreamBadgeFilter> = emptyList(),
    val groups: List<StreamBadgeGroup> = emptyList()
) {
    fun toBadgeRules(): StreamBadgeRules =
        StreamBadgeRules(
            imports = listOf(
                StreamBadgeImport(
                    sourceUrl = sourceUrl.ifBlank { "Local badge rules" },
                    filters = filters,
                    groups = groups
                )
            )
        )
}
