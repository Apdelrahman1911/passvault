import AuthenticationServices
import XCTest

// Compile the production Swift files into the test bundle (see IOS_CREDENTIAL_PROVIDER.md).
final class ProviderTests: XCTestCase {
    private let vault = UUID()
    private let service = ProviderService(kind: .domain, value: "example.test")

    private func identity(_ id: String = "opaque-1") -> ProviderIdentity {
        ProviderIdentity(id: id, kind: .password, service: service, label: "Example account")
    }

    func testCredentialPickerPagesWithoutTruncation() {
        let query = ProviderQuery(kind: .password, services: [service])
        for count in [0, 1, 20, 21, 41] {
            let candidates = (0..<count).map { identity("account-\($0)") }
            var results = PickerResults(candidates: candidates, query: query)
            XCTAssertEqual(Array(results.page.items), Array(candidates.prefix(20)))
            XCTAssertEqual(results.page.hasMore, count > 20)
            results.showMore()
            XCTAssertEqual(Array(results.page.items), Array(candidates.prefix(40)))
            results.showMore()
            XCTAssertEqual(Array(results.page.items), candidates)
            XCTAssertFalse(results.page.hasMore)
        }
    }

    func testCredentialPickerSearchesEveryEligibleIdentityAndResetsPagination() {
        let query = ProviderQuery(kind: .password, services: [service])
        let matches = (0..<21).map { identity("account-\($0)") }
        let last = ProviderIdentity(id: "last", kind: .password, service: service, label: "Café")
        let other = ProviderIdentity(id: "other", kind: .password,
            service: .init(kind: .domain, value: "other.example.test"), label: "Café")
        var results = PickerResults(candidates: matches + [last, other], query: query)
        results.showMore()
        results.search = "  CAFE  "
        XCTAssertEqual(Array(results.page.items), [last])
        results.search = "other.example.test"
        XCTAssertTrue(results.page.items.isEmpty)
        results.search = "example.test"
        XCTAssertEqual(results.page.items.count, 20)
        XCTAssertTrue(results.page.hasMore)
    }

    func testCredentialPickerPreservesExactPasskeyRPAndAllowList() throws {
        let allowed = Data([1])
        let query = ProviderQuery(kind: .passkey, services: [], assertion: try AssertionInput(
            rp: service.value, hash: Data(repeating: 0, count: 32), allowed: [allowed]))
        let expected = ProviderIdentity(id: "expected", kind: .passkey, service: service,
            label: "Account", credentialID: allowed, userHandle: allowed)
        let unlisted = ProviderIdentity(id: "unlisted", kind: .passkey, service: service,
            label: "Account", credentialID: Data([2]), userHandle: allowed)
        let subdomain = ProviderIdentity(id: "subdomain", kind: .passkey,
            service: .init(kind: .domain, value: "sub.example.test"), label: "Account",
            credentialID: allowed, userHandle: allowed)
        var results = PickerResults(candidates: [subdomain, expected, unlisted], query: query)
        results.search = "account"
        XCTAssertEqual(Array(results.page.items), [expected])
    }

    func testConfigurationIsolation() throws {
        let release = ProviderConfiguration.release
        let debug = ProviderConfiguration.debug
        XCTAssertEqual(release.bundleID, "com.passvault.ios.CredentialProvider")
        XCTAssertEqual(debug.bundleID, "com.passvault.ios.debug.CredentialProvider")
        XCTAssertEqual(release.groupID, "group.com.passvault.ios.provider")
        XCTAssertEqual(debug.groupID, "group.com.passvault.ios.debug.provider")
        XCTAssertEqual(try release.keychainGroup(prefix: "TEAM."), "TEAM.com.passvault.ios.provider")
        XCTAssertEqual(try debug.keychainGroup(prefix: "TEAM."), "TEAM.com.passvault.ios.debug.provider")
        XCTAssertThrowsError(try debug.keychainGroup(prefix: "$(AppIdentifierPrefix)"))
    }

    private func coordinator() -> SharedContainerMigrationCoordinator {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        return SharedContainerMigrationCoordinator(layout: ProviderLayout(directory: directory), schema: 7)
    }

    private func prepare(_ coordinator: SharedContainerMigrationCoordinator) throws {
        try coordinator.hostCutover(vault: vault) {
            try Data([1]).write(to: coordinator.layout.database, options: .completeFileProtection)
            try ProviderLayout.protect(coordinator.layout.database)
        }
    }

