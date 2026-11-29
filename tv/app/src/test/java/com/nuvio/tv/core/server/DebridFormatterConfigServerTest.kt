package com.nuvio.tv.core.server

import com.google.gson.Gson
import com.nuvio.tv.domain.model.DebridStreamPreferences
import com.nuvio.tv.domain.model.DebridStreamQuality
import com.nuvio.tv.domain.model.DebridStreamResolution
import fi.iki.elonen.NanoHTTPD
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets

class DebridFormatterConfigServerTest {
    @Test
    fun `saves formatter templates as utf8 json`() {
        var saved: DebridFormatterSettings? = null
        val server = DebridFormatterConfigServer(
            currentSettingsProvider = {
                DebridFormatterSettings(
                    nameTemplate = "",
                    descriptionTemplate = ""
                )
            },
            onSettingsChanged = { saved = it }
        )
        val body = Gson().toJson(
            mapOf(
                "nameTemplate" to "🔥4K UHD ☁️",
                "descriptionTemplate" to "🍿 Loki ⚡Ready 🗣️",
                "streamPreferences" to DebridStreamPreferences(
                    maxResults = 10,
                    requiredResolutions = listOf(DebridStreamResolution.P2160),
                    excludedQualities = listOf(DebridStreamQuality.CAM)
                )
            )
        )

        val response = server.serve(FakePostSession(body, pin = server.pinGuard.pin))

        assertEquals(NanoHTTPD.Response.Status.OK, response.status)
        assertEquals("🔥4K UHD ☁️", saved?.nameTemplate)
        assertEquals("🍿 Loki ⚡Ready 🗣️", saved?.descriptionTemplate)
        assertEquals(10, saved?.streamPreferences?.maxResults)
        assertEquals(listOf(DebridStreamResolution.P2160), saved?.streamPreferences?.requiredResolutions)
        assertEquals(listOf(DebridStreamQuality.CAM), saved?.streamPreferences?.excludedQualities)
    }

    @Test
    fun `saves blank formatter templates for original stream formatting`() {
        var saved: DebridFormatterSettings? = null
        val server = DebridFormatterConfigServer(
            currentSettingsProvider = {
                DebridFormatterSettings(
                    nameTemplate = "{stream.resolution}",
                    descriptionTemplate = "{stream.filename}"
                )
            },
            onSettingsChanged = { saved = it }
        )
        val body = Gson().toJson(
            mapOf(
                "nameTemplate" to "",
                "descriptionTemplate" to ""
            )
        )

        val response = server.serve(FakePostSession(body, pin = server.pinGuard.pin))

        assertEquals(NanoHTTPD.Response.Status.OK, response.status)
        assertEquals("", saved?.nameTemplate)
        assertEquals("", saved?.descriptionTemplate)
    }

    @Test
    fun `refuses api calls without the right pin and locks after too many wrong ones`() {
        var saved: DebridFormatterSettings? = null
        val server = DebridFormatterConfigServer(
            currentSettingsProvider = { DebridFormatterSettings(nameTemplate = "", descriptionTemplate = "") },
            onSettingsChanged = { saved = it }
        )
        val body = Gson().toJson(mapOf("nameTemplate" to "x", "descriptionTemplate" to "y"))

        assertEquals(NanoHTTPD.Response.Status.UNAUTHORIZED, server.serve(FakePostSession(body)).status)
        val wrongPin = if (server.pinGuard.pin == "123456") "654321" else "123456"
        repeat(10) {
            assertEquals(NanoHTTPD.Response.Status.UNAUTHORIZED, server.serve(FakePostSession(body, pin = wrongPin)).status)
        }
        assertEquals(
            NanoHTTPD.Response.Status.FORBIDDEN,
            server.serve(FakePostSession(body, pin = server.pinGuard.pin)).status
        )
        assertEquals(null, saved)
    }

    private class FakePostSession(
        body: String,
        private val uri: String = "/api/settings",
        private val pin: String? = null
    ) : NanoHTTPD.IHTTPSession {
        private val bytes = body.toByteArray(StandardCharsets.UTF_8)

        override fun execute() = Unit
        override fun getCookies(): NanoHTTPD.CookieHandler? = null
        override fun getHeaders(): Map<String, String> = mapOf(
            "content-length" to bytes.size.toString(),
            "content-type" to "application/json; charset=utf-8"
        ) + listOfNotNull(pin?.let { LocalServerPinGuard.HEADER to it })
        override fun getInputStream(): InputStream = ByteArrayInputStream(bytes)
        override fun getMethod(): NanoHTTPD.Method = NanoHTTPD.Method.POST
        override fun getParms(): Map<String, String> = emptyMap()
        override fun getParameters(): Map<String, List<String>> = emptyMap()
        override fun getQueryParameterString(): String? = null
        override fun getUri(): String = uri
        override fun parseBody(files: MutableMap<String, String>) {
            error("parseBody should not be used")
        }
        override fun getRemoteIpAddress(): String = "127.0.0.1"
        override fun getRemoteHostName(): String = "localhost"
    }
}
