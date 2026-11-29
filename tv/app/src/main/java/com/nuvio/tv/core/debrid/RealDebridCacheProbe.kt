package com.nuvio.tv.core.debrid

import com.nuvio.tv.data.remote.api.RealDebridApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Real-Debrid turned off its cache lookup in late 2024, so this answers honestly with what can
 * still be known:
 * 1. torrents already finished in the person's account play at once (one list call);
 * 2. for a few more hashes that are not in the account, add the magnet, select its files and
 *    look: a cached torrent is "downloaded" straight away. Only that probe torrent, which this
 *    app just created, is deleted again. Torrents already in the account are never touched.
 * Hashes beyond the probe budget stay unchecked (shown as unknown, not "not cached").
 */
@Singleton
class RealDebridCacheProbe @Inject constructor(
    private val api: RealDebridApi,
    private val account: RealDebridAccountGuard
) {
    private val mutex = Mutex()
    private val results = mutableMapOf<String, Pair<LocalDebridCachedItem?, Long>>()
    private val probeSlots = Semaphore(3)

    suspend fun check(apiKey: String, hashes: List<String>): LocalDebridCacheCheck? {
        val wanted = hashes.map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct()
        if (wanted.isEmpty()) return LocalDebridCacheCheck(emptyMap(), emptySet())
        val now = System.currentTimeMillis()
        val auth = "Bearer ${apiKey.trim()}"
        // Without the full account list nothing is probed: a probe could hit the person's torrent.
        val snapshot = account.snapshot(auth) ?: return null

        val cached = mutableMapOf<String, LocalDebridCachedItem>()
        val checked = mutableSetOf<String>()
        val toProbe = mutableListOf<String>()
        mutex.withLock {
            for (hash in wanted) {
                val owned = snapshot.byHash[hash]
                val remembered = results["$apiKey|$hash"]?.takeIf { it.second > now }
                when {
                    owned != null -> {
                        // In the account: finished plays at once, anything else is left unchecked.
                        if (owned.isDownloaded) {
                            cached[hash] = LocalDebridCachedItem(name = owned.filename, size = owned.bytes)
                            checked += hash
                        }
                    }
                    remembered != null -> { remembered.first?.let { cached[hash] = it }; checked += hash }
                    toProbe.size < PROBES_PER_CHECK -> toProbe += hash
                }
            }
        }

        val probed = coroutineScope {
            toProbe.map { hash -> async { hash to probeSlots.withPermit { probe(auth, hash) } } }.awaitAll()
        }
        mutex.withLock {
            probed.forEach { (hash, outcome) ->
                if (outcome == null) return@forEach // network trouble or the person's torrent: leave it unchecked
                checked += hash
                val item = outcome.getOrNull()
                if (item != null) cached[hash] = item
                results["$apiKey|$hash"] = item to (now + RESULT_TTL_MS)
            }
        }
        return LocalDebridCacheCheck(cached, checked)
    }

    /** null = could not tell; success(null) = not cached; success(item) = cached. */
    private suspend fun probe(auth: String, hash: String): Result<LocalDebridCachedItem?>? =
        account.withHash(auth, hash) {
            var torrentId: String? = null
            try {
                // Re-read under the hash lock: playback may have just kept this torrent.
                val snapshot = account.snapshot(auth, maxAgeMs = RealDebridAccountGuard.PRE_ADD_MAX_AGE_MS)
                    ?: return@withHash null
                if (hash in snapshot.byHash) return@withHash null
                val add = api.addMagnet(auth, "magnet:?xt=urn:btih:$hash")
                val addedId = add.body()?.id?.takeIf { add.isSuccessful && it.isNotBlank() } ?: return@withHash null
                // Adding a torrent that is already in the account hands back that same torrent:
                // leave it alone (never select or delete the person's own torrent).
                if (addedId in snapshot.ids) return@withHash null
                val existing = api.getTorrentInfo(auth, addedId)
                if (!existing.isSuccessful) return@withHash null
                if (existing.body()?.status?.lowercase() !in RealDebridAccountGuard.NEW_TORRENT_STATUSES) {
                    return@withHash null
                }
                torrentId = addedId
                val select = api.selectFiles(auth, addedId, "all")
                select.body()?.close()
                select.errorBody()?.close()
                if (!select.isSuccessful && select.code() != 202) return@withHash null
                val info = api.getTorrentInfo(auth, addedId)
                if (!info.isSuccessful) return@withHash null
                val body = info.body()
                if (body?.status.equals("downloaded", ignoreCase = true)) {
                    Result.success(LocalDebridCachedItem(name = body?.filename, size = body?.bytes))
                } else {
                    Result.success(null)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                null
            } finally {
                // Only the probe torrent this call created; also when the check was cancelled.
                torrentId?.let { id ->
                    withContext(NonCancellable) { runCatching { api.deleteTorrent(auth, id).body()?.close() } }
                }
            }
        }

    private companion object {
        // ponytail: fixed budget per check, keeps us far under RD's 250 requests/minute. Raise if
        // auto-play often runs out of cached candidates.
        const val PROBES_PER_CHECK = 8
        const val RESULT_TTL_MS = 30 * 60 * 1000L
    }
}
