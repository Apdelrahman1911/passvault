package com.passvault.shared

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeUIViewController
import com.passvault.shared.di.AppModule
import com.passvault.shared.di.LivePassVaultApp
import com.passvault.shared.di.iosModule
import com.passvault.shared.platform.applyIosNativeLayoutDirection
import com.passvault.shared.platform.initialIosLayoutDirection
import org.koin.core.context.startKoin
import org.koin.mp.KoinPlatform
import platform.UIKit.UIViewController

/**
 * UIKit entry point consumed by the lightweight SwiftUI host in iosApp.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun mainViewController(): UIViewController {
    if (KoinPlatform.getKoinOrNull() == null) {
        startKoin {
            modules(AppModule.getLiveModules(iosModule))
        }
    }

    val controller = ComposeUIViewController(
        configure = {
            // Keep the Metal layer opaque so alpha-animated transitions, ripples, and
            // Snackbars never composite against the underlying UIKit launch surface and flash.
            // ContentView's .ignoresSafeArea(.container, edges: .all) still draws edge-to-edge.
            opaque = true
            // Compose UI owns the single start-edge Back input. Its default
            // end edge remains disabled so RTL never enables both edges.
        },
        content = { LivePassVaultApp() },
    )
    // Set UIKit's direction before the view enters its window hierarchy so Compose UI's default
    // edge-back recognizer is installed on the correct physical edge from the first frame.
    applyIosNativeLayoutDirection(controller, initialIosLayoutDirection())
    return controller
}
