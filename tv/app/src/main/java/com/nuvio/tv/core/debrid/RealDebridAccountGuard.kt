package com.nuvio.tv.core.debrid

import com.nuvio.tv.data.remote.api.RealDebridApi
import com.nuvio.tv.data.remote.dto.RealDebridTorrentInfoDto
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What is already in the person's Real-Debrid account, and the rules that keep it safe.
 *
 * Adding a magnet that is already in the account hands back that same torrent, so every add,
 * select and delete must first know whether the hash belongs to the person. The rules:
 * - a hash in the account (any state) is only ever read: never added, selected or deleted;
 * - without a complete, fresh list of the account nothing is added at all;
 * - a torrent is deleted only when this app created it moments ago and it did not resolve;
 * - add/select/delete for one hash run one at a time, so a cache check can never delete a
 *   torrent that playback just kept.
 */
@Singleton
class RealDebridAccountGuard @Inject constructor(
    private val api: RealDebridApi
) {
    data class Torrent(
        val id: String,
        val status: String,
        val filename: String?,
        val bytes: Long?
    ) {
        val isDownloaded: Boolean get() = status == "downloaded"
    }

    data class Snapshot(
        val byHash: Map<String, Torrent>,
        val ids: Set<String>
    )

    private val mutex = Mutex()
    private var cached: Triple<String, Snapshot, Long>? = null
    private val hashLocks = mutableMapOf<String, Pair<Mutex, Int>>()

    /**
     * The whole account, or null when it could not be read completely. [maxAgeMs] limits how old a
     * remembered list may be: right before an add it is a few seconds, so a torrent the person just
     * added elsewhere is seen.
     */
    suspend fun snapshot(authorization: String, maxAgeMs: Long = SNAPSHOT_TTL_MS): Snapshot? {
        val now = System.currentTimeMillis()
        mutex.withLock {
            cached?.takeIf { it.first == authorization && it.third > now && it.third - SNAPSHOT_TTL_MS + maxAgeMs > now }
                ?.let { return it.second }
        }
        val byHash = mutableMapOf<String, Torrent>()
        val ids = mutableSetOf<String>()
        var complete = false
        for (page in 1..MAX_PAGES) {
            val text = try {
                val response = api.listTorrentsRaw(authorization, limit = PAGE_SIZE, page = page)
                if (!response.isSuccessful) {
                    response.errorBody()?.close()
                    return null
                }
                response.body()?.use { it.string() }.orEmpty()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                return null
            }
            // 204 (no torrents on this page) has no body. Read straight from the JSON: a row the typed
            // model could not decode must still count, or that torrent would be missing from the list.
            val rows = if (text.isBlank()) {
                JsonArray(emptyList())
            } else {
                runCatching { Json.parseToJsonElement(text) as? JsonArray }.getOrNull() ?: return null
            }
            for (element in rows) {
                val row = element as? JsonObject ?: return null
                fun field(key: String) = (row[key] as? JsonPrimitive)?.contentOrNull
                val id = field("id")?.takeIf { it.isNotBlank() } ?: return null
                ids += id
                val hash = field("hash")?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: continue
                byHash[hash] = Torrent(id, field("status")?.lowercase().orEmpty(), field("filename"), field("bytes")?.toLongOrNull())
            }
            if (rows.size < PAGE_SIZE) {
                complete = true
                break
            }
        }
        if (!complete) return null
        val snapshot = Snapshot(byHash, ids)
        mutex.withLock { cached = Triple(authorization, snapshot, now + SNAPSHOT_TTL_MS) }
        return snapshot
    }

    /** Records a torrent this app added and kept, so later checks treat it as the person's. */
    suspend fun remember(authorization: String, hash: String, torrent: Torrent) {
        mutex.withLock {
            val current = cached ?: return
            if (current.first != authorization) return
            val snapshot = current.second
            cached = Triple(
                authorization,
                Snapshot(snapshot.byHash + (hash.trim().lowercase() to torrent), snapshot.ids + torrent.id),
                current.third
            )
        }
    }

    suspend fun <T> withHash(authorization: String, hash: String, block: suspend () -> T): T {
        val key = "$authorization|${hash.trim().lowercase()}"
        val lock = mutex.withLock {
            val entry = hashLocks[key]
            val lock = entry?.first ?: Mutex()
            hashLocks[key] = lock to ((entry?.second ?: 0) + 1)
            lock
        }
        try {
            return lock.withLock { block() }
        } finally {
            mutex.withLock {
                val entry = hashLocks[key]
                if (entry != null) {
                    if (entry.second <= 1) hashLocks.remove(key) else hashLocks[key] = entry.first to (entry.second - 1)
                }
            }
        }
    }

    companion object {
        /** States of a torrent that was just added. Any other state means it was already there. */
        val NEW_TORRENT_STATUSES = setOf("magnet_conversion", "waiting_files_selection")

        private const val PAGE_SIZE = 1000
        // ponytail: 50 pages = 50,000 torrents. A bigger account is treated as unreadable, so
        // nothing new is added for it (torrents already in the account still play).
        private const val MAX_PAGES = 50
        private const val SNAPSHOT_TTL_MS = 60 * 1000L
        /** How old the account list may be when deciding to add (and maybe delete) a torrent. */
        const val PRE_ADD_MAX_AGE_MS = 5 * 1000L

        fun hashFromMagnet(magnet: String): String? =
            Regex("xt=urn:btih:([^&]+)", RegexOption.IGNORE_CASE).find(magnet)
                ?.groupValues?.get(1)?.trim()?.lowercase()?.takeIf { it.isNotBlank() }

        /** The link of [fileId]: links follow the selected files in id order. */
        fun downloadLinkFor(info: RealDebridTorrentInfoDto, fileId: Int): String? {
            if (!info.status.equals("downloaded", ignoreCase = true)) return null
            val links = info.links.orEmpty().filter { it.isNotBlank() }
            val selected = info.files.orEmpty().filter { it.selected == 1 }.sortedBy { it.id ?: 0 }
            if (selected.size == links.size) {
                val index = selected.indexOfFirst { it.id == fileId }
                return if (index >= 0) links[index] else null
            }
            return links.singleOrNull()
        }
    }
}
