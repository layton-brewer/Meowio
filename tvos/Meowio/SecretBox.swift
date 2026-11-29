import CryptoKit
import Foundation
import Security

/// Encrypts sign-in tokens and API keys before they are saved, with a key kept in the Apple Keychain.
///
/// Sealed values carry a prefix, so plain values saved by older versions are still read as they are
/// and are sealed the first time they are read. Nobody is signed out by the update. If the Keychain
/// cannot be used, values are saved as before so sign-in keeps working.
enum SecretBox {
    private static let prefix = "mws1:"
    private static let service = "com.meowio.secrets"
    private static let account = "value-key-v1"
    private static let lock = NSLock()
    private static var cachedKey: SymmetricKey?

    static func isSealed(_ stored: String?) -> Bool { stored?.hasPrefix(prefix) == true }

    private static let fingerprintPrefix = "sha256:"

    /// A one-way SHA-256 fingerprint of a key, for remembering which key was seen without keeping it.
    /// An empty value stays empty.
    static func fingerprint(_ plain: String) -> String {
        guard !plain.isEmpty, !isFingerprint(plain) else { return plain }
        let digest = SHA256.hash(data: Data(plain.utf8))
        return fingerprintPrefix + digest.map { String(format: "%02x", $0) }.joined()
    }

    static func isFingerprint(_ value: String?) -> Bool { value?.hasPrefix(fingerprintPrefix) == true }

    static func seal(_ plain: String) -> String {
        guard !plain.isEmpty, !isSealed(plain), let key = key(),
              let box = try? AES.GCM.seal(Data(plain.utf8), using: key),
              let combined = box.combined else { return plain }
        return prefix + combined.base64EncodedString()
    }

    /// The plain value; a sealed value this device can no longer open reads as nil (sign in again).
    static func open(_ stored: String?) -> String? {
        guard let stored else { return nil }
        guard isSealed(stored) else { return stored }
        guard let data = Data(base64Encoded: String(stored.dropFirst(prefix.count))),
              let key = key(),
              let box = try? AES.GCM.SealedBox(combined: data),
              let plain = try? AES.GCM.open(box, using: key) else { return nil }
        return String(data: plain, encoding: .utf8)
    }

    private static func key() -> SymmetricKey? {
        lock.lock(); defer { lock.unlock() }
        if let cachedKey { return cachedKey }
        if let data = readKeychain(), data.count == 32 {
            cachedKey = SymmetricKey(data: data)
            return cachedKey
        }
        let fresh = SymmetricKey(size: .bits256)
        let bytes = fresh.withUnsafeBytes { Data($0) }
        if addKeychain(bytes) {
            cachedKey = fresh
            return fresh
        }
        // Someone else saved one first, or the Keychain is unavailable.
        if let data = readKeychain(), data.count == 32 {
            cachedKey = SymmetricKey(data: data)
            return cachedKey
        }
        return nil
    }

    private static func baseQuery() -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: service,
         kSecAttrAccount as String: account]
    }

    private static func readKeychain() -> Data? {
        var query = baseQuery()
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: AnyObject?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess else { return nil }
        return result as? Data
    }

    private static func addKeychain(_ data: Data) -> Bool {
        var query = baseQuery()
        query[kSecValueData as String] = data
        query[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlock
        return SecItemAdd(query as CFDictionary, nil) == errSecSuccess
    }
}

extension UserDefaults {
    /// Reads a saved secret. A plain value from an older version is sealed on the spot.
    func secret(forKey key: String) -> String? {
        guard let stored = string(forKey: key) else { return nil }
        if SecretBox.isSealed(stored) { return SecretBox.open(stored) }
        if !stored.isEmpty {
            let sealed = SecretBox.seal(stored)
            if SecretBox.isSealed(sealed), SecretBox.open(sealed) == stored { set(sealed, forKey: key) }
        }
        return stored
    }

    /// Saves a secret sealed; nil removes it.
    func setSecret(_ value: String?, forKey key: String) {
        guard let value else { removeObject(forKey: key); return }
        set(SecretBox.seal(value), forKey: key)
    }
}
