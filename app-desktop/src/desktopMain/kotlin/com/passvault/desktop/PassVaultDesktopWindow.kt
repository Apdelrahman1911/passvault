package com.passvault.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberWindowState
import com.passvault.core.database.VaultDatabase
import com.passvault.core.domain.model.VaultSessionState
import com.passvault.core.domain.repository.VaultRepository
import com.passvault.core.designsystem.generated.resources.Res
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.navigation.AppCommand
import com.passvault.core.navigation.AppCommandDispatcher
import com.passvault.core.security.ClipboardService
import com.passvault.core.security.VaultUiSecurityCoordinator
import com.passvault.desktop.components.DesktopMenuBar
import com.passvault.desktop.components.KeyboardShortcuts
import com.passvault.desktop.provider.DesktopBrowserProvider
import com.passvault.desktop.quickaccess.QuickAccessController
import com.passvault.desktop.security.DesktopSystemSessionObserver
import com.passvault.desktop.security.DesktopWindowProtection
import com.passvault.desktop.security.biometric.DesktopBiometricHost
import com.passvault.desktop.tray.DesktopSystemTray
import com.passvault.desktop.tray.DesktopTrayStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import org.koin.core.context.GlobalContext
import com.passvault.feature.vault.presentation.VaultViewModel
import com.passvault.shared.di.activeVaultGraph
import com.passvault.shared.di.activeVaultHandle
import java.awt.AWTEvent
import java.awt.event.AWTEventListener
import java.awt.event.WindowEvent
import java.awt.Dimension
import java.awt.KeyboardFocusManager
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Toolkit
import java.util.prefs.Preferences
import javax.swing.SwingUtilities

/**
 * Main desktop window for PassVault.
 * Provides window management, keyboard shortcuts, menu bar, and security features.
 */
@Composable
internal fun PassVaultDesktopWindow(
    shutdownCoordinator: DesktopShutdownCoordinator,
    onCloseRequest: () -> Unit,
    content: @Composable () -> Unit,
) {
    val securityScope = remember { GlobalContext.get().get<CoroutineScope>() }
    val vaultRepository = remember { GlobalContext.get().get<VaultRepository>() }
    val commandDispatcher = remember { GlobalContext.get().get<AppCommandDispatcher>() }
    val clipboardService = remember { GlobalContext.get().get<ClipboardService>() }
    val vaultUiSecurityCoordinator = remember { GlobalContext.get().get<VaultUiSecurityCoordinator>() }
    val sessionState by vaultRepository.getSessionState()
        .collectAsState(initial = VaultSessionState.Uninitialized)
    val windowState = rememberPersistentWindowState()
    val windowProtection = remember { GlobalContext.get().get<DesktopWindowProtection>() }
    val systemTray = remember { GlobalContext.get().get<DesktopSystemTray>() }
    val biometricHost = remember { GlobalContext.get().get<DesktopBiometricHost>() }
    val trayStrings = desktopTrayStrings()
    val focusRequester = remember { FocusRequester() }
    val requestClose = rememberCloseHandler(
        windowState,
        systemTray,
        windowProtection,
        shutdownCoordinator,
        onCloseRequest,
    )
    val keyboardShortcuts = rememberKeyboardShortcuts(
        commandDispatcher,
        windowProtection,
        sessionState,
        requestClose,
    )
    DesktopWindowEffects(
        windowProtection,
        sessionState,
        securityScope,
        vaultRepository,
        clipboardService,
        vaultUiSecurityCoordinator,
        biometricHost,
    )
    DesktopApplicationWindow(
        windowState,
        sessionState,
        focusRequester,
        keyboardShortcuts,
        commandDispatcher,
        windowProtection,
        systemTray,
        trayStrings,
        biometricHost,
        requestClose,
        content,
    )
}

@Composable
private fun desktopTrayStrings(): DesktopTrayStrings = DesktopTrayStrings(
    tooltip = stringResource(Res.string.desktop_tray_tooltip),
    showApp = stringResource(Res.string.desktop_tray_show),
    lockVault = stringResource(Res.string.desktop_tray_lock),
    exit = stringResource(Res.string.desktop_tray_exit),
    search = stringResource(Res.string.desktop_menu_search),
)

