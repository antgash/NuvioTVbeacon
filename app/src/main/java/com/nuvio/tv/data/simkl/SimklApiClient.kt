package com.nuvio.tv.data.simkl

import android.util.Log
import com.nuvio.tv.core.tracking.TRACKING_SCROBBLE_DIAGNOSTIC_TAG
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.max
import kotlin.random.Random

enum class SimklHttpMethod {
    GET,
    POST,
    DELETE
}

enum class SimklRetryPolicy {
    TRANSIENT_FAILURES,
    SYNC_WRITE,
    NEVER
}

data class SimklApiRequest(
    val method: SimklHttpMethod,
    val path: String,
    val query: Map<String, String> = emptyMap(),
    val body: String = "",
    val requiresAuthentication: Boolean = true,
    val retryPolicy: SimklRetryPolicy = SimklRetryPolicy.TRANSIENT_FAILURES,
    val scrobbleStopConflictIsSuccess: Boolean = false,
    /** Sends [body] as `application/x-www-form-urlencoded` (Simkl's AUTH V2 oauth2 endpoints). */
    val formBody: Boolean = false
)

data class SimklRawHttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap()
)

data class SimklApiResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String>,
    val isSoftSuccess: Boolean = false
)

class SimklApiException(
    val status: Int?,
    val errorCode: String?,
    override val message: String,
    cause: Throwable? = null
) : Exception(message, cause)

fun interface SimklHttpEngine {
    suspend fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String
    ): SimklRawHttpResponse
}

