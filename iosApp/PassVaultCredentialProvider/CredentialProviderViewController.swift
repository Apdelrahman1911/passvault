import AuthenticationServices
import SwiftUI
import UIKit

// Phase 3 composition root. Supply a factory from the extension-only framework at target wiring.
@MainActor
enum ProviderDependencies {
    static var makeBackend: () throws -> ProviderVaultBackend = { throw ProviderFailure.interactionRequired }
}

private enum ProviderOperation {
    case fill(ProviderQuery)
    case register(RegistrationInput)
}

@MainActor
final class CredentialProviderViewController: ASCredentialProviderViewController {
    private var session: ProviderSession?
    private var completion = RequestCompletion()
    private var watchdog: Task<Void, Never>?
    private var host: UIHostingController<ProviderPicker>?
    private var operation: ProviderOperation?
    private var model = PickerModel()

    override func viewDidLoad() {
        super.viewDidLoad()
        for name in [Notification.Name.NSExtensionHostDidEnterBackground, UIApplication.didEnterBackgroundNotification,
                     UIApplication.protectedDataWillBecomeUnavailableNotification] {
            NotificationCenter.default.addObserver(self, selector: #selector(interrupted), name: name, object: nil)
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        interrupted()
    }

    @objc private func interrupted() {
        if session != nil { fail(ProviderFailure.userCanceled) }
    }

    override func prepareCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        begin(.fill(ProviderQuery(kind: .password, services: serviceIdentifiers.compactMap(ProviderService.init))))
    }

    override func prepareOneTimeCodeCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        begin(.fill(ProviderQuery(kind: .code, services: serviceIdentifiers.compactMap(ProviderService.init))))
    }

