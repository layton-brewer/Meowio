package com.nuvio.app.core.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Settings that mean the same thing on every Meowio device: the phone, the desktop app and Android TV.
 *
 * Each app keeps its own settings copy on the account (one per platform), so a change made on the TV
 * never reached the phone. Every app now also writes a small shared section, [SECTION_KEY], into its
 * own copy: the value of each setting below plus the time it was last changed on any device. Each app
 * reads the shared sections of all three copies and takes the newest change of every setting.
 *
 * Values travel in the same `{"type": ..., "value": ...}` form both apps already use for synced
 * settings. JSON null means the setting was reset to its default. Service logins and API keys are
 * never part of this list.
 *
 * Keep this file the same in `mobile/composeApp` and `tv/app` apart from the package line.
 */
object CrossDeviceSettings {
    const val SECTION_KEY = "meowio_shared"
    private const val FORMAT = 1

    enum class Side { MOBILE, TV }

    class Slot(val feature: String, val key: String)

    class Entry(
        val id: String,
        val type: String,
        val mobile: Slot,
        val tv: Slot,
        /** A blank string counts as "not set", so an empty field and a missing one compare equal. */
        val blankIsUnset: Boolean = false,
    ) {
        fun slot(side: Side): Slot = if (side == Side.MOBILE) mobile else tv
    }

    /** What one device knows: each setting's value (JSON null = default) and when it last changed. */
    data class State(
        val values: Map<String, JsonElement> = emptyMap(),
        val changedAt: Map<String, Long> = emptyMap(),
    ) {
        fun time(id: String): Long = changedAt[id] ?: 0L
    }

    /** Feature names the phone's sync blob uses; [CUSTOM_POSTER] is a plain text field there. */
    const val CUSTOM_POSTER = "custom_poster"

    private const val STRING = "string"
    private const val BOOLEAN = "boolean"
    private const val INT = "int"
    private const val FLOAT = "float"
    private const val STRING_SET = "string_set"

    private fun same(id: String, type: String, mobileFeature: String, tvFeature: String = mobileFeature) =
        Entry(id, type, Slot(mobileFeature, id), Slot(tvFeature, id))

    private fun player(id: String, type: String) = same(id, type, "player_settings")

    private fun debrid(tvKey: String, mobileKey: String, type: String) =
        Entry("debrid.$tvKey", type, Slot("debrid_settings", mobileKey), Slot("debrid_settings", tvKey))

