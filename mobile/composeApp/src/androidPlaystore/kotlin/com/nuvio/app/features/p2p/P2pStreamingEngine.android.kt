package com.nuvio.app.features.p2p

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The Google Play build has no peer-to-peer streaming: the torrent engine is not bundled, and this
 * stand-in keeps the shared code compiling. The full build uses the real engine in androidFull.
 */
actual object P2pStreamingEngine {
    private val _state = MutableStateFlow<P2pStreamingState>(P2pStreamingState.Idle)
    actual val state: StateFlow<P2pStreamingState> = _state.asStateFlow()
    private val _cacheState = MutableStateFlow(P2pCacheUiState())
    actual val cacheState: StateFlow<P2pCacheUiState> = _cacheState.asStateFlow()

    @Suppress("UNUSED_PARAMETER")
    fun initialize(context: Context) = Unit

    actual suspend fun startStream(request: P2pStreamRequest): String {
        val message = "P2P streaming is not available in this build"
        _state.value = P2pStreamingState.Error(message)
        throw P2pStreamingException(message)
    }

    actual suspend fun clearCache(): P2pCacheClearResult =
        P2pCacheClearResult(reclaimedBytes = 0L, remainingBytes = 0L, protectedBytes = 0L)

    actual fun stopStream() {
        _state.value = P2pStreamingState.Idle
    }

    actual fun shutdown() {
        _state.value = P2pStreamingState.Idle
    }
}