    func testUnmigratedDatabaseIsNeverOpenedOrChanged() throws {
        let c = coordinator()
        XCTAssertThrowsError(try c.withReady { _ in XCTFail("Extension opened a missing DB") }) {
            XCTAssertEqual($0 as? ProviderFailure, .interactionRequired)
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: c.layout.directory.path))
        XCTAssertThrowsError(try c.hostCutover(vault: vault) {
            try Data([42]).write(to: c.layout.database)
            throw ProviderFailure.interactionRequired
        })
        XCTAssertFalse(FileManager.default.fileExists(atPath: c.layout.marker.path))
        XCTAssertThrowsError(try c.withReady { _ in XCTFail("Incomplete cutover accepted") })
        XCTAssertEqual(try Data(contentsOf: c.layout.database), Data([42]))
        try prepare(c)
        try c.hostCutover(vault: vault) { XCTFail("Repeated migration") }
        XCTAssertEqual(try c.withReady { $0.vault }, vault)
    }

    func testReopenRejectsRevokedGenerationAndUnprotectedSidecars() throws {
        let c = coordinator()
        try prepare(c)
        let previous = try c.withReady { $0 }
        try c.hostRevoke(vault: vault)
        let reopened = SharedContainerMigrationCoordinator(layout: c.layout, schema: c.schema)
        XCTAssertThrowsError(try reopened.withReady(expected: previous) { _ in XCTFail("Released after revocation") })
        XCTAssertEqual(try reopened.withReady { $0.generation }, 1)
        for suffix in ["-wal", "-shm", "-journal"] {
            let url = URL(fileURLWithPath: c.layout.database.path + suffix)
            try Data().write(to: url, options: .noFileProtection)
            XCTAssertThrowsError(try reopened.withReady { _ in XCTFail("Accepted unprotected sidecar") })
            try ProviderLayout.protect(url)
            XCTAssertNoThrow(try reopened.withReady { _ in return })
        }
    }

    func testWrongSchemaAndLockContentionFailClosed() throws {
        let c = coordinator()
        try prepare(c)
        let wrong = SharedContainerMigrationCoordinator(layout: c.layout, schema: 8)
        XCTAssertThrowsError(try wrong.withReady { _ in XCTFail() })
        try c.withReady { _ in
            XCTAssertThrowsError(try c.hostRevoke(vault: vault))
        }
    }

    func testStaleIdentityAndServiceChangeRejected() {
        let selected = identity()
        let q = ProviderQuery(kind: .password, services: [service], selected: selected)
        XCTAssertTrue(q.permits(selected))
        XCTAssertFalse(q.permits(identity("another-id")))
        XCTAssertFalse(q.permits(ProviderIdentity(id: selected.id, kind: .password,
            service: .init(kind: .domain, value: "sub.example.test"), label: selected.label)))
        XCTAssertFalse(q.permits(ProviderIdentity(id: selected.id, kind: .code, service: service, label: selected.label)))
    }

    func testOptInIncrementalDeleteAndRemoval() throws {
        var outbox = IdentityOutboxState()
        outbox.save(identity(), vault: vault)
        let initial = try XCTUnwrap(outbox.begin(incremental: true))
        XCTAssertTrue(initial.target.isEmpty)
        outbox.finish(initial)
        outbox.setOptIn(true, vault: vault, snapshot: [identity()])
        let full = try XCTUnwrap(outbox.begin(incremental: true))
        XCTAssertTrue(full.replace)
        XCTAssertEqual(full.target.values.first, identity())
        outbox.finish(full)
        let other = identity("opaque-2")
        outbox.save(other, vault: vault)
        outbox.delete(id: identity().id, vault: vault)
        let delta = try XCTUnwrap(outbox.begin(incremental: true))
        XCTAssertFalse(delta.replace)
        XCTAssertEqual(delta.added, [other])
        XCTAssertEqual(delta.removed, [identity()])
        outbox.finish(delta)
        XCTAssertNil(try outbox.begin(incremental: true))
        outbox.setOptIn(false, vault: vault)
        outbox.save(other, vault: vault)
        let purge = try XCTUnwrap(outbox.begin(incremental: true))
        XCTAssertTrue(purge.replace)
        XCTAssertTrue(purge.target.isEmpty)
    }

    func testCrashReplayAndMutationDuringDelivery() throws {
        var state = IdentityOutboxState()
        state.setOptIn(true, vault: vault, snapshot: [identity()])
        let full = try XCTUnwrap(state.begin(incremental: false))
        state.finish(full)
        state.delete(id: identity().id, vault: vault)
        let delta = try XCTUnwrap(state.begin(incremental: true))
        XCTAssertFalse(delta.replace)
        // Process dies after the OS applied some changes but before the transaction acknowledged delivery.
        var recovered = try JSONDecoder().decode(IdentityOutboxState.self, from: JSONEncoder().encode(state))
        let retry = try XCTUnwrap(recovered.begin(incremental: true))
        XCTAssertTrue(retry.replace)
        XCTAssertTrue(retry.target.isEmpty)
        recovered.save(identity(), vault: vault)
        recovered.finish(retry)
        let last = try XCTUnwrap(recovered.begin(incremental: true))
        XCTAssertTrue(last.replace)
        XCTAssertEqual(last.target.values.first, identity())
        recovered.finish(last)
        recovered.delete(id: identity().id, vault: vault)
        XCTAssertTrue(try XCTUnwrap(recovered.begin(incremental: false)).replace)
    }

    func testPasskeyAllowListAndExactHashContract() throws {
        let hash = Data(0..<32)
        let id = Data([1, 4]), handle = Data([0, 255])
        let assertion = try AssertionInput(rp: service.value, hash: hash, allowed: [id])
        let q = ProviderQuery(kind: .passkey, services: [], assertion: assertion)
        var item = ProviderIdentity(id: "opaque", kind: .passkey, service: service, label: "user",
                                    credentialID: id, userHandle: handle)
        XCTAssertTrue(q.permits(item))
        item.credentialID = Data([2])
        XCTAssertFalse(q.permits(item))
        XCTAssertThrowsError(try AssertionInput(rp: service.value, hash: Data(), allowed: []))
        let result = assertion.credential(from: SignedAssertion(authenticatorData: Data([3]), signature: Data([5])),
                                          user: handle, id: id)
        XCTAssertEqual(result.clientDataHash, hash)
        XCTAssertEqual(result.credentialID, id)
        XCTAssertEqual(result.userHandle, handle)
        XCTAssertEqual(result.relyingParty, service.value)
        XCTAssertEqual(result.authenticatorData, Data([3]))
        XCTAssertEqual(result.signature, Data([5]))
    }

    func testRegistrationRequiresSupportedAlgorithmAndSuccessfulCommit() throws {
        let lease = RegistrationLease()
        let input = RegistrationInput(rp: service.value, label: "user", userHandle: Data([5]),
            hash: Data((0..<32).reversed()), algorithms: [99, -8, -7], excluded: [Data([3])])
        XCTAssertThrowsError(try input.selectAlgorithm(supported: []))
        XCTAssertThrowsError(try input.commit(using: lease))
        lease.canCommit = true
        let result = try input.commit(using: lease)
        XCTAssertEqual(lease.algorithm, -8)
        XCTAssertEqual(lease.input?.hash, input.hash)
        XCTAssertEqual(lease.input?.excluded, input.excluded)
        XCTAssertEqual(result.clientDataHash, input.hash)
        XCTAssertEqual(result.relyingParty, service.value)
        XCTAssertEqual(result.credentialID, Data([4]))
        XCTAssertEqual(result.attestationObject, Data([6]))
    }

    @MainActor
    func testPersistedOutboxRetriesUnacknowledgedStoreCall() async throws {
        let db = TestOutboxStorage()
        let adapter = TransactionalIdentityOutbox(vault: db)
        let store = TestSuggestionStore()
        let worker = CredentialIdentityOutbox(database: adapter, store: store)
        try adapter.transaction { $0.setOptIn(true, vault: vault, snapshot: [identity()]) }
        try await worker.drain()
        XCTAssertTrue(store.batches.isEmpty)
        store.enabled = true
        store.fail = true
        do {
            try await worker.drain()
            XCTFail("Store failure was acknowledged")
        } catch { XCTAssertEqual(error as? ProviderFailure, .interactionRequired) }
        store.fail = false
        let restarted = CredentialIdentityOutbox(database: TransactionalIdentityOutbox(vault: db), store: store)
        try await restarted.drain()
        XCTAssertEqual(store.batches.map { $0.replace }, [true, true])
        try adapter.transaction { $0.delete(id: identity().id, vault: vault) }
        try await restarted.drain()
        XCTAssertEqual(store.batches.last?.removed, [identity()])
        XCTAssertEqual(store.batches.last?.replace, false)
        try await restarted.drain()
        XCTAssertEqual(store.batches.count, 3)
    }

    func testAppleIdentityTypesPreservePublicMetadata() throws {
        let password = try XCTUnwrap(identity().systemIdentity() as? ASPasswordCredentialIdentity)
        XCTAssertEqual(password.recordIdentifier, identity().id)
        XCTAssertEqual(password.serviceIdentifier.identifier, service.value)
        let code = ProviderIdentity(id: "code-id", kind: .code, service: service, label: "OTP")
        XCTAssertEqual(try (code.systemIdentity() as? ASOneTimeCodeCredentialIdentity)?.label, "OTP")
        let key = ProviderIdentity(id: "key-id", kind: .passkey, service: service, label: "Passkey",
                                   credentialID: Data([8]), userHandle: Data([9]))
        let system = try XCTUnwrap(key.systemIdentity() as? ASPasskeyCredentialIdentity)
        XCTAssertEqual(system.relyingPartyIdentifier, service.value)
        XCTAssertEqual(system.credentialID, key.credentialID)
        XCTAssertEqual(system.userHandle, key.userHandle)
    }

    @MainActor
    func testRevokedSessionWipesLeaseBeforeResolution() async throws {
        let c = coordinator()
        try prepare(c)
        let backend = TestVaultBackend()
        let session = try ProviderSession(backend: backend, coordinator: c)
        try await session.unlock(method: .masterPassword) { Data([1]) }
        try c.hostRevoke(vault: vault)
        XCTAssertThrowsError(try session.use { _ in XCTFail("Revoked lease used") })
        XCTAssertEqual(backend.lease.closeCount, 1)
        session.close()
        XCTAssertEqual(backend.lease.closeCount, 1)
    }

    @MainActor
    func testSecondUnlockCannotReplaceActiveLease() async throws {
        let c = coordinator()
        try prepare(c)
        let backend = TestVaultBackend()
        let session = try ProviderSession(backend: backend, coordinator: c)
        try await session.unlock(method: .masterPassword) { Data([1]) }
        do {
            try await session.unlock(method: .masterPassword) {
                XCTFail("Requested secret for an already open session")
                return Data()
            }
            XCTFail("Accepted second unlock")
        } catch {
            XCTAssertEqual(error as? ProviderFailure, .interactionRequired)
        }
        session.close()
        XCTAssertEqual(backend.lease.closeCount, 1)
    }

    @MainActor
    func testCompletionIsSingleEvenWhenReentered() {
        let completion = RequestCompletion()
        var calls = 0
        completion.once {
            calls += 1
            completion.once { XCTFail("Reentrant completion") }
        }
        completion.once { XCTFail("Late completion") }
        XCTAssertEqual(calls, 1)
    }
}

