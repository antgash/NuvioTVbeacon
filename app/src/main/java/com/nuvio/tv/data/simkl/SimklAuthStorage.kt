package com.nuvio.tv.data.simkl

import kotlinx.coroutines.flow.StateFlow

data class SimklAuthScope(
    val profileId: Int,
    val generation: Long
)

data class SimklAuthorization(
    val scope: SimklAuthScope,
    val accessToken: String,
    /** AUTH V2 only: renews the 7-day access token. Null for V1 tokens, which do not expire. */
    val refreshToken: String? = null,
    val expiresAtEpochMs: Long? = null
)

interface SimklAuthStorage {
    val state: StateFlow<SimklAuthState>

    fun currentScope(): SimklAuthScope
    fun isCurrent(scope: SimklAuthScope): Boolean
    fun authorization(): SimklAuthorization?
    fun accessToken(): String? = authorization()?.accessToken
    fun savePinSession(session: SimklPinSession, scope: SimklAuthScope = currentScope()): Boolean
    fun clearPinSession(
        error: SimklAuthError? = null,
        scope: SimklAuthScope = currentScope()
    ): Boolean
    fun completePinAuthorization(token: String, scope: SimklAuthScope): Boolean
    /** Saves an AUTH V2 sign-in: the access token plus the refresh token that keeps it alive. */
    fun completeOAuth2Authorization(
        accessToken: String,
        refreshToken: String?,
        expiresAtEpochMs: Long?,
        scope: SimklAuthScope
    ): Boolean = completePinAuthorization(accessToken, scope)
    /**
     * Swaps in a renewed AUTH V2 access token, only if [previous] is still the stored sign-in.
     * Answers the authorization to use from now on, or null when nothing was saved.
     */
    fun saveRefreshedAuthorization(
        previous: SimklAuthorization,
        accessToken: String,
        refreshToken: String?,
        expiresAtEpochMs: Long?
    ): SimklAuthorization? = null
    fun saveIdentity(
        username: String?,
        accountId: Long?,
        accountType: String? = null,
        settingsActivityWatermark: String? = null,
        scope: SimklAuthScope = currentScope()
    ): Boolean
    fun recordSettingsActivityWatermark(
        watermark: String,
        scope: SimklAuthScope = currentScope()
    ): Boolean
    fun clearAuth(
        error: SimklAuthError? = null,
        scope: SimklAuthScope = currentScope(),
        expectedAccessToken: String? = null
    ): Boolean
    fun removeProfile(profileId: Int)
    fun clearAllProfiles()
}
