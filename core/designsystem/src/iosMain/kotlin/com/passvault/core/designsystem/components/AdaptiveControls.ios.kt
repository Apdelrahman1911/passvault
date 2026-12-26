@file:OptIn(
    kotlinx.cinterop.BetaInteropApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package com.passvault.core.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.UIKitInteropInteractionMode
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import io.github.nativra.ui.ExperimentalNativraUiApi
import io.github.nativra.ui.dropdown.AdaptiveDropDownItem
import io.github.nativra.ui.dropdown.AdaptiveDropDownSection
import io.github.nativra.ui.sheet.AdaptiveBottomSheet
import io.github.nativra.ui.sheet.rememberAdaptiveSheetState
import io.github.nativra.ui.uikit.UIKitImage
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.useContents
import kotlinx.coroutines.delay
import platform.CoreGraphics.CGPoint
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarIdentifierGregorian
import platform.Foundation.NSDate
import platform.Foundation.NSLocale
import platform.Foundation.NSTimeZone
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUUID
import platform.Foundation.currentLocale
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.timeZoneForSecondsFromGMT
import kotlin.math.floor
import platform.QuartzCore.CATransaction
import platform.UIKit.UIAction
import platform.UIKit.UIButton
import platform.UIKit.UIColor
import platform.UIKit.UIContextMenuConfiguration
import platform.UIKit.UIContextMenuInteraction
import platform.UIKit.UIContextMenuInteractionAnimatingProtocol
import platform.UIKit.UIContextMenuInteractionDelegateProtocol
import platform.UIKit.UIControlEventValueChanged
import platform.UIKit.UIDatePicker
import platform.UIKit.UIDatePickerMode
import platform.UIKit.UIDatePickerStyle
import platform.UIKit.UIImage
import platform.UIKit.UIMenu
import platform.UIKit.UIMenuElementAttributesDisabled
import platform.UIKit.UIMenuElementAttributesDestructive
import platform.UIKit.UIMenuOptionsDisplayInline
import platform.UIKit.UISemanticContentAttributeForceLeftToRight
import platform.UIKit.UISemanticContentAttributeForceRightToLeft
import platform.UIKit.UIUserInterfaceStyle
import platform.UIKit.UIView
import platform.UIKit.accessibilityLabel
import platform.UIKit.isAccessibilityElement
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.objc.sel_registerName

@OptIn(ExperimentalNativraUiApi::class)
@Suppress("LongParameterList", "UnusedParameter", "UNUSED_PARAMETER")
@Composable
actual fun BoxScope.PassVaultAdaptiveDropDown(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    iosItems: List<AdaptiveDropDownItem>,
    modifier: Modifier,
    anchorAlignment: Alignment,
    iosSections: List<AdaptiveDropDownSection>,
    materialContent: @Composable ColumnScope.() -> Unit,
) {
    val direction = LocalLayoutDirection.current
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    var redrawSignal by remember { mutableIntStateOf(0) }
    var redrawPulse by remember { mutableIntStateOf(0) }
    val button = remember { PassVaultDropDownButton() }

    LaunchedEffect(redrawSignal) {
        if (redrawSignal == 0) return@LaunchedEffect
        redrawPulse++
        delay(80)
        nudgeHostRedraw(button)
        redrawPulse++
        delay(160)
        nudgeHostRedraw(button)
        redrawPulse++
    }

    SideEffect {
        button.onDismissRequest = onDismissRequest
        button.onRedrawRequested = {
            nudgeHostRedraw(button)
            redrawSignal++
        }
        button.updateModel(iosItems, iosSections)
        button.applyStyle(isDark = isDark, direction = direction)
        button.setMenuExpanded(expanded)
    }
    DisposableEffect(button) { onDispose { button.dispose() } }

    // Placed as an overlay so Compose never punches a BlendMode.Clear hole over sibling
    // trigger controls (workaround for Nativra/Nativra#187).
    val anchorModifier = if (expanded) {
        Modifier.matchParentSize()
    } else {
        Modifier.size(1.dp).align(anchorAlignment)
    }
    UIKitView(
        factory = { button },
        modifier = anchorModifier,
        properties = UIKitInteropProperties(
            interactionMode = null,
            isNativeAccessibilityEnabled = false,
            placedAsOverlay = true,
        ),
        onRelease = { it.dispose() },
    )
    if (redrawPulse > 0) {
        Box(
            modifier = Modifier
                .size(1.dp)
                .alpha(if (redrawPulse % 2 == 0) 0f else 0.001f),
        )
    }
}

private class PassVaultDropDownButton :
    UIButton(frame = CGRectMake(0.0, 0.0, 0.0, 0.0)),
    UIContextMenuInteractionDelegateProtocol {

    var onDismissRequest: () -> Unit = {}
    var onRedrawRequested: () -> Unit = {}

    private var items: List<AdaptiveDropDownItem> = emptyList()
    private var sections: List<AdaptiveDropDownSection> = emptyList()
    private var requestedExpanded = false
    private var presented = false
    private var opening = false
    private var dismissing = false
    private var reopenAfterDismiss = false
    private var disposed = false
    private var activeId: NSUUID? = null

    init {
        opaque = false
        backgroundColor = UIColor.clearColor
        showsMenuAsPrimaryAction = true
        isAccessibilityElement = false
    }

    fun updateModel(newItems: List<AdaptiveDropDownItem>, newSections: List<AdaptiveDropDownSection>) {
        items = newItems
        sections = newSections
    }

    fun applyStyle(isDark: Boolean, direction: LayoutDirection) {
        overrideUserInterfaceStyle = if (isDark) {
            UIUserInterfaceStyle.UIUserInterfaceStyleDark
        } else {
            UIUserInterfaceStyle.UIUserInterfaceStyleLight
        }
        semanticContentAttribute = if (direction == LayoutDirection.Rtl) {
            UISemanticContentAttributeForceRightToLeft
        } else {
            UISemanticContentAttributeForceLeftToRight
        }
    }

    fun setMenuExpanded(expanded: Boolean) {
        requestedExpanded = expanded
        updatePresentation()
    }

    private fun hasItems(): Boolean = items.isNotEmpty() || sections.any { it.items.isNotEmpty() }

    private fun updatePresentation() {
        if (disposed) return
        if (!requestedExpanded) {
            reopenAfterDismiss = false
            if (presented || opening) contextMenuInteraction?.dismissMenu()
        } else if (!hasItems()) {
            requestedExpanded = false
            reopenAfterDismiss = false
            onDismissRequest()
        } else if (dismissing) {
            reopenAfterDismiss = true
        } else if (canOpenMenu()) {
            opening = true
            menu = buildNativeMenu()
            performPrimaryAction()
        }
    }

    private fun canOpenMenu(): Boolean =
        !presented && !opening && !dismissing && window != null && hasItems() &&
            bounds.useContents { size.width > 0.0 && size.height > 0.0 }

    private fun buildNativeMenu(): UIMenu {
        val topActions = items.map { buildAction(it) }
        val inlineSections = sections.map { section ->
            UIMenu.menuWithTitle(
                title = section.title,
                image = null,
                identifier = null,
                options = UIMenuOptionsDisplayInline,
                children = section.items.map { buildAction(it) },
            )
        }
        return UIMenu.menuWithTitle(title = "", children = topActions + inlineSections)
    }

    private fun buildAction(item: AdaptiveDropDownItem): UIAction {
        val image = when (val icon = item.iosIcon) {
            is UIKitImage.SystemName -> UIImage.systemImageNamed(icon.name)
            else -> null
        }
        return UIAction.actionWithTitle(
            title = item.title,
            image = image,
            identifier = null,
        ) { _ ->
            if (disposed) return@actionWithTitle
            requestedExpanded = false
            item.onClick()
            dispatch_async(dispatch_get_main_queue()) {
                if (!disposed) onRedrawRequested()
            }
        }.apply {
            var flags = 0uL
            if (item.isDestructive) flags = flags or UIMenuElementAttributesDestructive
            if (item.isDisabled) flags = flags or UIMenuElementAttributesDisabled
            attributes = flags
        }
    }

    override fun didMoveToWindow() {
        super.didMoveToWindow()
        if (window != null) {
            dispatch_async(dispatch_get_main_queue()) { updatePresentation() }
        }
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        if (window != null && bounds.useContents { size.width > 0.0 && size.height > 0.0 }) {
            dispatch_async(dispatch_get_main_queue()) { updatePresentation() }
        }
    }

    @ObjCSignatureOverride
    override fun contextMenuInteraction(
        interaction: UIContextMenuInteraction,
        configurationForMenuAtLocation: CValue<CGPoint>,
    ): UIContextMenuConfiguration? {
        val requestedMenu = if (interaction.objcPtr() == contextMenuInteraction?.objcPtr()) menu else null
        if (requestedMenu == null) {
            if (interaction.objcPtr() == contextMenuInteraction?.objcPtr()) opening = false
            return null
        }
        val identifier = activeId ?: NSUUID().also { activeId = it }
        return UIContextMenuConfiguration.configurationWithIdentifier(
            identifier = identifier,
            previewProvider = null,
            actionProvider = { requestedMenu },
        )
    }

    @ObjCSignatureOverride
    override fun contextMenuInteraction(
        interaction: UIContextMenuInteraction,
        willDisplayMenuForConfiguration: UIContextMenuConfiguration,
        animator: UIContextMenuInteractionAnimatingProtocol?,
    ) {
        super<UIButton>.contextMenuInteraction(
            interaction,
            willDisplayMenuForConfiguration = willDisplayMenuForConfiguration,
            animator = animator,
        )
        val owns = interaction.objcPtr() == contextMenuInteraction?.objcPtr() &&
            activeId?.let { it == willDisplayMenuForConfiguration.identifier } == true
        if (!owns) return
        opening = false
        dismissing = false
        presented = true
        if (!requestedExpanded || disposed) interaction.dismissMenu()
    }

    @ObjCSignatureOverride
    override fun contextMenuInteraction(
        interaction: UIContextMenuInteraction,
        willEndForConfiguration: UIContextMenuConfiguration,
        animator: UIContextMenuInteractionAnimatingProtocol?,
    ) {
        super<UIButton>.contextMenuInteraction(
            interaction,
            willEndForConfiguration = willEndForConfiguration,
            animator = animator,
        )
        val owns = interaction.objcPtr() == contextMenuInteraction?.objcPtr() &&
            activeId?.let { it == willEndForConfiguration.identifier } == true
        if (!owns) return
        dismissing = true
        val finish = {
            activeId = null
            opening = false
            presented = false
            dismissing = false
            menu = null
            if (!disposed) {
                if (reopenAfterDismiss && requestedExpanded) {
                    reopenAfterDismiss = false
                    updatePresentation()
                } else if (requestedExpanded) {
                    requestedExpanded = false
                    onDismissRequest()
                }
                onRedrawRequested()
            }
        }
        if (animator != null) animator.addCompletion(finish) else finish()
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        activeId = null
        opening = false
        presented = false
        dismissing = false
        reopenAfterDismiss = false
        requestedExpanded = false
        onDismissRequest = {}
        onRedrawRequested = {}
        contextMenuInteraction?.dismissMenu()
        menu = null
    }
}

private fun nudgeHostRedraw(view: UIView) {
    dispatch_async(dispatch_get_main_queue()) {
        val root = view.window?.rootViewController?.view
        root?.setNeedsLayout()
        root?.setNeedsDisplay()
        root?.layer?.setNeedsDisplay()
        view.superview?.setNeedsLayout()
        view.superview?.setNeedsDisplay()
        view.superview?.layer?.setNeedsDisplay()
        CATransaction.flush()
    }
}

@Suppress("LongParameterList", "UnusedParameter", "UNUSED_PARAMETER")
@Composable
actual fun PassVaultCompactDatePicker(
    selectedDateMillis: Long,
    onDateSelected: (Long) -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    placeholder: String,
    confirmText: String,
    dismissText: String,
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val direction = LocalLayoutDirection.current
    val fontScale = LocalDensity.current.fontScale
    val currentOnDateSelected by rememberUpdatedState(onDateSelected)

    val holder = remember {
        NativeCompactDatePickerHolder(
            initialDateMillis = normalizeUtcDayStartMillis(selectedDateMillis),
            onDateSelected = { millis -> currentOnDateSelected(millis) },
        )
    }
    var pickerSize by remember(holder) { mutableStateOf(holder.measureCompactSize()) }

    DisposableEffect(holder) {
        onDispose { holder.dispose() }
    }

    SideEffect {
        holder.update(
            dateMillis = normalizeUtcDayStartMillis(selectedDateMillis),
            enabled = enabled,
            tintColor = primaryColor.toIosColor(),
            isDark = isDark,
            direction = direction,
            placeholder = placeholder,
        )
        val measured = holder.measureCompactSize()
        if (measured != pickerSize) {
            pickerSize = measured
        }
    }
    LaunchedEffect(fontScale, direction) {
        val measured = holder.measureCompactSize()
        if (measured != pickerSize) {
            pickerSize = measured
        }
    }

    // Native compact UIDatePicker placed as a transparent overlay so zero gray backing rectangle
    // or BlendMode.Clear cutout ever appears inside Compose cards (workaround for Nativra#185).
    UIKitView(
        factory = { holder.picker },
        onRelease = { holder.dispose() },
        properties = UIKitInteropProperties(
            interactionMode = UIKitInteropInteractionMode.NonCooperative,
            placedAsOverlay = true,
        ),
        modifier = modifier.size(pickerSize),
    )
}

private class NativeCompactDatePickerHolder(
    initialDateMillis: Long,
    private val onDateSelected: (Long) -> Unit,
) {
    private val utcZone = NSTimeZone.timeZoneForSecondsFromGMT(0)
    private val calendar = NSCalendar(calendarIdentifier = NSCalendarIdentifierGregorian).apply {
        timeZone = utcZone
    }
    private val selector = sel_registerName("onDateChanged:")
    private var appliedLocaleKey: String? = activeIosLocaleKey()
    private var disposed = false

    private val target = object : NSObject() {
        @Suppress("unused")
        @ObjCAction
        fun onDateChanged(sender: UIDatePicker) {
            if (disposed) return
            onDateSelected(sender.date.toUtcDayStartMillis())
        }
    }

    val picker: UIDatePicker = UIDatePicker().apply {
        locale = iosLocaleForKey(appliedLocaleKey)
        this.calendar = this@NativeCompactDatePickerHolder.calendar
        timeZone = utcZone
        datePickerMode = UIDatePickerMode.UIDatePickerModeDate
        preferredDatePickerStyle = UIDatePickerStyle.UIDatePickerStyleCompact
        opaque = false
        backgroundColor = UIColor.clearColor
        setDate(NSDate.dateWithTimeIntervalSince1970(initialDateMillis / 1000.0), animated = false)
        addTarget(
            target = this@NativeCompactDatePickerHolder.target,
            action = selector,
            forControlEvents = UIControlEventValueChanged,
        )
    }

    fun update(
        dateMillis: Long,
        enabled: Boolean,
        tintColor: UIColor,
        isDark: Boolean,
        direction: LayoutDirection,
        placeholder: String,
    ) {
        if (disposed) return
        val desiredLocaleKey = activeIosLocaleKey()
        if (desiredLocaleKey != appliedLocaleKey) {
            appliedLocaleKey = desiredLocaleKey
            picker.locale = iosLocaleForKey(desiredLocaleKey)
        }
        picker.enabled = enabled
        picker.tintColor = tintColor
        picker.opaque = false
        picker.backgroundColor = UIColor.clearColor
        picker.accessibilityLabel = placeholder.ifBlank { null }
        picker.overrideUserInterfaceStyle = if (isDark) {
            UIUserInterfaceStyle.UIUserInterfaceStyleDark
        } else {
            UIUserInterfaceStyle.UIUserInterfaceStyleLight
        }
        picker.semanticContentAttribute = if (direction == LayoutDirection.Rtl) {
            UISemanticContentAttributeForceRightToLeft
        } else {
            UISemanticContentAttributeForceLeftToRight
        }
        if (picker.date.toUtcDayStartMillis() != dateMillis) {
            picker.setDate(NSDate.dateWithTimeIntervalSince1970(dateMillis / 1000.0), animated = false)
        }
    }

    fun measureCompactSize(): DpSize {
        val fitted = picker.sizeThatFits(CGSizeMake(0.0, 0.0))
        return fitted.useContents {
            DpSize(
                width = width.coerceIn(108.0, 240.0).dp,
                height = height.coerceIn(34.0, 64.0).dp,
            )
        }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        picker.removeTarget(
            target = target,
            action = selector,
            forControlEvents = UIControlEventValueChanged,
        )
    }
}

private fun activeIosLocaleKey(): String? =
    (NSUserDefaults.standardUserDefaults.arrayForKey("AppleLanguages")
        ?.firstOrNull() as? String)
        ?.takeIf { it.isNotBlank() }

private fun iosLocaleForKey(key: String?): NSLocale =
    if (key != null) NSLocale(localeIdentifier = key) else NSLocale.currentLocale

private fun normalizeUtcDayStartMillis(epochMillis: Long): Long {
    val seconds = if (epochMillis >= 0L) epochMillis / 1_000L else (epochMillis - 999L) / 1_000L
    val day = if (seconds >= 0L) seconds / 86_400L else (seconds - 86_399L) / 86_400L
    return day * 86_400_000L
}

private fun NSDate.toUtcDayStartMillis(): Long {
    val seconds = floor(timeIntervalSince1970).toLong()
    val day = if (seconds >= 0L) seconds / 86_400L else (seconds - 86_399L) / 86_400L
    return day * 86_400_000L
}

private fun Color.toIosColor(): UIColor = UIColor.colorWithRed(
    red = red.toDouble(),
    green = green.toDouble(),
    blue = blue.toDouble(),
    alpha = alpha.toDouble(),
)

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongParameterList")
@Composable
actual fun PassVaultAdaptiveSheetDialog(
    onDismissRequest: () -> Unit,
    title: String?,
    modifier: Modifier,
    dismissible: Boolean,
    confirmInFooter: Boolean,
    confirmAction: (@Composable () -> Unit)?,
    dismissAction: (@Composable () -> Unit)?,
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheetState = rememberAdaptiveSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { value -> dismissible || value != SheetValue.Hidden },
    )
    val sheetBackground = MaterialTheme.colorScheme.surfaceContainerLow

    AdaptiveBottomSheet(
        onDismissRequest = { if (dismissible) onDismissRequest() },
        adaptiveSheetState = sheetState,
        containerColor = sheetBackground,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier,
    ) {
        Surface(
            color = sheetBackground,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding()
                    .navigationBarsPadding(),
            ) {
                IosSheetNavigationBar(
                    title = title,
                    leadingAction = dismissAction,
                    trailingAction = if (confirmInFooter) null else confirmAction,
                )
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    content()
                    if (confirmInFooter && confirmAction != null) {
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            confirmAction()
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

@Composable
private fun IosSheetNavigationBar(
    title: String?,
    leadingAction: (@Composable () -> Unit)?,
    trailingAction: (@Composable () -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.defaultMinSize(minWidth = 72.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            leadingAction?.invoke()
        }
        Box(
            modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (!title.isNullOrBlank()) {
                Text(
                    text = title,
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            modifier = Modifier.defaultMinSize(minWidth = 72.dp),
            contentAlignment = Alignment.CenterEnd,
        ) {
            trailingAction?.invoke()
        }
    }
}

@Composable
actual fun passVaultSwitchColors(): SwitchColors {
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.background.luminance() < 0.5f
    val checkedThumb = if (scheme.primary.luminance() >= 0.55f) scheme.onPrimary else Color.White
    val uncheckedTrack = if (isDark) Color(0x52787880) else Color(0x2E787880)
    val disabledUncheckedTrack = if (isDark) Color(0x2E787880) else Color(0x1A787880)
    return SwitchDefaults.colors(
        checkedThumbColor = checkedThumb,
        checkedTrackColor = scheme.primary,
        checkedBorderColor = Color.Transparent,
        uncheckedThumbColor = Color.White,
        uncheckedTrackColor = uncheckedTrack,
        uncheckedBorderColor = Color.Transparent,
        disabledCheckedThumbColor = checkedThumb.copy(alpha = 0.7f),
        disabledCheckedTrackColor = scheme.primary.copy(alpha = 0.35f),
        disabledCheckedBorderColor = Color.Transparent,
        disabledUncheckedThumbColor = Color.White.copy(alpha = 0.7f),
        disabledUncheckedTrackColor = disabledUncheckedTrack,
        disabledUncheckedBorderColor = Color.Transparent,
    )
}

@Composable
actual fun passVaultSliderColors(): SliderColors {
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.background.luminance() < 0.5f
    val thumbColor = if (scheme.primary.luminance() >= 0.55f) scheme.onPrimary else Color.White
    val inactiveTrack = if (isDark) Color(0x4D787880) else Color(0x2E787880)
    return SliderDefaults.colors(
        thumbColor = thumbColor,
        disabledThumbColor = thumbColor.copy(alpha = 0.6f),
        activeTrackColor = scheme.primary,
        inactiveTrackColor = inactiveTrack,
        activeTickColor = thumbColor.copy(alpha = 0.55f),
        inactiveTickColor = scheme.onSurfaceVariant.copy(alpha = 0.35f),
    )
}
