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
}
