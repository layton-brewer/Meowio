package com.nuvio.tv.core.cloud

import com.nuvio.tv.core.debrid.DebridProviders
import com.nuvio.tv.data.remote.api.RealDebridApi
import com.nuvio.tv.data.remote.dto.RealDebridTorrentInfoDto
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Real-Debrid's torrents list. A finished torrent's `links` are its selected files in order; the
 * list call has no file names, so torrents with several files are looked up one by one.
 */
@Singleton
class RealDebridCloudLibraryProviderApi @Inject constructor(
    private val api: RealDebridApi
) : CloudLibraryProviderApi {
    override val provider = DebridProviders.RealDebrid

    override suspend fun listItems(apiKey: String): Result<List<CloudLibraryItem>> =
        runCatching {
            val auth = "Bearer $apiKey"
            val response = api.listTorrents(auth)
            if (!response.isSuccessful) {
                throw IllegalStateException(
                    response.errorBody()?.string().orEmpty().ifBlank { "Real-Debrid request failed (HTTP ${response.code()})." }
                )
            }
            val torrents = response.body().orEmpty()
            val slots = Semaphore(4)
            // At most MAX_INFO_LOOKUPS info calls per refresh (Real-Debrid allows 250 a minute); later
            // torrents without links get one file that is looked up when it is played.
            var lookups = 0
            coroutineScope {
                torrents.map { torrent ->
                    // The list call often leaves `links` empty, so finished torrents without links are looked up too.
                    val links = torrent.links.orEmpty()
                    val needsInfo = torrent.isDownloaded && (links.isEmpty() || links.size > 1) && lookups++ < MAX_INFO_LOOKUPS
                    async {
                        val info = if (needsInfo) {
                            slots.withPermit { runCatching { api.getTorrentInfo(auth, torrent.id.orEmpty()).body() }.getOrNull() }
                        } else {
                            null
                        }
                        realDebridCloudItem(torrent, info, provider.id, provider.displayName)
                    }
                }.awaitAll().filterNotNull()
            }
        }

    override suspend fun resolvePlayback(
        apiKey: String,
        item: CloudLibraryItem,
        file: CloudLibraryFile
    ): CloudLibraryPlaybackResult {
        if (!file.playable) return CloudLibraryPlaybackResult.NotPlayable
        val link = (file.id?.takeIf { it.isNotBlank() } ?: return CloudLibraryPlaybackResult.Failed())
            .let { id -> if (id.startsWith(RD_LOOKUP_PREFIX)) lookUpLargestVideoLink(apiKey, id.removePrefix(RD_LOOKUP_PREFIX)) ?: return CloudLibraryPlaybackResult.Failed() else id }
        return try {
            val response = api.unrestrictLink("Bearer $apiKey", link)
            val body = response.body()
            val url = body?.download?.takeIf { response.isSuccessful && it.isNotBlank() }
                ?: return CloudLibraryPlaybackResult.Failed(response.errorBody()?.string())
            CloudLibraryPlaybackResult.Success(
                url = url,
                filename = body.filename?.takeIf { it.isNotBlank() } ?: file.name,
                videoSizeBytes = body.filesize ?: file.sizeBytes
            )
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            CloudLibraryPlaybackResult.Failed(error.message)
        }
    }

    /** The link of the torrent's largest video file (links follow the selected files in order). */
    private suspend fun lookUpLargestVideoLink(apiKey: String, torrentId: String): String? {
        val info = runCatching { api.getTorrentInfo("Bearer $apiKey", torrentId).body() }.getOrNull() ?: return null
        val links = info.links.orEmpty().filter { it.isNotBlank() }
        val selected = info.files.orEmpty().filter { it.selected == 1 }.sortedBy { it.id ?: 0 }
        if (selected.size != links.size) return links.firstOrNull()
        return selected.zip(links)
            .filterNot { (file, _) -> looksLikeNonVideoFile(file.displayName()) }
            .maxByOrNull { (file, _) -> file.bytes ?: 0L }
            ?.second
            ?: links.firstOrNull()
    }
}

private const val MAX_INFO_LOOKUPS = 150
internal const val RD_LOOKUP_PREFIX = "rd-torrent:"

private val RealDebridTorrentInfoDto.isDownloaded: Boolean
    get() = status.equals("downloaded", ignoreCase = true)

internal fun realDebridCloudItem(
    torrent: RealDebridTorrentInfoDto,
    info: RealDebridTorrentInfoDto?,
    providerId: String,
    providerName: String
): CloudLibraryItem? {
    val id = torrent.id?.takeIf { it.isNotBlank() } ?: return null
    val name = torrent.filename?.takeIf { it.isNotBlank() } ?: id
    val links = torrent.links.orEmpty().filter { it.isNotBlank() }
        .ifEmpty { info?.links.orEmpty().filter { it.isNotBlank() } }
    val selected = info?.files.orEmpty().filter { it.selected == 1 }.sortedBy { it.id ?: 0 }
    val files = if (!torrent.isDownloaded) {
        emptyList()
    } else if (links.isEmpty()) {
        // Not looked up this refresh: one entry that finds the torrent's largest video when played.
        listOf(CloudLibraryFile(id = RD_LOOKUP_PREFIX + id, name = name, sizeBytes = torrent.bytes, playable = true))
    } else {
        links.mapIndexed { index, link ->
            val selectedFile = selected.getOrNull(index)?.takeIf { selected.size == links.size }
            val fileName = when {
                selectedFile != null -> selectedFile.displayName()
                links.size == 1 -> name
                else -> "$name (${index + 1})"
            }
            CloudLibraryFile(
                id = link,
                name = fileName,
                sizeBytes = selectedFile?.bytes ?: torrent.bytes.takeIf { links.size == 1 },
                // Every link is a file picked when the torrent was added: playable unless clearly not a video.
                // A one-file torrent is often named after its folder ("Show.S01.1080p.x264").
                playable = isPlayablePremiumizeCloudFile(fileName, null) || !looksLikeNonVideoFile(fileName)
            )
        }.sortedWith(compareBy<CloudLibraryFile> { !it.playable }.thenBy { it.name.lowercase() })
    }
    return CloudLibraryItem(
        providerId = providerId,
        providerName = providerName,
        id = id,
        type = CloudLibraryItemType.Torrent,
        name = name,
        status = if (torrent.isDownloaded) "Ready" else torrent.status,
        sizeBytes = torrent.bytes,
        progressFraction = torrent.progress?.let { (it / 100.0).toFloat() },
        files = files
    )
}

private val nonVideoCloudExtensions = setOf(
    "srt", "sub", "idx", "ass", "ssa", "vtt", "sup", "nfo", "txt", "md", "url", "sfv", "md5", "sha1",
    "jpg", "jpeg", "png", "gif", "webp", "bmp", "pdf", "exe", "zip", "rar", "7z", "tar", "gz",
    "mp3", "flac", "aac", "m4a", "ogg", "wav", "opus",
)

/** True only for names whose extension is a known non-video type. */
internal fun looksLikeNonVideoFile(name: String): Boolean =
    name.substringAfterLast('.', missingDelimiterValue = "").lowercase() in nonVideoCloudExtensions
