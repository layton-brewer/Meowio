package com.nuvio.app.features.debrid

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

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
internal object RealDebridAccount {
    private const val PAGE_SIZE = 1000
    // ponytail: 50 pages = 50,000 torrents. A bigger account is treated as unreadable, so nothing
    // new is added for it (playback of torrents already in the account still works).
    private const val MAX_PAGES = 50
    private const val SNAPSHOT_TTL_MS = 60 * 1000L
    /** How old the account list may be when deciding to add (and maybe delete) a torrent. */
    const val PRE_ADD_MAX_AGE_MS = 5 * 1000L

    internal data class Torrent(
        val id: String,
        val status: String,
        val filename: String?,
        val bytes: Long?,
    ) {
        val isDownloaded: Boolean get() = status == "downloaded"
    }

    internal data class Snapshot(
        val byHash: Map<String, Torrent>,
        val ids: Set<String>,
    )

    private val mutex = Mutex()
    private var cached: Triple<String, Snapshot, Long>? = null
    private val hashLocks = mutableMapOf<String, Pair<Mutex, Int>>()

    /**
     * The whole account, or null when it could not be read completely. [maxAgeMs] limits how old a
     * remembered list may be: right before an add it is a few seconds, so a torrent the person just
     * added elsewhere is seen.
     */
    suspend fun snapshot(apiKey: String, maxAgeMs: Long = SNAPSHOT_TTL_MS): Snapshot? {
        val now = Clock.System.now().toEpochMilliseconds()
        mutex.withLock {
            cached?.takeIf { it.first == apiKey && it.third > now && it.third - SNAPSHOT_TTL_MS + maxAgeMs > now }
                ?.let { return it.second }
        }
        val byHash = mutableMapOf<String, Torrent>()
        val ids = mutableSetOf<String>()
        var complete = false
        for (page in 1..MAX_PAGES) {
            val response = try {
                RealDebridApiClient.listTorrents(apiKey, limit = PAGE_SIZE, page = page)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                return null
            }
            if (!response.isSuccessful) return null
            // Read straight from the JSON: a row the typed model could not decode must still count,
            // or the person's torrent would be missing from the list.
            val rows = if (response.rawBody.isBlank()) {
                JsonArray(emptyList()) // 204: no torrents on this page
            } else {
                runCatching { DebridApiJson.json.parseToJsonElement(response.rawBody) as? JsonArray }.getOrNull() ?: return null
            }
            for (element in rows) {
                val row = element as? JsonObject ?: return null
                fun text(key: String) = (row[key] as? JsonPrimitive)?.contentOrNull
                val id = text("id")?.takeIf { it.isNotBlank() } ?: return null
                ids += id
                val hash = text("hash")?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: continue
                byHash[hash] = Torrent(id, text("status")?.lowercase().orEmpty(), text("filename"), text("bytes")?.toLongOrNull())
            }
            if (rows.size < PAGE_SIZE) {
                complete = true
                break
            }
        }
        if (!complete) return null
        val snapshot = Snapshot(byHash, ids)
        mutex.withLock { cached = Triple(apiKey, snapshot, now + SNAPSHOT_TTL_MS) }
        return snapshot
    }

    /** Records a torrent this app added and kept, so later checks treat it as the person's. */
    suspend fun remember(apiKey: String, hash: String, torrent: Torrent) {
        mutex.withLock {
            val current = cached ?: return
            if (current.first != apiKey) return
            val snapshot = current.second
            cached = Triple(
                apiKey,
                Snapshot(snapshot.byHash + (hash.trim().lowercase() to torrent), snapshot.ids + torrent.id),
                current.third,
            )
        }
    }

    suspend fun <T> withHash(apiKey: String, hash: String, block: suspend () -> T): T {
        val key = "$apiKey|${hash.trim().lowercase()}"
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

    /** States of a torrent that was just added. Any other state means it was already there. */
    val NEW_TORRENT_STATUSES = setOf("magnet_conversion", "waiting_files_selection")

    fun hashFromMagnet(magnet: String): String? =
        Regex("xt=urn:btih:([^&]+)", RegexOption.IGNORE_CASE).find(magnet)
            ?.groupValues?.get(1)?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
}
