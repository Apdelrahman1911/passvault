import AuthenticationServices
import Foundation
import LocalAuthentication
import Security

struct ProviderService: Codable, Hashable {
    enum Kind: String, Codable { case domain, url }
    let kind: Kind
    let value: String

    init(kind: Kind, value: String) {
        self.kind = kind
        self.value = value
    }

    init?(_ identifier: ASCredentialServiceIdentifier) {
        switch identifier.type {
        case .domain: kind = .domain
        case .URL: kind = .url
        default: return nil
        }
        value = identifier.identifier
        guard !value.isEmpty else { return nil }
    }

    var identifier: ASCredentialServiceIdentifier {
        ASCredentialServiceIdentifier(identifier: value, type: kind == .domain ? .domain : .URL)
    }
}

enum CredentialKind: String, Codable { case password, passkey, code }

// Public suggestion metadata only. id is globally unique, opaque and never reused.
struct ProviderIdentity: Codable, Equatable, Identifiable {
    let id: String
    let kind: CredentialKind
    let service: ProviderService
    let label: String
    var credentialID: Data?
    var userHandle: Data?
}

struct AssertionInput {
    let rp: String
    let hash: Data
    let allowed: [Data]

    init(rp: String, hash: Data, allowed: [Data]) throws {
        guard !rp.isEmpty, hash.count == 32 else { throw ProviderFailure.unsupported }
        self.rp = rp
        self.hash = hash
        self.allowed = allowed
    }
}

struct RegistrationInput {
    let rp: String
    let label: String
    let userHandle: Data
    let hash: Data
    let algorithms: [Int]
    let excluded: [Data]

    func selectAlgorithm(supported: Set<Int>) throws -> Int {
        guard !rp.isEmpty, hash.count == 32, (1...64).contains(userHandle.count),
              let first = algorithms.first(where: supported.contains) else { throw ProviderFailure.unsupported }
        return first
    }
}

struct ProviderQuery {
    let kind: CredentialKind
    let services: [ProviderService]
    var assertion: AssertionInput?
    var selected: ProviderIdentity?

    func permits(_ identity: ProviderIdentity) -> Bool {
        guard !identity.id.isEmpty, identity.kind == kind, selected == nil || selected == identity else { return false }
        if let assertion {
            guard identity.service == ProviderService(kind: .domain, value: assertion.rp),
                  let credentialID = identity.credentialID, !credentialID.isEmpty,
                  let user = identity.userHandle, (1...64).contains(user.count) else { return false }
            return assertion.allowed.isEmpty || assertion.allowed.contains(credentialID)
        }
        return services.contains(identity.service)
    }
}

struct SignedAssertion {
    let authenticatorData: Data
    let signature: Data
}

struct CommittedRegistration {
    let credentialID: Data
    let attestationObject: Data
}

enum ProviderUnlockMethod { case masterPassword, biometricKey }

// Implemented by the extension-safe facade. Opening must disable schema creation/migrations.
// Validate vault authentication metadata before returning a lease. Failure wipes partial keys.
protocol ProviderVaultBackend {
    var schema: Int { get }
    func hasRecord(_ identity: ProviderIdentity, in database: URL, vault: UUID) throws -> Bool
    func unlock(database: URL, vault: UUID, method: ProviderUnlockMethod, bytes: Data) throws -> ProviderVaultLease
}

protocol ProviderVaultLease: AnyObject {
    var supportedAlgorithms: Set<Int> { get }
    func candidates(_ query: ProviderQuery) throws -> [ProviderIdentity]
    func currentIdentity(id: String) throws -> ProviderIdentity?
    // All resolutions must read and compare the complete identity in the same DB transaction.
    func password(for identity: ProviderIdentity) throws -> String
    func currentCode(for identity: ProviderIdentity) throws -> String
    func sign(_ input: AssertionInput, identity: ProviderIdentity) throws -> SignedAssertion
    // Check excluded IDs, atomically persist key/identity/outbox before returning.
    func register(_ input: RegistrationInput, algorithm: Int) throws -> CommittedRegistration
    func closeAndWipe()
}

struct BiometricKey {
    let group: String
    let vault: UUID