    override func prepareCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier],
                                        requestParameters: ASPasskeyCredentialRequestParameters) {
        begin(try .fill(ProviderQuery(kind: .passkey, services: [], assertion: AssertionInput(
            rp: requestParameters.relyingPartyIdentifier, hash: requestParameters.clientDataHash,
            allowed: requestParameters.allowedCredentials))))
    }

    private func query(_ request: any ASCredentialRequest) throws -> ProviderQuery {
        let identity = request.credentialIdentity
        guard let id = identity.recordIdentifier, !id.isEmpty else { throw ProviderFailure.staleIdentity }
        if request.type == .passkeyAssertion, let passkey = request as? ASPasskeyCredentialRequest,
           let item = identity as? ASPasskeyCredentialIdentity {
            let assertion = try AssertionInput(rp: item.relyingPartyIdentifier, hash: passkey.clientDataHash,
                                               allowed: [item.credentialID])
            let selected = ProviderIdentity(id: id, kind: .passkey, service: .init(kind: .domain, value: assertion.rp),
                                            label: item.userName, credentialID: item.credentialID, userHandle: item.userHandle)
            return ProviderQuery(kind: .passkey, services: [], assertion: assertion, selected: selected)
        }
        guard let service = ProviderService(identity.serviceIdentifier) else { throw ProviderFailure.staleIdentity }
        let kind: CredentialKind
        if request.type == .password, request is ASPasswordCredentialRequest, identity is ASPasswordCredentialIdentity {
            kind = .password
        } else if request.type == .oneTimeCode, request is ASOneTimeCodeCredentialRequest,
                  identity is ASOneTimeCodeCredentialIdentity {
            kind = .code
        } else { throw ProviderFailure.unsupported }
        let selected = ProviderIdentity(id: id, kind: kind, service: service, label: identity.user)
        return ProviderQuery(kind: kind, services: [service], selected: selected)
    }

    override func provideCredentialWithoutUserInteraction(for credentialRequest: any ASCredentialRequest) {
        reset()
        do {
            guard let selected = try query(credentialRequest).selected else { throw ProviderFailure.staleIdentity }
            let backend = try ProviderDependencies.makeBackend()
            let coordinator = try makeCoordinator(backend)
            let exists = try coordinator.withReady {
                try backend.hasRecord(selected, in: coordinator.layout.database, vault: $0.vault)
            }
            fail(exists ? ProviderFailure.interactionRequired : ProviderFailure.staleIdentity)
        } catch { fail(error) }
    }

    override func prepareInterfaceToProvideCredential(for credentialRequest: any ASCredentialRequest) {
        begin(try .fill(query(credentialRequest)))
    }

    override func prepareInterface(forPasskeyRegistration registrationRequest: any ASCredentialRequest) {
        begin(try registration(registrationRequest))
    }

    private func registration(_ request: any ASCredentialRequest) throws -> ProviderOperation {
        guard request.type == .passkeyRegistration, let key = request as? ASPasskeyCredentialRequest,
              let identity = key.credentialIdentity as? ASPasskeyCredentialIdentity else { throw ProviderFailure.unsupported }
        return .register(RegistrationInput(rp: identity.relyingPartyIdentifier, label: identity.userName,
                                           userHandle: identity.userHandle, hash: key.clientDataHash,
                                           algorithms: key.supportedAlgorithms.map { $0.rawValue },
                                           excluded: key.excludedCredentials?.map { $0.credentialID } ?? []))
    }

    private func makeCoordinator(_ backend: ProviderVaultBackend) throws -> SharedContainerMigrationCoordinator {
        try SharedContainerMigrationCoordinator(layout: ProviderConfiguration.current().layout(), schema: backend.schema)
    }

    private func begin(_ makeOperation: @autoclosure () throws -> ProviderOperation) {
        reset()
        do {
            let op = try makeOperation()
            let backend = try ProviderDependencies.makeBackend()
            let active = try ProviderSession(backend: backend, coordinator: makeCoordinator(backend))
            session = active
            operation = op
            loadViewIfNeeded()
            let picker = ProviderPicker(model: model, unlock: { [weak self] biometric in self?.unlock(biometric) },
                                        select: { [weak self] identity in self?.select(identity) },
                                        register: { [weak self] in self?.register() },
                                        cancel: { [weak self] in self?.interrupted() })
            let child = UIHostingController(rootView: picker)
            addChild(child)
            child.view.frame = view.bounds
            child.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            view.addSubview(child.view)
            child.didMove(toParent: self)
            host = child
            watchdog = Task { [weak self, weak active] in
                while !Task.isCancelled {
                    do { try await Task.sleep(for: .milliseconds(500)) } catch { return }
                    guard let self, let active, self.session === active else { return }
                    do { try active.validate() } catch { self.fail(error); return }
                }
            }
        } catch { fail(error) }
    }

    private func unlock(_ biometric: Bool) {
        guard let active = session, !model.busy else { return }
        model.busy = true
        UIAccessibility.post(notification: .announcement,
                             argument: NSLocalizedString("unlock_in_progress", comment: "Vault unlock progress"))
        let source: () throws -> Data
        if biometric {
            // Keychain prompts off the main thread. Invalidating the request context cancels the prompt.
            do {
                let config = try ProviderConfiguration.current()
                let prefix = Bundle.main.object(forInfoDictionaryKey: "ProviderAppIdentifierPrefix") as? String ?? ""
                let item = BiometricKey(group: try config.keychainGroup(prefix: prefix), vault: active.marker.vault)
                let context = active.context
                source = { try item.read(context: context) }
            } catch { fail(error); return }
        } else {
            var password = Data(model.password.utf8)
            source = {
                defer { password.resetBytes(in: password.startIndex..<password.endIndex) }
                return password
            }
        }
        model.password = ""
        Task {
            do {
                try await active.unlock(method: biometric ? .biometricKey : .masterPassword, source: source)
            } catch {
                guard session === active else { return }
                if error as? ProviderFailure == .userCanceled { fail(error); return }
                do { try active.validate() } catch { fail(error); return }
                model.busy = false
                model.message = "unlock_failed"
                return
            }
            guard session === active else { return }
            do {
                switch operation {
                case .fill(let query):
                    model.results = try active.use { lease in
                        if let chosen = query.selected {
                            guard try lease.currentIdentity(id: chosen.id) == chosen, query.permits(chosen) else {
                                throw ProviderFailure.staleIdentity
                            }
                            return PickerResults(candidates: [chosen], query: query)
                        }
                        return PickerResults(candidates: try lease.candidates(query), query: query)
                    }
                case .register(let input):
                    model.registration = [input.rp, input.label]
                case nil: throw ProviderFailure.userCanceled
                }
                model.unlocked = true
                model.busy = false
                model.message = nil
            } catch { fail(error) }
        }
    }

    private func select(_ item: ProviderIdentity) {
        guard let active = session, case .fill(let query) = operation else { return }
        do {
            try active.use(writing: item.kind == .passkey) { lease in
                guard query.permits(item), try lease.currentIdentity(id: item.id) == item else {
                    throw ProviderFailure.staleIdentity
                }
                switch item.kind {
                case .password:
                    let value = try ASPasswordCredential(user: item.label, password: lease.password(for: item))
                    try release(active) { self.extensionContext.completeRequest(withSelectedCredential: value, completionHandler: nil) }
                case .code:
                    let value = try ASOneTimeCodeCredential(code: lease.currentCode(for: item))
                    try release(active) { self.extensionContext.completeOneTimeCodeRequest(using: value, completionHandler: nil) }
                case .passkey:
                    guard let input = query.assertion, let user = item.userHandle, let id = item.credentialID else {
                        throw ProviderFailure.staleIdentity
                    }
                    let value = try input.credential(from: lease.sign(input, identity: item), user: user, id: id)
                    try release(active) { self.extensionContext.completeAssertionRequest(using: value, completionHandler: nil) }
                }
            }
        } catch { fail(error) }
    }

    private func register() {
        guard let active = session, case .register(let input) = operation else { return }
        do {
            try active.use(writing: true) { lease in
                let value = try input.commit(using: lease)
                try release(active) { self.extensionContext.completeRegistrationRequest(using: value, completionHandler: nil) }
            }
        } catch { fail(error) }
    }

    private func release(_ active: ProviderSession, _ send: () -> Void) throws {
        try active.coordinator.layout.verifyDatabase()
        try active.checkTime()
        completion.once { cleanUp(); send() }
    }

    private func fail(_ error: Error) {
        let code: ASExtensionError.Code
        switch error as? ProviderFailure {
        case .userCanceled: code = .userCanceled
        case .staleIdentity: code = .credentialIdentityNotFound
        case .interactionRequired: code = .userInteractionRequired
        case .excludedCredential: code = .matchedExcludedCredential
        default: code = .failed
        }
        completion.once {
            cleanUp()
            extensionContext.cancelRequest(withError: NSError(domain: ASExtensionError.errorDomain, code: code.rawValue))
        }
    }

    private func reset() {
        cleanUp()
        completion = RequestCompletion()
        model = PickerModel()
    }

    private func cleanUp() {
        watchdog?.cancel()
        watchdog = nil
        session?.close()
        session = nil
        operation = nil
        model.password = ""
        model.results = PickerResults()
        model.registration = []
        host?.willMove(toParent: nil)
        host?.view.removeFromSuperview()
        host?.removeFromParent()
        host = nil
    }
}