@Composable
private fun DesktopApplicationWindow(
    windowState: WindowState,
    sessionState: VaultSessionState,
    focusRequester: FocusRequester,
    keyboardShortcuts: KeyboardShortcuts,
    commandDispatcher: AppCommandDispatcher,
    windowProtection: DesktopWindowProtection,
    systemTray: DesktopSystemTray,
    trayStrings: DesktopTrayStrings,
    biometricHost: DesktopBiometricHost,
    requestClose: () -> Unit,
    content: @Composable () -> Unit,
) {
    Window(
        onCloseRequest = requestClose,
        title = AppInfo.getVersionString(),
        state = windowState,
        visible = true,
        resizable = true,
        enabled = true,
        alwaysOnTop = false,
        focusable = true,
        icon = null,
        onPreviewKeyEvent = { event ->
            keyboardShortcuts.handleKeyEvent(event)
        },
    ) {
        val owner = window
        DisposableEffect(owner) {
            val expansion = GlobalContext.get().get<DesktopExpansionProvider>()
            expansion.owner = owner
            onDispose { expansion.owner = null }
        }
        LaunchedEffect(owner) {
            val browser = GlobalContext.get().get<DesktopBrowserProvider>()
            runCatching { browser.listen(owner) }
        }
        LaunchedEffect(sessionState) {
            if (sessionState is VaultSessionState.Unlocked) {
                val rootKoin = GlobalContext.get()
                val activeGraph = rootKoin.activeVaultGraph()
                val handle = rootKoin.activeVaultHandle()
                val database = activeGraph?.getOrNull<VaultDatabase>()
                val vaultViewModel = activeGraph?.getOrNull<VaultViewModel>()
                if (database != null && vaultViewModel != null) {
                    DesktopExternalVaultWatcher.watch(
                        slotDirectory = DesktopExternalVaultWatcher.resolveSlotDirectory(handle),
                        database = database,
                    ) {
                        vaultViewModel.onEvent(VaultViewModel.VaultEvent.OnRefresh)
                    }
                }
            }
        }
        BindDesktopNativeWindow(windowProtection, systemTray, biometricHost)
        BindDesktopQuickAccess(sessionState, windowProtection, commandDispatcher, systemTray, trayStrings, requestClose)
        LaunchedEffect(focusRequester) { focusRequester.requestFocus() }
        UpdateDesktopWindowTitle(sessionState, windowProtection)
        DesktopWindowMenu(
            commandDispatcher,
            windowProtection,
            sessionState,
            windowState,
            requestClose,
        )
        DesktopWindowContent(focusRequester, keyboardShortcuts, content)
    }
}

@Composable
private fun rememberCloseHandler(
    windowState: WindowState,
    systemTray: DesktopSystemTray,
    windowProtection: DesktopWindowProtection,
    shutdownCoordinator: DesktopShutdownCoordinator,
    onCloseRequest: () -> Unit,
): () -> Unit {
    return remember(
        windowState,
        systemTray,
        windowProtection,
        shutdownCoordinator,
        onCloseRequest,
    ) {
        {
            shutdownCoordinator.requestClose(
                prepareWindowForExit = {
                    windowProtection.prepareForShutdown()
                    saveWindowState(windowState)
                    systemTray.hide()
                },
                exitApplication = onCloseRequest,
            )
        }
    }
}

@Composable
private fun rememberKeyboardShortcuts(
    commandDispatcher: AppCommandDispatcher,
    windowProtection: DesktopWindowProtection,
    sessionState: VaultSessionState,
    requestClose: () -> Unit,
): KeyboardShortcuts {
    val canLock = areDesktopSessionActionsEnabled(sessionState)
    return remember(commandDispatcher, windowProtection, canLock, requestClose) {
        KeyboardShortcuts(
            sessionActionsEnabled = canLock,
            onNewCredential = { commandDispatcher.dispatch(AppCommand.NEW_CREDENTIAL) },
            onSearch = { commandDispatcher.dispatch(AppCommand.SEARCH) },
            onLock = { if (canLock) windowProtection.lock() },
            onGeneratePassword = { commandDispatcher.dispatch(AppCommand.GENERATOR) },
            onSettings = { commandDispatcher.dispatch(AppCommand.SETTINGS) },
            onHelp = { commandDispatcher.dispatch(AppCommand.HELP) },
            onQuit = requestClose,
        )
    }
}

