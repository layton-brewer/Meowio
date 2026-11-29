package com.nuvio.app.features.debrid

import com.nuvio.app.features.streams.StreamClientResolve
import com.nuvio.app.features.streams.StreamItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

internal interface DebridProviderApi {
    val provider: DebridProvider

    suspend fun validateApiKey(apiKey: String): Boolean

    suspend fun startDeviceAuthorization(appName: String): DebridDeviceAuthorization? = null

    suspend fun redeemDeviceAuthorization(deviceCode: String): DebridDeviceAuthorizationTokenResult =
        DebridDeviceAuthorizationTokenResult.Unsupported

    suspend fun resolveClientStream(
        stream: StreamItem,
        apiKey: String,
        season: Int?,
        episode: Int?,
    ): DirectDebridResolveResult
}

internal object DebridProviderApis {
    private val registered = listOf(
        TorboxDebridProviderApi(),
        PremiumizeDebridProviderApi(),
        RealDebridProviderApi(),
    )

    fun apiFor(providerId: String?): DebridProviderApi? {
        val normalized = DebridProviders.byId(providerId)?.id ?: return null
        return registered.firstOrNull { it.provider.id == normalized }
    }
}

@Serializable
internal data class DebridDeviceAuthorization(
    val providerId: String,
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val friendlyVerificationUrl: String,
    val intervalSeconds: Int,
    val expiresAt: String?,
)

internal sealed interface DebridDeviceAuthorizationTokenResult {
    data class Authorized(val accessToken: String) : DebridDeviceAuthorizationTokenResult
    data object Pending : DebridDeviceAuthorizationTokenResult
    data object Expired : DebridDeviceAuthorizationTokenResult
    data object Unsupported : DebridDeviceAuthorizationTokenResult
    data class Failed(val message: String?) : DebridDeviceAuthorizationTokenResult
}

private class TorboxDebridProviderApi(
    private val fileSelector: TorboxFileSelector = TorboxFileSelector(),
) : DebridProviderApi {
    override val provider: DebridProvider = DebridProviders.Torbox

    override suspend fun validateApiKey(apiKey: String): Boolean =
        TorboxApiClient.validateApiKey(apiKey)

    override suspend fun startDeviceAuthorization(appName: String): DebridDeviceAuthorization? {
        val response = TorboxApiClient.startDeviceAuthorization(appName = appName)
        val data = response.body?.takeIf { response.isSuccessful && it.success != false }?.data
            ?: return null
        val deviceCode = data.deviceCode?.takeIf { it.isNotBlank() } ?: return null
        val userCode = data.code?.takeIf { it.isNotBlank() } ?: return null
        val verificationUrl = data.verificationUrl?.takeIf { it.isNotBlank() } ?: return null
        return DebridDeviceAuthorization(
            providerId = provider.id,
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUrl = verificationUrl,
            friendlyVerificationUrl = data.friendlyVerificationUrl?.takeIf { it.isNotBlank() }
                ?: verificationUrl,
            intervalSeconds = data.interval?.coerceAtLeast(1) ?: 5,
            expiresAt = data.expiresAt?.takeIf { it.isNotBlank() },
        )
    }

    override suspend fun redeemDeviceAuthorization(deviceCode: String): DebridDeviceAuthorizationTokenResult {
        val normalized = deviceCode.trim()
        if (normalized.isBlank()) return DebridDeviceAuthorizationTokenResult.Failed(null)
        val response = TorboxApiClient.redeemDeviceAuthorization(deviceCode = normalized)
        return torboxDeviceAuthorizationTokenResult(response)
    }

    override suspend fun resolveClientStream(
        stream: StreamItem,
        apiKey: String,
        season: Int?,
        episode: Int?,
    ): DirectDebridResolveResult {
        val resolve = stream.clientResolve ?: return DirectDebridResolveResult.Error
        val magnet = resolve.magnetUri?.takeIf { it.isNotBlank() }
            ?: buildMagnetUri(resolve)
            ?: return DirectDebridResolveResult.Stale

        return try {
            val create = TorboxApiClient.createTorrent(apiKey = apiKey, magnet = magnet)
            val torrentId = create.body?.takeIf { it.success != false }?.data?.resolvedTorrentId()
                ?: return create.toFailureForCreate()

            val torrent = TorboxApiClient.getTorrent(apiKey = apiKey, id = torrentId)
            if (!torrent.isSuccessful) {
                return DirectDebridResolveResult.Stale
            }
            val files = torrent.body?.data?.files.orEmpty()
            val file = fileSelector.selectFile(files, resolve, season, episode)
                ?: return DirectDebridResolveResult.Stale
            val fileId = file.id ?: return DirectDebridResolveResult.Stale

            val link = TorboxApiClient.requestDownloadLink(
                apiKey = apiKey,
                torrentId = torrentId,
                fileId = fileId,
            )
            if (!link.isSuccessful) {
                return DirectDebridResolveResult.Stale
            }
            val url = link.body?.data?.takeIf { it.isNotBlank() }
                ?: return DirectDebridResolveResult.Stale

            DirectDebridResolveResult.Success(
                url = url,
                filename = file.displayName().takeIf { it.isNotBlank() },
                videoSize = file.size,
            )
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            DirectDebridResolveResult.Error
        }
    }
}

