package com.nuvio.app.core.diagnostics

import io.sentry.Breadcrumb
import io.sentry.SentryEvent
import okhttp3.HttpUrl

/**
 * Keeps secrets out of crash reports. Stremio add-on URLs carry debrid and API keys in their
 * path (for example `/realdebrid=KEY/stream/...` or a base64 config), and debrid download links
 * carry a token in the path, so only the scheme and host of a URL ever leave the device.
 */
internal object SentryUrlScrubber {
    private val urlPattern = Regex("""\b([a-zA-Z][a-zA-Z0-9+.-]*)://([^/\s"'<>?#]+)[^\s"'<>]*""")

    fun origin(url: HttpUrl): String {
        val defaultPort = HttpUrl.defaultPort(url.scheme)
        val port = if (url.port != defaultPort) ":${url.port}" else ""
        return "${url.scheme}://${url.host}$port"
    }

    /** Replaces every URL in [text] with its scheme and host. */
    fun redact(text: String): String =
        urlPattern.replace(text) { match ->
            val scheme = match.groupValues[1]
            val authority = match.groupValues[2].substringAfterLast('@')
            val hadMore = match.value.length > scheme.length + 3 + match.groupValues[2].length
            if (hadMore) "$scheme://$authority/[redacted]" else "$scheme://$authority"
        }

    fun scrub(breadcrumb: Breadcrumb): Breadcrumb {
        breadcrumb.message?.let { breadcrumb.message = redact(it) }
        breadcrumb.removeData("path")
        val data = breadcrumb.data
        for (key in data.keys.toList()) {
            val value = data[key]
            if (value is String) breadcrumb.setData(key, redact(value))
        }
        return breadcrumb
    }

    fun scrub(event: SentryEvent) {
        event.message?.let { message ->
            message.formatted?.let { message.formatted = redact(it) }
            message.message?.let { message.message = redact(it) }
        }
        event.exceptions?.forEach { exception ->
            exception.value?.let { exception.value = redact(it) }
        }
        event.breadcrumbs?.forEach { scrub(it) }
    }
}