@Composable
private fun FrameWindowScope.BindDesktopQuickAccess(
    sessionState: VaultSessionState,
    windowProtection: DesktopWindowProtection,
    dispatcher: AppCommandDispatcher,
    systemTray: DesktopSystemTray,
    trayStrings: DesktopTrayStrings,
    requestClose: () -> Unit,
) {
    val owner = window
    val currentSession by rememberUpdatedState(sessionState)
    val vault = remember(sessionState) {
        if (sessionState is VaultSessionState.Unlocked) {
            GlobalContext.get().activeVaultGraph()?.getOrNull<VaultViewModel>()
        } else null
    }
    val controller = remember(owner, dispatcher, windowProtection) {
        QuickAccessController(
            restoreWindow = windowProtection::restoreWindow,
            session = { (currentSession as? VaultSessionState.Unlocked)?.takeUnless { windowProtection.isLocked } },
            focused = { owner.isFocused },
            openSearch = { dispatcher.dispatch(AppCommand.SEARCH) },
        )
    }
    fun owns(candidate: java.awt.Window?): Boolean =
        generateSequence(candidate) { it.owner }.any { it === owner }

    fun dismissAndLock() {
        vault?.onEvent(VaultViewModel.VaultEvent.QuickAccess(false))
        windowProtection.lock()
    }

    // A queued search command can arrive after an external focus-loss notification.
    LaunchedEffect(owner, vault) {
        vault?.state?.map { it.quickAccessOpen }?.distinctUntilChanged()?.collect { open ->
            if (open && !owns(KeyboardFocusManager.getCurrentKeyboardFocusManager().focusedWindow)) {
                dismissAndLock()
            }
        }
    }
    DisposableEffect(owner, controller, vault) {
        // Compose dialogs may own native focus while the main frame is inactive.
        val listener = AWTEventListener { event ->
            if (event !is WindowEvent || event.id != WindowEvent.WINDOW_LOST_FOCUS) return@AWTEventListener
            if (owns(event.window) && !owns(event.oppositeWindow)) {
                controller.cancel()
                if (vault?.state?.value?.quickAccessOpen == true) dismissAndLock()
            }
        }
        val toolkit = Toolkit.getDefaultToolkit()
        toolkit.addAWTEventListener(listener, AWTEvent.WINDOW_FOCUS_EVENT_MASK)
        onDispose {
            controller.cancel()
            toolkit.removeAWTEventListener(listener)
        }
    }
    LaunchedEffect(controller) {
        runCatching { com.passvault.desktop.quickaccess.GlobalQuickAccessShortcut.listen(controller::open) }
    }
    LaunchedEffect(trayStrings, systemTray, controller, requestClose) {
        systemTray.setup(
            strings = trayStrings,
            onShow = windowProtection::restoreWindow,
            onSearch = controller::open,
            onLock = { if (areDesktopSessionActionsEnabled(currentSession)) windowProtection.lock() },
            onExit = requestClose,
        )
    }
}

