@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, ExperimentalEncodingApi::class, ExperimentalUnsignedTypes::class)

package com.nuvio.app.core.security

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.refTo
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreCrypto.CCCrypt
import platform.CoreCrypto.CCHmac
import platform.CoreCrypto.kCCAlgorithmAES
import platform.CoreCrypto.kCCBlockSizeAES128
import platform.CoreCrypto.kCCDecrypt
import platform.CoreCrypto.kCCEncrypt
import platform.CoreCrypto.kCCHmacAlgSHA256
import platform.CoreCrypto.kCCOptionPKCS7Padding
import platform.CoreCrypto.kCCSuccess
import platform.CoreFoundation.*
import platform.Security.*
import platform.posix.size_tVar
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Values are encrypted with AES-256-CBC and authenticated with HMAC-SHA256. Both keys are random,
 * created on first use and kept in the Apple Keychain (never in app storage).
 */
actual object SecretCipher {
    private const val PREFIX = "mws1:"
    private const val SERVICE = "com.meowio.secrets"
    private const val ACCOUNT = "value-key-v1"
    private const val KEY_BYTES = 64

    @Volatile
    private var cachedKey: ByteArray? = null

    actual fun isSealed(stored: String?): Boolean = stored?.startsWith(PREFIX) == true

    actual fun seal(plain: String): String {
        if (plain.isEmpty() || isSealed(plain)) return plain
        val key = key() ?: return plain
        val iv = randomBytes(16) ?: return plain
        val encrypted = aes(encrypt = true, key = key.copyOfRange(0, 32), iv = iv, input = plain.encodeToByteArray())
            ?: return plain
        val mac = hmac(key.copyOfRange(32, 64), iv + encrypted)
        return PREFIX + Base64.encode(iv) + "." + Base64.encode(encrypted) + "." + Base64.encode(mac)
    }

    actual fun open(stored: String?): String? {
        if (stored == null || !isSealed(stored)) return stored
        return runCatching {
            val parts = stored.removePrefix(PREFIX).split('.')
            require(parts.size == 3)
            val iv = Base64.decode(parts[0])
            val encrypted = Base64.decode(parts[1])
            val mac = Base64.decode(parts[2])
            val key = key() ?: return null
            require(iv.size == 16 && encrypted.isNotEmpty())
            require(constantTimeEquals(mac, hmac(key.copyOfRange(32, 64), iv + encrypted)))
            aes(encrypt = false, key = key.copyOfRange(0, 32), iv = iv, input = encrypted)?.decodeToString()
        }.getOrNull()
    }

    private fun key(): ByteArray? {
        cachedKey?.let { return it }
        val existing = readKeychainKey()
        if (existing != null && existing.size == KEY_BYTES) {
            cachedKey = existing
            return existing
        }
        val created = randomBytes(KEY_BYTES) ?: return null
        if (!addKeychainKey(created)) {
            // Another thread may have created it at the same moment; use whatever the Keychain holds.
            return readKeychainKey()?.takeIf { it.size == KEY_BYTES }?.also { cachedKey = it }
        }
        cachedKey = created
        return created
    }

    private inline fun <T> withQuery(block: (CFMutableDictionaryRef) -> T): T? {
        val service = CFStringCreateWithCString(null, SERVICE, kCFStringEncodingUTF8) ?: return null
        val account = CFStringCreateWithCString(null, ACCOUNT, kCFStringEncodingUTF8)
        if (account == null) {
            CFRelease(service)
            return null
        }
        val query = CFDictionaryCreateMutable(null, 0L, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        if (query == null) {
            CFRelease(account)
            CFRelease(service)
            return null
        }
        try {
            CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword)
            CFDictionarySetValue(query, kSecAttrService, service)
            CFDictionarySetValue(query, kSecAttrAccount, account)
            return block(query)
        } finally {
            CFRelease(query)
            CFRelease(account)
            CFRelease(service)
        }
    }

    private fun readKeychainKey(): ByteArray? = withQuery { query ->
        CFDictionarySetValue(query, kSecReturnData, kCFBooleanTrue)
        CFDictionarySetValue(query, kSecMatchLimit, kSecMatchLimitOne)
        memScoped {
            val result = alloc<CFTypeRefVar>()
            val status = SecItemCopyMatching(query, result.ptr)
            if (status != errSecSuccess) return@memScoped null
            val data: CFDataRef = result.value?.reinterpret() ?: return@memScoped null
            try {
                val bytes = CFDataGetBytePtr(data) ?: return@memScoped null
                ByteArray(CFDataGetLength(data).toInt()) { bytes[it].toByte() }
            } finally {
                CFRelease(data)
            }
        }
    }

    private fun addKeychainKey(bytes: ByteArray): Boolean = withQuery { query ->
        val unsigned = bytes.toUByteArray()
        val data = CFDataCreate(null, unsigned.refTo(0), unsigned.size.toLong()) ?: return@withQuery false
        try {
            CFDictionarySetValue(query, kSecValueData, data)
            // Readable after the first unlock so background refreshes work; restored with encrypted backups.
            CFDictionarySetValue(query, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlock)
            SecItemAdd(query, null) == errSecSuccess
        } finally {
            CFRelease(data)
        }
    } ?: false

    private fun randomBytes(count: Int): ByteArray? {
        val bytes = ByteArray(count)
        val status = bytes.usePinned { SecRandomCopyBytes(kSecRandomDefault, count.convert(), it.addressOf(0)) }
        return if (status == 0) bytes else null
    }

    private fun aes(encrypt: Boolean, key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray? = memScoped {
        if (input.isEmpty()) return null
        val output = ByteArray(input.size + kCCBlockSizeAES128.toInt())
        val moved = alloc<size_tVar>()
        val status = key.usePinned { k ->
            iv.usePinned { v ->
                input.usePinned { i ->
                    output.usePinned { o ->
                        CCCrypt(
                            (if (encrypt) kCCEncrypt else kCCDecrypt).convert(),
                            kCCAlgorithmAES.convert(),
                            kCCOptionPKCS7Padding.convert(),
                            k.addressOf(0),
                            key.size.convert(),
                            v.addressOf(0),
                            i.addressOf(0),
                            input.size.convert(),
                            o.addressOf(0),
                            output.size.convert(),
                            moved.ptr
                        )
                    }
                }
            }
        }
        if (status.toInt() != kCCSuccess.toInt()) return null
        output.copyOf(moved.value.toInt())
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = ByteArray(32)
        key.usePinned { k ->
            data.usePinned { d ->
                mac.usePinned { m ->
                    CCHmac(
                        kCCHmacAlgSHA256.convert(),
                        k.addressOf(0),
                        key.size.convert(),
                        d.addressOf(0),
                        data.size.convert(),
                        m.addressOf(0)
                    )
                }
            }
        }
        return mac
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (index in a.indices) diff = diff or (a[index].toInt() xor b[index].toInt())
        return diff == 0
    }
}
