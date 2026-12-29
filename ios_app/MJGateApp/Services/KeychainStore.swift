import Foundation
import Security

/// Keychain wrapper storing device keys & sensitive tokens with
/// kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly. Never logs secret values.
final class KeychainStore: @unchecked Sendable {
    static let shared = KeychainStore()
    private let service = "com.mjgate.keychain.v1"
    private let lock = NSLock()

    private init() {}

    enum ReadResult {
        case found(String)
        case notFound
        case failed(OSStatus)
    }

    func getStringResult(account: String) -> ReadResult {
        lock.lock()
        defer { lock.unlock() }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound {
            return .notFound
        }
        guard status == errSecSuccess,
              let data = result as? Data,
              let str = String(data: data, encoding: .utf8) else {
            return .failed(status)
        }
        return .found(str)
    }

    func getString(account: String) -> String? {
        switch getStringResult(account: account) {
        case .found(let value): return value
        case .notFound, .failed: return nil
        }
    }

    @discardableResult
    func setString(_ value: String, account: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let data = Data(value.utf8)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        let attributes: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        ]
        let updateStatus = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if updateStatus == errSecSuccess {
            return true
        }
        guard updateStatus == errSecItemNotFound else {
            return false
        }
        var addQuery = query
        addQuery[kSecValueData as String] = data
        addQuery[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
        return addStatus == errSecSuccess
    }

    func remove(account: String) {
        lock.lock()
        defer { lock.unlock() }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        SecItemDelete(query as CFDictionary)
    }
}
