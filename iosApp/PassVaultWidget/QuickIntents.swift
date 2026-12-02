import AppIntents

enum QuickAction: String, Sendable { case search, generator, lock }

/// Register once in the foreground app during startup, before servicing intents.
struct QuickActionHandler: Sendable {
    let perform: @Sendable (QuickAction) async throws -> Void
}

struct SearchIntent: AppIntent {
    static var title: LocalizedStringResource { "Open Search" }
    static var openAppWhenRun: Bool { true }
    @Dependency private var handler: QuickActionHandler

    func perform() async throws -> some IntentResult {
        try await handler.perform(.search)
        return .result()
    }
}

struct GeneratorIntent: AppIntent {
    static var title: LocalizedStringResource { "Open Generator" }
    static var openAppWhenRun: Bool { true }
    @Dependency private var handler: QuickActionHandler

    func perform() async throws -> some IntentResult {
        try await handler.perform(.generator)
        return .result()
    }
}

struct LockIntent: AppIntent {
    static var title: LocalizedStringResource { "Lock Vault" }
    static var openAppWhenRun: Bool { true }
    @Dependency private var handler: QuickActionHandler

    func perform() async throws -> some IntentResult {
        try await handler.perform(.lock)
        return .result()
    }
}

struct PassVaultShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: SearchIntent(),
            phrases: ["Search in \(.applicationName)"],
            shortTitle: "Open Search",
            systemImageName: "magnifyingglass"
        )
        AppShortcut(
            intent: GeneratorIntent(),
            phrases: ["Open the generator in \(.applicationName)"],
            shortTitle: "Open Generator",
            systemImageName: "key"
        )
        AppShortcut(
            intent: LockIntent(),
            phrases: ["Lock \(.applicationName)"],
            shortTitle: "Lock Vault",
            systemImageName: "lock"
        )
    }
}