struct PickerResults {
    private static let pageSize = 20
    private let eligible: [ProviderIdentity]
    private var limit = PickerResults.pageSize

    var search = "" {
        didSet { limit = Self.pageSize }
    }

    init() { eligible = [] }

    init(candidates: [ProviderIdentity], query: ProviderQuery) {
        eligible = candidates.filter(query.permits)
    }

    var canSearch: Bool { eligible.count > 1 }

    var page: (items: ArraySlice<ProviderIdentity>, hasMore: Bool) {
        let term = search.trimmingCharacters(in: .whitespacesAndNewlines)
        let matches = term.isEmpty ? eligible : eligible.filter {
            $0.label.localizedStandardContains(term) || $0.service.value.localizedStandardContains(term)
        }
        return (matches.prefix(limit), matches.count > limit)
    }

    mutating func showMore() { limit += Self.pageSize }
}

private final class PickerModel: ObservableObject {
    @Published var password = ""
    @Published var busy = false
    @Published var unlocked = false
    @Published var results = PickerResults()
    @Published var registration: [String] = []
    @Published var message: LocalizedStringKey?
}

private struct ProviderPicker: View {
    @ObservedObject var model: PickerModel
    let unlock: (Bool) -> Void
    let select: (ProviderIdentity) -> Void
    let register: () -> Void
    let cancel: () -> Void

    var body: some View {
        Form {
            if !model.unlocked {
                SecureField("master_password", text: $model.password).disabled(model.busy)
                if model.busy {
                    ProgressView("unlock_in_progress")
                }
                Button("unlock") { unlock(false) }.disabled(model.password.isEmpty || model.busy)
                Button("use_biometrics") { unlock(true) }.disabled(model.busy)
                if let message = model.message { Text(message) }
            } else if model.registration.count == 2 {
                Text(verbatim: model.registration[0])
                Text(verbatim: model.registration[1])
                Button("create_passkey", action: register)
            } else {
                if model.results.canSearch {
                    TextField("search_credentials", text: $model.results.search)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                }
                let page = model.results.page
                if page.items.isEmpty { Text("no_matches") }
                ForEach(page.items) { item in
                    Button { select(item) } label: {
                        VStack(alignment: .leading) {
                            Text(verbatim: item.label)
                            Text(verbatim: item.service.value).font(.caption)
                        }
                    }
                }
                if page.hasMore { Button("show_more_credentials") { model.results.showMore() } }
            }
            Button("cancel", role: .cancel, action: cancel)
        }
        .privacySensitive()
    }
}