    val entries: List<Entry> = listOf(
        // Playback: autoplay, failover, next episode
        player("stream_auto_play_mode", STRING),
        player("stream_auto_play_source", STRING),
        player("stream_auto_play_selected_addons", STRING_SET),
        player("stream_auto_play_selected_plugins", STRING_SET),
        player("stream_pinned_sources", STRING_SET),
        player("stream_auto_play_regex", STRING),
        player("stream_auto_play_timeout_seconds", INT),
        player("stream_auto_play_next_episode_enabled", BOOLEAN),
        player("stream_auto_play_next_episode_fallback_enabled", BOOLEAN),
        player("stream_auto_play_fallback_on_failure", BOOLEAN),
        player("stream_auto_play_fallback_max_sources", INT),
        player("stream_auto_play_fallback_startup_timeout_seconds", INT),
        Entry(
            "stream_auto_play_prefer_binge_group",
            BOOLEAN,
            Slot("player_settings", "stream_auto_play_prefer_binge_group"),
            Slot("player_settings", "stream_auto_play_prefer_bingegroup_next_episode"),
        ),
        player("stream_auto_play_reuse_binge_group", BOOLEAN),
        player("next_episode_threshold_mode", STRING),
        player("next_episode_threshold_percent_v2", FLOAT),
        player("next_episode_threshold_minutes_before_end_v2", FLOAT),
        player("preload_next_episode_sources", BOOLEAN),
        player("stream_reuse_last_link_enabled", BOOLEAN),
        player("stream_reuse_last_link_cache_hours", INT),

        // Playback: languages, subtitles behaviour, skipping
        player("preferred_audio_language", STRING),
        player("secondary_preferred_audio_language", STRING),
        Entry(
            "subtitle_preferred_language",
            STRING,
            Slot("player_settings", "preferred_subtitle_language"),
            Slot("player_settings", "subtitle_preferred_language"),
        ),
        Entry(
            "subtitle_secondary_language",
            STRING,
            Slot("player_settings", "secondary_preferred_subtitle_language"),
            Slot("player_settings", "subtitle_secondary_language"),
        ),
        player("subtitle_use_forced_subtitles", BOOLEAN),
        player("subtitle_show_only_preferred_languages", BOOLEAN),
        player("subtitle_strip_sdh", BOOLEAN),
        player("skip_intro_enabled", BOOLEAN),
        player("auto_skip_segment_types", STRING_SET),
        Entry(
            "animeskip_enabled",
            BOOLEAN,
            Slot("player_settings", "animeskip_enabled"),
            Slot("animeskip_settings", "animeskip_enabled"),
        ),

        // Player screen
        Entry(
            "parental_guide_enabled",
            BOOLEAN,
            Slot("player_settings", "show_parental_guide"),
            Slot("player_settings", "parental_guide_enabled"),
        ),
        player("pause_overlay_enabled", BOOLEAN),
        Entry(
            "loading_overlay_enabled",
            BOOLEAN,
            Slot("player_settings", "show_loading_overlay"),
            Slot("player_settings", "loading_overlay_enabled"),
        ),
        player("show_player_loading_status", BOOLEAN),

        // Debrid source picking (never the API keys)
        debrid("debrid_enabled", "debrid_enabled", BOOLEAN),
        debrid("cloud_library_enabled", "debrid_cloud_library_enabled", BOOLEAN),
        debrid("preferred_resolver_provider_id", "debrid_preferred_resolver_provider_id", STRING),
        debrid("instant_playback_preparation_limit", "debrid_instant_playback_preparation_limit", INT),
        debrid("stream_max_results", "debrid_stream_max_results", INT),
        debrid("stream_sort_mode", "debrid_stream_sort_mode", STRING),
        debrid("stream_minimum_quality", "debrid_stream_minimum_quality", STRING),
        debrid("stream_dolby_vision_filter", "debrid_stream_dolby_vision_filter", STRING),
        debrid("stream_hdr_filter", "debrid_stream_hdr_filter", STRING),
        debrid("stream_codec_filter", "debrid_stream_codec_filter", STRING),
        debrid("stream_preferences", "debrid_stream_preferences", STRING),
        debrid("debrid_stream_name_template", "debrid_stream_name_template", STRING),
        debrid("debrid_stream_description_template", "debrid_stream_description_template", STRING),

        // Stream badges
        same("stream_badge_rules", STRING, "stream_badge_settings"),
        same("show_file_size_badges", BOOLEAN, "stream_badge_settings"),
        same("show_badges_in_player", BOOLEAN, "stream_badge_settings"),
        same("player_badge_source", STRING, "stream_badge_settings"),
        same("stream_badge_placement", STRING, "stream_badge_settings"),

        // TMDB (never the API key)
        same("tmdb_enabled", BOOLEAN, "tmdb_settings"),
        same("tmdb_language", STRING, "tmdb_settings"),
        same("tmdb_use_artwork", BOOLEAN, "tmdb_settings"),
        same("tmdb_use_basic_info", BOOLEAN, "tmdb_settings"),
        same("tmdb_use_details", BOOLEAN, "tmdb_settings"),
        same("tmdb_use_credits", BOOLEAN, "tmdb_settings"),
        same("tmdb_use_productions", BOOLEAN, "tmdb_settings"),
        same("tmdb_use_networks", BOOLEAN, "tmdb_settings"),
        same("tmdb_use_episodes", BOOLEAN, "tmdb_settings"),
        same("tmdb_use_season_posters", BOOLEAN, "tmdb_settings"),
        same("tmdb_use_trailers", BOOLEAN, "tmdb_settings"),
        same("tmdb_use_more_like_this", BOOLEAN, "tmdb_settings"),
        same("tmdb_use_collections", BOOLEAN, "tmdb_settings"),

        // MDBList ratings (never the API key)
        same("mdblist_enabled", BOOLEAN, "mdblist_settings"),
        same("mdblist_show_on_hero", BOOLEAN, "mdblist_settings"),
        mdbList("imdb"),
        mdbList("tmdb"),
        mdbList("tomatoes"),
        mdbList("metacritic"),
        mdbList("trakt"),
        mdbList("letterboxd"),
        mdbList("audience"),
        mdbList("mal"),

        // Look
        same("selected_theme", STRING, "theme_settings"),
        same("custom_theme_colors", STRING, "theme_settings"),
        Entry(
            "amoled",
            BOOLEAN,
            Slot("theme_settings", "amoled_enabled"),
            Slot("theme_settings", "amoled_mode"),
        ),
        Entry(
            "custom_poster_url_pattern",
            STRING,
            Slot(CUSTOM_POSTER, "custom_poster_url_pattern"),
            Slot("layout_settings", "custom_poster_url_pattern"),
            blankIsUnset = true,
        ),
    )

