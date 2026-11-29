package com.nuvio.app.core.sync

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.network.SupabaseProvider
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** The settings copies each kind of Meowio app keeps on the account. */
internal val CROSS_DEVICE_SETTINGS_PLATFORMS = listOf("mobile", "desktop", "tv")

/**
 * Keeps the [CrossDeviceSettings] in step between this phone or computer and the account's other
 * devices. The phone and desktop sync code hand it their settings; it remembers what each shared
 * setting was last time, so it can tell a local edit (stamped now) from a value it took from
 * another device (which keeps that device's change time).
 *
 * The memory belongs to the signed-in account: after a sign-out, an account switch or a deleted
 * profile it is not used, so nothing left over is ever taken for a fresh edit.
 */
@OptIn(ExperimentalTime::class)
internal object CrossDeviceSettingsSync {
    private val log = Logger.withTag("CrossDeviceSettingsSync")
    private val json = Json { ignoreUnknownKeys = true }
    private const val OWNER_KEY = "owner"

    /** What a pull found: settings to write into this device, and the state to keep once written. */
    data class Incoming(
        val changes: Map<String, JsonObject>,
        val merged: CrossDeviceSettings.State,
    )

    private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    private fun owner(): String? =
        (AuthRepository.state.value as? AuthState.Authenticated)?.takeUnless { it.isAnonymous }?.userId

    private fun load(profileId: Int): CrossDeviceSettings.State? {
        val root = CrossDeviceSettingsStateStorage.load(profileId)
            ?.let { runCatching { json.parseToJsonElement(it) }.getOrNull() } as? JsonObject
            ?: return null
        val storedOwner = (root[OWNER_KEY] as? JsonPrimitive)?.contentOrNull
        // Kept for another account (or from before this check): start over as on a first run.
        if (storedOwner == null || storedOwner != owner()) return null
        return CrossDeviceSettings.fromJson(root)
    }

    fun saveState(profileId: Int, state: CrossDeviceSettings.State) {
        val owner = owner() ?: return
        val root = JsonObject(CrossDeviceSettings.toJson(state) + (OWNER_KEY to JsonPrimitive(owner)))
        CrossDeviceSettingsStateStorage.save(profileId, root.toString())
    }

    /** Forgets every profile's memory (sign-out). */
    fun clearAll() = CrossDeviceSettingsStateStorage.clearAll()

    /** Forgets one profile's memory (the profile was deleted; a new one may reuse its slot). */
    fun clear(profileId: Int) = CrossDeviceSettingsStateStorage.clear(profileId)

    /** Records local edits since last time and returns the state with them stamped. */
    fun stampLocal(profileId: Int, features: Map<String, JsonObject>): CrossDeviceSettings.State {
        val current = CrossDeviceSettings.read(features, CrossDeviceSettings.Side.MOBILE)
        val stamped = CrossDeviceSettings.stamp(load(profileId), current, nowMs())
        saveState(profileId, stamped)
        return stamped
    }

    /** The shared section to put in this device's own settings copy. */
    fun sectionForPush(profileId: Int, features: Map<String, JsonObject>): JsonObject =
        CrossDeviceSettings.toJson(stampLocal(profileId, features))

    /**
     * For taking this platform's own settings copy: the shared settings to write over it, so a value
     * this device changed more recently than the copy is kept, and the state to save once applied.
     */
    fun resolveOwnCopy(
        profileId: Int,
        localFeatures: Map<String, JsonObject>,
        copyFeatures: Map<String, JsonObject>,
        ownSection: JsonElement?,
    ): Incoming {
        val local = stampLocal(profileId, localFeatures)
        val (winners, state) = CrossDeviceSettings.resolveOwnCopy(local, CrossDeviceSettings.fromJson(ownSection))
        return Incoming(CrossDeviceSettings.write(copyFeatures, CrossDeviceSettings.Side.MOBILE, winners), state)
    }

    /**
     * Reads the shared sections of the settings copies on the account and returns the settings
     * another device changed more recently than this one, ready to write into [features]. Nothing
     * is saved: the caller saves [Incoming.merged] once the changes are written (see [settle]).
     * [ownSection] is the shared section already read from this device's own copy, if any; with
     * [includeOtherPlatforms] false only that section is looked at.
     */
    suspend fun pullIncoming(
        profileId: Int,
        ownPlatform: String,
        ownSection: JsonElement?,
        features: Map<String, JsonObject>,
        includeOtherPlatforms: Boolean = true,
    ): Incoming {
        val local = stampLocal(profileId, features)
        val others = buildList {
            CrossDeviceSettings.fromJson(ownSection)?.let { add(it) }
            if (includeOtherPlatforms) {
                CROSS_DEVICE_SETTINGS_PLATFORMS.filter { it != ownPlatform }.forEach { platform ->
                    readSection(profileId, platform)?.let(CrossDeviceSettings::fromJson)?.let { add(it) }
                }
            }
        }
        val merged = CrossDeviceSettings.merge(local, others)
        val incoming = CrossDeviceSettings.incoming(local, merged)
        if (incoming.isEmpty()) return Incoming(emptyMap(), merged)
        log.i { "Taking ${incoming.size} setting(s) changed on another device for profile $profileId" }
        return Incoming(CrossDeviceSettings.write(features, CrossDeviceSettings.Side.MOBILE, incoming), merged)
    }

    /** The shared section of [platform]'s copy, or null when it could not be read. */
    suspend fun readSection(profileId: Int, platform: String): JsonElement? =
        try {
            pullSection(profileId, platform)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            log.w(error) { "Could not read the $platform settings for profile $profileId" }
            null
        }

    /**
     * After writing settings, keeps the change times of [state] (or of the saved state) but takes
     * the values as this device stored them, so a value an app tidies up (a language code, say) is
     * not mistaken for a local edit and sent back.
     */
    fun settle(profileId: Int, features: Map<String, JsonObject>, state: CrossDeviceSettings.State? = null) {
        val base = state ?: load(profileId) ?: return
        saveState(profileId, base.copy(values = CrossDeviceSettings.read(features, CrossDeviceSettings.Side.MOBILE)))
    }

    private suspend fun pullSection(profileId: Int, platform: String): JsonElement? {
        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_platform", platform)
        }
        val result = SupabaseProvider.client.postgrest.rpc("sync_pull_profile_settings_blob", params)
        return result.decodeList<CrossDeviceBlobRow>().firstOrNull()?.settingsJson?.get(CrossDeviceSettings.SECTION_KEY)
    }
}

@Serializable
private data class CrossDeviceBlobRow(
    @SerialName("settings_json") val settingsJson: JsonObject? = null,
)

/** Per-profile memory of the shared settings, as text. */
internal expect object CrossDeviceSettingsStateStorage {
    fun load(profileId: Int): String?
    fun save(profileId: Int, value: String)
    fun clear(profileId: Int)
    fun clearAll()
}
