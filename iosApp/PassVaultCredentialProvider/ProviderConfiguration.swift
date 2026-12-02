import Foundation

enum ProviderFailure: Error, Equatable {
    case interactionRequired, staleIdentity, userCanceled, excludedCredential, unsupported
}

enum ProviderConfiguration: CaseIterable {
    case debug, release

    var hostID: String { self == .debug ? "com.passvault.ios.debug" : "com.passvault.ios" }
    var bundleID: String { hostID + ".CredentialProvider" }
    var groupID: String { "group." + hostID + ".provider" }

    func keychainGroup(prefix: String) throws -> String {
        guard !prefix.isEmpty, prefix.hasSuffix("."), !prefix.contains("$") else {
            throw ProviderFailure.interactionRequired
        }
        return prefix + hostID + ".provider"
    }

    static func current(bundle: Bundle = .main) throws -> Self {
        guard let config = allCases.first(where: { $0.bundleID == bundle.bundleIdentifier }) else {
            throw ProviderFailure.interactionRequired
        }
        return config
    }

    func layout() throws -> ProviderLayout {
        guard let group = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: groupID) else {
            throw ProviderFailure.interactionRequired
        }
        return ProviderLayout(directory: group.appendingPathComponent("Provider", isDirectory: true))
    }
}

struct ProviderLayout {
    let directory: URL
    var database: URL { directory.appendingPathComponent("passvault.db") }
    var lock: URL { directory.appendingPathComponent("provider.lock") }
    var marker: URL { directory.appendingPathComponent("ready-v1.json") }

    static func protect(_ url: URL) throws {
        try FileManager.default.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: url.path)
        var mutableURL = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try mutableURL.setResourceValues(values)
        try verify(url)
    }

    static func verify(_ url: URL) throws {
        let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
        let values = try URL(fileURLWithPath: url.path).resourceValues(forKeys: [.isExcludedFromBackupKey])
        guard attributes[.type] as? FileAttributeType != .typeSymbolicLink,
              attributes[.protectionKey] as? FileProtectionType == .complete,
              values.isExcludedFromBackup == true else { throw ProviderFailure.interactionRequired }
    }

    func verifyDatabase() throws {
        try Self.verify(directory)
        try Self.verify(database)
        // Enumerate so permission errors cannot look like missing sidecars.
        let files = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        let names = ["passvault.db-shm", "passvault.db-wal", "passvault.db-journal"]
        for url in files where names.contains(url.lastPathComponent) { try Self.verify(url) }
    }
}