    private fun mdbList(source: String) = Entry(
        "mdblist_$source",
        BOOLEAN,
        Slot("mdblist_settings", "mdblist_use_$source"),
        Slot("mdblist_settings", "mdblist_show_$source"),
    )

    private val entriesById: Map<String, Entry> = entries.associateBy { it.id }

    /** Features a side has to hand over for [read] and [write]. */
    fun features(side: Side): Set<String> = entries.mapTo(linkedSetOf()) { it.slot(side).feature }

    /** The current value of every shared setting, read from this device's sync features. */
    fun read(features: Map<String, JsonObject>, side: Side): Map<String, JsonElement> =
        entries.associate { entry ->
            val slot = entry.slot(side)
            entry.id to normalize(entry, features[slot.feature]?.get(slot.key))
        }

    /**
     * Copies of [features] with [values] written in. Only features that change are returned;
     * a JSON null value removes the setting so the app falls back to its default.
     */
    fun write(
        features: Map<String, JsonObject>,
        side: Side,
        values: Map<String, JsonElement>,
    ): Map<String, JsonObject> {
        val changed = mutableMapOf<String, MutableMap<String, JsonElement>>()
        values.forEach { (id, value) ->
            val entry = entriesById[id] ?: return@forEach
            val normalized = userManualChoice(id, normalize(entry, value))
            val slot = entry.slot(side)
            val current = features[slot.feature]
            if (normalize(entry, current?.get(slot.key)) == normalized) return@forEach
            val target = changed.getOrPut(slot.feature) { current.orEmpty().toMutableMap() }
            if (normalized is JsonNull) target.remove(slot.key) else target[slot.key] = normalized
        }
        return changed.mapValues { (_, map) -> JsonObject(map) }
    }

    /**
     * Notes local edits: every setting whose value differs from [previous] gets [nowMs] as its
     * change time. With no [previous] (first run after updating) nothing counts as changed, so a
     * device that was never touched does not overwrite the others.
     */
    fun stamp(previous: State?, current: Map<String, JsonElement>, nowMs: Long): State {
        if (previous == null) return State(values = current, changedAt = emptyMap())
        val changedAt = previous.changedAt.toMutableMap()
        // A new edit always beats every time this device has already seen, even when another
        // device's clock runs ahead of this one.
        val editTime = maxOf(nowMs, (previous.changedAt.values.maxOrNull() ?: 0L) + 1)
        current.forEach { (id, value) ->
            val before = previous.values[id] ?: JsonNull
            if (before != value) changedAt[id] = editTime
        }
        return State(values = current, changedAt = changedAt.filterKeys { it in current })
    }

    /** The newest value of every setting across [local] and the copies from other devices. */
    fun merge(local: State, others: List<State>): State {
        val values = local.values.toMutableMap()
        val changedAt = local.changedAt.toMutableMap()
        others.forEach { other ->
            other.changedAt.forEach { (id, time) ->
                if (id !in entriesById) return@forEach
                if (time > (changedAt[id] ?: 0L)) {
                    changedAt[id] = time
                    values[id] = normalize(entriesById.getValue(id), other.values[id])
                }
            }
        }
        return State(values = values, changedAt = changedAt)
    }

