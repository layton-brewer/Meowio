package com.nuvio.tv.core.deeplink

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.repository.TrackingAddonConsentController
import com.nuvio.tv.data.repository.isTrackingAddon
import com.nuvio.tv.domain.repository.AddonRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

class DeepLinkHandler @Inject constructor(
    private val addonRepository: AddonRepository,
    private val trackingAddonConsentController: TrackingAddonConsentController,
    @ApplicationContext private val context: Context
) {
    suspend fun installAddon(manifestUrl: String): DeepLinkInstallResult {
        return when (val result = addonRepository.fetchAddon(manifestUrl)) {
            is NetworkResult.Success -> {
                // Any web page or app can fire a stremio:// link, so every install from a link is
                // confirmed on the TV first; tracking add-ons get their fuller consent dialog.
                trackingAddonConsentController.request(
                    manifestUrl,
                    result.data,
                    isTracking = result.data.isTrackingAddon
                )
                DeepLinkInstallResult.ConsentRequired
            }
            is NetworkResult.Error -> DeepLinkInstallResult.Error(result.message)
            NetworkResult.Loading -> DeepLinkInstallResult.Error(context.getString(R.string.addon_error_invalid_url))
        }
    }
}

sealed interface DeepLinkInstallResult {
    val message: String

    data class Success(
        override val message: String
    ) : DeepLinkInstallResult

    data class Error(
        override val message: String
    ) : DeepLinkInstallResult

    data object ConsentRequired : DeepLinkInstallResult {
        override val message: String = ""
    }
}
