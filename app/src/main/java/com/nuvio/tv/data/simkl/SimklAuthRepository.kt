package com.nuvio.tv.data.simkl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SimklAuthRepository(
    private val apiClient: SimklApiClient,
    private val configuration: SimklApiConfiguration,
    private val storage: SimklAuthStorage,
    private val nowEpochMs: () -> Long = System::currentTimeMillis
) {
    @Inject
    constructor(
        apiClient: SimklApiClient,
        configuration: SimklApiConfiguration,
        storage: SimklAuthStorage
    ) : this(apiClient, configuration, storage, System::currentTimeMillis)

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    val state: StateFlow<SimklAuthState> = storage.state

    fun hasRequiredCredentials(): Boolean = configuration.clientId.isNotBlank()

    suspend fun startPinAuth(): SimklPinSession = mutex.withLock {
        val authScope = storage.currentScope()
        if (!hasRequiredCredentials()) throw SimklAuthException(SimklAuthError.MISSING_CLIENT_ID)
        // Simkl apps registered since AUTH V2 (Sept 2026) only take the V2 device sign-in, and older V1
        // apps only take the V1 PIN sign-in. Try V2 first and fall back when Simkl says the client is V1.
        startDeviceAuth(authScope)?.let { return@withLock it }
        val response = executeAuthRequest(SimklApiRequest(SimklHttpMethod.GET, "/oauth/pin", requiresAuthentication = false))
        val payload = decodePinResponse(response.body)
        val userCode = payload.userCode?.trim()?.takeIf(String::isNotBlank)
        val verificationUri = (payload.verificationUri ?: payload.verificationUrl)
            ?.trim()
            ?.takeIf(String::isNotBlank)
        val expiresIn = payload.expiresIn?.takeIf { it > 0L }
        val interval = payload.interval?.coerceAtLeast(1)
        if (payload.result != "OK" || userCode == null || verificationUri == null || expiresIn == null || interval == null) {
            throw SimklAuthException(SimklAuthError.INVALID_PIN_RESPONSE)
        }
        val session = SimklPinSession(
            userCode = userCode,
            verificationUri = verificationUri,
            expiresAtEpochMs = nowEpochMs() + expiresIn * 1_000L,
            intervalSeconds = interval
        )
        if (!storage.savePinSession(session, authScope)) {
            throw SimklAuthException(SimklAuthError.PIN_INVALIDATED)
        }
        session
    }

    suspend fun pollPin(): SimklPinPollResult = mutex.withLock {
        val authScope = storage.currentScope()
        val session = storage.state.value.pinSession ?: return@withLock SimklPinPollResult.Invalidated
        if (nowEpochMs() >= session.expiresAtEpochMs) {
            storage.clearPinSession(SimklAuthError.PIN_EXPIRED, authScope)
            return@withLock SimklPinPollResult.Expired
        }
        if (session.deviceCode != null) return@withLock pollDeviceAuth(session, authScope)
        if (!PIN_PATTERN.matches(session.userCode)) {
            storage.clearPinSession(SimklAuthError.PIN_INVALIDATED, authScope)
            return@withLock SimklPinPollResult.Invalidated
        }
        val response = executeAuthRequest(
            SimklApiRequest(
                method = SimklHttpMethod.GET,
                path = "/oauth/pin/${session.userCode}",
                requiresAuthentication = false
            )
        )
        val payload = decodePinResponse(response.body)
        if (!payload.deviceCode.isNullOrBlank()) {
            storage.clearPinSession(SimklAuthError.PIN_INVALIDATED, authScope)
            return@withLock SimklPinPollResult.Invalidated
        }
        val token = payload.accessToken?.trim()?.takeIf(String::isNotBlank)
        if (payload.result == "OK" && token != null) {
            if (!storage.completePinAuthorization(token, authScope)) {
                return@withLock SimklPinPollResult.Invalidated
            }
            try {
                refreshUserSettings(scope = authScope)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                Unit
            }
            return@withLock SimklPinPollResult.Authorized
        }
        if (payload.result == "KO") return@withLock SimklPinPollResult.Pending
        throw SimklAuthException(SimklAuthError.INVALID_PIN_RESPONSE)
    }

    suspend fun refreshUserSettings(
        activityWatermark: String? = null,
        scope: SimklAuthScope = storage.currentScope()
    ): String? {
        if (!storage.isCurrent(scope) || !storage.state.value.isAuthenticated) return null
        val response = apiClient.execute(
            request = SimklApiRequest(SimklHttpMethod.POST, "/users/settings"),
            expectedAuthScope = scope
        )
        val settings = runCatching { json.decodeFromString<SimklUserSettingsResponse>(response.body) }.getOrNull()
            ?: return null
        val username = settings.user?.name?.trim()?.takeIf(String::isNotBlank)
        val accountType = settings.account?.type?.trim()?.takeIf(String::isNotBlank)
        val saved = storage.saveIdentity(
            username = username,
            accountId = settings.account?.id,
            accountType = accountType,
            settingsActivityWatermark = activityWatermark,
            scope = scope
        )
        return username.takeIf { saved }
    }

    /**
     * The plan the account is on, read from `/users/settings` when the stored plan is unknown or does
     * not prove Pro or VIP.
     *
     * Used to check the rewatch setting at the moment the user enables it. A read that fails gives back
     * the stored plan instead of throwing, so a network hiccup cannot break the settings screen: the
     * caller only needs to know whether rewatches are selectable at all.
     */
    suspend fun ensurePlanLoaded(): String? {
        val authScope = storage.currentScope()
        val current = storage.state.value
        if (!storage.isCurrent(authScope) || !current.isAuthenticated) return current.accountType
        if (isSimklRewatchPlanEligible(current.accountType)) return current.accountType
        try {
            refreshUserSettings(scope = authScope)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            Unit
        }
        return storage.state.value.accountType
    }

    /**
     * Corrects the cached plan when the account says rewatches are not part of it.
     *
     * Simkl answers a stop with `rewatch_status: "pro_required"` when the account can no longer record
     * rewatches, and its guide names that answer as the moment to correct the cached plan. Without the
     * correction every rewatch decision would keep being made against a plan the account no longer has,
     * so the flag would keep going out and each rewatch would be dropped.
     *
     * Only the plan is written. The user's own setting and the sessions already on their account are
     * left alone, so an account that resubscribes finds everything as it was: a plan that does not
     * prove Pro or VIP is read again, which is where the upgrade is picked up.
     *
     * Answers whether the plan was corrected, so a caller can tell a real correction from an account
     * that was on a plan without rewatches already.
     *
     * The scope is read here rather than passed in, so the method stays a plain call for the caller
     * that only knows the answer it got.
     */
    suspend fun markPlanAsFree(): Boolean {
        val authScope = storage.currentScope()
        if (!storage.isCurrent(authScope) || !storage.state.value.isAuthenticated) return false
        val current = storage.state.value
        if (!isSimklRewatchPlanEligible(current.accountType)) return false
        return storage.saveIdentity(
            username = current.username,
            accountId = current.accountId,
            accountType = SIMKL_FREE_PLAN,
            scope = authScope
        )
    }

    suspend fun synchronizeUserSettings(activityWatermark: String?) {
        val authScope = storage.currentScope()
        if (!storage.state.value.isAuthenticated) return
        try {
            when (simklSettingsRefreshAction(storage.state.value, activityWatermark)) {
                SimklSettingsRefreshAction.NONE -> Unit
                SimklSettingsRefreshAction.RECORD_WATERMARK -> {
                    storage.recordSettingsActivityWatermark(requireNotNull(activityWatermark), authScope)
                }
                SimklSettingsRefreshAction.FETCH -> refreshUserSettings(activityWatermark, authScope)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            Unit
        }
    }

    fun cancelPinAuth() = storage.clearPinSession()

    fun disconnect() = storage.clearAuth()

    /**
     * Starts the AUTH V2 device sign-in. Answers null when the client ID is a V1 registration, so the
     * caller can use the V1 PIN sign-in instead.
     */
    private suspend fun startDeviceAuth(authScope: SimklAuthScope): SimklPinSession? {
        val response = try {
            apiClient.execute(
                SimklApiRequest(
                    method = SimklHttpMethod.POST,
                    path = SIMKL_OAUTH2_DEVICE_PATH,
                    body = simklFormBody(
                        "client_id" to configuration.clientId,
                        "scope" to SIMKL_OAUTH2_SCOPE
                    ),
                    requiresAuthentication = false,
                    formBody = true
                )
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: SimklApiException) {
            if (isV1Client(error)) return null
            throw SimklAuthException(SimklAuthError.NETWORK, error)
        } catch (error: Throwable) {
            throw SimklAuthException(SimklAuthError.NETWORK, error)
        }
        val payload = runCatching { json.decodeFromString<SimklDeviceCodeResponse>(response.body) }
            .getOrElse { throw SimklAuthException(SimklAuthError.INVALID_PIN_RESPONSE, it) }
        val deviceCode = payload.deviceCode?.trim()?.takeIf(String::isNotBlank)
        val userCode = payload.userCode?.trim()?.takeIf(String::isNotBlank)
        val verificationUri = payload.verificationUri?.trim()?.takeIf(String::isNotBlank)
        val expiresIn = payload.expiresIn?.takeIf { it > 0L }
        if (deviceCode == null || userCode == null || verificationUri == null || expiresIn == null) {
            throw SimklAuthException(SimklAuthError.INVALID_PIN_RESPONSE)
        }
        val session = SimklPinSession(
            userCode = userCode,
            verificationUri = verificationUri,
            expiresAtEpochMs = nowEpochMs() + expiresIn * 1_000L,
            intervalSeconds = (payload.interval ?: DEFAULT_DEVICE_INTERVAL_SECONDS).coerceAtLeast(1),
            deviceCode = deviceCode,
            verificationUriComplete = payload.verificationUriComplete?.trim()?.takeIf(String::isNotBlank)
        )
        if (!storage.savePinSession(session, authScope)) {
            throw SimklAuthException(SimklAuthError.PIN_INVALIDATED)
        }
        return session
    }

    private suspend fun pollDeviceAuth(session: SimklPinSession, authScope: SimklAuthScope): SimklPinPollResult {
        val deviceCode = session.deviceCode ?: return SimklPinPollResult.Invalidated
        val response = try {
            apiClient.execute(
                SimklApiRequest(
                    method = SimklHttpMethod.POST,
                    path = SIMKL_OAUTH2_TOKEN_PATH,
                    body = simklFormBody(
                        "grant_type" to DEVICE_CODE_GRANT,
                        "client_id" to configuration.clientId,
                        "device_code" to deviceCode
                    ),
                    requiresAuthentication = false,
                    retryPolicy = SimklRetryPolicy.NEVER,
                    formBody = true
                )
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: SimklApiException) {
            return when (error.errorCode) {
                "authorization_pending" -> SimklPinPollResult.Pending
                "slow_down" -> {
                    storage.savePinSession(
                        session.copy(intervalSeconds = session.intervalSeconds + SLOW_DOWN_STEP_SECONDS),
                        authScope
                    )
                    SimklPinPollResult.Pending
                }
                "expired_token" -> {
                    storage.clearPinSession(SimklAuthError.PIN_EXPIRED, authScope)
                    SimklPinPollResult.Expired
                }
                "access_denied", "invalid_grant", "invalid_client", "unauthorized_client" -> {
                    storage.clearPinSession(SimklAuthError.PIN_INVALIDATED, authScope)
                    SimklPinPollResult.Invalidated
                }
                else -> throw SimklAuthException(SimklAuthError.NETWORK, error)
            }
        } catch (error: Throwable) {
            throw SimklAuthException(SimklAuthError.NETWORK, error)
        }
        val tokens = parseSimklOAuth2Tokens(json, response.body, nowEpochMs())
            ?: throw SimklAuthException(SimklAuthError.INVALID_PIN_RESPONSE)
        if (!storage.completeOAuth2Authorization(tokens.accessToken, tokens.refreshToken, tokens.expiresAtEpochMs, authScope)) {
            return SimklPinPollResult.Invalidated
        }
        try {
            refreshUserSettings(scope = authScope)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            Unit
        }
        return SimklPinPollResult.Authorized
    }

    private fun isV1Client(error: SimklApiException): Boolean =
        error.errorCode == "invalid_client" || error.errorCode == "unauthorized_client"

    private suspend fun executeAuthRequest(request: SimklApiRequest): SimklApiResponse = try {
        apiClient.execute(request)
    } catch (error: CancellationException) {
        throw error
    } catch (error: SimklAuthException) {
        throw error
    } catch (error: Throwable) {
        throw SimklAuthException(SimklAuthError.NETWORK, error)
    }

    private fun decodePinResponse(body: String): SimklPinResponse =
        runCatching { json.decodeFromString<SimklPinResponse>(body) }
            .getOrElse { throw SimklAuthException(SimklAuthError.INVALID_PIN_RESPONSE, it) }

    private companion object {
        val PIN_PATTERN = Regex("[A-Za-z0-9]{4,12}")
        const val SIMKL_OAUTH2_DEVICE_PATH = "/oauth2/device"
        const val SIMKL_OAUTH2_SCOPE = "media:read media:write"
        const val DEVICE_CODE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"
        const val DEFAULT_DEVICE_INTERVAL_SECONDS = 5
        const val SLOW_DOWN_STEP_SECONDS = 5
    }
}