private final class RegistrationLease: ProviderVaultLease {
    let supportedAlgorithms: Set<Int> = [-7, -8]
    var canCommit = false
    var input: RegistrationInput?
    var algorithm: Int?

    func register(_ input: RegistrationInput, algorithm: Int) throws -> CommittedRegistration {
        self.input = input
        self.algorithm = algorithm
        guard canCommit else { throw ProviderFailure.interactionRequired }
        return CommittedRegistration(credentialID: Data([4]), attestationObject: Data([6]))
    }

    func candidates(_ query: ProviderQuery) throws -> [ProviderIdentity] { [] }
    func currentIdentity(id: String) throws -> ProviderIdentity? { nil }
    func password(for identity: ProviderIdentity) throws -> String { throw ProviderFailure.staleIdentity }
    func currentCode(for identity: ProviderIdentity) throws -> String { throw ProviderFailure.staleIdentity }
    func sign(_ input: AssertionInput, identity: ProviderIdentity) throws -> SignedAssertion { throw ProviderFailure.staleIdentity }
    var closeCount = 0
    func closeAndWipe() { closeCount += 1 }
}

private final class TestOutboxStorage: VaultOutboxTransactions, VaultOutboxRow {
    private var bytes: Data?
    func read() throws -> Data? { bytes }
    func write(_ bytes: Data) throws { self.bytes = bytes }
    func withWriteTransaction<T>(_ body: (VaultOutboxRow) throws -> T) throws -> T {
        let previous = bytes
        do { return try body(self) } catch {
            bytes = previous
            throw error
        }
    }
}

@MainActor
private final class TestSuggestionStore: ProviderSuggestionStore {
    var enabled = false
    var fail = false
    var batches: [IdentityBatch] = []

    func capabilities() async -> (enabled: Bool, incremental: Bool) { (enabled, true) }
    func deliver(_ batch: IdentityBatch) async throws {
        batches.append(batch)
        if fail { throw ProviderFailure.interactionRequired }
    }
}

private struct TestVaultBackend: ProviderVaultBackend {
    let schema = 7
    let lease = RegistrationLease()
    func hasRecord(_ identity: ProviderIdentity, in database: URL, vault: UUID) throws -> Bool { false }
    func unlock(database: URL, vault: UUID, method: ProviderUnlockMethod, bytes: Data) throws -> ProviderVaultLease {
        lease
    }
}
