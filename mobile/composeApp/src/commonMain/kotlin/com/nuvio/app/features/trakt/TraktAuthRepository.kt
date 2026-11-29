package com.nuvio.app.features.trakt

import co.touchlab.kermit.Logger
import com.nuvio.app.features.addons.httpGetTextWithHeaders
import com.nuvio.app.features.addons.httpPostJsonWithHeaders
import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingAuthProvider
import com.nuvio.app.features.tracking.TrackingCapability
import com.nuvio.app.features.tracking.TrackingProviderDescriptor
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

object TraktAuthRepository : TrackingAuthProvider {
    private const val BASE_URL = "https://api.trakt.tv"
    // Trakt serves every OAuth request from its own host.
    private const val AUTH_URL = "https://auth.trakt.tv"
    private const val AUTHORIZE_URL = "https://trakt.tv/oauth/authorize"
    // Every app signs in with a device code: it needs no redirect URI (Trakt Production only allows https ones).
    private const val isDesktop = true
    private const val DEVICE_ACTIVATE_URL = "https://trakt.tv/activate"
    private const val API_VERSION = "2"

    private val log = Logger.withTag("TraktAuth")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false // leaves client_secret out when the app has none
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val refreshMutex = Mutex()

    private val _uiState = MutableStateFlow(TraktAuthUiState())
    val uiState: StateFlow<TraktAuthUiState> = _uiState.asStateFlow()

    private val _isAuthenticated = MutableStateFlow(false)
    override val isAuthenticated: StateFlow<Boolean> = _isAuthenticated.asStateFlow()

    override val descriptor = TrackingProviderDescriptor(
        id = TrackingProviderId.TRAKT,
        displayName = "Trakt",
        capabilities = setOf(
            TrackingCapability.AUTHENTICATION,
            TrackingCapability.LIBRARY_READ,
            TrackingCapability.LIBRARY_WRITE,
            TrackingCapability.WATCHED_READ,
            TrackingCapability.WATCHED_WRITE,
            TrackingCapability.PROGRESS_READ,
            TrackingCapability.PROGRESS_WRITE,
            TrackingCapability.SCROBBLE,
            TrackingCapability.COMMENTS,
            TrackingCapability.RECOMMENDATIONS,
        ),
    )

    init {
        TrackingProviderRegistry.register(this)
    }

    private var hasLoaded = false
    private var currentProfileId: Int = 1
    private var profileGeneration: Long = 0L
    private var authState = TraktAuthState()
    private var devicePollingJob: Job? = null

    override fun ensureLoaded() {
        ensureLoaded(ProfileRepository.activeProfileId)
    }

    override fun onProfileChanged() {
        onProfileChanged(ProfileRepository.activeProfileId)
    }

    fun ensureLoaded(profileId: Int) {
        if (hasLoaded && currentProfileId == profileId) return
        loadFromDisk(profileId)
    }

    fun onProfileChanged(profileId: Int) {
        devicePollingJob?.cancel()
        loadFromDisk(profileId)
    }

    override fun clearLocalState() {
        devicePollingJob?.cancel()
        TraktWatchedShowSnapshotRepository.clear()
        hasLoaded = false
        currentProfileId = 1
        profileGeneration += 1L
        authState = TraktAuthState()
        publish()
    }

    override fun removeStoredProfile(profileId: Int) {
        TraktAuthStorage.removeProfile(profileId)
    }

    fun snapshot(profileId: Int = ProfileRepository.activeProfileId): TraktAuthUiState {
        ensureLoaded(profileId)
        return _uiState.value
    }

    fun hasRequiredCredentials(): Boolean =
        TraktConfig.CLIENT_ID.isNotBlank()

    fun onConnectRequested(profileId: Int = ProfileRepository.activeProfileId): String? {
        ensureLoaded(profileId)
        if (!hasRequiredCredentials()) {
            publish(errorMessage = localizedString(Res.string.trakt_missing_credentials))
            return null
        }

        if (isDesktop) {
            return startDeviceAuthorization(profileId)
        }

        val oauthState = generateOauthState()
        authState = authState.copy(
            pendingAuthorizationState = oauthState,
            pendingAuthorizationStartedAtMillis = TraktPlatformClock.nowEpochMs(),
        )
        persist(profileId)
        publish(
            statusMessage = localizedString(Res.string.trakt_complete_sign_in_browser),
            errorMessage = null,
        )

        return buildAuthorizationUrl(oauthState)
    }

