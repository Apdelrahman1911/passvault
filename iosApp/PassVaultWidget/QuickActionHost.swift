// Containing app target only.
import AppIntents
import PassVaultShared
import UIKit

enum QuickActionHost {
    enum Failure: Error { case unavailable }

    @MainActor
    static func register() {
        let handler = QuickActionHandler { action in
            try await deliver(action)
        }
        AppDependencyManager.shared.add(dependency: handler)
    }

    @MainActor
    private static func deliver(_ action: QuickAction) async throws {
        guard UIApplication.shared.isProtectedDataAvailable else { throw Failure.unavailable }
        try await IosQuickActionBridge().perform(
            action: action.rawValue,
            deliveryId: UUID().uuidString
        )
    }
}
