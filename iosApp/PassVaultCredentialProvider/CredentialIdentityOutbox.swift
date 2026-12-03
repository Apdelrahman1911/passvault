import AuthenticationServices
import Foundation

// Encode inside an encrypted host DB row. The host calls the mutators on the row in
// the *same transaction* as the associated vault edit. A separate file cannot do this.
struct IdentityOutboxState: Codable {
    private(set) var optedIn = Set<UUID>()
    private(set) var desired: [UUID: [String: ProviderIdentity]] = [:]
    private(set) var acknowledged: [String: ProviderIdentity] = [:]
    private(set) var revision = UUID()
    private(set) var needsReplacement = true
    private(set) var inFlight = false

    mutating func setOptIn(_ enabled: Bool, vault: UUID, snapshot: [ProviderIdentity] = []) {
        if enabled {
            optedIn.insert(vault)
            desired[vault] = snapshot.reduce(into: [:]) { $0[$1.id] = $1 }
        } else {
            optedIn.remove(vault)
            desired.removeValue(forKey: vault)
        }
        // Full replacement also purges unknown identities from a prior installation.
        acknowledged.removeAll()
        needsReplacement = true
        revision = UUID()
    }

    mutating func save(_ identity: ProviderIdentity, vault: UUID) {
        guard optedIn.contains(vault) else { return }
        desired[vault, default: [:]][identity.id] = identity
        revision = UUID()
    }

    mutating func delete(id: String, vault: UUID) {
        if desired[vault]?.removeValue(forKey: id) != nil { revision = UUID() }
    }

    mutating func begin(incremental: Bool) throws -> IdentityBatch? {
        var target: [String: ProviderIdentity] = [:]
        for vault in optedIn {
            for (id, identity) in desired[vault] ?? [:] {
                guard target.updateValue(identity, forKey: id) == nil else { throw ProviderFailure.staleIdentity }
            }
        }
        guard inFlight || needsReplacement || target != acknowledged else { return nil }
        let replace = inFlight || needsReplacement || !incremental
        inFlight = true
        return IdentityBatch(revision: revision, replace: replace, target: target,
                             removed: acknowledged.values.filter { target[$0.id] != $0 },
                             added: target.values.filter { acknowledged[$0.id] != $0 })
    }

    mutating func requestRebuild() {
        needsReplacement = true
        revision = UUID()
    }

    mutating func finish(_ batch: IdentityBatch) {
        inFlight = false
        needsReplacement = revision != batch.revision
        acknowledged = needsReplacement ? [:] : batch.target
    }
}

struct IdentityBatch {
    let revision: UUID
    let replace: Bool
    let target: [String: ProviderIdentity]
    let removed: [ProviderIdentity]
    let added: [ProviderIdentity]
}

// Exactly one host worker. The facade commits the mutation before returning its result.
protocol IdentityOutboxDatabase {
    func transaction<T>(_ body: (inout IdentityOutboxState) throws -> T) throws -> T
}

// Host facade maps this row to its versioned encrypted metadata table. A missing row
// means first use. Authentication, decoding and I/O errors must propagate.
protocol VaultOutboxRow {
    func read() throws -> Data?
    func write(_ bytes: Data) throws
}

protocol VaultOutboxTransactions {
    func withWriteTransaction<T>(_ body: (VaultOutboxRow) throws -> T) throws -> T
}

struct TransactionalIdentityOutbox: IdentityOutboxDatabase {
    let vault: VaultOutboxTransactions

    // Use this overload inside a caller's already-open credential mutation transaction.
    static func update<T>(row: VaultOutboxRow, _ body: (inout IdentityOutboxState) throws -> T) throws -> T {
        var state = try row.read().map { try JSONDecoder().decode(IdentityOutboxState.self, from: $0) }
            ?? IdentityOutboxState()
        let result = try body(&state)
        try row.write(JSONEncoder().encode(state))
        return result
    }

    func transaction<T>(_ body: (inout IdentityOutboxState) throws -> T) throws -> T {
        try vault.withWriteTransaction { try Self.update(row: $0, body) }
    }
}

extension ProviderIdentity {
    func systemIdentity() throws -> any ASCredentialIdentity {
        switch kind {
        case .password:
            return ASPasswordCredentialIdentity(serviceIdentifier: service.identifier, user: label, recordIdentifier: id)
        case .code:
            return ASOneTimeCodeCredentialIdentity(serviceIdentifier: service.identifier, label: label, recordIdentifier: id)
        case .passkey:
            guard service.kind == .domain, let credentialID, let userHandle else { throw ProviderFailure.staleIdentity }
            return ASPasskeyCredentialIdentity(relyingPartyIdentifier: service.value, userName: label,
                                              credentialID: credentialID, userHandle: userHandle, recordIdentifier: id)
        }
    }
}

@MainActor
protocol ProviderSuggestionStore {
    func capabilities() async -> (enabled: Bool, incremental: Bool)
    func deliver(_ batch: IdentityBatch) async throws
}

@MainActor
final class CredentialIdentityOutbox {
    private var draining = false
    private let database: IdentityOutboxDatabase
    private let store: ProviderSuggestionStore

    init(database: IdentityOutboxDatabase, store: ProviderSuggestionStore) {
        self.database = database
        self.store = store
    }

    convenience init(database: IdentityOutboxDatabase) {
        self.init(database: database, store: SystemSuggestionStore())
    }

    func drain() async throws {
        guard !draining else { return }
        draining = true
        defer { draining = false }
        let capabilities = await store.capabilities()
        guard capabilities.enabled else {
            try database.transaction { $0.requestRebuild() }
            return
        }
        while let batch = try database.transaction({ try $0.begin(incremental: capabilities.incremental) }) {
            try await store.deliver(batch)
            try database.transaction { $0.finish(batch) }
        }
    }
}

@MainActor
struct SystemSuggestionStore: ProviderSuggestionStore {
    private let store = ASCredentialIdentityStore.shared

    func capabilities() async -> (enabled: Bool, incremental: Bool) {
        await withCheckedContinuation { continuation in
            store.getState { state in
                continuation.resume(returning: (state.isEnabled, state.supportsIncrementalUpdates))
            }
        }
    }

    func deliver(_ batch: IdentityBatch) async throws {
        if batch.replace {
            let all = try batch.target.values.map { try $0.systemIdentity() }
            try await apply { store.replaceCredentialIdentities(all, completion: $0) }
        } else {
            let removed = try batch.removed.map { try $0.systemIdentity() }
            let added = try batch.added.map { try $0.systemIdentity() }
            if !removed.isEmpty { try await apply { store.removeCredentialIdentities(removed, completion: $0) } }
            if !added.isEmpty { try await apply { store.saveCredentialIdentities(added, completion: $0) } }
        }
    }

    private func apply(_ operation: (@escaping (Bool, Error?) -> Void) -> Void) async throws {
        try await withCheckedThrowingContinuation { (reply: CheckedContinuation<Void, Error>) in
            operation { ok, error in
                if ok { reply.resume() } else { reply.resume(throwing: error ?? ProviderFailure.interactionRequired) }
            }
        }
    }
}
