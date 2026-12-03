import PassVaultShared
import SwiftUI
import UIKit

struct ContentView: View {
    let privacyCoverVisible: Bool
    let onControllerReady: () -> Void
    let onControllerDisposed: () -> Void

    var body: some View {
        ComposeView(
            privacyCoverVisible: privacyCoverVisible,
            onControllerReady: onControllerReady,
            onControllerDisposed: onControllerDisposed
        )
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            // Compose owns both safe-area and IME padding. Ignoring the
            // SwiftUI keyboard inset prevents the keyboard height from
            // being applied a second time around the Compose scene.
            .ignoresSafeArea(.container, edges: .all)
            .ignoresSafeArea(.keyboard, edges: .bottom)
    }
}

private struct ComposeView: UIViewControllerRepresentable {
    let privacyCoverVisible: Bool
    let onControllerReady: () -> Void
    let onControllerDisposed: () -> Void

    final class Coordinator {
        var onControllerDisposed: () -> Void
        private var didDispose = false

        init(onControllerDisposed: @escaping () -> Void) {
            self.onControllerDisposed = onControllerDisposed
        }

        func controllerDidDispose() {
            guard !didDispose else { return }
            didDispose = true
            onControllerDisposed()
        }
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(onControllerDisposed: onControllerDisposed)
    }

    func makeUIViewController(context: Context) -> UIViewController {
        let controller = MainViewControllerKt.mainViewController()
        // Mirror the privacy cover natively on the UIKit root view rather than
        // SwiftUI's .accessibilityHidden modifier, which can leave a
        // UIViewControllerRepresentable permanently hidden from VoiceOver/XCTest
        // after privacyCoverVisible transitions from true to false.
        controller.view.accessibilityElementsHidden = privacyCoverVisible
        controller.view.accessibilityIdentifier = privacyCoverVisible ? "ios.cover.active" : "ios.compose.active"
        // mainViewController() starts Koin before it returns. Dispatch native
        // readiness onto the next main run-loop turn so SwiftUI @State updates
        // never execute inside makeUIViewController during a view update pass.
        DispatchQueue.main.async {
            onControllerReady()
        }
        return controller
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {
        // Compose owns and updates the view hierarchy.
        context.coordinator.onControllerDisposed = onControllerDisposed
        uiViewController.view.accessibilityIdentifier = privacyCoverVisible ? "ios.cover.active" : "ios.compose.active"
        if uiViewController.view.accessibilityElementsHidden != privacyCoverVisible {
            uiViewController.view.accessibilityElementsHidden = privacyCoverVisible
            UIAccessibility.post(
                notification: .screenChanged,
                argument: privacyCoverVisible ? nil : uiViewController.view
            )
        }
    }

    static func dismantleUIViewController(
        _ uiViewController: UIViewController,
        coordinator: Coordinator
    ) {
        coordinator.controllerDidDispose()
    }
}
