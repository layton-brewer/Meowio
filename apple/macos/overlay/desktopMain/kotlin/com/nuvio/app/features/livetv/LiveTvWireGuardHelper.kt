package com.nuvio.app.features.livetv

import com.nuvio.app.core.storage.DesktopStorage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The Live TV VPN on Mac and Windows. WireGuard runs in a small helper program shipped inside the
 * app (native/livetv-vpn, the same engine as the phone and TV apps). It runs on a private network
 * stack, needs no driver or administrator rights, and never becomes a system VPN: it is reachable
 * only as a password-protected proxy on 127.0.0.1, which only the Live TV relay uses.
 */
internal object LiveTvWireGuardHelper {
    private val resourceDir: String? by lazy {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val cpu = if (arch.contains("aarch64") || arch.contains("arm64")) "arm64" else "x86_64"
        when {
            os.contains("win") -> "windows-x86_64"
            os.contains("mac") -> "macos-$cpu"
            else -> null
        }
    }

    private val resourceName: String?
        get() = resourceDir?.let { "/livetv-vpn/$it/meowio-vpn" + if (it.startsWith("windows")) ".exe" else "" }

    @Volatile
    private var extracted: File? = null

    /**
     * The helper written out next to the app's data, or null when this build does not include it.
     * Each build's helper gets its own file name (from its content), so a copy still running from an
     * older app version never has to be replaced; Windows refuses to overwrite a running .exe. A
     * failure is not remembered, so the next call tries again.
     */
    private val executable: File?
        get() = extracted ?: synchronized(this) { extracted ?: extractHelper()?.also { extracted = it } }

    private fun extractHelper(): File? {
        val name = resourceName ?: return null
        val stream = LiveTvWireGuardHelper::class.java.getResourceAsStream(name) ?: return null
        return runCatching {
            stream.use { input ->
                val dir = DesktopStorage.rootDir.resolve("livetv-vpn").also { Files.createDirectories(it) }
                val bytes = input.readBytes()
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .take(8).joinToString("") { "%02x".format(it) }
                val base = name.substringAfterLast('/')
                val fileName = base.substringBeforeLast(".exe") + "-" + digest + (if (base.endsWith(".exe")) ".exe" else "")
                val target = dir.resolve(fileName)
                if (!Files.exists(target) || Files.size(target) != bytes.size.toLong()) {
                    val temp = Files.createTempFile(dir, "helper", ".tmp")
                    Files.write(temp, bytes)
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                }
                // Best effort: older helpers go once nothing runs them (a running one cannot be deleted on Windows).
                runCatching {
                    Files.list(dir).use { files ->
                        files.filter { it != target && it.fileName.toString().startsWith("meowio-vpn") }
                            .forEach { runCatching { Files.deleteIfExists(it) } }
                    }
                }
                target.toFile().apply { setExecutable(true) }
            }
        }.getOrNull()
    }

    val available: Boolean get() = executable != null

    /** Null when [text] is a WireGuard file the Live TV VPN can use, otherwise the reason it cannot. */
    fun problem(text: String): String? {
        val exe = executable ?: return "WireGuard is not included in this build. Use an HTTP proxy instead."
        return try {
            val process = ProcessBuilder(exe.path, "check").redirectErrorStream(true).start()
            process.outputStream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            // Read on another thread: reading to the end blocks until the helper exits, so the
            // timeout below would never apply to a helper that hangs.
            val reading = CompletableFuture.supplyAsync { process.inputStream.bufferedReader(Charsets.UTF_8).readText() }
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return "The WireGuard check did not finish."
            }
            val output = runCatching { reading.get(2, TimeUnit.SECONDS) }.getOrDefault("").trim()
            if (process.exitValue() == 0) null else output.ifBlank { "WireGuard configuration is invalid." }
        } catch (e: IOException) {
            "WireGuard could not be checked on this computer."
        }
    }

    /** Starts the helper with [config]; it stays up until [LiveTvRelay.Tunnel.close] is called. */
    @Throws(IOException::class)
    fun start(config: String, protectHttps: Boolean): LiveTvRelay.Tunnel {
        val exe = executable ?: throw IOException("WireGuard is not included in this build.")
        val secret = ByteArray(24).also(SecureRandom()::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret)
        val process = ProcessBuilder(exe.path, "run").redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val request = buildJsonObject {
            put("config", config)
            put("protectHttps", protectHttps)
            put("token", token)
        }
        process.outputStream.apply {
            write((request.toString() + "\n").toByteArray(Charsets.UTF_8))
            flush()
        }
        val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
        val line = try {
            val future = CompletableFuture.supplyAsync { reader.readLine() }
            future.get(30, TimeUnit.SECONDS)
        } catch (e: Exception) {
            process.destroyForcibly()
            throw IOException("The Live TV VPN could not connect.")
        }
        val reply = runCatching { Json.parseToJsonElement(line ?: "") as? JsonObject }.getOrNull()
        val port = reply?.get("port")?.jsonPrimitive?.int
        if (port == null || port <= 0) {
            process.destroyForcibly()
            val reason = reply?.get("error")?.jsonPrimitive?.content
            throw IOException(reason?.takeIf { it.isNotBlank() } ?: "The Live TV VPN could not connect.")
        }
        return LiveTvRelay.Tunnel(
            proxy = LiveProxy("127.0.0.1", port, "nuvio", token),
            close = {
                runCatching {
                    process.outputStream.write("quit\n".toByteArray())
                    process.outputStream.flush()
                    process.outputStream.close()
                }
                if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
            },
        )
    }
}
