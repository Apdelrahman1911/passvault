import Darwin
import Foundation

struct ReadyMarker: Codable, Equatable {
    let version: Int
    let schema: Int
    let vault: UUID
    let cutover: UUID
    var generation: UInt64
}

// One directory/DB for the migrated active vault. A replacement gets a fresh cutover UUID.
struct SharedContainerMigrationCoordinator {
    let layout: ProviderLayout
    let schema: Int

    private func locked<T>(hostSetup: Bool = false, exclusive: Bool, _ body: () throws -> T) throws -> T {
        if hostSetup {
            try FileManager.default.createDirectory(at: layout.directory, withIntermediateDirectories: true,
                                                    attributes: [.protectionKey: FileProtectionType.complete])
            try ProviderLayout.protect(layout.directory)
        }
        let flags = (hostSetup ? O_CREAT | O_RDWR : O_RDONLY) | O_CLOEXEC | O_NOFOLLOW
        let fd = open(layout.lock.path, flags, S_IRUSR | S_IWUSR)
        guard fd >= 0 else { throw ProviderFailure.interactionRequired }
        defer { Darwin.close(fd) }
        // A suspended owner must never hang AutoFill.
        guard flock(fd, (exclusive ? LOCK_EX : LOCK_SH) | LOCK_NB) == 0 else {
            throw ProviderFailure.interactionRequired
        }
        if hostSetup { try ProviderLayout.protect(layout.lock) }
        return try body()
    }

    private func readMarker() throws -> ReadyMarker {
        do {
            try ProviderLayout.verify(layout.marker)
            let marker = try JSONDecoder().decode(ReadyMarker.self, from: Data(contentsOf: layout.marker))
            guard marker.version == 1, marker.schema == schema else { throw ProviderFailure.interactionRequired }
            return marker
        } catch { throw ProviderFailure.interactionRequired }
    }

    func withReady<T>(expected: ReadyMarker? = nil, exclusive: Bool = false,
                      _ body: (ReadyMarker) throws -> T) throws -> T {
        try locked(exclusive: exclusive) {
            let current = try readMarker()
            guard expected == nil || expected == current else { throw ProviderFailure.interactionRequired }
            try layout.verifyDatabase()
            return try body(current)
        }
    }

    private func publish(_ marker: ReadyMarker) throws {
        let staged = layout.directory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: staged) }
        try JSONEncoder().encode(marker).write(to: staged, options: .completeFileProtection)
        try ProviderLayout.protect(staged)
        guard rename(staged.path, layout.marker.path) == 0 else { throw ProviderFailure.interactionRequired }
    }

    // Host owns the quiesce/checkpoint, snapshot verification and migration transaction.
    // Never replace an existing but unreadable marker with a new authority.
    func hostCutover(vault: UUID, migrateAndVerify: () throws -> Void) throws {
        try locked(hostSetup: true, exclusive: true) {
            if try FileManager.default.contentsOfDirectory(atPath: layout.directory.path)
                .contains(layout.marker.lastPathComponent) {
                try layout.verifyDatabase()
                guard try readMarker().vault == vault else { throw ProviderFailure.interactionRequired }
                return
            }
            try migrateAndVerify()
            try layout.verifyDatabase()
            try publish(ReadyMarker(version: 1, schema: schema, vault: vault, cutover: UUID(), generation: 0))
        }
    }

    func hostRevoke(vault: UUID) throws {
        try locked(exclusive: true) {
            let current = try readMarker()
            guard current.vault == vault, current.generation < UInt64.max else {
                throw ProviderFailure.interactionRequired
            }
            var next = current
            next.generation += 1
            try publish(next)
        }
    }
}