internal class PremiumizeDebridProviderApi(
    private val fileSelector: PremiumizeDirectDownloadFileSelector = PremiumizeDirectDownloadFileSelector(),
    private val clientIdProvider: () -> String = { PremiumizeConfig.CLIENT_ID },
) : DebridProviderApi {
    override val provider: DebridProvider = DebridProviders.Premiumize

    override suspend fun validateApiKey(apiKey: String): Boolean =
        PremiumizeApiClient.validateApiKey(apiKey)

    override suspend fun startDeviceAuthorization(appName: String): DebridDeviceAuthorization? {
        val clientId = premiumizeClientIdOrThrow()
        val response = PremiumizeApiClient.startDeviceAuthorization(clientId = clientId)
        return premiumizeDeviceAuthorizationFromResponse(response, provider.id)
    }

    override suspend fun redeemDeviceAuthorization(deviceCode: String): DebridDeviceAuthorizationTokenResult {
        val clientId = premiumizeClientIdOrThrow()
        val normalized = deviceCode.trim()
        if (normalized.isBlank()) return DebridDeviceAuthorizationTokenResult.Failed(null)
        val response = PremiumizeApiClient.redeemDeviceAuthorization(
            clientId = clientId,
            deviceCode = normalized,
        )
        return premiumizeDeviceAuthorizationTokenResult(response)
    }

    override suspend fun resolveClientStream(
        stream: StreamItem,
        apiKey: String,
        season: Int?,
        episode: Int?,
    ): DirectDebridResolveResult {
        val resolve = stream.clientResolve ?: return DirectDebridResolveResult.Error
        val source = resolve.magnetUri?.takeIf { it.isNotBlank() }
            ?: buildMagnetUri(resolve)
            ?: stream.playableDirectUrl?.takeIf { it.isNotBlank() }
            ?: return DirectDebridResolveResult.Stale
        return resolvePremiumizeDirectDownload(
            apiKey = apiKey,
            source = source,
            resolve = resolve,
            season = season,
            episode = episode,
            fallbackFilename = stream.behaviorHints.filename,
            fallbackSize = stream.behaviorHints.videoSize,
            fileSelector = fileSelector,
        )
    }

    private fun premiumizeClientIdOrThrow(): String =
        clientIdProvider().trim().takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Premiumize sign-in is missing PREMIUMIZE_CLIENT_ID.")
}