@Composable
private fun DesktopWindowEffects(
    windowProtection: DesktopWindowProtection,
    sessionState: VaultSessionState,
    securityScope: CoroutineScope,
    vaultRepository: VaultRepository,
    clipboardService: ClipboardService,
    vaultUiSecurityCoordinator: VaultUiSecurityCoordinator,
    biometricHost: DesktopBiometricHost,
) {
    BindBiometricPromptFocusPolicy(windowProtection, biometricHost)
    BindSystemSessionLock(windowProtection)
    val canAutoLock = areDesktopSessionActionsEnabled(sessionState)
    LaunchedEffect(canAutoLock, windowProtection) {
        windowProtection.configureAutoLock(
            lockOnMinimize = canAutoLock,
            lockOnFocusLost = canAutoLock,
            // This independent boundary is intentionally stricter than the
            // user-configurable inactivity timeout (minimum: one minute).
            focusLossDelayMs = DEFAULT_FOCUS_LOCK_DELAY_MS,
            maximumSuppressedFocusLossMs = MAXIMUM_BIOMETRIC_FOCUS_LOSS_MS,
        )
    }
    DisposableEffect(
        windowProtection,
        securityScope,
        vaultRepository,
        clipboardService,
        vaultUiSecurityCoordinator,
        biometricHost,
    ) {
        val lockListener = {
            revokeDesktopCompanions()
            biometricHost.cancelActive()
            securityScope.launch {
                val contentSecured = lockClearAndAwaitUiSecurity(
                    vaultRepository,
                    clipboardService,
                    vaultUiSecurityCoordinator,
                )
                withContext(Dispatchers.Main.immediate) {
                    if (contentSecured) {
                        windowProtection.onVaultContentSecured()
                    } else {
                        windowProtection.onVaultContentSecurityFailed()
                    }
                }
            }
            Unit
        }
        windowProtection.setLockListener(lockListener)
        onDispose {
            windowProtection.setLockListener(null)
        }
    }
}

@Composable
private fun BindSystemSessionLock(windowProtection: DesktopWindowProtection) {
    DisposableEffect(windowProtection) {
        val observer = DesktopSystemSessionObserver.install {
            revokeDesktopCompanions()
            if (SwingUtilities.isEventDispatchThread()) windowProtection.lock()
            else SwingUtilities.invokeLater(windowProtection::lock)
        }
        onDispose(observer::close)
    }
}

private fun revokeDesktopCompanions() {
    val koin = GlobalContext.get()
    runCatching { koin.get<DesktopBrowserProvider>().revoke() }
    runCatching { koin.get<DesktopDeveloperToolsHost>().disable() }
}

@Composable
private fun BindBiometricPromptFocusPolicy(
    windowProtection: DesktopWindowProtection,
    biometricHost: DesktopBiometricHost,
) {
    DisposableEffect(windowProtection, biometricHost) {
        windowProtection.focusLossAutoLockSuppressed = { biometricHost.isPromptActive }
        biometricHost.setPromptFinishedListener {
            SwingUtilities.invokeLater(windowProtection::onFocusLossSuppressionEnded)
        }
        onDispose {
            biometricHost.setPromptFinishedListener(null)
            windowProtection.focusLossAutoLockSuppressed = { false }
        }
    }
}

@Composable
private fun FrameWindowScope.BindDesktopNativeWindow(
    windowProtection: DesktopWindowProtection,
    systemTray: DesktopSystemTray,
    biometricHost: DesktopBiometricHost,
) {
    DisposableEffect(window, windowProtection, systemTray, biometricHost) {
        windowProtection.attachWindow(window)
        biometricHost.attach(window)
        val usableBounds = window.graphicsConfiguration.bounds
        val insets = Toolkit.getDefaultToolkit().getScreenInsets(window.graphicsConfiguration)
        window.minimumSize = Dimension(
            MIN_WINDOW_WIDTH.coerceAtMost((usableBounds.width - insets.left - insets.right).coerceAtLeast(1)),
            MIN_WINDOW_HEIGHT.coerceAtMost((usableBounds.height - insets.top - insets.bottom).coerceAtLeast(1)),
        )
        onDispose {
            biometricHost.detach(window)
            systemTray.cleanup()
            windowProtection.cleanup()
        }
    }
}

@Composable
private fun FrameWindowScope.UpdateDesktopWindowTitle(
    sessionState: VaultSessionState,
    windowProtection: DesktopWindowProtection,
) {
    val lockedWindowTitle = stringResource(Res.string.desktop_window_title_locked, AppInfo.NAME)
    LaunchedEffect(sessionState, lockedWindowTitle, windowProtection) {
        when (sessionState) {
            is VaultSessionState.Unlocked -> windowProtection.unlock()
            else -> Unit
        }
        window.title = if (sessionState is VaultSessionState.Unlocked) {
            AppInfo.getVersionString()
        } else {
            lockedWindowTitle
        }
    }
}

