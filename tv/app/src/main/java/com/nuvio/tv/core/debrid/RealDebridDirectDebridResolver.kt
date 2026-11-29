package com.nuvio.tv.core.debrid

import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.data.remote.api.RealDebridApi
import com.nuvio.tv.data.remote.dto.RealDebridTorrentFileDto
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamClientResolve
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RealDebridDirectDebridResolver @Inject constructor(
    private val dataStore: DebridSettingsDataStore,
    private val api: RealDebridApi,
    private val fileSelector: RealDebridFileSelector,
    private val account: RealDebridAccountGuard
) {
    suspend fun resolve(
        stream: Stream,
        season: Int?,
        episode: Int?
    ): DirectDebridResolveResult {
        val resolve = stream.clientResolve ?: return DirectDebridResolveResult.Error
        val apiKey = dataStore.settings.first().realDebridApiKey.trim()
        if (apiKey.isBlank()) return DirectDebridResolveResult.MissingApiKey
        val magnet = resolve.magnetUri?.takeIf { it.isNotBlank() }
            ?: buildMagnetUri(resolve)
            ?: return DirectDebridResolveResult.Stale
        val hash = resolve.infoHash?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: RealDebridAccountGuard.hashFromMagnet(magnet)
            ?: return DirectDebridResolveResult.Stale
        val authorization = "Bearer $apiKey"

        return try {
            account.withHash(authorization, hash) {
                resolveLocked(authorization, magnet, hash, resolve, season, episode)
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            DirectDebridResolveResult.Error
        }
    }

    private suspend fun resolveLocked(
        authorization: String,
        magnet: String,
        hash: String,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?
    ): DirectDebridResolveResult {
        // Nothing is added without the full account list: the add could hit the person's torrent.
        val snapshot = account.snapshot(authorization, maxAgeMs = RealDebridAccountGuard.PRE_ADD_MAX_AGE_MS)
            ?: return DirectDebridResolveResult.Error
        snapshot.byHash[hash]?.let { owned ->
            return resolveExisting(authorization, owned.id, resolve, season, episode)
        }

        val add = api.addMagnet(authorization, magnet)
        val torrentId = add.body()?.id?.takeIf { add.isSuccessful && it.isNotBlank() }
            ?: return add.toFailureForAdd()
        // Adding a torrent that is already in the account hands back that same torrent.
        if (torrentId in snapshot.ids) return resolveExisting(authorization, torrentId, resolve, season, episode)

        // Set when this torrent must stay in the account: it resolved, or it may not be ours.
        var keep = false
        try {
            val infoBefore = api.getTorrentInfo(authorization, torrentId)
            if (!infoBefore.isSuccessful) {
                keep = true
                return DirectDebridResolveResult.Stale
            }
            if (infoBefore.body()?.status?.lowercase() !in RealDebridAccountGuard.NEW_TORRENT_STATUSES) {
                // Further along than a fresh add, so it was already there. Read it only.
                keep = true
                return resolveExisting(authorization, torrentId, resolve, season, episode)
            }
            val file = fileSelector.selectFile(
                files = infoBefore.body()?.files.orEmpty(),
                resolve = resolve,
                season = season,
                episode = episode
            ) ?: return DirectDebridResolveResult.Stale
            val fileId = file.id ?: return DirectDebridResolveResult.Stale
            val select = api.selectFiles(
                authorization = authorization,
                id = torrentId,
                files = fileId.toString()
            )
            select.body()?.close()
            select.errorBody()?.close()
            if (!select.isSuccessful && select.code() != 202) {
                return DirectDebridResolveResult.Stale
            }

            val infoAfter = api.getTorrentInfo(authorization, torrentId)
            if (!infoAfter.isSuccessful) return DirectDebridResolveResult.Stale
            val body = infoAfter.body() ?: return DirectDebridResolveResult.Stale
            // Real-Debrid has no cache lookup any more: a cached torrent is "downloaded" the
            // moment its file is selected, anything else would have to download first.
            if (!body.status.equals("downloaded", ignoreCase = true)) {
                return DirectDebridResolveResult.NotCached
            }
            val link = RealDebridAccountGuard.downloadLinkFor(body, fileId)
                ?: return DirectDebridResolveResult.Stale
            val result = unrestrict(authorization, link, file)
            if (result is DirectDebridResolveResult.Success) {
                keep = true
                account.remember(
                    authorization,
                    hash,
                    RealDebridAccountGuard.Torrent(torrentId, "downloaded", body.filename, body.bytes)
                )
            }
            return result
        } finally {
            if (!keep) {
                // Only a torrent this call just created; also when the lookup was cancelled.
                withContext(NonCancellable) {
                    runCatching { api.deleteTorrent(authorization, torrentId).body()?.close() }
                }
            }
        }
    }

    /** A torrent already in the account: read only, never selected, re-selected or deleted. */
    private suspend fun resolveExisting(
        authorization: String,
        torrentId: String,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?
    ): DirectDebridResolveResult {
        val info = api.getTorrentInfo(authorization, torrentId)
        if (!info.isSuccessful) return DirectDebridResolveResult.Stale
        val body = info.body() ?: return DirectDebridResolveResult.Stale
        if (!body.status.equals("downloaded", ignoreCase = true)) return DirectDebridResolveResult.NotCached
        val file = fileSelector.selectFile(
            files = body.files.orEmpty(),
            resolve = resolve,
            season = season,
            episode = episode
        ) ?: return DirectDebridResolveResult.Stale
        // A file the person did not select has no link, and selecting it would change their torrent.
        if (file.selected != 1) return DirectDebridResolveResult.NotCached
        val fileId = file.id ?: return DirectDebridResolveResult.Stale
        val link = RealDebridAccountGuard.downloadLinkFor(body, fileId) ?: return DirectDebridResolveResult.Stale
        return unrestrict(authorization, link, file)
    }

    private suspend fun unrestrict(
        authorization: String,
        link: String,
        file: RealDebridTorrentFileDto
    ): DirectDebridResolveResult {
        val unrestrict = api.unrestrictLink(authorization, link)
        if (!unrestrict.isSuccessful) return DirectDebridResolveResult.Stale
        val body = unrestrict.body() ?: return DirectDebridResolveResult.Stale
        val url = body.download?.takeIf { it.isNotBlank() } ?: return DirectDebridResolveResult.Stale
        return DirectDebridResolveResult.Success(
            url = url,
            filename = body.filename?.takeIf { it.isNotBlank() }
                ?: file.displayName().takeIf { it.isNotBlank() },
            videoSize = body.filesize ?: file.bytes
        )
    }

    private fun retrofit2.Response<com.nuvio.tv.data.remote.dto.RealDebridAddTorrentDto>.toFailureForAdd(): DirectDebridResolveResult {
        return when (code()) {
            401, 403 -> DirectDebridResolveResult.Error
            else -> DirectDebridResolveResult.Stale
        }
    }

    private fun buildMagnetUri(resolve: StreamClientResolve): String? {
        val hash = resolve.infoHash?.takeIf { it.isNotBlank() } ?: return null
        return buildString {
            append("magnet:?xt=urn:btih:")
            append(hash)
            resolve.sources
                ?.filter { it.isNotBlank() }
                ?.forEach { source ->
                    append("&tr=")
                    append(java.net.URLEncoder.encode(source, "UTF-8"))
                }
        }
    }
}