    fun pendingAuthorizationUrl(profileId: Int = ProfileRepository.activeProfileId): String? {
        ensureLoaded(profileId)
        if (isDesktop) {
            return authState.pendingDeviceVerificationUrl
                ?.takeUnless { isDeviceAuthorizationExpired(authState) }
        }
        val oauthState = authState.pendingAuthorizationState ?: return null
        return buildAuthorizationUrl(oauthState)
    }

    fun onCancelAuthorization(profileId: Int = ProfileRepository.activeProfileId) {
        ensureLoaded(profileId)
        devicePollingJob?.cancel()
        clearPendingAuthorization()
        persist(profileId)
        publish(statusMessage = null, errorMessage = null)
    }

    fun onCancelDeviceFlow(profileId: Int = ProfileRepository.activeProfileId) {
        onCancelAuthorization(profileId)
    }

    fun onAuthLaunchFailed(reason: String) {
        publish(errorMessage = reason)
    }

    fun onAuthCallbackReceived(callbackUrl: String) {
        // The sign-in may have started on another profile than the one open now: Android can restart
        // the app while the browser is open, and the profile is not chosen yet when the link arrives.
        val profileId = profileWaitingFor(callbackUrl) ?: ProfileRepository.activeProfileId
        ensureLoaded(profileId)
        if (isDesktop) return
        if (!callbackUrl.startsWith("${TraktConfig.REDIRECT_URI}?", ignoreCase = true) &&
            !callbackUrl.equals(TraktConfig.REDIRECT_URI, ignoreCase = true)
        ) {
            return
        }

        scope.launch {
            completeAuthorizationFromCallback(callbackUrl, profileId)
        }
    }

    /** The profile whose Trakt sign-in is waiting for this callback's state, if any. */
    private fun profileWaitingFor(callbackUrl: String): Int? {
        val state = runCatching { Url(callbackUrl).parameters["state"] }.getOrNull()?.trim()
        if (state.isNullOrBlank()) return null
        return (1..com.nuvio.app.features.profiles.MAX_PROFILES).firstOrNull { profileId ->
            val payload = TraktAuthStorage.loadPayload(profileId).orEmpty().trim()
            if (payload.isBlank()) return@firstOrNull false
            val pending = runCatching { json.decodeFromString<TraktAuthState>(payload) }.getOrNull()
                ?.pendingAuthorizationState
            !pending.isNullOrBlank() && com.nuvio.app.features.simkl.constantTimeEquals(state, pending)
        }
    }

    override fun handleAuthCallback(url: String): Boolean {
        if (!isTraktAuthCallback(url)) return false
        onAuthCallbackReceived(url)
        return true
    }

    private fun isTraktAuthCallback(url: String): Boolean =
        url == TraktConfig.REDIRECT_URI || url.startsWith("${TraktConfig.REDIRECT_URI}?")

    suspend fun authorizedHeaders(profileId: Int = currentProfileId): Map<String, String>? {
        ensureLoaded(profileId)
        if (!authState.isAuthenticated) return null

        val hasValidToken = refreshTokenIfNeeded(force = false, profileId = profileId)
        if (!hasValidToken) return null

        val accessToken = authState.accessToken?.trim().orEmpty()
        if (accessToken.isBlank()) return null

        return mapOf(
            "trakt-api-version" to API_VERSION,
            "trakt-api-key" to TraktConfig.CLIENT_ID,
            "Authorization" to "Bearer $accessToken",
        )
    }