@Composable
private fun FrameWindowScope.DesktopWindowMenu(
    commandDispatcher: AppCommandDispatcher,
    windowProtection: DesktopWindowProtection,
    sessionState: VaultSessionState,
    windowState: WindowState,
    requestClose: () -> Unit,
) {
    val canLock = areDesktopSessionActionsEnabled(sessionState)
    val menuScope = androidx.compose.runtime.rememberCoroutineScope()
    DesktopMenuBar(
        sessionActionsEnabled = canLock,
        onNewCredential = { commandDispatcher.dispatch(AppCommand.NEW_CREDENTIAL) },
        onImport = { commandDispatcher.dispatch(AppCommand.IMPORT) },
        onExport = { commandDispatcher.dispatch(AppCommand.EXPORT) },
        onSettings = { commandDispatcher.dispatch(AppCommand.SETTINGS) },
        onLock = { if (canLock) windowProtection.lock() },
        onSearch = { commandDispatcher.dispatch(AppCommand.SEARCH) },
        onConfigureLocalApi = {
            val session = sessionState as? VaultSessionState.Unlocked
            if (session != null) menuScope.launch {
                val koin = GlobalContext.get()
                val graph = koin.activeVaultGraph() ?: return@launch
                val operations = graph.get<DesktopVaultOperations>()
                val audit = withContext(Dispatchers.IO) {
                    runCatching { koin.get<com.passvault.core.devtools.AuditTrail>().snapshot().size }.getOrNull()
                }
                configureLocalApi(window, session, koin.get(), graph.get(), operations, auditEntries = audit)
            }
        },
        onPairBrowser = {
            GlobalContext.get().get<DesktopBrowserProvider>().configure(window)
        },
        onToggleDarkMode = { commandDispatcher.dispatch(AppCommand.TOGGLE_THEME) },
        onToggleFullscreen = {
            windowState.placement = if (windowState.placement == WindowPlacement.Fullscreen) {
                WindowPlacement.Floating
            } else {
                WindowPlacement.Fullscreen
            }
        },
        onGenerator = { commandDispatcher.dispatch(AppCommand.GENERATOR) },
        onHealth = { commandDispatcher.dispatch(AppCommand.HEALTH) },
        onClearClipboard = { commandDispatcher.dispatch(AppCommand.CLEAR_CLIPBOARD) },
        onDocumentation = { commandDispatcher.dispatch(AppCommand.HELP) },
        onKeyboardShortcuts = { commandDispatcher.dispatch(AppCommand.HELP) },
        onAbout = { commandDispatcher.dispatch(AppCommand.ABOUT) },
        onQuit = requestClose,
    )
}

@Composable
private fun DesktopWindowContent(
    focusRequester: FocusRequester,
    keyboardShortcuts: KeyboardShortcuts,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .onPreviewKeyEvent(keyboardShortcuts::handleKeyEvent),
    ) {
        content()
    }
}

/**
 * Remember window state with persistence.
 */
@Composable
private fun rememberPersistentWindowState(): WindowState {
    val prefs = remember { Preferences.userNodeForPackage(AppInfo::class.java) }
    val workAreas = remember { currentMonitorWorkAreas() }
    val primaryArea = workAreas.firstOrNull() ?: run {
        val screenSize = Toolkit.getDefaultToolkit().screenSize
        Rectangle(0, 0, screenSize.width.coerceAtLeast(1), screenSize.height.coerceAtLeast(1))
    }
    val defaultWidth = DEFAULT_WINDOW_WIDTH.coerceAtMost(primaryArea.width.coerceAtLeast(1))
    val defaultHeight = DEFAULT_WINDOW_HEIGHT.coerceAtMost(primaryArea.height.coerceAtLeast(1))
    val defaultX = primaryArea.x + (primaryArea.width - defaultWidth) / 2
    val defaultY = primaryArea.y + (primaryArea.height - defaultHeight) / 2

    val restored = resolveRestoredWindowBounds(
        savedX = prefs.getInt("window.x", defaultX),
        savedY = prefs.getInt("window.y", defaultY),
        savedWidth = prefs.getInt("window.width", defaultWidth),
        savedHeight = prefs.getInt("window.height", defaultHeight),
        workAreas = workAreas.ifEmpty { listOf(primaryArea) },
    )
    val savedMaximized = prefs.getBoolean("window.maximized", false)

    return rememberWindowState(
        placement = if (savedMaximized) WindowPlacement.Maximized else WindowPlacement.Floating,
        size = DpSize(restored.width.dp, restored.height.dp),
        position = WindowPosition(restored.x.dp, restored.y.dp),
    )
}

