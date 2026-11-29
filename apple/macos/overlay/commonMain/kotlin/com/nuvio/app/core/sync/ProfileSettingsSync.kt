package com.nuvio.app.core.sync

import co.touchlab.kermit.Logger
import com.nuvio.app.isDesktop
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.features.collection.CollectionMobileSettingsRepository
import com.nuvio.app.features.collection.CollectionMobileSettingsStorage
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.debrid.DebridSettingsStorage
import com.nuvio.app.features.details.MetaScreenSettingsStorage
import com.nuvio.app.features.details.MetaScreenSettingsRepository
import com.nuvio.app.features.mdblist.MdbListMetadataService
import com.nuvio.app.features.mdblist.MdbListSettingsStorage
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationsRepository
import com.nuvio.app.features.player.PlayerSettingsStorage
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.core.ui.CardDepthStyleRepository
import com.nuvio.app.core.ui.CardDepthStyleStorage
import com.nuvio.app.core.ui.PosterCardStyleRepository
import com.nuvio.app.core.poster.CustomPosterUrlRepository
import com.nuvio.app.core.poster.CustomPosterUrlStorage
import com.nuvio.app.core.ui.PosterCardStyleStorage
import com.nuvio.app.features.settings.ThemeSettingsStorage
import com.nuvio.app.features.settings.ThemeSettingsRepository
import com.nuvio.app.features.streams.StreamBadgeSettingsRepository
import com.nuvio.app.features.streams.StreamBadgeSettingsStorage
import com.nuvio.app.features.tmdb.TmdbSettingsStorage
import com.nuvio.app.features.tmdb.TmdbSettingsRepository
import com.nuvio.app.features.trakt.TraktCommentsStorage
import com.nuvio.app.features.trakt.TraktCommentsSettings
import com.nuvio.app.features.trakt.TraktSettingsStorage
import com.nuvio.app.features.tracking.TrackingSettingsRepository
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesStorage
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesRepository
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

private const val PUSH_DEBOUNCE_MS = 1500L
private const val BACKUP_APP = "meowio-mobile"
/** Set in backups that left personal add-on links out; restoring one keeps this device's own. */
private const val BACKUP_PRIVATE_LINKS_LEFT_OUT = "privateAddonLinksLeftOut"
const val BACKUP_FILE_NAME = "meowio-mobile-backup.json"

object ProfileSettingsSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val log = Logger.withTag("ProfileSettingsSync")
    private val syncMutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var isApplyingRemoteBlob: Boolean = false

    @Volatile
    private var isServerSyncInFlight: Boolean = false

    @Volatile
    private var skipNextPushSignature: String? = null

    private var observeJob: Job? = null

    private val profileSettingsPlatform: String
        get() = if (isDesktop) DESKTOP_SYNC_PLATFORM else MOBILE_SYNC_PLATFORM

    fun startObserving() {
        if (observeJob?.isActive == true) return
        ensureRepositoriesLoaded()
        ProviderCredentialSync.startObserving()
        MediaServerSync.startObserving()
        observeLocalChangesAndPush()
    }

    fun clearAccountState() {
        observeJob?.cancel()
        observeJob = null
        skipNextPushSignature = null
        // Signed out: what this device remembered about the account's shared settings must not
        // come back as fresh edits after the next sign-in.
        CrossDeviceSettingsSync.clearAll()
        ProviderCredentialSync.clearAccountState()
        MediaServerSync.clearAccountState()
    }

    fun onProfileChanged() {
        if (observeJob?.isActive != true) return
        skipNextPushSignature = currentObservedStateSignature()
        ProviderCredentialSync.onProfileChanged()
    }

    suspend fun pull(profileId: Int): Boolean {
        ensureRepositoriesLoaded()
        return syncMutex.withLock {
            if (ProfileRepository.activeProfileId != profileId) {
                log.d { "pull(profileId=$profileId) — skipped because profile is no longer active" }
                return@withLock false
            }
            isServerSyncInFlight = true
            try {
                var ownSection: JsonElement? = null
                val appliedOwn = pullOwnBlobLocked(profileId) { ownSection = it }
                if (ProfileRepository.activeProfileId != profileId) return@withLock appliedOwn
                val appliedShared = pullCrossDeviceLocked(profileId, ownSection)
                appliedOwn || appliedShared
            } catch (error: Exception) {
                log.e(error) { "pull(profileId=$profileId) — FAILED" }
                false
            } finally {
                isServerSyncInFlight = false
            }
        }
    }

    /** Takes this platform's own settings copy from the account. True when it changed anything. */
    private suspend fun pullOwnBlobLocked(profileId: Int, onSection: (JsonElement?) -> Unit): Boolean {
        val localBlob = exportSettingsBlob()
        if (ProfileRepository.activeProfileId != profileId) return false
        val localSignature = buildSignature(localBlob)

        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_platform", profileSettingsPlatform)
        }
        val result = SupabaseProvider.client.postgrest.rpc("sync_pull_profile_settings_blob", params)
        if (ProfileRepository.activeProfileId != profileId) return false
        val response = result.decodeList<SettingsBlobResponse>().firstOrNull()
        val remoteJson = response?.settingsJson

        if (remoteJson == null) {
            log.i { "pull(profileId=$profileId) — no remote settings blob found" }
            return false
        }
        onSection(remoteJson[CrossDeviceSettings.SECTION_KEY])

        isApplyingRemoteBlob = true
        try {
            val remoteBlob = runCatching {
                json.decodeFromJsonElement(MobileProfileSettingsBlob.serializer(), remoteJson)
            }.getOrElse { error ->
                log.e(error) { "pull(profileId=$profileId) — failed to decode remote settings blob" }
                return false
            }
            val remoteSignature = buildSignature(remoteBlob)
            if (remoteSignature == localSignature) {
                log.d { "pull(profileId=$profileId) — remote matches local" }
                return false
            }

            if (ProfileRepository.activeProfileId != profileId) return false
            // Per shared setting, keep whichever side changed it last: an edit made here, or a value
            // taken from another device, is never reverted by an older copy pushed by a sibling device.
            val resolved = CrossDeviceSettingsSync.resolveOwnCopy(
                profileId = profileId,
                localFeatures = localBlob.features.crossDeviceFeatures(),
                copyFeatures = remoteBlob.features.crossDeviceFeatures(),
                ownSection = remoteJson[CrossDeviceSettings.SECTION_KEY],
            )
            val patchedBlob = remoteBlob.copy(features = remoteBlob.features.withCrossDevice(resolved.changes))
            if (buildSignature(patchedBlob) == localSignature) {
                CrossDeviceSettingsSync.saveState(profileId, resolved.merged)
                return false
            }
            applyRemoteBlob(patchedBlob)
            CrossDeviceSettingsSync.settle(profileId, exportSettingsBlob().features.crossDeviceFeatures(), resolved.merged)
            if (resolved.changes.isNotEmpty()) {
                // The copy on the account is behind this device for those settings: bring it up to date.
                runCatching { pushToRemoteLocked(profileId, exportSettingsBlob()) }
                    .onFailure { error ->
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        log.w(error) { "pull(profileId=$profileId) — could not send newer shared settings back" }
                    }
            }
            skipNextPushSignature = currentObservedStateSignature()
        } finally {
            isApplyingRemoteBlob = false
        }

        log.i { "pull(profileId=$profileId) — applied remote settings blob" }
        return true
    }

    /**
     * Takes the settings shared with the account's other kinds of device (Android TV, the phone,
     * the desktop app) that were changed there more recently than here. True when it changed anything.
     * The merged values go back up with the next push, so this device's own copy carries them too.
     */
    private suspend fun pullCrossDeviceLocked(profileId: Int, ownSection: JsonElement?): Boolean {
        val localBlob = exportSettingsBlob()
        val incoming = CrossDeviceSettingsSync.pullIncoming(
            profileId = profileId,
            ownPlatform = profileSettingsPlatform,
            ownSection = ownSection,
            features = localBlob.features.crossDeviceFeatures(),
        )
        // The merged state is saved only once its values are really written here; otherwise this
        // device's old values would later look like fresh edits and overwrite the other devices.
        if (ProfileRepository.activeProfileId != profileId) return false
        currentCoroutineContext().ensureActive()
        if (incoming.changes.isEmpty()) {
            CrossDeviceSettingsSync.saveState(profileId, incoming.merged)
            return false
        }
        isApplyingRemoteBlob = true
        try {
            applyRemoteBlob(localBlob.copy(features = localBlob.features.withCrossDevice(incoming.changes)))
            CrossDeviceSettingsSync.settle(profileId, exportSettingsBlob().features.crossDeviceFeatures(), incoming.merged)
        } finally {
            isApplyingRemoteBlob = false
        }
        return true
    }

    suspend fun pushCurrentProfileToRemote(): Boolean {
        ensureRepositoriesLoaded()
        return syncMutex.withLock {
            runCatching {
                val profileId = ProfileRepository.activeProfileId
                val blob = exportSettingsBlob()
                if (ProfileRepository.activeProfileId != profileId) return@runCatching false
                pushToRemoteLocked(profileId, blob)
                true
            }.onFailure { error ->
                log.e(error) { "pushCurrentProfileToRemote() — FAILED" }
            }.getOrDefault(false)
        }
    }

    @OptIn(FlowPreview::class)
    private fun observeLocalChangesAndPush() {
        val signatureFlows = listOf(
            ThemeSettingsRepository.selectedThemePreference.map { "theme" },
            ThemeSettingsRepository.customThemePreference.map { "custom_theme_colors" },
            ThemeSettingsRepository.amoledEnabled.map { "amoled" },
            ThemeSettingsRepository.liquidGlassNativeTabBarEnabled.map { "liquid_glass_tab_bar" },
            ThemeSettingsRepository.desktopNavigationLayout.map { "desktop_navigation_layout" },
            ThemeSettingsRepository.navBarGlowEnabled.map { "nav_bar_glow_enabled" },
            ThemeSettingsRepository.navBarStyle.map { "nav_bar_style" },
            PosterCardStyleRepository.uiState.map { "poster_card_style" },
            CustomPosterUrlRepository.pattern.map { "custom_poster_url" },
            CustomPosterUrlRepository.enabledScreens.map { "custom_poster_screens" },
            CardDepthStyleRepository.uiState.map { "card_depth_style" },
            PlayerSettingsRepository.uiState.map { "player" },
            StreamBadgeSettingsRepository.uiState.map { "stream_badges" },
            DebridSettingsRepository.uiState.map { "debrid" },
            TmdbSettingsRepository.uiState.map { "tmdb" },
            MdbListSettingsRepository.uiState.map { "mdblist" },
            MetaScreenSettingsRepository.uiState.map { "meta" },
            CollectionMobileSettingsRepository.uiState.map { "collection_mobile_settings" },
            ContinueWatchingPreferencesRepository.uiState.map { "continue_watching" },
            TrackingSettingsRepository.uiState.map { "trakt_settings" },
            TraktCommentsSettings.enabled.map { "trakt_comments" },
            EpisodeReleaseNotificationsRepository.uiState.map { "episode_release_alerts" },
        )

        observeJob = scope.launch {
            combine(signatureFlows) { currentObservedStateSignature() }
                .distinctUntilChanged()
                .drop(1)
                .debounce(PUSH_DEBOUNCE_MS)
                .collect { signature ->
                    val authState = AuthRepository.state.value
                    if (authState !is AuthState.Authenticated || authState.isAnonymous) return@collect
                    if (isApplyingRemoteBlob || isServerSyncInFlight) return@collect
                    if (signature != currentObservedStateSignature()) return@collect
                    if (signature == skipNextPushSignature) {
                        skipNextPushSignature = null
                        return@collect
                    }
                    pushCurrentProfileToRemote()
                }
        }
    }

    private suspend fun pushToRemoteLocked(profileId: Int, blob: MobileProfileSettingsBlob) {
        var toPush = blob
        // Another phone or computer on this copy may have pushed newer shared settings since this
        // device last pulled: take them first, so this push does not wipe them out.
        val ownSection = CrossDeviceSettingsSync.readSection(profileId, profileSettingsPlatform)
        if (ownSection != null && ProfileRepository.activeProfileId == profileId) {
            val incoming = CrossDeviceSettingsSync.pullIncoming(
                profileId = profileId,
                ownPlatform = profileSettingsPlatform,
                ownSection = ownSection,
                features = blob.features.crossDeviceFeatures(),
                includeOtherPlatforms = false,
            )
            if (incoming.changes.isEmpty()) {
                CrossDeviceSettingsSync.saveState(profileId, incoming.merged)
            } else {
                // Also called from inside a pull, which has set this flag itself.
                val wasApplying = isApplyingRemoteBlob
                isApplyingRemoteBlob = true
                try {
                    applyRemoteBlob(blob.copy(features = blob.features.withCrossDevice(incoming.changes)))
                    toPush = exportSettingsBlob()
                    CrossDeviceSettingsSync.settle(profileId, toPush.features.crossDeviceFeatures(), incoming.merged)
                    skipNextPushSignature = currentObservedStateSignature()
                } finally {
                    isApplyingRemoteBlob = wasApplying
                }
            }
        }
        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_platform", profileSettingsPlatform)
            val shared = CrossDeviceSettingsSync.sectionForPush(profileId, toPush.features.crossDeviceFeatures())
            put("p_settings_json", json.encodeToJsonElement(MobileProfileSettingsBlob.serializer(), toPush.copy(shared = shared)))
            putSyncOriginClientId()
        }
        SupabaseProvider.client.postgrest.rpc("sync_push_profile_settings_blob", params)
        log.d { "pushToRemoteLocked(profileId=$profileId) — success" }
    }

    /**
     * Everything worth keeping for the active profile, as text for a backup file: the settings
     * that sync, plus add-ons, collections and the home row order. Service logins and API keys
     * are left out. Add-on links that carry a configuration (and usually a debrid key) are left out
     * too unless [includePrivateAddonLinks] is set, so the default file is safe to keep anywhere.
     */
    fun exportBackupJson(includePrivateAddonLinks: Boolean = false): String {
        val profileId = ProfileRepository.activeProfileId
        val keep: (String) -> Boolean = { includePrivateAddonLinks || !BackupAddonLinks.isPrivate(it) }
        return buildJsonObject {
            put("app", BACKUP_APP)
            put("format", 1)
            put("settings", json.encodeToJsonElement(MobileProfileSettingsBlob.serializer(), exportSettingsBlob()))
            if (!includePrivateAddonLinks) put(BACKUP_PRIVATE_LINKS_LEFT_OUT, true)
            put("addons", kotlinx.serialization.json.JsonArray(
                com.nuvio.app.features.addons.AddonStorage.loadInstalledAddonUrls(profileId)
                    .filter(keep)
                    .map { kotlinx.serialization.json.JsonPrimitive(it) },
            ))
            put("addonStates", buildJsonObject {
                com.nuvio.app.features.addons.AddonStorage.loadAddonEnabledStates(profileId)
                    .filterKeys(keep)
                    .forEach { (url, enabled) -> put(url, enabled) }
            })
            put("collections", com.nuvio.app.features.collection.CollectionStorage.loadPayload().orEmpty())
            put("homeCatalogs", com.nuvio.app.features.home.HomeCatalogSettingsStorage.loadPayload().orEmpty())
        }.toString()
    }

    /** Restores a file made by [exportBackupJson] into the active profile. False when it is not one. */
    suspend fun importBackupJson(text: String): Boolean = syncMutex.withLock {
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull()
            as? kotlinx.serialization.json.JsonObject ?: return@withLock false
        val app = (root["app"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        if (app != BACKUP_APP) return@withLock false
        val blob = root["settings"]?.let {
            runCatching { json.decodeFromJsonElement(MobileProfileSettingsBlob.serializer(), it) }.getOrNull()
        } ?: return@withLock false
        val profileId = ProfileRepository.activeProfileId
        ensureRepositoriesLoaded()
        isApplyingRemoteBlob = true
        try {
            applyRemoteBlob(blob)
        } finally {
            isApplyingRemoteBlob = false
        }
        (root["addons"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
            ?.takeIf { it.isNotEmpty() }
            ?.let { backedUpUrls ->
                // Backups that left personal links out keep the ones already on this device.
                // Older backups have no marker and replace the list as before.
                val privateLinksLeftOut = root[BACKUP_PRIVATE_LINKS_LEFT_OUT] != null
                val currentUrls = com.nuvio.app.features.addons.AddonStorage.loadInstalledAddonUrls(profileId)
                val currentStates = com.nuvio.app.features.addons.AddonStorage.loadAddonEnabledStates(profileId)
                val urls = if (privateLinksLeftOut) BackupAddonLinks.mergeKeptPrivate(backedUpUrls, currentUrls) else backedUpUrls
                val backedUpStates = (root["addonStates"] as? kotlinx.serialization.json.JsonObject)
                    ?.mapNotNull { (url, value) ->
                        (value as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { url to it }
                    }?.toMap().orEmpty()
                val states = if (privateLinksLeftOut) {
                    currentStates.filterKeys { it in urls && it !in backedUpUrls } + backedUpStates
                } else {
                    backedUpStates
                }
                com.nuvio.app.features.addons.AddonStorage.saveInstalledAddonUrls(profileId, urls)
                com.nuvio.app.features.addons.AddonStorage.saveAddonEnabledStates(profileId, states)
                com.nuvio.app.features.addons.AddonRepository.onProfileChanged(profileId)
            }
        (root["collections"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf(String::isNotBlank)?.let {
            com.nuvio.app.features.collection.CollectionStorage.savePayload(it)
            com.nuvio.app.features.collection.CollectionRepository.onProfileChanged()
        }
        (root["homeCatalogs"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf(String::isNotBlank)?.let {
            com.nuvio.app.features.home.HomeCatalogSettingsStorage.savePayload(it)
            com.nuvio.app.features.home.HomeCatalogSettingsRepository.onProfileChanged()
        }
        true
    }

    private fun exportSettingsBlob(): MobileProfileSettingsBlob {
        ensureRepositoriesLoaded()
        return MobileProfileSettingsBlob(
            features = MobileProfileSettingsFeatures(
                themeSettings = ThemeSettingsStorage.exportToSyncPayload(),
                posterCardStyleSettingsPayload = PosterCardStyleStorage.loadPayload().orEmpty().trim(),
                customPosterUrlPattern = CustomPosterUrlStorage.loadPattern().orEmpty().trim(),
                customPosterEnabledScreens = CustomPosterUrlStorage.loadEnabledScreens()
                    ?.joinToString(",").orEmpty(),
                cardDepthStyleSettingsPayload = CardDepthStyleStorage.loadPayload().orEmpty().trim(),
                playerSettings = withoutProfileCredentials(
                    PROFILE_PLAYER_SETTINGS_FEATURE,
                    PlayerSettingsStorage.exportToSyncPayload(),
                ),
                streamBadgeSettings = StreamBadgeSettingsStorage.exportToSyncPayload(),
                debridSettings = withoutProfileCredentials(
                    PROFILE_DEBRID_SETTINGS_FEATURE,
                    DebridSettingsStorage.exportToSyncPayload(),
                ),
                tmdbSettings = withoutProfileCredentials(
                    PROFILE_TMDB_SETTINGS_FEATURE,
                    TmdbSettingsStorage.exportToSyncPayload(),
                ),
                mdbListSettings = withoutProfileCredentials(
                    PROFILE_MDBLIST_SETTINGS_FEATURE,
                    MdbListSettingsStorage.exportToSyncPayload(),
                ),
                metaScreenSettingsPayload = MetaScreenSettingsStorage.loadPayload().orEmpty().trim(),
                collectionMobileSettingsPayload = CollectionMobileSettingsStorage.loadPayload().orEmpty().trim(),
                continueWatchingSettingsPayload = ContinueWatchingPreferencesStorage.loadPayload().orEmpty().trim(),
                traktSettingsPayload = TraktSettingsStorage.loadPayload().orEmpty().trim(),
                traktCommentsSettings = TraktCommentsStorage.exportToSyncPayload(),
                notificationsSettings = NotificationsSettingsPayload(
                    episodeReleaseAlertsEnabled = EpisodeReleaseNotificationsRepository.uiState.value.isEnabled,
                ),
            ),
        )
    }

    private fun applyRemoteBlob(blob: MobileProfileSettingsBlob) {
        ThemeSettingsStorage.replaceFromSyncPayload(blob.features.themeSettings)
        ThemeSettingsRepository.onProfileChanged()

        PosterCardStyleStorage.savePayload(blob.features.posterCardStyleSettingsPayload)
        PosterCardStyleRepository.onProfileChanged()

        CustomPosterUrlStorage.savePattern(blob.features.customPosterUrlPattern.ifBlank { null })
        val remoteScreenKeys = blob.features.customPosterEnabledScreens
            .takeIf { it.isNotBlank() }
            ?.split(",")
            ?.toSet()
        CustomPosterUrlStorage.saveEnabledScreens(remoteScreenKeys)
        CustomPosterUrlRepository.onProfileChanged()
        com.nuvio.app.features.home.HomeRepository.applyCurrentSettings()

        CardDepthStyleStorage.savePayload(blob.features.cardDepthStyleSettingsPayload)
        CardDepthStyleRepository.onProfileChanged()

        val localPlayerSettings = PlayerSettingsStorage.exportToSyncPayload()
        val localIntroDbApiKey = PlayerSettingsStorage.loadIntroDbApiKey()
        PlayerSettingsStorage.replaceFromSyncPayload(
            preservingLocalProfileCredentials(
                PROFILE_PLAYER_SETTINGS_FEATURE,
                blob.features.playerSettings,
                localPlayerSettings,
            ),
        )
        localIntroDbApiKey?.let(PlayerSettingsStorage::saveIntroDbApiKey)
        PlayerSettingsRepository.onProfileChanged()

        StreamBadgeSettingsStorage.replaceFromSyncPayload(blob.features.streamBadgeSettings)
        StreamBadgeSettingsRepository.onProfileChanged()

        DebridSettingsStorage.replaceFromSyncPayload(
            preservingLocalProfileCredentials(
                PROFILE_DEBRID_SETTINGS_FEATURE,
                blob.features.debridSettings,
                DebridSettingsStorage.exportToSyncPayload(),
            ),
        )
        DebridSettingsRepository.onProfileChanged()

        TmdbSettingsStorage.replaceFromSyncPayload(
            preservingLocalProfileCredentials(
                PROFILE_TMDB_SETTINGS_FEATURE,
                blob.features.tmdbSettings,
                TmdbSettingsStorage.exportToSyncPayload(),
            ),
        )
        TmdbSettingsRepository.onProfileChanged()

        MdbListSettingsStorage.replaceFromSyncPayload(
            preservingLocalProfileCredentials(
                PROFILE_MDBLIST_SETTINGS_FEATURE,
                blob.features.mdbListSettings,
                MdbListSettingsStorage.exportToSyncPayload(),
            ),
        )
        MdbListMetadataService.clearCache()
        MdbListSettingsRepository.onProfileChanged()

        MetaScreenSettingsStorage.savePayload(blob.features.metaScreenSettingsPayload)
        MetaScreenSettingsRepository.onProfileChanged()

        CollectionMobileSettingsStorage.savePayload(blob.features.collectionMobileSettingsPayload)
        CollectionMobileSettingsRepository.onProfileChanged()

        ContinueWatchingPreferencesStorage.savePayload(blob.features.continueWatchingSettingsPayload)
        ContinueWatchingPreferencesRepository.onProfileChanged()

        TraktSettingsStorage.savePayload(blob.features.traktSettingsPayload)
        TrackingSettingsRepository.onProfileChanged()

        TraktCommentsStorage.replaceFromSyncPayload(blob.features.traktCommentsSettings)
        TraktCommentsSettings.onProfileChanged()

        EpisodeReleaseNotificationsRepository.applyFromSyncEnabled(blob.features.notificationsSettings.episodeReleaseAlertsEnabled)
    }

    private fun ensureRepositoriesLoaded() {
        ThemeSettingsRepository.ensureLoaded()
        PosterCardStyleRepository.ensureLoaded()
        CustomPosterUrlRepository.ensureLoaded()
        CardDepthStyleRepository.ensureLoaded()
        PlayerSettingsRepository.ensureLoaded()
        StreamBadgeSettingsRepository.ensureLoaded()
        DebridSettingsRepository.ensureLoaded()
        TmdbSettingsRepository.ensureLoaded()
        MdbListSettingsRepository.ensureLoaded()
        MetaScreenSettingsRepository.ensureLoaded()
        CollectionMobileSettingsRepository.ensureLoaded()
        ContinueWatchingPreferencesRepository.ensureLoaded()
        TrackingSettingsRepository.ensureLoaded()
        TraktCommentsSettings.ensureLoaded()
        EpisodeReleaseNotificationsRepository.ensureLoaded()
    }

    private fun buildSignature(blob: MobileProfileSettingsBlob): String =
        json.encodeToString(MobileProfileSettingsBlob.serializer(), blob.copy(shared = null))

    /** This device's settings, in the feature form [CrossDeviceSettings] reads. */
    private fun MobileProfileSettingsFeatures.crossDeviceFeatures(): Map<String, JsonObject> = mapOf(
        "theme_settings" to themeSettings,
        "player_settings" to playerSettings,
        "debrid_settings" to debridSettings,
        "tmdb_settings" to tmdbSettings,
        "mdblist_settings" to mdbListSettings,
        "stream_badge_settings" to streamBadgeSettings,
        CrossDeviceSettings.CUSTOM_POSTER to buildJsonObject {
            customPosterUrlPattern.takeIf { it.isNotBlank() }?.let {
                put(CUSTOM_POSTER_PATTERN_KEY, encodeSyncString(it))
            }
        },
    )

    /** These settings with the features [CrossDeviceSettings.write] changed swapped in. */
    private fun MobileProfileSettingsFeatures.withCrossDevice(
        changed: Map<String, JsonObject>,
    ): MobileProfileSettingsFeatures = copy(
        themeSettings = changed["theme_settings"] ?: themeSettings,
        playerSettings = changed["player_settings"] ?: playerSettings,
        debridSettings = changed["debrid_settings"] ?: debridSettings,
        tmdbSettings = changed["tmdb_settings"] ?: tmdbSettings,
        mdbListSettings = changed["mdblist_settings"] ?: mdbListSettings,
        streamBadgeSettings = changed["stream_badge_settings"] ?: streamBadgeSettings,
        customPosterUrlPattern = changed[CrossDeviceSettings.CUSTOM_POSTER]
            ?.let { it.decodeSyncString(CUSTOM_POSTER_PATTERN_KEY).orEmpty() }
            ?: customPosterUrlPattern,
    )

    private fun currentObservedStateSignature(): String = listOf(
        "theme=${ThemeSettingsRepository.selectedThemePreference.value?.name}",
        "custom_theme_colors=${ThemeSettingsRepository.customThemePreference.value}",
        "amoled=${ThemeSettingsRepository.amoledEnabled.value}",
        "liquid_glass_tab_bar=${ThemeSettingsRepository.liquidGlassNativeTabBarEnabled.value}",
        "desktop_navigation_layout=${ThemeSettingsRepository.desktopNavigationLayout.value.name}",
        "nav_bar_glow_enabled=${ThemeSettingsRepository.navBarGlowEnabled.value}",
        "nav_bar_style=${ThemeSettingsRepository.navBarStyle.value.key}",
        "poster_card_style=${PosterCardStyleRepository.uiState.value}",
        "custom_poster_url=${CustomPosterUrlRepository.pattern.value}",
        "card_depth_style=${CardDepthStyleRepository.uiState.value}",
        "player=${PlayerSettingsRepository.uiState.value}",
        "stream_badges=${StreamBadgeSettingsRepository.uiState.value}",
        "debrid=${DebridSettingsRepository.uiState.value}",
        "tmdb=${TmdbSettingsRepository.uiState.value}",
        "mdblist=${MdbListSettingsRepository.uiState.value}",
        "meta=${MetaScreenSettingsRepository.uiState.value}",
        "collection_mobile_settings=${CollectionMobileSettingsRepository.uiState.value}",
        "continue=${ContinueWatchingPreferencesRepository.uiState.value}",
        "trakt_settings=${TrackingSettingsRepository.uiState.value}",
        "trakt_comments=${TraktCommentsSettings.enabled.value}",
        "episode_release_alerts=${EpisodeReleaseNotificationsRepository.uiState.value.isEnabled}",
    ).joinToString(separator = "||")

}

@Serializable
private data class MobileProfileSettingsBlob(
    val version: Int = 4,
    val features: MobileProfileSettingsFeatures = MobileProfileSettingsFeatures(),
    /** Settings shared with the account's other kinds of device; see [CrossDeviceSettings]. */
    @SerialName(CrossDeviceSettings.SECTION_KEY) val shared: JsonObject? = null,
)

private const val CUSTOM_POSTER_PATTERN_KEY = "custom_poster_url_pattern"

@Serializable
private data class MobileProfileSettingsFeatures(
    @SerialName("theme_settings") val themeSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("poster_card_style_settings_payload") val posterCardStyleSettingsPayload: String = "",
    @SerialName("custom_poster_url_pattern") val customPosterUrlPattern: String = "",
    @SerialName("custom_poster_enabled_screens") val customPosterEnabledScreens: String = "",
    @SerialName("card_depth_style_settings_payload") val cardDepthStyleSettingsPayload: String = "",
    @SerialName("player_settings") val playerSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("stream_badge_settings") val streamBadgeSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("debrid_settings") val debridSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("tmdb_settings") val tmdbSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("mdblist_settings") val mdbListSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("meta_screen_settings_payload") val metaScreenSettingsPayload: String = "",
    @SerialName("collection_mobile_settings_payload") val collectionMobileSettingsPayload: String = "",
    @SerialName("continue_watching_settings_payload") val continueWatchingSettingsPayload: String = "",
    @SerialName("trakt_settings_payload") val traktSettingsPayload: String = "",
    @SerialName("trakt_comments_settings") val traktCommentsSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("notifications_settings") val notificationsSettings: NotificationsSettingsPayload = NotificationsSettingsPayload(),
)

@Serializable
private data class NotificationsSettingsPayload(
    @SerialName("episode_release_alerts_enabled") val episodeReleaseAlertsEnabled: Boolean = false,
)

@Serializable
private data class SettingsBlobResponse(
    @SerialName("profile_id") val profileId: Int = 0,
    @SerialName("settings_json") val settingsJson: JsonObject? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)
