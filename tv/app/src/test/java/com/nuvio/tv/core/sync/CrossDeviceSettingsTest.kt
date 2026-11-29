package com.nuvio.tv.core.sync

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossDeviceSettingsTest {
    private fun encoded(type: String, value: JsonPrimitive) = buildJsonObject {
        put("type", JsonPrimitive(type))
        put("value", value)
    }

    @Test
    fun `phone and TV key names meet on one shared id`() {
        val tv = mapOf(
            "player_settings" to JsonObject(
                mapOf(
                    "subtitle_preferred_language" to encoded("string", JsonPrimitive("en")),
                    "stream_auto_play_prefer_bingegroup_next_episode" to encoded("boolean", JsonPrimitive(true))
                )
            )
        )
        val values = CrossDeviceSettings.read(tv, CrossDeviceSettings.Side.TV)
        val phone = CrossDeviceSettings.write(emptyMap(), CrossDeviceSettings.Side.MOBILE, values)
        val player = phone.getValue("player_settings")
        assertEquals(encoded("string", JsonPrimitive("en")), player["preferred_subtitle_language"])
        assertEquals(encoded("boolean", JsonPrimitive(true)), player["stream_auto_play_prefer_binge_group"])
    }

    @Test
    fun `newest change of each setting wins and untouched devices change nothing`() {
        val first = CrossDeviceSettings.stamp(
            previous = null,
            current = mapOf("skip_intro_enabled" to encoded("boolean", JsonPrimitive(false))),
            nowMs = 10
        )
        assertTrue(first.changedAt.isEmpty())

        val edited = CrossDeviceSettings.stamp(
            previous = first,
            current = mapOf("skip_intro_enabled" to encoded("boolean", JsonPrimitive(true))),
            nowMs = 20
        )
        assertEquals(20L, edited.time("skip_intro_enabled"))

        val older = CrossDeviceSettings.State(
            values = mapOf("skip_intro_enabled" to encoded("boolean", JsonPrimitive(false))),
            changedAt = mapOf("skip_intro_enabled" to 15L)
        )
        val merged = CrossDeviceSettings.merge(edited, listOf(older))
        assertTrue(CrossDeviceSettings.incoming(edited, merged).isEmpty())

        val newer = older.copy(changedAt = mapOf("skip_intro_enabled" to 30L))
        val incoming = CrossDeviceSettings.incoming(edited, CrossDeviceSettings.merge(edited, listOf(newer)))
        assertEquals(encoded("boolean", JsonPrimitive(false)), incoming["skip_intro_enabled"])
    }

    @Test
    fun `numbers compare equal however a device spelled them`() {
        val tv = mapOf(
            "player_settings" to JsonObject(
                mapOf("next_episode_threshold_percent_v2" to encoded("float", JsonPrimitive(90)))
            )
        )
        val phone = mapOf(
            "player_settings" to JsonObject(
                mapOf("next_episode_threshold_percent_v2" to encoded("float", JsonPrimitive(90.0f)))
            )
        )
        assertEquals(
            CrossDeviceSettings.read(tv, CrossDeviceSettings.Side.TV)["next_episode_threshold_percent_v2"],
            CrossDeviceSettings.read(phone, CrossDeviceSettings.Side.MOBILE)["next_episode_threshold_percent_v2"]
        )
    }

    @Test
    fun `values of the wrong type and API keys are never shared`() {
        val tv = mapOf(
            "player_settings" to JsonObject(mapOf("skip_intro_enabled" to encoded("string", JsonPrimitive("yes")))),
            "debrid_settings" to JsonObject(mapOf("real_debrid_api_key" to encoded("string", JsonPrimitive("secret"))))
        )
        val values = CrossDeviceSettings.read(tv, CrossDeviceSettings.Side.TV)
        assertEquals(JsonNull, values["skip_intro_enabled"])
        assertFalse(values.values.any { it.toString().contains("secret") })
        assertFalse(CrossDeviceSettings.entries.any { it.mobile.key.contains("api_key") || it.tv.key.contains("api_key") })
    }

    @Test
    fun `manual source selection from Apple TV arrives as the user's manual choice`() {
        val written = CrossDeviceSettings.write(
            emptyMap(),
            CrossDeviceSettings.Side.TV,
            mapOf("stream_auto_play_mode" to encoded("string", JsonPrimitive("MANUAL")))
        )
        assertEquals(encoded("string", JsonPrimitive("MANUAL_USER")), written.getValue("player_settings")["stream_auto_play_mode"])
    }

    @Test
    fun `a new edit beats times already seen from a device whose clock runs ahead`() {
        val seen = CrossDeviceSettings.State(
            values = mapOf("skip_intro_enabled" to encoded("boolean", JsonPrimitive(false))),
            changedAt = mapOf("skip_intro_enabled" to 1_000L)
        )
        val edited = CrossDeviceSettings.stamp(
            previous = seen,
            current = mapOf("skip_intro_enabled" to encoded("boolean", JsonPrimitive(true))),
            nowMs = 500
        )
        assertEquals(1_001L, edited.time("skip_intro_enabled"))
    }

    @Test
    fun `own platform copy only wins settings it changed more recently`() {
        val local = CrossDeviceSettings.State(
            values = mapOf(
                "skip_intro_enabled" to encoded("boolean", JsonPrimitive(true)),
                "stream_auto_play_next_episode_enabled" to encoded("boolean", JsonPrimitive(true))
            ),
            changedAt = mapOf("skip_intro_enabled" to 50L, "stream_auto_play_next_episode_enabled" to 10L)
        )
        val own = CrossDeviceSettings.State(
            values = mapOf(
                "skip_intro_enabled" to encoded("boolean", JsonPrimitive(false)),
                "stream_auto_play_next_episode_enabled" to encoded("boolean", JsonPrimitive(false))
            ),
            changedAt = mapOf("skip_intro_enabled" to 20L, "stream_auto_play_next_episode_enabled" to 40L)
        )
        val (winners, state) = CrossDeviceSettings.resolveOwnCopy(local, own)
        assertEquals(encoded("boolean", JsonPrimitive(true)), winners["skip_intro_enabled"])
        assertEquals(encoded("boolean", JsonPrimitive(false)), winners["stream_auto_play_next_episode_enabled"])
        assertEquals(50L, state.time("skip_intro_enabled"))
        assertEquals(40L, state.time("stream_auto_play_next_episode_enabled"))
    }
}