internal fun currentMonitorWorkAreas(): List<Rectangle> = runCatching {
    val toolkit = Toolkit.getDefaultToolkit()
    val environment = GraphicsEnvironment.getLocalGraphicsEnvironment()
    environment.screenDevices.sortedBy { it != environment.defaultScreenDevice }.mapNotNull { device ->
        val config = device.defaultConfiguration ?: return@mapNotNull null
        val bounds = config.bounds
        val insets = toolkit.getScreenInsets(config)
        val width = (bounds.width - insets.left - insets.right).coerceAtLeast(1)
        val height = (bounds.height - insets.top - insets.bottom).coerceAtLeast(1)
        Rectangle(bounds.x + insets.left, bounds.y + insets.top, width, height)
    }
}.getOrDefault(emptyList())

internal fun resolveRestoredWindowBounds(
    savedX: Int,
    savedY: Int,
    savedWidth: Int,
    savedHeight: Int,
    workAreas: List<Rectangle>,
): Rectangle {
    require(workAreas.isNotEmpty()) { "At least one monitor work area is required" }
    val primary = workAreas.first()
    val savedCenterX = savedX + savedWidth / 2
    val savedCenterY = savedY + savedHeight / 2
    val targetArea = workAreas.firstOrNull { area ->
        area.contains(savedCenterX, savedCenterY)
    } ?: workAreas.firstOrNull { area ->
        Rectangle(savedX, savedY, savedWidth.coerceAtLeast(1), savedHeight.coerceAtLeast(1)).intersects(area)
    } ?: primary

    val minWidth = MIN_WINDOW_WIDTH.coerceAtMost(targetArea.width.coerceAtLeast(1))
    val minHeight = MIN_WINDOW_HEIGHT.coerceAtMost(targetArea.height.coerceAtLeast(1))
    val width = savedWidth.coerceIn(minWidth, targetArea.width.coerceAtLeast(1))
    val height = savedHeight.coerceIn(minHeight, targetArea.height.coerceAtLeast(1))
    return Rectangle(
        savedX.coerceIn(targetArea.x, targetArea.x + targetArea.width - width),
        savedY.coerceIn(targetArea.y, targetArea.y + targetArea.height - height),
        width,
        height,
    )
}

/**
 * Save window state to preferences.
 */
private fun saveWindowState(windowState: WindowState) {
    runCatching {
        val prefs = Preferences.userNodeForPackage(AppInfo::class.java)
        prefs.putInt("window.width", windowState.size.width.value.toInt())
        prefs.putInt("window.height", windowState.size.height.value.toInt())
        prefs.putInt("window.x", windowState.position.x.value.toInt())
        prefs.putInt("window.y", windowState.position.y.value.toInt())
        prefs.putBoolean("window.maximized", windowState.placement == WindowPlacement.Maximized)
        prefs.putLong("window.savedAt", System.currentTimeMillis())
        prefs.sync()
    }
}

private const val DEFAULT_WINDOW_WIDTH = 1200
private const val DEFAULT_WINDOW_HEIGHT = 800
private const val MIN_WINDOW_WIDTH = 480
private const val MIN_WINDOW_HEIGHT = 360
private const val DEFAULT_FOCUS_LOCK_DELAY_MS = 30_000L
private const val MAXIMUM_BIOMETRIC_FOCUS_LOSS_MS = 60_000L