    private var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "PassVault.Provider.VEK.v1",
         kSecAttrAccessGroup as String: group, kSecAttrAccount as String: vault.uuidString,
         kSecAttrSynchronizable as String: false]
    }

    // Called only by the host after master-password verification and explicit opt-in.
    func enroll(_ bytes: Data) throws {
        guard bytes.count == 32, let control = SecAccessControlCreateWithFlags(nil,
            kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly, .biometryCurrentSet, nil) else {
            throw ProviderFailure.interactionRequired
        }
        var item = query
        item[kSecAttrAccessControl as String] = control
        item[kSecValueData as String] = bytes
        let deletion = SecItemDelete(query as CFDictionary)
        guard deletion == errSecSuccess || deletion == errSecItemNotFound,
              SecItemAdd(item as CFDictionary, nil) == errSecSuccess else { throw ProviderFailure.interactionRequired }
    }

    func read(context: LAContext) throws -> Data {
        var item = query
        item[kSecUseAuthenticationContext as String] = context
        item[kSecReturnData as String] = true
        var value: CFTypeRef?
        let status = SecItemCopyMatching(item as CFDictionary, &value)
        if status == errSecUserCanceled { throw ProviderFailure.userCanceled }
        guard status == errSecSuccess, let bytes = value as? Data, bytes.count == 32 else {
            throw ProviderFailure.interactionRequired
        }
        return bytes
    }
}

// The controller owns exactly one of these for a system request. All leases are main-actor isolated.
@MainActor
final class ProviderSession {
    let coordinator: SharedContainerMigrationCoordinator
    let marker: ReadyMarker
    private let backend: ProviderVaultBackend
    private var lease: ProviderVaultLease?
    private var unlocking = false
    private var closed = false
    let context = LAContext()
    private let deadline = ContinuousClock.now.advanced(by: .seconds(30))

    init(backend: ProviderVaultBackend, coordinator: SharedContainerMigrationCoordinator) throws {
        self.backend = backend
        self.coordinator = coordinator
        marker = try coordinator.withReady { $0 }
        context.localizedReason = NSLocalizedString("biometric_reason", comment: "")
        context.touchIDAuthenticationAllowableReuseDuration = 0
    }

    func checkTime() throws {
        guard !closed, ContinuousClock.now < deadline else {
            close()
            throw ProviderFailure.interactionRequired
        }
    }

    func validate() throws {
        try checkTime()
        do { try coordinator.withReady(expected: marker) { _ in return } } catch {
            close()
            throw error
        }
    }

    func unlock(method: ProviderUnlockMethod, source: @escaping () throws -> Data) async throws {
        try checkTime()
        guard !unlocking, lease == nil else { throw ProviderFailure.interactionRequired }
        unlocking = true
        defer { unlocking = false }
        let (coordinator, marker, backend) = (self.coordinator, self.marker, self.backend)
        let opened = try await Task.detached(priority: .userInitiated) {
            var bytes = try source()
            defer { bytes.resetBytes(in: bytes.startIndex..<bytes.endIndex) }
            return try coordinator.withReady(expected: marker) { _ in
                try backend.unlock(database: coordinator.layout.database, vault: marker.vault,
                                   method: method, bytes: bytes)
            }
        }.value
        do { try validate() } catch {
            opened.closeAndWipe()
            throw error
        }
        lease = opened
    }

    // Keep the OS completion inside the lock. Host revocation and release have a defined order.
    func use<T>(writing: Bool = false, _ body: (ProviderVaultLease) throws -> T) throws -> T {
        try checkTime()
        guard let lease else { throw ProviderFailure.interactionRequired }
        do {
            return try coordinator.withReady(expected: marker, exclusive: writing) { _ in
                try checkTime()
                return try body(lease)
            }
        } catch {
            close()
            throw error
        }
    }

    deinit {
        context.invalidate()
        lease?.closeAndWipe()
    }

    func close() {
        closed = true
        context.invalidate()
        lease?.closeAndWipe()
        lease = nil
    }
}

@MainActor
final class RequestCompletion {
    private(set) var finished = false
    func once(_ body: () -> Void) {
        guard !finished else { return }
        finished = true
        body()
    }
}

extension AssertionInput {
    func credential(from result: SignedAssertion, user: Data, id: Data) -> ASPasskeyAssertionCredential {
        ASPasskeyAssertionCredential(userHandle: user, relyingParty: rp, signature: result.signature,
                                     clientDataHash: hash, authenticatorData: result.authenticatorData, credentialID: id)
    }
}

extension RegistrationInput {
    func commit(using lease: ProviderVaultLease) throws -> ASPasskeyRegistrationCredential {
        let algorithm = try selectAlgorithm(supported: lease.supportedAlgorithms)
        let result = try lease.register(self, algorithm: algorithm)
        return ASPasskeyRegistrationCredential(relyingParty: rp, clientDataHash: hash,
                                              credentialID: result.credentialID, attestationObject: result.attestationObject)
    }
}