    /**
     * For taking this platform's own settings copy (shared by every phone, every computer or every
     * Android TV): per shared setting, whichever side changed it last wins, and keeps its time.
     * Returns the values to write over the copy, and the state to remember afterwards. Settings
     * neither side ever stamped are left out, so the copy's value applies as before.
     */
    fun resolveOwnCopy(local: State, own: State?): Pair<Map<String, JsonElement>, State> {
        val winners = mutableMapOf<String, JsonElement>()
        val changedAt = local.changedAt.toMutableMap()
        entries.forEach { entry ->
            val id = entry.id
            val localTime = local.time(id)
            val ownTime = own?.time(id) ?: 0L
            if (maxOf(localTime, ownTime) <= 0L) return@forEach
            if (own != null && ownTime > localTime) {
                winners[id] = own.values[id] ?: JsonNull
                changedAt[id] = ownTime
            } else {
                winners[id] = local.values[id] ?: JsonNull
            }
        }
        return winners to State(values = local.values + winners, changedAt = changedAt)
    }

    /** Settings [merged] holds a newer value for than [local], to write into this device. */
    fun incoming(local: State, merged: State): Map<String, JsonElement> =
        merged.values.filter { (id, value) ->
            merged.time(id) > local.time(id) && (local.values[id] ?: JsonNull) != value
        }

    fun toJson(state: State): JsonObject = buildJsonObject {
        put("format", JsonPrimitive(FORMAT))
        put("values", JsonObject(state.values))
        put("changed_at", JsonObject(state.changedAt.mapValues { (_, time) -> JsonPrimitive(time) }))
    }

    fun fromJson(element: JsonElement?): State? {
        val root = element as? JsonObject ?: return null
        val values = (root["values"] as? JsonObject).orEmpty()
            .filterKeys { it in entriesById }
            .mapValues { (id, value) -> normalize(entriesById.getValue(id), value) }
        val changedAt = (root["changed_at"] as? JsonObject).orEmpty()
            .filterKeys { it in entriesById }
            .mapNotNull { (id, time) -> (time as? JsonPrimitive)?.longOrNull?.let { id to it } }
            .toMap()
        return State(values = values, changedAt = changedAt)
    }

    /** Keeps a value only when it has the type this setting uses on every device. */
    private fun normalize(entry: Entry, value: JsonElement?): JsonElement {
        val encoded = value as? JsonObject ?: return JsonNull
        val type = (encoded["type"] as? JsonPrimitive)?.contentOrNull
        if (type != entry.type) return JsonNull
        val raw = encoded["value"] ?: return JsonNull
        if (raw is JsonNull) return JsonNull
        val canonical = canonicalValue(type, raw) ?: return JsonNull
        if (entry.blankIsUnset && (canonical as? JsonPrimitive)?.contentOrNull.isNullOrBlank()) return JsonNull
        return buildJsonObject {
            put("type", JsonPrimitive(type))
            put("value", canonical)
        }
    }

    /** One spelling per value, so `90`, `90.0` and `"90"` from different devices compare equal. */
    private fun canonicalValue(type: String, raw: JsonElement): JsonElement? = when (type) {
        STRING -> (raw as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.let { JsonPrimitive(it) }
        BOOLEAN -> (raw as? JsonPrimitive)?.booleanOrNull?.let { JsonPrimitive(it) }
        INT -> (raw as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }?.let { JsonPrimitive(it) }
        FLOAT -> (raw as? JsonPrimitive)?.floatOrNull?.let { JsonPrimitive(it) }
        STRING_SET -> (raw as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content }
            ?.sorted()
            ?.let { items -> JsonArray(items.map { JsonPrimitive(it) }) }
        else -> null
    }

    /**
     * Apple TV 0.2.87 wrote a Manual choice as "MANUAL", which the Android and desktop apps read as
     * an old value and turn into Smart. Coming from another device it is always a user's choice.
     */
    private fun userManualChoice(id: String, value: JsonElement): JsonElement {
        if (id != "stream_auto_play_mode") return value
        val raw = ((value as? JsonObject)?.get("value") as? JsonPrimitive)?.contentOrNull
        if (raw != "MANUAL") return value
        return buildJsonObject {
            put("type", JsonPrimitive(STRING))
            put("value", JsonPrimitive("MANUAL_USER"))
        }
    }

    private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())
}