internal class RealDebridProviderApi(
    private val fileSelector: RealDebridFileSelector = RealDebridFileSelector(),
) : DebridProviderApi {
    override val provider: DebridProvider = DebridProviders.RealDebrid

    override suspend fun validateApiKey(apiKey: String): Boolean =
        RealDebridApiClient.validateApiKey(apiKey)

    override suspend fun startDeviceAuthorization(appName: String): DebridDeviceAuthorization? {
        val response = RealDebridApiClient.startDeviceAuthorization()
        val data = response.body?.takeIf { response.isSuccessful } ?: return null
        val verificationUrl = data.verificationUrl?.takeIf { it.isNotBlank() } ?: "https://real-debrid.com/device"
        return DebridDeviceAuthorization(
            providerId = provider.id,
            deviceCode = data.deviceCode?.takeIf { it.isNotBlank() } ?: return null,
            userCode = data.userCode?.takeIf { it.isNotBlank() } ?: return null,
            verificationUrl = verificationUrl,
            friendlyVerificationUrl = verificationUrl,
            intervalSeconds = data.interval?.coerceAtLeast(1) ?: 5,
            expiresAt = data.expiresIn?.takeIf { it > 0 }?.let { "${it}s" },
        )
    }

    override suspend fun redeemDeviceAuthorization(deviceCode: String): DebridDeviceAuthorizationTokenResult {
        val code = deviceCode.trim().takeIf { it.isNotBlank() }
            ?: return DebridDeviceAuthorizationTokenResult.Failed(null)
        // Until the person approves the code, this answers with an error; keep polling.
        val credentials = RealDebridApiClient.deviceCredentials(code)
        val clientId = credentials.body?.clientId?.takeIf { credentials.isSuccessful && it.isNotBlank() }
        val clientSecret = credentials.body?.clientSecret?.takeIf { it.isNotBlank() }
        if (clientId == null || clientSecret == null) {
            return if (credentials.status in 500..599) {
                DebridDeviceAuthorizationTokenResult.Failed(null)
            } else {
                DebridDeviceAuthorizationTokenResult.Pending
            }
        }
        val token = RealDebridApiClient.token(clientId, clientSecret, code)
        val refreshToken = token.body?.refreshToken?.takeIf { token.isSuccessful && it.isNotBlank() }
            ?: return DebridDeviceAuthorizationTokenResult.Failed(token.rawBody.takeIf { it.isNotBlank() })
        return DebridDeviceAuthorizationTokenResult.Authorized(
            accessToken = RealDebridAuth.encode(clientId, clientSecret, refreshToken),
        )
    }

    override suspend fun resolveClientStream(
        stream: StreamItem,
        apiKey: String,
        season: Int?,
        episode: Int?,
    ): DirectDebridResolveResult {
        val resolve = stream.clientResolve ?: return DirectDebridResolveResult.Error
        val magnet = resolve.magnetUri?.takeIf { it.isNotBlank() }
            ?: buildMagnetUri(resolve)
            ?: return DirectDebridResolveResult.Stale

        val hash = resolve.infoHash?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: RealDebridAccount.hashFromMagnet(magnet)
            ?: return DirectDebridResolveResult.Stale

        return try {
            RealDebridAccount.withHash(apiKey, hash) {
                resolveLocked(apiKey, magnet, hash, resolve, season, episode)
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            DirectDebridResolveResult.Error
        }
    }

    private suspend fun resolveLocked(
        apiKey: String,
        magnet: String,
        hash: String,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?,
    ): DirectDebridResolveResult {
        // Nothing is added without the full account list: the add could hit the person's torrent.
        val account = RealDebridAccount.snapshot(apiKey, maxAgeMs = RealDebridAccount.PRE_ADD_MAX_AGE_MS)
            ?: return DirectDebridResolveResult.Error
        account.byHash[hash]?.let { owned ->
            return resolveExisting(apiKey, owned.id, resolve, season, episode)
        }

        val add = RealDebridApiClient.addMagnet(apiKey, magnet)
        val torrentId = add.body?.id?.takeIf { add.isSuccessful && it.isNotBlank() }
            ?: return add.toFailureForAdd()
        // Adding a torrent that is already in the account hands back that same torrent.
        if (torrentId in account.ids) return resolveExisting(apiKey, torrentId, resolve, season, episode)

        // Set when this torrent must stay in the account: it resolved, or it may not be ours.
        var keep = false
        try {
            // Right after adding, Real-Debrid can still be reading the torrent's file list.
            var infoBefore = RealDebridApiClient.getTorrentInfo(apiKey, torrentId)
            repeat(RD_POLL_ATTEMPTS) {
                if (!infoBefore.isSuccessful || !infoBefore.body?.files.isNullOrEmpty()) return@repeat
                delay(RD_POLL_DELAY_MS)
                infoBefore = RealDebridApiClient.getTorrentInfo(apiKey, torrentId)
            }
            if (!infoBefore.isSuccessful) {
                // Unknown state: it may be the person's, so it stays.
                keep = true
                return DirectDebridResolveResult.Stale
            }
            if (infoBefore.body?.status?.lowercase() !in RealDebridAccount.NEW_TORRENT_STATUSES) {
                // Further along than a fresh add, so it was already there. Read it only.
                keep = true
                return resolveExisting(apiKey, torrentId, resolve, season, episode)
            }
            val filesBefore = infoBefore.body?.files.orEmpty()
            val file = fileSelector.selectFile(
                files = filesBefore,
                resolve = resolve,
                season = season,
                episode = episode,
            ) ?: return DirectDebridResolveResult.Stale
            val fileId = file.id ?: return DirectDebridResolveResult.Stale
            // For an episode, every video file of the pack is selected (instant when cached),
            // so the other episodes of the same pack resolve from this torrent later.
            val ids = if (season != null && episode != null) {
                (filesBefore.filter { it.id != null && it.displayName().isMainVideoFile() }.mapNotNull { it.id } + fileId)
                    .distinct().sorted()
            } else {
                listOf(fileId)
            }
            val select = RealDebridApiClient.selectFiles(apiKey, torrentId, ids.joinToString(","))
            if (!select.isSuccessful && select.status != 202) {
                return DirectDebridResolveResult.Stale
            }

            // A cached file turns "downloaded" right after it is selected, but Real-Debrid can
            // take a moment to switch over; give it a few seconds like the website does.
            var infoAfter = RealDebridApiClient.getTorrentInfo(apiKey, torrentId)
            repeat(RD_POLL_ATTEMPTS) {
                val status = infoAfter.body?.status?.lowercase()
                if (!infoAfter.isSuccessful || status !in RD_SETTLING_STATUSES) return@repeat
                delay(RD_POLL_DELAY_MS)
                infoAfter = RealDebridApiClient.getTorrentInfo(apiKey, torrentId)
            }
            if (!infoAfter.isSuccessful) {
                return DirectDebridResolveResult.Stale
            }
            // Real-Debrid has no cache lookup any more: a cached torrent is "downloaded" the
            // moment its file is selected, anything else would have to download first.
            if (!infoAfter.body?.status.equals("downloaded", ignoreCase = true)) {
                return DirectDebridResolveResult.NotCached
            }
            val link = infoAfter.body?.downloadLinkFor(fileId)
                ?: return DirectDebridResolveResult.Stale
            val result = unrestrict(apiKey, link, file)
            if (result is DirectDebridResolveResult.Success) {
                keep = true
                RealDebridAccount.remember(
                    apiKey,
                    hash,
                    RealDebridAccount.Torrent(torrentId, "downloaded", infoAfter.body?.filename, infoAfter.body?.bytes),
                )
            }
            return result
        } finally {
            if (!keep) {
                // Only a torrent this call just created; also when the lookup was cancelled.
                withContext(NonCancellable) {
                    runCatching { RealDebridApiClient.deleteTorrent(apiKey, torrentId) }
                }
            }
        }
    }

    /** A torrent already in the account: read only, never selected, re-selected or deleted. */
    private suspend fun resolveExisting(
        apiKey: String,
        torrentId: String,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?,
    ): DirectDebridResolveResult {
        val info = RealDebridApiClient.getTorrentInfo(apiKey, torrentId)
        if (!info.isSuccessful) return DirectDebridResolveResult.Stale
        val body = info.body ?: return DirectDebridResolveResult.Stale
        if (!body.status.equals("downloaded", ignoreCase = true)) return DirectDebridResolveResult.NotCached
        val file = fileSelector.selectFile(
            files = body.files.orEmpty(),
            resolve = resolve,
            season = season,
            episode = episode,
        ) ?: return DirectDebridResolveResult.Stale
        // A file the person did not select has no link, and selecting it would change their torrent.
        if (file.selected != 1) return DirectDebridResolveResult.NotCached
        val fileId = file.id ?: return DirectDebridResolveResult.Stale
        val link = body.downloadLinkFor(fileId) ?: return DirectDebridResolveResult.Stale
        return unrestrict(apiKey, link, file)
    }

    private suspend fun unrestrict(apiKey: String, link: String, file: RealDebridTorrentFileDto): DirectDebridResolveResult {
        val unrestrict = RealDebridApiClient.unrestrictLink(apiKey, link)
        if (!unrestrict.isSuccessful) {
            return DirectDebridResolveResult.Stale
        }
        val body = unrestrict.body ?: return DirectDebridResolveResult.Stale
        val url = body.download?.takeIf { it.isNotBlank() } ?: return DirectDebridResolveResult.Stale
        return DirectDebridResolveResult.Success(
            url = url,
            filename = body.filename?.takeIf { it.isNotBlank() }
                ?: file.displayName().takeIf { it.isNotBlank() },
            videoSize = body.filesize ?: file.bytes,
        )
    }
}

private const val RD_POLL_ATTEMPTS = 5
private const val RD_POLL_DELAY_MS = 1_000L
private val RD_SETTLING_STATUSES = setOf("magnet_conversion", "waiting_files_selection", "queued")

private fun buildMagnetUri(resolve: StreamClientResolve): String? {
    val hash = resolve.infoHash?.takeIf { it.isNotBlank() } ?: return null
    return buildString {
        append("magnet:?xt=urn:btih:")
        append(hash)
        resolve.sources
            .mapNotNull { it.toTrackerUrlOrNull() }
            .distinct()
            .forEach { source ->
                append("&tr=")
                append(encodePathSegment(source))
            }
    }
}

internal fun premiumizeDeviceAuthorizationFromResponse(
    response: DebridApiResponse<PremiumizeDeviceAuthorizationDto>,
    providerId: String,
): DebridDeviceAuthorization? {
    val data = response.body?.takeIf { response.isSuccessful } ?: return null
    val deviceCode = data.deviceCode?.takeIf { it.isNotBlank() } ?: return null
    val userCode = data.userCode?.takeIf { it.isNotBlank() } ?: return null
    val verificationUrl = data.verificationUri?.takeIf { it.isNotBlank() } ?: return null
    return DebridDeviceAuthorization(
        providerId = providerId,
        deviceCode = deviceCode,
        userCode = userCode,
        verificationUrl = verificationUrl,
        friendlyVerificationUrl = data.verificationUriComplete?.takeIf { it.isNotBlank() }
            ?: verificationUrl,
        intervalSeconds = data.interval?.coerceAtLeast(1) ?: 5,
        expiresAt = data.expiresIn?.takeIf { it > 0 }?.let { "${it}s" },
    )
}

internal fun torboxDeviceAuthorizationTokenResult(
    response: DebridApiResponse<TorboxEnvelopeDto<TorboxDeviceTokenDto>>,
): DebridDeviceAuthorizationTokenResult {
    val envelope = response.body
    val accessToken = envelope
        ?.takeIf { response.isSuccessful && it.success != false }
        ?.data
        ?.accessToken
        ?.takeIf { it.isNotBlank() }
    if (accessToken != null) {
        return DebridDeviceAuthorizationTokenResult.Authorized(accessToken)
    }
    val message = listOfNotNull(envelope?.error, envelope?.detail, response.rawBody)
        .joinToString(" ")
        .lowercase()
    return when {
        message.contains("pending") ||
            message.contains("not authorized") ||
            message.contains("not been used") ||
            message.contains("not used yet") ||
            message.contains("scan the code") ->
            DebridDeviceAuthorizationTokenResult.Pending
        message.contains("expired") ->
            DebridDeviceAuthorizationTokenResult.Expired
        response.status == 404 || response.status == 409 || response.status == 425 ->
            DebridDeviceAuthorizationTokenResult.Pending
        response.status == 410 ->
            DebridDeviceAuthorizationTokenResult.Expired
        else ->
            DebridDeviceAuthorizationTokenResult.Failed(envelope?.detail ?: envelope?.error)
    }
}

internal fun premiumizeDeviceAuthorizationTokenResult(
    response: DebridApiResponse<PremiumizeDeviceTokenDto>,
): DebridDeviceAuthorizationTokenResult {
    val body = response.body
    body?.accessToken?.takeIf { response.isSuccessful && it.isNotBlank() }?.let { accessToken ->
        return DebridDeviceAuthorizationTokenResult.Authorized(accessToken)
    }
    return when (body?.error?.lowercase()) {
        "authorization_pending", "slow_down" -> DebridDeviceAuthorizationTokenResult.Pending
        "invalid_grant", "expired_token" -> DebridDeviceAuthorizationTokenResult.Expired
        "access_denied" -> DebridDeviceAuthorizationTokenResult.Failed(body.errorDescription)
        else -> {
            if (response.status == 400 && body?.error.isNullOrBlank()) {
                DebridDeviceAuthorizationTokenResult.Pending
            } else {
                DebridDeviceAuthorizationTokenResult.Failed(body?.errorDescription ?: body?.error ?: response.rawBody)
            }
        }
    }
}

internal suspend fun resolvePremiumizeDirectDownload(
    apiKey: String,
    source: String,
    resolve: StreamClientResolve,
    season: Int?,
    episode: Int?,
    fallbackFilename: String? = null,
    fallbackSize: Long? = null,
    fileSelector: PremiumizeDirectDownloadFileSelector = PremiumizeDirectDownloadFileSelector(),
): DirectDebridResolveResult {
    val normalizedSource = source.trim().takeIf { it.isNotBlank() } ?: return DirectDebridResolveResult.Stale
    return try {
        val response = PremiumizeApiClient.directDownload(apiKey = apiKey, source = normalizedSource)
        if (!response.isSuccessful) {
            return when (response.status) {
                401, 403 -> DirectDebridResolveResult.Error
                else -> DirectDebridResolveResult.Stale
            }
        }
        val body = response.body ?: return DirectDebridResolveResult.Stale
        if (body.status.equals("error", ignoreCase = true)) {
            val message = listOfNotNull(body.message, body.code).joinToString(" ").lowercase()
            return if (message.contains("cache") || message.contains("not found")) {
                DirectDebridResolveResult.NotCached
            } else {
                DirectDebridResolveResult.Stale
            }
        }
        val file = fileSelector.selectFile(
            files = body.content.orEmpty(),
            resolve = resolve,
            season = season,
            episode = episode,
        ) ?: return DirectDebridResolveResult.Stale
        val url = file.link?.takeIf { it.isNotBlank() } ?: return DirectDebridResolveResult.Stale
        DirectDebridResolveResult.Success(
            url = url,
            filename = file.displayName().takeIf { it.isNotBlank() } ?: fallbackFilename,
            videoSize = file.size ?: fallbackSize,
        )
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        DirectDebridResolveResult.Error
    }
}

private fun String.toTrackerUrlOrNull(): String? {
    val value = trim()
    if (value.isBlank() || value.startsWith("dht:", ignoreCase = true)) return null
    return value.removePrefix("tracker:").trim().takeIf { it.isNotBlank() }
}

private fun DebridApiResponse<TorboxEnvelopeDto<TorboxCreateTorrentDataDto>>.toFailureForCreate(): DirectDebridResolveResult =
    when (status) {
        401, 403 -> DirectDebridResolveResult.Error
        409 -> DirectDebridResolveResult.NotCached
        else -> DirectDebridResolveResult.Stale
    }

private fun DebridApiResponse<RealDebridAddTorrentDto>.toFailureForAdd(): DirectDebridResolveResult =
    when (status) {
        401, 403 -> DirectDebridResolveResult.Error
        else -> DirectDebridResolveResult.Stale
    }

/** The link of file [fileId]: links follow the selected files in file order. */
private fun RealDebridTorrentInfoDto.downloadLinkFor(fileId: Int): String? {
    if (!status.equals("downloaded", ignoreCase = true)) return null
    val links = links.orEmpty().filter { it.isNotBlank() }
    val selected = files.orEmpty().filter { it.selected == 1 }.sortedBy { it.id ?: 0 }
    if (selected.size == links.size) {
        val index = selected.indexOfFirst { it.id == fileId }
        return if (index >= 0) links[index] else null
    }
    return links.singleOrNull()
}
