package com.nuvio.app.core.sync

import co.touchlab.kermit.Logger
import com.nuvio.app.core.network.SupabaseProvider
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The settings copies each kind of Meowio app keeps on the account. */
internal val CROSS_DEVICE_SETTINGS_PLATFORMS = listOf("mobile", "desktop", "tv")

/**
 * Keeps the [CrossDeviceSettings] in step between this phone or computer and the account's other
 * devices. The phone and desktop sync code hand it their settings; it remembers what each shared
 * setting was last time, so it can tell a local edit (stamped now) from a value it took from
 * another device (which keeps that device's change time).
 */
@OptIn(ExperimentalTime::class)
internal object CrossDeviceSettingsSync {
    private val log = Logger.withTag("CrossDeviceSettingsSync")
    private val json = Json { ignoreUnknownKeys = true }

    private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    private fun load(profileId: Int): CrossDeviceSettings.State? =
        CrossDeviceSettingsStateStorage.load(profileId)
            ?.let { runCatching { json.parseToJsonElement(it) }.getOrNull() }
            ?.let(CrossDeviceSettings::fromJson)

    private fun save(profileId: Int, state: CrossDeviceSettings.State) {
        CrossDeviceSettingsStateStorage.save(profileId, CrossDeviceSettings.toJson(state).toString())
    }

    /** Records local edits since last time and returns the state with them stamped. */
    fun stampLocal(profileId: Int, features: Map<String, JsonObject>): CrossDeviceSettings.State {
        val current = CrossDeviceSettings.read(features, CrossDeviceSettings.Side.MOBILE)
        val stamped = CrossDeviceSettings.stamp(load(profileId), current, nowMs())
        save(profileId, stamped)
        return stamped
    }

    /** The shared section to put in this device's own settings copy. */
    fun sectionForPush(profileId: Int, features: Map<String, JsonObject>): JsonObject =
        CrossDeviceSettings.toJson(stampLocal(profileId, features))

    /**
     * Reads the shared sections of every settings copy on the account and returns the settings
     * another device changed more recently than this one, ready to write into [features].
     * [ownSection] is the shared section already read from this device's own copy, if any.
     */
    suspend fun pullIncoming(
        profileId: Int,
        ownPlatform: String,
        ownSection: JsonElement?,
        features: Map<String, JsonObject>,
    ): Map<String, JsonObject> {
        val local = stampLocal(profileId, features)
        val others = buildList {
            CrossDeviceSettings.fromJson(ownSection)?.let { add(it) }
            CROSS_DEVICE_SETTINGS_PLATFORMS.filter { it != ownPlatform }.forEach { platform ->
                runCatching { pullSection(profileId, platform) }
                    .onFailure { log.w(it) { "Could not read the $platform settings for profile $profileId" } }
                    .getOrNull()
                    ?.let(CrossDeviceSettings::fromJson)
                    ?.let { add(it) }
            }
        }
        val merged = CrossDeviceSettings.merge(local, others)
        val incoming = CrossDeviceSettings.incoming(local, merged)
        save(profileId, merged)
        if (incoming.isEmpty()) return emptyMap()
        log.i { "Taking ${incoming.size} setting(s) changed on another device for profile $profileId" }
        return CrossDeviceSettings.write(features, CrossDeviceSettings.Side.MOBILE, incoming)
    }

    /**
     * After writing settings from another device, keeps their change times but takes the values
     * as this device stored them, so a value an app tidies up (a language code, say) is not
     * mistaken for a local edit and sent back.
     */
    fun settle(profileId: Int, features: Map<String, JsonObject>) {
        val state = load(profileId) ?: return
        save(profileId, state.copy(values = CrossDeviceSettings.read(features, CrossDeviceSettings.Side.MOBILE)))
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
}