    suspend fun refreshUserSettings(profileId: Int = currentProfileId): String? {
        ensureLoaded(profileId)
        val headers = authorizedHeaders(profileId) ?: return null
        val response = runCatching {
            httpGetTextWithHeaders(
                url = "$BASE_URL/users/settings",
                headers = headers,
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w { "Failed to fetch Trakt user settings: ${error.message}" }
        }.getOrNull() ?: return null

        val parsed = runCatching {
            json.decodeFromString<TraktUserSettingsResponse>(response)
        }.getOrNull() ?: return null

        authState = authState.copy(
            username = parsed.user?.username,
            userSlug = parsed.user?.ids?.slug,
        )
        persist(profileId)
        publish()
        return authState.username
    }

    fun onDisconnectRequested(profileId: Int = currentProfileId) {
        ensureLoaded(profileId)
        scope.launch {
            disconnect(profileId)
        }
    }

    private fun startDeviceAuthorization(profileId: Int): String? {
        val existingVerificationUrl = authState.pendingDeviceVerificationUrl
            ?.takeIf { authState.hasPendingDeviceAuthorization }
            ?.takeUnless { isDeviceAuthorizationExpired(authState) }
        if (existingVerificationUrl != null) {
            publish(
                isLoading = false,
                statusMessage = localizedString(Res.string.trakt_device_authorization_waiting),
                errorMessage = null,
            )
            startDevicePollingIfNeeded(profileId)
            return existingVerificationUrl
        }

        devicePollingJob?.cancel()
        clearPendingAuthorization()
        persist(profileId)
        publish(
            isLoading = true,
            statusMessage = localizedString(Res.string.trakt_device_authorization_starting),
            errorMessage = null,
        )
        val generation = profileGeneration
        scope.launch {
            requestDeviceAuthorization(profileId, generation)
        }
        return null
    }

    private suspend fun requestDeviceAuthorization(profileId: Int, generation: Long) {
        val body = json.encodeToString(
            TraktDeviceCodeRequest(clientId = TraktConfig.CLIENT_ID),
        )
        val response = runCatching {
            postTraktJson<TraktDeviceCodeResponse>(
                url = "$AUTH_URL/oauth/device/code",
                body = body,
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w { "Failed to start Trakt device authorization: ${error.message}" }
        }.getOrNull()
        if (currentProfileId != profileId || profileGeneration != generation) return

        val parsed = response?.body
        val deviceCode = parsed?.deviceCode?.takeIf { it.isNotBlank() }
        val userCode = parsed?.userCode?.takeIf { it.isNotBlank() }
        val verificationUrl = parsed?.verificationUrl?.takeIf { it.isNotBlank() }
            ?: parsed?.verificationUri?.takeIf { it.isNotBlank() }
            ?: DEVICE_ACTIVATE_URL
        if (response?.isSuccessful != true || deviceCode == null || userCode == null) {
            clearPendingAuthorization()
            persist(profileId)
            publish(
                isLoading = false,
                statusMessage = null,
                errorMessage = localizedString(Res.string.trakt_device_authorization_failed),
            )
            return
        }

        val now = TraktPlatformClock.nowEpochMs()
        val expiresInSeconds = parsed.expiresIn?.coerceAtLeast(1) ?: 600
        authState = authState.copy(
            pendingAuthorizationState = null,
            pendingAuthorizationStartedAtMillis = now,
            pendingDeviceCode = deviceCode,
            pendingDeviceUserCode = userCode,
            pendingDeviceVerificationUrl = verificationUrl,
            pendingDeviceIntervalSeconds = parsed.interval?.coerceAtLeast(1) ?: 5,
            pendingDeviceExpiresAtMillis = now + expiresInSeconds * 1_000L,
        )
        persist(profileId)
        publish(
            isLoading = false,
            statusMessage = localizedString(Res.string.trakt_device_authorization_waiting),
            errorMessage = null,
        )
        startDevicePollingIfNeeded(profileId)
    }

    private fun startDevicePollingIfNeeded(profileId: Int = currentProfileId) {
        if (currentProfileId != profileId) return
        if (!isDesktop || !authState.hasPendingDeviceAuthorization) return
        if (isDeviceAuthorizationExpired(authState)) {
            clearPendingAuthorization()
            persist(profileId)
            publish(
                isLoading = false,
                statusMessage = null,
                errorMessage = localizedString(Res.string.trakt_device_authorization_expired),
            )
            return
        }
        if (devicePollingJob?.isActive == true) return
        val deviceCode = authState.pendingDeviceCode ?: return
        val generation = profileGeneration
        devicePollingJob = scope.launch {
            pollDeviceAuthorization(deviceCode, profileId, generation)
        }
    }

    private suspend fun pollDeviceAuthorization(
        deviceCode: String,
        profileId: Int,
        generation: Long,
    ) {
        var intervalSeconds = authState.pendingDeviceIntervalSeconds?.coerceAtLeast(1) ?: 5
        while (true) {
            if (currentProfileId != profileId ||
                profileGeneration != generation ||
                !isDesktop ||
                authState.pendingDeviceCode != deviceCode ||
                authState.isAuthenticated
            ) {
                return
            }
            if (isDeviceAuthorizationExpired(authState)) {
                clearPendingAuthorization()
                persist(profileId)
                publish(
                    isLoading = false,
                    statusMessage = null,
                    errorMessage = localizedString(Res.string.trakt_device_authorization_expired),
                )
                return
            }

            delay(intervalSeconds.coerceAtLeast(1) * 1_000L)

            val result = try {
                redeemDeviceAuthorization(deviceCode)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.w { "Failed to poll Trakt device authorization: ${error.message}" }
                TraktDeviceTokenResult.Failed(null)
            }

            when (result) {
                is TraktDeviceTokenResult.Authorized -> {
                    publish(isLoading = true, errorMessage = null)
                    completeAuthorizationWithToken(result.token, profileId)
                    return
                }

                TraktDeviceTokenResult.Pending -> {
                    publish(
                        isLoading = false,
                        statusMessage = localizedString(Res.string.trakt_device_authorization_waiting),
                        errorMessage = null,
                    )
                }

                TraktDeviceTokenResult.SlowDown -> {
                    intervalSeconds += authState.pendingDeviceIntervalSeconds?.coerceAtLeast(1) ?: 5
                    publish(
                        isLoading = false,
                        statusMessage = localizedString(Res.string.trakt_device_authorization_waiting),
                        errorMessage = null,
                    )
                }

                TraktDeviceTokenResult.Expired -> {
                    clearPendingAuthorization()
                    persist(profileId)
                    publish(
                        isLoading = false,
                        statusMessage = null,
                        errorMessage = localizedString(Res.string.trakt_device_authorization_expired),
                    )
                    return
                }

                TraktDeviceTokenResult.Denied -> {
                    clearPendingAuthorization()
                    persist(profileId)
                    publish(
                        isLoading = false,
                        statusMessage = null,
                        errorMessage = localizedString(Res.string.trakt_authorization_denied),
                    )
                    return
                }

                is TraktDeviceTokenResult.Failed -> {
                    clearPendingAuthorization()
                    persist(profileId)
                    publish(
                        isLoading = false,
                        statusMessage = null,
                        errorMessage = result.message
                            ?: localizedString(Res.string.trakt_sign_in_complete_failed),
                    )
                    return
                }
            }
        }
    }

    private suspend fun redeemDeviceAuthorization(deviceCode: String): TraktDeviceTokenResult {
        val body = json.encodeToString(
            TraktDeviceTokenRequest(
                code = deviceCode,
                clientId = TraktConfig.CLIENT_ID,
                clientSecret = TraktConfig.CLIENT_SECRET.ifBlank { null },
            ),
        )
        val response = postTraktJson<TraktTokenResponse>(
            url = "$AUTH_URL/oauth/device/token",
            body = body,
        )
        response.body?.takeIf { response.isSuccessful }?.let { token ->
            return TraktDeviceTokenResult.Authorized(token)
        }

        return when (response.status) {
            400 -> TraktDeviceTokenResult.Pending
            410 -> TraktDeviceTokenResult.Expired
            418 -> TraktDeviceTokenResult.Denied
            429 -> TraktDeviceTokenResult.SlowDown
            else -> {
                val error = decodeTraktBody<TraktOAuthErrorResponse>(response.rawBody)
                TraktDeviceTokenResult.Failed(
                    error?.errorDescription?.takeIf { it.isNotBlank() }
                        ?: error?.error?.takeIf { it.isNotBlank() },
                )
            }
        }
    }

    private suspend fun completeAuthorizationFromCallback(
        callbackUrl: String,
        profileId: Int = currentProfileId,
    ) {
        // Any web page or app can open a nuvio:// link. A callback is only taken while this app
        // started a Trakt sign-in, so nobody can link their own Trakt account to this profile.
        if (authState.pendingAuthorizationState.isNullOrBlank()) {
            log.w { "Ignoring Trakt callback: no sign-in in progress" }
            return
        }
        publish(isLoading = true, errorMessage = null)

        val parsedUrl = runCatching { Url(callbackUrl) }
            .onFailure {
                log.w { "Invalid Trakt callback URL: ${it.message}" }
            }
            .getOrNull()

        if (parsedUrl == null) {
            clearPendingAuthorization()
            persist(profileId)
            publish(
                isLoading = false,
                errorMessage = localizedString(Res.string.trakt_invalid_callback),
            )
            return
        }

        val errorCode = parsedUrl.parameters["error"]
        if (!errorCode.isNullOrBlank()) {
            val errorDescription = parsedUrl.parameters["error_description"]
                ?: localizedString(Res.string.trakt_authorization_denied)
            clearPendingAuthorization()
            persist(profileId)
            publish(
                isLoading = false,
                errorMessage = errorDescription,
            )
            return
        }

        val code = parsedUrl.parameters["code"].orEmpty().trim()
        if (code.isBlank()) {
            clearPendingAuthorization()
            persist(profileId)
            publish(
                isLoading = false,
                errorMessage = localizedString(Res.string.trakt_missing_auth_code),
            )
            return
        }

        val expectedState = authState.pendingAuthorizationState
        val callbackState = parsedUrl.parameters["state"].orEmpty().trim()
        if (expectedState.isNullOrBlank() || callbackState.isBlank() ||
            !com.nuvio.app.features.simkl.constantTimeEquals(callbackState, expectedState)
        ) {
            clearPendingAuthorization()
            persist(profileId)
            publish(
                isLoading = false,
                errorMessage = localizedString(Res.string.trakt_invalid_callback_state),
            )
            return
        }

        exchangeAuthorizationCode(code, profileId)
    }

    private suspend fun exchangeAuthorizationCode(
        code: String,
        profileId: Int = currentProfileId,
    ) {
        val body = json.encodeToString(
            TraktAuthorizationCodeRequest(
                code = code,
                clientId = TraktConfig.CLIENT_ID,
                clientSecret = TraktConfig.CLIENT_SECRET.ifBlank { null },
                redirectUri = TraktConfig.REDIRECT_URI,
            ),
        )

        val response = runCatching {
            httpPostJsonWithHeaders(
                url = "$AUTH_URL/oauth/token",
                body = body,
                headers = emptyMap(),
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w { "Failed to exchange Trakt auth code: ${error.message}" }
        }.getOrNull()

        if (response == null) {
            clearPendingAuthorization()
            persist(profileId)
            publish(isLoading = false, errorMessage = localizedString(Res.string.trakt_sign_in_complete_failed))
            return
        }

        val parsed = runCatching {
            json.decodeFromString<TraktTokenResponse>(response)
        }.getOrNull()

        if (parsed == null) {
            clearPendingAuthorization()
            persist(profileId)
            publish(isLoading = false, errorMessage = localizedString(Res.string.trakt_invalid_token_response))
            return
        }

        completeAuthorizationWithToken(parsed, profileId)
    }

    private suspend fun completeAuthorizationWithToken(
        parsed: TraktTokenResponse,
        profileId: Int = currentProfileId,
    ) {
        if (currentProfileId != profileId) {
            // The open profile changed during the exchange: the code is single-use, so the tokens
            // still go to the profile that started the sign-in.
            val stored = TraktAuthStorage.loadPayload(profileId).orEmpty().trim()
            val storedState = runCatching { json.decodeFromString<TraktAuthState>(stored) }.getOrNull() ?: return
            if (storedState.pendingAuthorizationState.isNullOrBlank()) return
            val updated = storedState.copy(
                accessToken = parsed.accessToken,
                refreshToken = parsed.refreshToken,
                tokenType = parsed.tokenType,
                createdAt = parsed.createdAt,
                expiresIn = parsed.expiresIn,
                pendingAuthorizationState = null,
                pendingAuthorizationStartedAtMillis = null,
            )
            TraktAuthStorage.savePayload(profileId, json.encodeToString(updated))
            return
        }
        clearPendingAuthorization()
        authState = authState.copy(
            accessToken = parsed.accessToken,
            refreshToken = parsed.refreshToken,
            tokenType = parsed.tokenType,
            createdAt = parsed.createdAt,
            expiresIn = parsed.expiresIn,
        )
        persist(profileId)
        refreshUserSettings(profileId)
        publish(
            isLoading = false,
            statusMessage = localizedString(Res.string.trakt_connected_status),
            errorMessage = null,
        )
    }

    private suspend fun disconnect(profileId: Int = currentProfileId) {
        if (currentProfileId != profileId) return
        val generation = profileGeneration
        devicePollingJob?.cancel()
        publish(isLoading = true, errorMessage = null)

        val token = authState.accessToken?.takeIf { it.isNotBlank() }
        if (!token.isNullOrBlank() && hasRequiredCredentials()) {
            val body = json.encodeToString(
                TraktRevokeRequest(
                    token = token,
                    clientId = TraktConfig.CLIENT_ID,
                    clientSecret = TraktConfig.CLIENT_SECRET.ifBlank { null },
                ),
            )
            runCatching {
                httpPostJsonWithHeaders(
                    url = "$AUTH_URL/oauth/revoke",
                    body = body,
                    headers = emptyMap(),
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                log.w { "Failed to revoke Trakt token: ${error.message}" }
            }
        }

        // The profile may have changed during the revoke: sign out the profile asked for on disk,
        // and only touch what is in memory when it is still the open one.
        TraktAuthStorage.savePayload(profileId, json.encodeToString(TraktAuthState()))
        if (currentProfileId != profileId || profileGeneration != generation) return
        authState = TraktAuthState()
        publish(
            isLoading = false,
            statusMessage = localizedString(Res.string.trakt_disconnected_status),
            errorMessage = null,
        )
    }

    private suspend fun refreshTokenIfNeeded(
        force: Boolean,
        profileId: Int = currentProfileId,
    ): Boolean {
        // Trakt rotates the refresh token on use: once the request is sent, its answer is saved even
        // when the caller is cancelled (a profile switch), or that profile would be signed out.
        val refreshed = withContext(NonCancellable) { refreshTokenLocked(force, profileId) }
        currentCoroutineContext().ensureActive()
        return refreshed
    }

    private suspend fun refreshTokenLocked(
        force: Boolean,
        profileId: Int,
    ): Boolean = refreshMutex.withLock {
        if (!hasRequiredCredentials()) return@withLock false
        val refreshToken = authState.refreshToken?.takeIf { it.isNotBlank() }
            ?: return@withLock false

        if (!force && !isTokenExpiredOrExpiring(authState)) {
            return@withLock true
        }

        val body = json.encodeToString(
            TraktRefreshTokenRequest(
                refreshToken = refreshToken,
                clientId = TraktConfig.CLIENT_ID,
                clientSecret = TraktConfig.CLIENT_SECRET.ifBlank { null },
                redirectUri = TraktConfig.REDIRECT_URI,
            ),
        )

        val response = runCatching {
            httpRequestRaw(
                method = "POST",
                url = "$AUTH_URL/oauth/token",
                body = body,
                headers = mapOf(
                    "Accept" to "application/json",
                    "Content-Type" to "application/json",
                ),
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w { "Trakt token refresh transport failure: ${error.message}" }
        }.getOrNull() ?: return@withLock false

        if (ProfileRepository.activeProfileId != profileId || currentProfileId != profileId) {
            // Trakt rotates the refresh token on use, so a new pair must still be saved for the
            // profile it belongs to, or that profile is signed out at its next refresh.
            if (traktTokenRefreshResponseAction(response.status) == TraktTokenRefreshResponseAction.ACCEPT) {
                saveRefreshedTokensFor(profileId, refreshToken, response.body)
            }
            return@withLock false
        }
        if (authState.refreshToken != refreshToken) {
            return@withLock false
        }

        when (traktTokenRefreshResponseAction(response.status)) {
            TraktTokenRefreshResponseAction.INVALIDATE -> {
                log.w { "Trakt rejected the refresh token with HTTP 400; clearing local credentials" }
                invalidateCredentials(profileId)
                return@withLock false
            }

            TraktTokenRefreshResponseAction.TRANSIENT_FAILURE -> {
                log.w { "Trakt token refresh failed with HTTP ${response.status}" }
                return@withLock false
            }

            TraktTokenRefreshResponseAction.ACCEPT -> Unit
        }

        val parsed = runCatching {
            json.decodeFromString<TraktTokenResponse>(response.body)
        }.getOrNull() ?: return@withLock false

        authState = authState.copy(
            accessToken = parsed.accessToken,
            refreshToken = parsed.refreshToken,
            tokenType = parsed.tokenType,
            createdAt = parsed.createdAt,
            expiresIn = parsed.expiresIn,
        )
        persist(profileId)
        publish()
        true
    }

    /** Writes a refreshed token pair to a profile that is no longer open, unless it was disconnected meanwhile. */
    private fun saveRefreshedTokensFor(profileId: Int, sentRefreshToken: String, responseBody: String) {
        val parsed = runCatching { json.decodeFromString<TraktTokenResponse>(responseBody) }.getOrNull() ?: return
        val stored = TraktAuthStorage.loadPayload(profileId).orEmpty().trim()
        if (stored.isBlank()) return
        val storedState = runCatching { json.decodeFromString<TraktAuthState>(stored) }.getOrNull() ?: return
        if (storedState.refreshToken != sentRefreshToken) return
        val updated = storedState.copy(
            accessToken = parsed.accessToken,
            refreshToken = parsed.refreshToken,
            tokenType = parsed.tokenType,
            createdAt = parsed.createdAt,
            expiresIn = parsed.expiresIn,
        )
        TraktAuthStorage.savePayload(profileId, json.encodeToString(updated))
    }

    private fun invalidateCredentials(profileId: Int) {
        authState = TraktAuthState()
        persist(profileId)
        publish(
            isLoading = false,
            statusMessage = null,
            errorMessage = localizedString(Res.string.trakt_authorization_expired_reconnect),
        )
    }

    private fun loadFromDisk(profileId: Int) {
        devicePollingJob?.cancel()
        currentProfileId = profileId
        profileGeneration += 1L
        hasLoaded = true
        val payload = TraktAuthStorage.loadPayload(profileId).orEmpty().trim()
        authState = if (payload.isBlank()) {
            TraktAuthState()
        } else {
            runCatching { json.decodeFromString<TraktAuthState>(payload) }
                .getOrElse {
                    log.w { "Failed to parse Trakt auth payload: ${it.message}" }
                    TraktAuthState()
                }
        }
        publish(statusMessage = null, errorMessage = null)
        startDevicePollingIfNeeded(profileId)
    }

    private fun clearPendingAuthorization() {
        authState = authState.copy(
            pendingAuthorizationState = null,
            pendingAuthorizationStartedAtMillis = null,
            pendingDeviceCode = null,
            pendingDeviceUserCode = null,
            pendingDeviceVerificationUrl = null,
            pendingDeviceIntervalSeconds = null,
            pendingDeviceExpiresAtMillis = null,
        )
    }

    private fun publish(
        isLoading: Boolean = _uiState.value.isLoading,
        statusMessage: String? = _uiState.value.statusMessage,
        errorMessage: String? = _uiState.value.errorMessage,
    ) {
        val tokenExpiresAtMillis = authState.createdAt
            ?.let { createdAtSeconds ->
                authState.expiresIn?.let { expiresInSeconds ->
                    (createdAtSeconds + expiresInSeconds) * 1_000L
                }
            }

        val mode = when {
            authState.isAuthenticated -> TraktConnectionMode.CONNECTED
            !authState.pendingAuthorizationState.isNullOrBlank() ||
                (authState.hasPendingDeviceAuthorization && !isDeviceAuthorizationExpired(authState)) ->
                TraktConnectionMode.AWAITING_APPROVAL
            else -> TraktConnectionMode.DISCONNECTED
        }

        _isAuthenticated.value = authState.isAuthenticated
        _uiState.value = TraktAuthUiState(
            mode = mode,
            credentialsConfigured = hasRequiredCredentials(),
            isLoading = isLoading,
            username = authState.username,
            tokenExpiresAtMillis = tokenExpiresAtMillis,
            pendingAuthorizationStartedAtMillis = authState.pendingAuthorizationStartedAtMillis,
            usesDeviceCodeFlow = isDesktop,
            pendingDeviceUserCode = authState.pendingDeviceUserCode,
            pendingDeviceVerificationUrl = authState.pendingDeviceVerificationUrl,
            pendingDeviceExpiresAtMillis = authState.pendingDeviceExpiresAtMillis,
            statusMessage = statusMessage,
            errorMessage = errorMessage,
        )
    }

    private fun persist(profileId: Int = currentProfileId) {
        TraktAuthStorage.savePayload(profileId, json.encodeToString(authState))
    }

    private fun buildAuthorizationUrl(state: String): String {
        val responseType = "code"
        val encodedClientId = TraktConfig.CLIENT_ID.encodeURLParameter()
        val encodedRedirectUri = TraktConfig.REDIRECT_URI.encodeURLParameter()
        val encodedState = state.encodeURLParameter()
        return "$AUTHORIZE_URL?response_type=$responseType&client_id=$encodedClientId&redirect_uri=$encodedRedirectUri&state=$encodedState"
    }

    private fun generateOauthState(): String =
        com.nuvio.app.features.simkl.SimklPkceCrypto.secureRandomBytes(32)
            .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun isTokenExpiredOrExpiring(state: TraktAuthState): Boolean {
        val createdAt = state.createdAt ?: return true
        val expiresIn = state.expiresIn ?: return true
        val expiresAtSeconds = createdAt + expiresIn
        val nowSeconds = TraktPlatformClock.nowEpochMs() / 1_000L
        return nowSeconds >= (expiresAtSeconds - 60)
    }

    private fun isDeviceAuthorizationExpired(state: TraktAuthState): Boolean {
        val expiresAt = state.pendingDeviceExpiresAtMillis ?: return false
        return TraktPlatformClock.nowEpochMs() >= expiresAt
    }

    private suspend inline fun <reified T> postTraktJson(
        url: String,
        body: String,
    ): TraktApiResponse<T> {
        val response = httpRequestRaw(
            method = "POST",
            url = url,
            headers = mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json",
            ),
            body = body,
        )
        return TraktApiResponse(
            status = response.status,
            body = decodeTraktBody<T>(response.body),
            rawBody = response.body,
        )
    }

    private inline fun <reified T> decodeTraktBody(body: String): T? {
        if (body.isBlank()) return null
        return try {
            json.decodeFromString<T>(body)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

}

internal enum class TraktTokenRefreshResponseAction {
    ACCEPT,
    INVALIDATE,
    TRANSIENT_FAILURE,
}

internal fun traktTokenRefreshResponseAction(status: Int): TraktTokenRefreshResponseAction = when {
    status == 400 -> TraktTokenRefreshResponseAction.INVALIDATE
    status in 200..299 -> TraktTokenRefreshResponseAction.ACCEPT
    else -> TraktTokenRefreshResponseAction.TRANSIENT_FAILURE
}

private data class TraktApiResponse<T>(
    val status: Int,
    val body: T?,
    val rawBody: String,
) {
    val isSuccessful: Boolean
        get() = status in 200..299
}

private sealed interface TraktDeviceTokenResult {
    data class Authorized(val token: TraktTokenResponse) : TraktDeviceTokenResult
    data object Pending : TraktDeviceTokenResult
    data object SlowDown : TraktDeviceTokenResult
    data object Expired : TraktDeviceTokenResult
    data object Denied : TraktDeviceTokenResult
    data class Failed(val message: String?) : TraktDeviceTokenResult
}

@Serializable
private data class TraktAuthorizationCodeRequest(
    @SerialName("code") val code: String,
    @SerialName("client_id") val clientId: String,
    @SerialName("client_secret") val clientSecret: String?,
    @SerialName("redirect_uri") val redirectUri: String,
    @SerialName("grant_type") val grantType: String = "authorization_code",
)

@Serializable
private data class TraktDeviceCodeRequest(
    @SerialName("client_id") val clientId: String,
)

@Serializable
private data class TraktDeviceCodeResponse(
    @SerialName("device_code") val deviceCode: String? = null,
    @SerialName("user_code") val userCode: String? = null,
    @SerialName("verification_url") val verificationUrl: String? = null,
    @SerialName("verification_uri") val verificationUri: String? = null,
    @SerialName("expires_in") val expiresIn: Int? = null,
    val interval: Int? = null,
)

@Serializable
private data class TraktDeviceTokenRequest(
    val code: String,
    @SerialName("client_id") val clientId: String,
    @SerialName("client_secret") val clientSecret: String?,
)

@Serializable
private data class TraktOAuthErrorResponse(
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null,
)

@Serializable
private data class TraktRefreshTokenRequest(
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("client_id") val clientId: String,
    @SerialName("client_secret") val clientSecret: String?,
    @SerialName("redirect_uri") val redirectUri: String,
    @SerialName("grant_type") val grantType: String = "refresh_token",
)

@Serializable
private data class TraktRevokeRequest(
    @SerialName("token") val token: String,
    @SerialName("client_id") val clientId: String,
    @SerialName("client_secret") val clientSecret: String?,
)

@Serializable
private data class TraktTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("token_type") val tokenType: String,
    @SerialName("expires_in") val expiresIn: Int,
    @SerialName("created_at") val createdAt: Long,
)

@Serializable
private data class TraktUserSettingsResponse(
    val user: TraktUserDto? = null,
)

@Serializable
private data class TraktUserDto(
    val username: String? = null,
    val ids: TraktUserIdsDto? = null,
)

@Serializable
private data class TraktUserIdsDto(
    val slug: String? = null,
)
    private fun localizedString(resource: StringResource): String = runBlocking { getString(resource) }
