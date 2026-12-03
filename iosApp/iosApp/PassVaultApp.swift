import PassVaultShared
import SwiftUI
import UIKit

@main
struct PassVaultApp: App {
    @Environment(\.scenePhase) private var scenePhase
    @AppStorage("theme") private var themePreference = "SYSTEM"
    @State private var currentScenePhase: ScenePhase = .inactive
    @State private var privacyCoverVisible = true
    @State private var privacyRecoveryRequired = false
    @State private var hasCompletedInitialLaunch = false
    @State private var protectedDataAvailable = false
    @State private var runtimeMounted = false
    @State private var runtimeGeneration = 0
    @State private var runtimeControllerAttached = false
    @State private var protectedDataTransitionInFlight = false
    @State private var protectedDataRecoveryPending = false

    private let lifecycleBridge = IosAppLifecycleBridge()
    private let protectedDataBackgroundTask = ProtectedDataBackgroundTask()

    private var preferredColorScheme: ColorScheme? {
        switch themePreference {
        case "LIGHT": .light
        case "DARK": .dark
        default: nil
        }
    }

    var body: some Scene {
        WindowGroup {
            Group {
                if runtimeMounted {
                    ContentView(
                        privacyCoverVisible: privacyCoverVisible,
                        onControllerReady: {
                            runtimeControllerAttached = true
                            lifecycleBridge.composeRuntimeDidStart()
                            if currentScenePhase == .active || UIApplication.shared.applicationState == .active {
                                currentScenePhase = .active
                                requestContentReadiness()
                            }
                        },
                        onControllerDisposed: {
                            runtimeControllerAttached = false
                            completeProtectedDataRuntimeTeardown()
                        }
                    )
                    .id(runtimeGeneration)
                } else {
                    Color("LaunchBackground")
                        .ignoresSafeArea()
                        .accessibilityHidden(true)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .allowsHitTesting(!privacyCoverVisible)
            .overlay {
                if privacyCoverVisible {
                    if privacyRecoveryRequired {
                        PrivacyRecoveryView {
                            retryPrivacyRecovery()
                        }
                    } else {
                        Group {
                            if hasCompletedInitialLaunch {
                                Color(uiColor: .systemBackground)
                            } else {
                                Color("LaunchBackground")
                            }
                        }
                        .ignoresSafeArea()
                        .accessibilityHidden(true)
                    }
                }
            }
            .preferredColorScheme(preferredColorScheme)
            .onAppear {
                // Re-query UIApplication.shared after UIApplicationMain finishes
                // launching; reading isProtectedDataAvailable inside App.init()
                // can return false before the application object is ready.
                syncProtectedDataAvailability()
                if currentScenePhase == .active || UIApplication.shared.applicationState == .active {
                    currentScenePhase = .active
                    activateAvailableRuntime()
                }
            }
            .onReceive(
                NotificationCenter.default.publisher(
                    for: UIApplication.protectedDataWillBecomeUnavailableNotification
                )
            ) { _ in
                protectedDataWillBecomeUnavailable()
            }
            .onReceive(
                NotificationCenter.default.publisher(
                    for: UIApplication.protectedDataDidBecomeAvailableNotification
                )
            ) { _ in
                protectedDataDidBecomeAvailable()
            }
            .onReceive(
                NotificationCenter.default.publisher(
                    for: UIApplication.didBecomeActiveNotification
                )
            ) { _ in
                currentScenePhase = .active
                activateAvailableRuntime()
            }
            .onReceive(
                NotificationCenter.default.publisher(
                    for: UIApplication.willResignActiveNotification
                )
            ) { _ in
                currentScenePhase = .inactive
                privacyCoverVisible = true
                privacyRecoveryRequired = false
                if runtimeMounted && !protectedDataTransitionInFlight {
                    lifecycleBridge.applicationWillResignActive()
                }
            }
            .onReceive(
                NotificationCenter.default.publisher(
                    for: UIApplication.didEnterBackgroundNotification
                )
            ) { _ in
                currentScenePhase = .background
                privacyCoverVisible = true
                privacyRecoveryRequired = false
                if runtimeMounted && !protectedDataTransitionInFlight {
                    lifecycleBridge.applicationDidEnterBackground()
                }
            }
            .onChange(of: runtimeControllerAttached) { _, attached in
                if attached && (currentScenePhase == .active || UIApplication.shared.applicationState == .active) {
                    currentScenePhase = .active
                    requestContentReadiness()
                }
            }
            .onChange(of: scenePhase, initial: true) { _, newPhase in
                currentScenePhase = newPhase
                if newPhase != .active {
                    privacyCoverVisible = true
                    privacyRecoveryRequired = false
                }
                switch newPhase {
                case .active:
                    // A background lock can be waiting behind an in-progress
                    // unlock. Keep the opaque cover until Kotlin confirms that
                    // serialized cleanup has completed.
                    activateAvailableRuntime()
                case .inactive:
                    if runtimeMounted && !protectedDataTransitionInFlight {
                        lifecycleBridge.applicationWillResignActive()
                    }
                case .background:
                    if runtimeMounted && !protectedDataTransitionInFlight {
                        lifecycleBridge.applicationDidEnterBackground()
                    }
                @unknown default:
                    // A future non-active scene phase must fail closed rather
                    // than leave the vault key resident behind the privacy cover.
                    if runtimeMounted && !protectedDataTransitionInFlight {
                        lifecycleBridge.applicationDidEnterBackground()
                    }
                }
            }
        }
    }

    private func syncProtectedDataAvailability() {
        guard !protectedDataTransitionInFlight else { return }
        if !protectedDataAvailable && UIApplication.shared.isProtectedDataAvailable {
            protectedDataAvailable = true
            lifecycleBridge.applicationProtectedDataDidBecomeAvailable()
        }
    }

    private func requestContentReadiness() {
        syncProtectedDataAvailability()
        guard protectedDataAvailable,
              UIApplication.shared.isProtectedDataAvailable,
              runtimeMounted,
              !protectedDataTransitionInFlight else {
            return
        }
        privacyRecoveryRequired = false
        lifecycleBridge.applicationDidBecomeActive(
            onReady: {
                if currentScenePhase == .active &&
                    protectedDataAvailable &&
                    UIApplication.shared.isProtectedDataAvailable {
                    hasCompletedInitialLaunch = true
                    privacyCoverVisible = false
                }
            },
            onRecoveryRequired: {
                if currentScenePhase == .active {
                    privacyCoverVisible = true
                    privacyRecoveryRequired = true
                }
            }
        )
    }

    private func activateAvailableRuntime() {
        syncProtectedDataAvailability()
        guard protectedDataAvailable,
              UIApplication.shared.isProtectedDataAvailable,
              !protectedDataTransitionInFlight else {
            return
        }
        if runtimeMounted {
            requestContentReadiness()
        } else if protectedDataRecoveryPending {
            privacyRecoveryRequired = true
        } else {
            startRuntime()
        }
    }

    private func protectedDataWillBecomeUnavailable() {
        protectedDataAvailable = false
        privacyCoverVisible = true
        privacyRecoveryRequired = false
        guard runtimeMounted, !protectedDataTransitionInFlight else { return }

        protectedDataTransitionInFlight = true
        protectedDataRecoveryPending = false
        protectedDataBackgroundTask.begin()
        lifecycleBridge.applicationProtectedDataWillBecomeUnavailable(
            onRuntimeTeardownRequired: {
                detachRuntime(recoveryRequired: false)
            },
            onRecoveryRequired: {
                detachRuntime(recoveryRequired: true)
            }
        )
    }

    private func protectedDataDidBecomeAvailable() {
        protectedDataAvailable = true
        lifecycleBridge.applicationProtectedDataDidBecomeAvailable()
        if currentScenePhase == .active {
            activateAvailableRuntime()
        }
    }

    private func detachRuntime(recoveryRequired: Bool) {
        if recoveryRequired {
            protectedDataRecoveryPending = true
        }
        let controllerWasAttached = runtimeControllerAttached
        runtimeMounted = false
        if !controllerWasAttached {
            completeProtectedDataRuntimeTeardown()
        }
    }

    private func completeProtectedDataRuntimeTeardown() {
        guard protectedDataTransitionInFlight else { return }
        lifecycleBridge.composeRuntimeDidDetach(
            onRuntimeStopped: {
                finishProtectedDataRuntimeTeardown(recoveryRequired: false)
            },
            onRecoveryRequired: {
                finishProtectedDataRuntimeTeardown(recoveryRequired: true)
            }
        )
    }

    private func finishProtectedDataRuntimeTeardown(recoveryRequired: Bool) {
        if recoveryRequired {
            protectedDataRecoveryPending = true
        }
        protectedDataTransitionInFlight = false
        protectedDataBackgroundTask.end()
        if currentScenePhase == .active {
            activateAvailableRuntime()
        }
    }

    private func retryPrivacyRecovery() {
        syncProtectedDataAvailability()
        privacyRecoveryRequired = false
        if runtimeMounted {
            requestContentReadiness()
        } else if protectedDataAvailable &&
            UIApplication.shared.isProtectedDataAvailable &&
            !protectedDataTransitionInFlight {
            protectedDataRecoveryPending = false
            startRuntime()
        }
    }

    private func startRuntime() {
        guard protectedDataAvailable,
              UIApplication.shared.isProtectedDataAvailable,
              !protectedDataTransitionInFlight,
              !runtimeMounted else {
            return
        }
        privacyRecoveryRequired = false
        protectedDataRecoveryPending = false
        runtimeControllerAttached = false
        runtimeGeneration += 1
        runtimeMounted = true
    }
}

private final class ProtectedDataBackgroundTask {
    private var identifier = UIBackgroundTaskIdentifier.invalid

    func begin() {
        guard identifier == .invalid else { return }
        identifier = UIApplication.shared.beginBackgroundTask(
            withName: "PassVault protected-data shutdown",
            expirationHandler: { [weak self] in
                DispatchQueue.main.async {
                    self?.end()
                }
            }
        )
    }

    func end() {
        guard identifier != .invalid else { return }
        UIApplication.shared.endBackgroundTask(identifier)
        identifier = .invalid
    }

    deinit {
        end()
    }
}

private struct PrivacyRecoveryView: View {
    let onRetry: () -> Void

    var body: some View {
        ZStack {
            Color(uiColor: .systemBackground)
                .ignoresSafeArea()

            GeometryReader { geometry in
                ScrollView {
                    VStack(spacing: 16) {
                        Image(systemName: "lock.shield")
                            .font(.system(size: 36, weight: .semibold))
                            .accessibilityHidden(true)
                        Text("privacy_recovery_title")
                            .font(.headline)
                            .multilineTextAlignment(.center)
                        Text("privacy_recovery_message")
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                        Button("privacy_recovery_retry", action: onRetry)
                            .buttonStyle(.borderedProminent)
                    }
                    .padding(32)
                    .frame(maxWidth: .infinity, minHeight: geometry.size.height)
                }
            }
        }
    }
}