class SimklApiClient(
    private val engine: SimklHttpEngine,
    private val configuration: SimklApiConfiguration,
    private val authorization: () -> SimklAuthorization?,
    private val onUnauthorized: (SimklAuthorization) -> Unit,
    /** Saves a renewed AUTH V2 token; answers the authorization to use, or null if it was not saved. */
    private val onTokenRefreshed: (SimklAuthorization, SimklOAuth2Tokens) -> SimklAuthorization? = { _, _ -> null },
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val retryJitterMs: () -> Long = { Random.nextLong(RETRY_JITTER_BOUND_MS + 1L) }
) {
    private val requestMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private var nextGetAtEpochMs = 0L
    private var nextPostAtEpochMs = 0L

    suspend fun execute(
        request: SimklApiRequest,
        expectedAuthScope: SimklAuthScope? = null
    ): SimklApiResponse {
        val queuedAtEpochMs = nowEpochMs()
        if (request.path.startsWith("/scrobble/")) {
            Log.d(
                TRACKING_SCROBBLE_DIAGNOSTIC_TAG,
                "simkl client queued path=${request.path}"
            )
        }
        return requestMutex.withLock {
            if (request.path.startsWith("/scrobble/")) {
                Log.d(
                    TRACKING_SCROBBLE_DIAGNOSTIC_TAG,
                    "simkl client acquired path=${request.path} waitMs=" +
                        (nowEpochMs() - queuedAtEpochMs).coerceAtLeast(0L)
                )
            }
            val requestAuthorization = if (request.requiresAuthentication) {
                authorization()?.takeIf { it.accessToken.isNotBlank() }
                    ?.also { current ->
                        if (expectedAuthScope != null && current.scope != expectedAuthScope) {
                            throw SimklApiException(
                                409,
                                "auth_scope_changed",
                                "Simkl authentication profile changed"
                            )
                        }
                    }
                    ?: throw SimklApiException(401, "authentication_required", "Simkl authentication is required")
            } else {
                null
            }
            var currentAuthorization = requestAuthorization?.let { current ->
                if (current.needsRefresh(nowEpochMs())) refreshAuthorization(current) ?: current else current
            }
            var refreshedAfterUnauthorized = false
            val maxAttempts = if (request.retryPolicy == SimklRetryPolicy.NEVER) 1 else MAX_ATTEMPTS
            var syncWriteLockRetried = false
            repeat(maxAttempts) { attempt ->
                val response = try {
                    executeRateLimited(request.method) {
                        engine.execute(
                            method = request.method.name,
                            url = buildSimklApiUrl(configuration, request.path, request.query),
                            headers = simklRequestHeaders(
                                configuration = configuration,
                                accessToken = currentAuthorization?.accessToken,
                                contentTypeJson = request.method != SimklHttpMethod.GET && !request.formBody,
                                contentTypeForm = request.formBody
                            ),
                            body = request.body
                        )
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    if (attempt == maxAttempts - 1) {
                        throw SimklApiException(null, "transport_failure", "Simkl request failed", error)
                    }
                    sleep(retryDelayMs(attempt, null, retryJitterMs()))
                    return@repeat
                }

                logSyncResponse(request, response, attempt + 1)
                if (request.path.startsWith("/scrobble/")) {
                    Log.d(
                        TRACKING_SCROBBLE_DIAGNOSTIC_TAG,
                        "simkl client response path=${request.path} status=${response.status} attempt=${attempt + 1}"
                    )
                }
                if (
                    request.retryPolicy == SimklRetryPolicy.SYNC_WRITE &&
                    response.status == 400 &&
                    !syncWriteLockRetried &&
                    response.errorCode(json) == "rate_limit" &&
                    attempt < maxAttempts - 1
                ) {
                    syncWriteLockRetried = true
                    sleep(SYNC_WRITE_LOCK_RETRY_DELAY_MS)
                    return@repeat
                }

                when (classifySimklResponse(response.status, request.scrobbleStopConflictIsSuccess)) {
                    SimklResponseAction.SUCCESS -> return@withLock response.toApiResponse()
                    SimklResponseAction.SOFT_SUCCESS -> return@withLock response.toApiResponse(true)
                    SimklResponseAction.REAUTHENTICATE -> {
                        val expired = currentAuthorization
                        if (expired?.refreshToken != null && !refreshedAfterUnauthorized && attempt < maxAttempts - 1) {
                            refreshedAfterUnauthorized = true
                            val renewed = refreshAuthorization(expired)
                            if (renewed != null) {
                                currentAuthorization = renewed
                                return@repeat
                            }
                        }
                        currentAuthorization?.let(onUnauthorized)
                        throw response.toApiException(json)
                    }
                    SimklResponseAction.FAIL -> throw response.toApiException(json)
                    SimklResponseAction.RETRY -> {
                        // A 429 that names the daily allowance is not a burst that clears in a second:
                        // retrying spends the attempts and hides the reset the user should see.
                        if (attempt == maxAttempts - 1 || response.isDailyQuotaExceeded(json)) {
                            throw response.toApiException(json)
                        }
                        sleep(
                            retryDelayMs(
                                attempt,
                                response.headers.headerValue("retry-after"),
                                retryJitterMs()
                            )
                        )
                    }
                }
            }
            error("Simkl request loop completed without a response")
        }
    }

    /**
     * Renews an AUTH V2 access token with its refresh token. Runs inside the request lock, so it talks
     * to the engine directly. Answers null when Simkl refuses or cannot be reached.
     */
    private suspend fun refreshAuthorization(current: SimklAuthorization): SimklAuthorization? {
        val refreshToken = current.refreshToken ?: return null
        val response = try {
            executeRateLimited(SimklHttpMethod.POST) {
                engine.execute(
                    method = SimklHttpMethod.POST.name,
                    url = buildSimklApiUrl(configuration, SIMKL_OAUTH2_TOKEN_PATH),
                    headers = simklRequestHeaders(configuration, contentTypeForm = true),
                    body = simklFormBody(
                        "grant_type" to "refresh_token",
                        "client_id" to configuration.clientId,
                        "refresh_token" to refreshToken
                    )
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.w(SIMKL_AUTH_LOG_TAG, "Simkl token refresh failed to send", error)
            return null
        }
        if (response.status !in 200..299) {
            Log.w(SIMKL_AUTH_LOG_TAG, "Simkl token refresh refused: HTTP ${response.status}")
            return null
        }
        val tokens = parseSimklOAuth2Tokens(json, response.body, nowEpochMs()) ?: return null
        return onTokenRefreshed(current, tokens)
    }

    private suspend fun <T> executeRateLimited(
        method: SimklHttpMethod,
        block: suspend () -> T
    ): T {
        awaitRateLimit(method)
        return try {
            block()
        } finally {
            recordRateLimitCompletion(method)
        }
    }

    private suspend fun awaitRateLimit(method: SimklHttpMethod) {
        val now = nowEpochMs()
        val scheduledAt = when (method) {
            SimklHttpMethod.GET -> nextGetAtEpochMs
            SimklHttpMethod.POST, SimklHttpMethod.DELETE -> nextPostAtEpochMs
        }
        if (scheduledAt > now) sleep(scheduledAt - now)
    }

    private fun recordRateLimitCompletion(method: SimklHttpMethod) {
        val completedAt = nowEpochMs()
        when (method) {
            SimklHttpMethod.GET -> {
                nextGetAtEpochMs = max(nextGetAtEpochMs, completedAt + GET_INTERVAL_MS)
            }
            SimklHttpMethod.POST, SimklHttpMethod.DELETE -> {
                nextPostAtEpochMs = max(nextPostAtEpochMs, completedAt + POST_INTERVAL_MS)
            }
        }
    }

    private fun logSyncResponse(request: SimklApiRequest, response: SimklRawHttpResponse, attempt: Int) {
        if (request.path.startsWith("/sync/")) {
            Log.d("SimklSync", simklSyncResponseLogMessage(request, response, attempt))
        }
    }

    private companion object {
        const val GET_INTERVAL_MS = 100L
        const val POST_INTERVAL_MS = 1_000L
        const val MAX_ATTEMPTS = 5
        const val SYNC_WRITE_LOCK_RETRY_DELAY_MS = 3_000L
        const val RETRY_JITTER_BOUND_MS = 1_000L
    }
}

enum class SimklResponseAction {
    SUCCESS,
    SOFT_SUCCESS,
    REAUTHENTICATE,
    RETRY,
    FAIL
}

fun classifySimklResponse(
    status: Int,
    scrobbleStopConflictIsSuccess: Boolean = false
): SimklResponseAction = when {
    status in 200..299 -> SimklResponseAction.SUCCESS
    status == 409 && scrobbleStopConflictIsSuccess -> SimklResponseAction.SOFT_SUCCESS
    status == 401 -> SimklResponseAction.REAUTHENTICATE
    status == 429 || status == 500 || status == 502 || status == 503 -> SimklResponseAction.RETRY
    else -> SimklResponseAction.FAIL
}

fun retryDelayMs(attempt: Int, retryAfterHeader: String?, jitterMs: Long): Long {
    require(attempt in 0..4)
    val exponentialDelayMs = 1_000L shl attempt
    val retryAfterMs = retryAfterHeader
        ?.substringBefore(',')
        ?.trim()
        ?.toLongOrNull()
        ?.coerceAtLeast(0L)
        ?.times(1_000L)
        ?: 0L
    return (max(exponentialDelayMs, retryAfterMs) + jitterMs.coerceIn(0L, 1_000L)).coerceAtMost(60_000L)
}

fun simklSyncResponseLogMessage(
    request: SimklApiRequest,
    response: SimklRawHttpResponse,
    attempt: Int
): String {
    val queryKeys = request.query.keys.sorted().joinToString(prefix = "[", postfix = "]")
    val contentType = response.headers.headerValue("content-type") ?: "<missing>"
    return "Simkl HTTP response: method=${request.method} path=${request.path} " +
        "queryKeys=$queryKeys status=${response.status} attempt=$attempt " +
        "contentType=$contentType bodyChars=${response.body.length}"
}

/** A token answer from Simkl's AUTH V2 `/oauth2/token`, with the expiry turned into a clock time. */
data class SimklOAuth2Tokens(
    val accessToken: String,
    val refreshToken: String?,
    val expiresAtEpochMs: Long?
)

internal const val SIMKL_OAUTH2_TOKEN_PATH = "/oauth2/token"
internal const val SIMKL_AUTH_LOG_TAG = "SimklAuth"

/** Renew this long before the 7-day AUTH V2 access token runs out. */
private const val SIMKL_REFRESH_MARGIN_MS = 24L * 60L * 60L * 1_000L

internal fun SimklAuthorization.needsRefresh(nowEpochMs: Long): Boolean {
    val expiresAt = expiresAtEpochMs ?: return false
    return refreshToken != null && nowEpochMs >= expiresAt - SIMKL_REFRESH_MARGIN_MS
}

internal fun parseSimklOAuth2Tokens(json: Json, body: String, nowEpochMs: Long): SimklOAuth2Tokens? {
    val payload = runCatching { json.decodeFromString<SimklOAuth2TokenResponse>(body) }.getOrNull() ?: return null
    val accessToken = payload.accessToken?.trim()?.takeIf(String::isNotBlank) ?: return null
    return SimklOAuth2Tokens(
        accessToken = accessToken,
        refreshToken = payload.refreshToken?.trim()?.takeIf(String::isNotBlank),
        expiresAtEpochMs = payload.expiresIn?.takeIf { it > 0L }?.let { nowEpochMs + it * 1_000L }
    )
}

internal fun simklFormBody(vararg fields: Pair<String, String>): String =
    fields.joinToString("&") { (key, value) ->
        java.net.URLEncoder.encode(key, "UTF-8") + "=" + java.net.URLEncoder.encode(value, "UTF-8")
    }

private fun SimklRawHttpResponse.toApiResponse(isSoftSuccess: Boolean = false): SimklApiResponse =
    SimklApiResponse(status, body, headers, isSoftSuccess)

private fun SimklRawHttpResponse.toApiException(json: Json): SimklApiException {
    val envelope = errorEnvelope(json)
    return SimklApiException(
        status = status,
        errorCode = envelope?.error,
        message = envelope?.message?.takeIf(String::isNotBlank)
            ?: envelope?.errorDescription?.takeIf(String::isNotBlank)
            ?: envelope?.error?.takeIf(String::isNotBlank)
            ?: "Simkl request failed with HTTP $status"
    )
}

private fun SimklRawHttpResponse.errorCode(json: Json): String? = errorEnvelope(json)?.error

/** The two 429 bodies that mean the daily quota is spent rather than a burst that clears at once. */
private fun SimklRawHttpResponse.isDailyQuotaExceeded(json: Json): Boolean =
    status == 429 && errorCode(json) in DailyQuotaExceededErrorCodes

private val DailyQuotaExceededErrorCodes = setOf("user_limit_exceeded", "app_limit_exceeded")

private fun SimklRawHttpResponse.errorEnvelope(json: Json): SimklErrorEnvelope? = body
    .takeIf(String::isNotBlank)
    ?.let { runCatching { json.decodeFromString<SimklErrorEnvelope>(it) }.getOrNull() }

private fun Map<String, String>.headerValue(name: String): String? =
    entries.firstOrNull { (key, _) -> key.equals(name, ignoreCase = true) }?.value

@Serializable
private data class SimklErrorEnvelope(
    val error: String? = null,
    val code: Int? = null,
    val message: String? = null,
    @SerialName("error_description") val errorDescription: String? = null
)
