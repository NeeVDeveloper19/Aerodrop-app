package com.example.sendanywhere.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.LaptopMac
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.PhoneIphone
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastRoundToInt
import com.example.sendanywhere.model.ActiveTransferSession
import com.example.sendanywhere.model.DevicePlatform
import com.example.sendanywhere.model.FormatUtils
import com.example.sendanywhere.model.IncomingTransferOffer
import com.example.sendanywhere.model.NearbyPeer
import com.example.sendanywhere.model.RelayTransportMode
import com.example.sendanywhere.model.ShareMode
import com.example.sendanywhere.model.TransferState
import com.example.sendanywhere.nfc.NfcAvailability
import com.example.sendanywhere.nfc.NfcShareManager
import com.example.sendanywhere.ui.theme.AppThemeMode
import com.example.sendanywhere.ui.theme.CoralRose
import com.example.sendanywhere.ui.theme.CyberCyan
import com.example.sendanywhere.ui.theme.EmeraldMint
import com.example.sendanywhere.ui.theme.LiquidBlue
import com.example.sendanywhere.ui.theme.LocalIsDarkTheme
import com.example.sendanywhere.utils.QrCodeGenerator
import com.example.sendanywhere.viewmodel.MainTab
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.shapes.Capsule

@Composable
fun GlassBentoCard(
    modifier: Modifier = Modifier,
    highlightBorder: Boolean = false,
    useOverlayBackdrop: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(18.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    LiquidGlassCard(
        modifier = modifier,
        tier = LiquidGlassTier.PRIMARY_CARD,
        cornerRadius = 28.dp,
        highlightBorder = highlightBorder,
        useOverlayBackdrop = useOverlayBackdrop,
        contentPadding = contentPadding,
        onClick = onClick,
        content = content
    )
}

@Composable
fun AeroDropLogoMark(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(Brush.linearGradient(listOf(LiquidBlue, CyberCyan))),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(19.dp)) {
            val w = size.width
            val h = size.height
            val beam = Path().apply {
                moveTo(w * 0.90f, h * 0.14f)
                lineTo(w * 0.50f, h * 0.90f)
                lineTo(w * 0.34f, h * 0.62f)
                lineTo(w * 0.10f, h * 0.48f)
                close()
            }
            drawPath(path = beam, color = Color.White)
            val fold = Path().apply {
                moveTo(w * 0.90f, h * 0.14f)
                lineTo(w * 0.44f, h * 0.72f)
                lineTo(w * 0.34f, h * 0.62f)
                close()
            }
            drawPath(path = fold, color = Color(0xFFBAE6FD).copy(alpha = 0.75f))
        }
    }
}

@Composable
fun TopBrandBar(
    deviceName: String,
    isWifiConnected: Boolean,
    onOpenCrossPlatformSheet: () -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 580.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        val isCompact = maxWidth < 360.dp
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            LiquidLensBox(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .height(46.dp),
                tier = LiquidGlassTier.ELEVATED_CONTROL,
                cornerRadius = 999.dp,
                useOverlayBackdrop = false
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxHeight()
                        .padding(
                            start = 6.dp,
                            end = if (isCompact) 11.dp else 14.dp
                        ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AeroDropLogoMark()
                    Spacer(modifier = Modifier.width(9.dp))
                    Column(verticalArrangement = Arrangement.Center) {
                        Text(
                            text = "AeroDrop",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.ExtraBold,
                                lineHeight = 18.sp
                            ),
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (isWifiConnected) EmeraldMint else CyberCyan)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = deviceName,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.sp,
                                    lineHeight = 12.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LiquidLensBox(
                    modifier = Modifier.height(46.dp),
                    tier = LiquidGlassTier.ELEVATED_CONTROL,
                    cornerRadius = 999.dp,
                    useOverlayBackdrop = false,
                    onClick = onOpenCrossPlatformSheet
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxHeight()
                            .padding(horizontal = if (isCompact) 11.dp else 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PhoneIphone,
                            contentDescription = "Apple & Cross-Platform",
                            tint = CyberCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (isCompact) "iOS" else "iOS / Mac",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                LiquidLensBox(
                    modifier = Modifier.size(46.dp),
                    tier = LiquidGlassTier.ELEVATED_CONTROL,
                    cornerRadius = 999.dp,
                    useOverlayBackdrop = false,
                    onClick = onOpenCrossPlatformSheet
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Settings",
                            tint = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            }
        }
    }
}

private class TabBarWidthRef(var px: Float = 1f)

/**
 * Reusable Kyant0 / Square-style Liquid Glass segmented pill bar using `rememberCombinedBackdrop`
 * and `DampedDragAnimation`. Keeps the outer floating glass capsule completely cached in VRAM
 * while the magnifying chromatic glass droplet glides smoothly at locked 120Hz.
 */
@Composable
fun LiquidGlassTabBar(
    selectedIndex: Int,
    tabsCount: Int,
    onSelectIndex: (Int) -> Unit,
    backdrop: Backdrop?,
    barHeight: Dp,
    modifier: Modifier = Modifier,
    accentColor: Color = LiquidBlue,
    content: @Composable RowScope.() -> Unit,
) {
    val isDark = LocalIsDarkTheme.current
    val isPreview = LocalInspectionMode.current
    val isLightTheme = !isDark

    val containerColor =
        if (isLightTheme) Color(0xFFFFFFFF).copy(alpha = 0.56f)
        else Color(0xFF0E162B).copy(alpha = 0.44f)

    if (isPreview || backdrop == null) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .height(barHeight)
                .clip(RoundedCornerShape(999.dp))
                .background(containerColor)
                .padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )
        return
    }

    val tabsBackdrop = rememberLayerBackdrop()
    val density = LocalDensity.current
    val horizontalPadPx = remember(density) { with(density) { 8f.dp.toPx() } }
    val widthRef = remember { TabBarWidthRef() }

    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val animationScope = rememberCoroutineScope()
    var currentIndex by remember { mutableIntStateOf(selectedIndex) }
    val latestOnSelectIndex by rememberUpdatedState(onSelectIndex)

    val dampedDragAnimation = remember(animationScope, tabsCount) {
        DampedDragAnimation(
            animationScope = animationScope,
            initialValue = selectedIndex.toFloat(),
            valueRange = 0f..(tabsCount - 1).toFloat(),
            visibilityThreshold = 0.001f,
            initialScale = 1f,
            pressedScale = 68f / 56f,
            onDragStarted = {},
            onDragStopped = {
                val targetIndex = targetValue.fastRoundToInt().fastCoerceIn(0, tabsCount - 1)
                currentIndex = targetIndex
                animateToValue(targetIndex.toFloat())
                latestOnSelectIndex(targetIndex)
            },
            onDrag = { _, dragAmount ->
                val tabW = ((widthRef.px - horizontalPadPx) / tabsCount).coerceAtLeast(1f)
                updateValue(
                    (targetValue + dragAmount.x / tabW * if (isLtr) 1f else -1f)
                        .fastCoerceIn(0f, (tabsCount - 1).toFloat())
                )
            }
        )
    }

    LaunchedEffect(selectedIndex) {
        if (currentIndex != selectedIndex) {
            currentIndex = selectedIndex
            dampedDragAnimation.animateToValue(selectedIndex.toFloat())
        }
    }

    val combinedBackdrop = rememberCombinedBackdrop(backdrop, tabsBackdrop)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { widthRef.px = it.width.toFloat() },
        contentAlignment = Alignment.CenterStart
    ) {
        // Static outer floating glass capsule (cached in VRAM during droplet glide)
        Row(
            modifier = Modifier
                .drawBackdrop(
                    backdrop = backdrop,
                    shape = { Capsule() },
                    effects = {
                        vibrancy()
                        lens(14f.dp.toPx(), 18f.dp.toPx(), depthEffect = false, chromaticAberration = false)
                    },
                    highlight = {
                        Highlight(
                            width = 0.6.dp,
                            blurRadius = 0.dp,
                            alpha = if (isDark) 0.80f else 0.90f
                        )
                    },
                    onDrawSurface = { drawRect(containerColor) }
                )
                .height(barHeight)
                .fillMaxWidth()
                .padding(4f.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )

        // Hidden accent-tinted label layer refracted cleanly inside the floating lens pill
        Row(
            modifier = Modifier
                .clearAndSetSemantics {}
                .alpha(0f)
                .layerBackdrop(tabsBackdrop)
                .height(barHeight - 8.dp)
                .fillMaxWidth()
                .padding(horizontal = 4f.dp)
                .graphicsLayer(colorFilter = ColorFilter.tint(accentColor)),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )

        // Draggable / Damped-Spring Chromatic Liquid Glass Lens Droplet
        Box(
            modifier = Modifier
                .padding(horizontal = 4f.dp)
                .graphicsLayer {
                    val tabW = ((widthRef.px - horizontalPadPx) / tabsCount).coerceAtLeast(1f)
                    translationX =
                        if (isLtr) dampedDragAnimation.value * tabW
                        else size.width - (dampedDragAnimation.value + 1f) * tabW
                }
                .then(dampedDragAnimation.modifier)
                .drawBackdrop(
                    backdrop = combinedBackdrop,
                    shape = { Capsule() },
                    effects = {
                        lens(
                            refractionHeight = 10f.dp.toPx(),
                            refractionAmount = 17f.dp.toPx(),
                            depthEffect = true,
                            chromaticAberration = true
                        )
                    },
                    highlight = {
                        Highlight(width = 0.6.dp, blurRadius = 0.dp, alpha = 0.72f)
                    },
                    layerBlock = {
                        scaleX = dampedDragAnimation.scaleX
                        scaleY = dampedDragAnimation.scaleY
                        val velocity = dampedDragAnimation.velocity / 10f
                        scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
                        scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
                    },
                    onDrawSurface = {
                        val progress = dampedDragAnimation.pressProgress
                        drawRect(
                            if (isLightTheme) Color.White.copy(alpha = 0.26f)
                            else Color.White.copy(alpha = 0.13f),
                            alpha = 1f - progress
                        )
                        drawRect(Color.Black.copy(alpha = 0.03f * progress))
                    }
                )
                .height(barHeight - 8.dp)
                .fillMaxWidth(1f / tabsCount)
        )
    }
}

@Composable
fun ModeSegmentedPill(
    selectedMode: ShareMode,
    onSelectMode: (ShareMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val modes = ShareMode.entries
    val selectedIndex = modes.indexOf(selectedMode)
    val backdrop = LocalWallpaperBackdrop.current

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val isCompact = maxWidth < 340.dp
        LiquidGlassTabBar(
            selectedIndex = selectedIndex,
            tabsCount = modes.size,
            onSelectIndex = { idx ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onSelectMode(modes[idx])
            },
            backdrop = backdrop,
            barHeight = 62.dp,
            accentColor = if (selectedMode == ShareMode.NEARBY) CyberCyan else LiquidBlue
        ) {
            modes.forEach { mode ->
                val isSelected = mode == selectedMode
                val primaryColor = if (isSelected) MaterialTheme.colorScheme.onBackground
                else MaterialTheme.colorScheme.onBackground.copy(alpha = 0.78f)
                val subColor = if (isSelected) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                Row(
                    modifier = Modifier
                        .clip(Capsule())
                        .clickable(
                            interactionSource = null,
                            indication = null,
                            role = Role.Tab,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelectMode(mode)
                            }
                        )
                        .fillMaxHeight()
                        .weight(1f)
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = if (mode == ShareMode.NEARBY) Icons.Rounded.WifiTethering else Icons.Rounded.Public,
                        contentDescription = null,
                        tint = if (isSelected) (if (mode == ShareMode.NEARBY) CyberCyan else LiquidBlue) else primaryColor,
                        modifier = Modifier.size(if (isCompact) 16.dp else 18.dp)
                    )
                    Spacer(modifier = Modifier.width(if (isCompact) 5.dp else 8.dp))
                    Column {
                        Text(
                            text = mode.title,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = primaryColor,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (mode == ShareMode.NEARBY) {
                                if (isCompact) "Wi-Fi • Cross-OS" else "Wi-Fi • Apple/Android"
                            } else {
                                if (isCompact) "Any Distance" else "Global • 0-Wait"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = subColor,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ZeroWaitPipelineBanner(
    mode: ShareMode,
    isGlobalRelayConfigured: Boolean = false,
    autoHotspotBoost: Boolean = true,
    onToggleAutoHotspot: ((Boolean) -> Unit)? = null,
    onConfigureRelay: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val accentTint = if (mode == ShareMode.ANYWHERE && !isGlobalRelayConfigured) CyberCyan else EmeraldMint
    LiquidLensBox(
        modifier = modifier.fillMaxWidth(),
        tier = LiquidGlassTier.PRIMARY_CARD,
        cornerRadius = 22.dp,
        tintColor = if ((mode == ShareMode.ANYWHERE && isGlobalRelayConfigured) || (mode == ShareMode.NEARBY && autoHotspotBoost)) {
            EmeraldMint
        } else {
            LiquidBlue
        },
        tintAlpha = 0.18f,
        onClick = onConfigureRelay
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(accentTint.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (mode == ShareMode.ANYWHERE) Icons.Rounded.Public else Icons.Rounded.Bolt,
                    contentDescription = null,
                    tint = accentTint,
                    modifier = Modifier.size(19.dp)
                )
            }
            Spacer(modifier = Modifier.width(11.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when {
                        mode == ShareMode.NEARBY && autoHotspotBoost -> "Auto 5GHz Hotspot + Wi-Fi"
                        mode == ShareMode.NEARBY -> "Instant Wi-Fi + Apple Web Bridge"
                        isGlobalRelayConfigured -> "Zero-Wait Global Stream Ready"
                        else -> "Zero-Wait Direct & Anywhere Stream"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when {
                        mode == ShareMode.NEARBY && autoHotspotBoost ->
                            "Auto-connects 5GHz Direct Hotspot on same Wi-Fi to bypass slow routers."
                        mode == ShareMode.NEARBY ->
                            "Full Wi-Fi / Hotspot speed to nearby Android, iPhone, iPad, or Mac."
                        isGlobalRelayConfigured ->
                            "Auto-upgrades to direct P2P or streams live worldwide with 0 cloud storage."
                        else ->
                            "Direct IPv6 / Router P2P + Wi-Fi. Share your 6-digit key or smart link."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (mode == ShareMode.NEARBY && onToggleAutoHotspot != null) {
                Spacer(modifier = Modifier.width(8.dp))
                LiquidLensBox(
                    tier = LiquidGlassTier.SUBTLE_INSET,
                    cornerRadius = 999.dp,
                    tintColor = if (autoHotspotBoost) EmeraldMint else Color.Unspecified,
                    tintAlpha = if (autoHotspotBoost) 0.24f else null,
                    highlightBorder = autoHotspotBoost,
                    onClick = { onToggleAutoHotspot(!autoHotspotBoost) }
                ) {
                    Text(
                        text = if (autoHotspotBoost) "5GHz Auto" else "Wi-Fi Only",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = if (autoHotspotBoost) EmeraldMint else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

/**
 * Floating iOS 26 / Square-Style Liquid Glass Bottom Tab Bar:
 * Uses `LocalOverlayBackdrop` + `tabsBackdrop` combined via `rememberCombinedBackdrop`,
 * allowing tapping or dragging the magnifying chromatic glass droplet across Send / Receive / Activity.
 */
@Composable
fun FloatingBottomNav(
    selectedTab: MainTab,
    onSelectTab: (MainTab) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val isDark = LocalIsDarkTheme.current
    val tabs = MainTab.entries
    val selectedIndex = tabs.indexOf(selectedTab)
    val backdrop = LocalOverlayBackdrop.current

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center
    ) {
        val isCompact = maxWidth < 360.dp
        Box(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .padding(horizontal = if (isCompact) 14.dp else 22.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            LiquidGlassTabBar(
                selectedIndex = selectedIndex,
                tabsCount = tabs.size,
                onSelectIndex = { idx ->
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSelectTab(tabs[idx])
                },
                backdrop = backdrop,
                barHeight = 64.dp,
                accentColor = CyberCyan
            ) {
                tabs.forEach { tab ->
                    val selected = tab == selectedTab
                    val iconTint = when {
                        selected -> CyberCyan
                        isDark -> Color.White.copy(alpha = 0.80f)
                        else -> MaterialTheme.colorScheme.onBackground.copy(alpha = 0.76f)
                    }
                    val labelColor = when {
                        selected -> MaterialTheme.colorScheme.onBackground
                        isDark -> Color.White.copy(alpha = 0.82f)
                        else -> MaterialTheme.colorScheme.onBackground.copy(alpha = 0.78f)
                    }
                    val icon = when (tab) {
                        MainTab.SEND -> Icons.Rounded.Upload
                        MainTab.RECEIVE -> Icons.Rounded.Download
                        MainTab.HISTORY -> Icons.Rounded.History
                    }
                    Row(
                        modifier = Modifier
                            .clip(Capsule())
                            .clickable(
                                interactionSource = null,
                                indication = null,
                                role = Role.Tab,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelectTab(tab)
                                }
                            )
                            .fillMaxHeight()
                            .weight(1f)
                            .padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = tab.label,
                            tint = iconTint,
                            modifier = Modifier.size(if (isCompact) 18.dp else 20.dp)
                        )
                        Spacer(modifier = Modifier.width(if (isCompact) 4.dp else 6.dp))
                        Text(
                            text = tab.label,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontSize = if (isCompact) 12.sp else 13.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold
                            ),
                            color = labelColor,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun RadarScannerCard(
    peers: List<NearbyPeer>,
    isReceiveScreen: Boolean,
    isActive: Boolean = true,
    hasSelectedFiles: Boolean = false,
    isWifiDirectActive: Boolean = false,
    autoHotspotBoost: Boolean = true,
    onToggleAutoHotspot: ((Boolean) -> Unit)? = null,
    onEnableWifiDirect: (() -> Unit)? = null,
    onPeerClick: (NearbyPeer) -> Unit,
    onRefresh: () -> Unit
) {
    var refreshPulseCount by remember { mutableIntStateOf(0) }
    GlassBentoCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (peers.isEmpty()) "Scanning Nearby Radar..." else "${peers.size} Nearby Device(s) Found",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (!isReceiveScreen && hasSelectedFiles && peers.isNotEmpty()) {
                        "Tap any device below to send your selected files directly"
                    } else {
                        "Wi-Fi + 5GHz Direct Hotspot + BLE Proximity Radar"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onEnableWifiDirect != null) {
                    LiquidLensBox(
                        tier = LiquidGlassTier.SUBTLE_INSET,
                        cornerRadius = 999.dp,
                        tintColor = if (isWifiDirectActive) EmeraldMint else CyberCyan,
                        tintAlpha = if (isWifiDirectActive) 0.22f else 0.14f,
                        onClick = onEnableWifiDirect
                    ) {
                        Text(
                            text = if (isWifiDirectActive) "5GHz P2P On" else "5GHz Direct",
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = if (isWifiDirectActive) EmeraldMint else CyberCyan,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                TextButton(
                    onClick = {
                        refreshPulseCount++
                        onRefresh()
                    }
                ) {
                    Text("Refresh", color = CyberCyan, maxLines = 1, softWrap = false)
                }
            }
        }

        if (onToggleAutoHotspot != null) {
            Spacer(modifier = Modifier.height(8.dp))
            LiquidLensBox(
                modifier = Modifier.fillMaxWidth(),
                tier = LiquidGlassTier.SUBTLE_INSET,
                cornerRadius = 14.dp,
                tintColor = if (autoHotspotBoost) EmeraldMint else Color.Unspecified,
                tintAlpha = if (autoHotspotBoost) 0.14f else null,
                onClick = { onToggleAutoHotspot(!autoHotspotBoost) }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(
                            imageVector = Icons.Rounded.Bolt,
                            contentDescription = null,
                            tint = if (autoHotspotBoost) EmeraldMint else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (autoHotspotBoost) {
                                "Auto 5GHz Direct Hotspot • Router Bypassed"
                            } else {
                                "Auto 5GHz Direct Hotspot Off • Wi-Fi LAN"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = if (autoHotspotBoost) EmeraldMint else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (autoHotspotBoost) "ON" else "OFF",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.ExtraBold),
                        color = if (autoHotspotBoost) EmeraldMint else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (peers.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(130.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(62.dp)
                        .border(1.2.dp, CyberCyan.copy(alpha = 0.34f), CircleShape)
                )
                Box(
                    modifier = Modifier
                        .size(96.dp)
                        .border(1.2.dp, LiquidBlue.copy(alpha = 0.24f), CircleShape)
                )
                Box(
                    modifier = Modifier
                        .size(124.dp)
                        .border(1.dp, CyberCyan.copy(alpha = 0.14f), CircleShape)
                )
                if (isActive && refreshPulseCount > 0) {
                    RadarOneShotPulse(triggerKey = refreshPulseCount)
                }
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Brush.linearGradient(listOf(LiquidBlue, CyberCyan))),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WifiTethering,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                peers.forEach { peer ->
                    val highlightPeer = peer.isOfferingFiles || (!isReceiveScreen && hasSelectedFiles)
                    LiquidLensBox(
                        tier = LiquidGlassTier.SUBTLE_INSET,
                        cornerRadius = 18.dp,
                        highlightBorder = highlightPeer,
                        onClick = { onPeerClick(peer) }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(LiquidBlue.copy(alpha = 0.22f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = platformIcon(peer.platform),
                                    contentDescription = null,
                                    tint = CyberCyan
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = peer.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${peer.platform.label} • ${peer.transport.badge} • ${peer.host}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = if (highlightPeer) EmeraldMint.copy(alpha = 0.22f) else LiquidBlue.copy(alpha = 0.20f)
                            ) {
                                Text(
                                    text = when {
                                        !isReceiveScreen && hasSelectedFiles -> "Tap to Send"
                                        peer.isOfferingFiles -> "Tap to Receive"
                                        isReceiveScreen -> "Check Files"
                                        else -> "Ready"
                                    },
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (highlightPeer) EmeraldMint else CyberCyan,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RadarOneShotPulse(triggerKey: Int) {
    val sweep = remember { Animatable(0f) }
    LaunchedEffect(triggerKey) {
        sweep.snapTo(0f)
        sweep.animateTo(
            targetValue = 1f,
            animationSpec = tween(680, easing = LinearEasing)
        )
    }
    if (sweep.value < 1f) {
        Box(
            modifier = Modifier
                .size(124.dp)
                .graphicsLayer {
                    val p = sweep.value
                    val s = 0.30f + 0.70f * p
                    scaleX = s
                    scaleY = s
                    alpha = (1f - p) * 0.78f
                }
                .border(1.8.dp, CyberCyan, CircleShape)
        )
    }
}

@Composable
fun ActiveTransferProgressCard(
    session: ActiveTransferSession,
    onCancelOrDone: () -> Unit,
    onOpenReceivedFile: (() -> Unit)? = null
) {
    val animatedProgress by animateFloatAsState(
        targetValue = session.progressFraction,
        animationSpec = tween(220),
        label = "progressAnim"
    )
    val isDone = session.state == TransferState.COMPLETED
    val isFailed = session.state == TransferState.FAILED

    GlassBentoCard(highlightBorder = !isFailed) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = when {
                        isDone -> Icons.Rounded.CheckCircle
                        isFailed -> Icons.Rounded.ErrorOutline
                        else -> Icons.Rounded.Bolt
                    },
                    contentDescription = null,
                    tint = when {
                        isDone -> EmeraldMint
                        isFailed -> CoralRose
                        else -> CyberCyan
                    },
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column {
                    Text(
                        text = when {
                            isDone -> if (session.isSender) "Stream Delivered" else "Download Saved"
                            isFailed -> "Transfer Failed"
                            session.state == TransferState.WAITING_FOR_RECEIVER -> "Waiting for Receiver"
                            session.isSender -> "Streaming Live"
                            else -> "Receiving Live"
                        },
                        style = MaterialTheme.typography.titleMedium
                    )
                    val isDirectHotspot = session.transportMode == RelayTransportMode.WIFI_DIRECT_HOTSPOT
                    Text(
                        text = session.transportMode.label,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = if (isDirectHotspot) FontWeight.Bold else FontWeight.Normal
                        ),
                        color = if (isDirectHotspot) EmeraldMint else CyberCyan
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = Color.White.copy(alpha = 0.12f)
            ) {
                Text(
                    text = "${(animatedProgress * 100).toInt()}%",
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.ExtraBold,
                        fontFeatureSettings = "tnum"
                    ),
                    color = if (isDone) EmeraldMint else MaterialTheme.colorScheme.onBackground
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        LinearProgressIndicator(
            progress = { if (isDone) 1f else animatedProgress },
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(99)),
            color = if (isDone) EmeraldMint else LiquidBlue,
            trackColor = Color.White.copy(alpha = 0.14f),
            strokeCap = StrokeCap.Round
        )

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "${FormatUtils.formatBytes(session.transferredBytes)} / ${FormatUtils.formatBytes(session.totalBytes)}",
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (!isDone && !isFailed && session.speedBytesPerSec > 0) {
                Text(
                    text = "${FormatUtils.formatSpeed(session.speedBytesPerSec)} • ${FormatUtils.formatEta(session.etaSeconds)}",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum"
                    ),
                    color = CyberCyan,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        if (session.statusMessage.isNotBlank() || session.errorMessage != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = session.errorMessage ?: session.statusMessage,
                style = MaterialTheme.typography.labelSmall,
                color = if (isFailed) CoralRose else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (!isDone && !isFailed) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = EmeraldMint,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Background Safe • Continues streaming even if you switch or close app",
                    style = MaterialTheme.typography.labelSmall,
                    color = EmeraldMint
                )
            }
        }

        if (!session.isSender && session.files.isNotEmpty()) {
            Spacer(modifier = Modifier.height(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                session.files.take(3).forEach { file ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.05f))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = fileIconForMime(file.mimeType, file.name),
                            contentDescription = null,
                            tint = if (isDone) EmeraldMint else CyberCyan,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = file.name,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = FormatUtils.formatBytes(file.sizeBytes),
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                if (session.files.size > 3) {
                    Text(
                        text = "+ ${session.files.size - 3} more file(s) • See all in Activity tab",
                        style = MaterialTheme.typography.labelSmall,
                        color = CyberCyan
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Max),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (isDone && !session.isSender && onOpenReceivedFile != null) {
                LiquidLensBox(
                    modifier = Modifier
                        .weight(1f)
                        .height(46.dp),
                    tier = LiquidGlassTier.ELEVATED_CONTROL,
                    cornerRadius = 999.dp,
                    tintColor = EmeraldMint,
                    tintAlpha = 0.72f,
                    highlightBorder = true,
                    onClick = onOpenReceivedFile
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Open File",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = Color(0xFF022C16),
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
            LiquidLensBox(
                modifier = Modifier
                    .weight(1f)
                    .height(46.dp),
                tier = LiquidGlassTier.ELEVATED_CONTROL,
                cornerRadius = 999.dp,
                onClick = onCancelOrDone
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isDone || isFailed) "Done" else "Cancel Transfer",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IncomingOfferBottomSheet(
    offer: IncomingTransferOffer,
    onAccept: () -> Unit,
    onDecline: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isDark = LocalIsDarkTheme.current
    val sheetBg = if (isDark) Color(0xFF0B1224).copy(alpha = 0.96f) else Color(0xFFF6F9FF).copy(alpha = 0.98f)
    val cardBg = if (isDark) Color.White.copy(alpha = 0.07f) else Color(0xFF0F294A).copy(alpha = 0.05f)
    val cardBorder = if (isDark) Color.White.copy(alpha = 0.20f) else Color(0xFF0F294A).copy(alpha = 0.12f)
    ModalBottomSheet(
        onDismissRequest = onDecline,
        sheetState = sheetState,
        containerColor = sheetBg,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 22.dp)
                .padding(bottom = 24.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Brush.linearGradient(listOf(EmeraldMint, CyberCyan))),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = platformIcon(offer.senderPlatform),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(26.dp)
                    )
                }
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Incoming Zero-Wait Transfer",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                    )
                    Text(
                        text = "From ${offer.senderName} (${offer.senderPlatform.label})",
                        style = MaterialTheme.typography.bodyMedium,
                        color = CyberCyan
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Surface(
                shape = RoundedCornerShape(20.dp),
                color = cardBg,
                border = BorderStroke(1.dp, cardBorder)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${offer.files.size} File(s) Ready to Stream",
                            style = MaterialTheme.typography.labelLarge
                        )
                        Text(
                            text = FormatUtils.formatBytes(offer.totalBytes),
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = FontWeight.ExtraBold,
                                fontFeatureSettings = "tnum"
                            ),
                            color = EmeraldMint
                        )
                    }
                    offer.files.take(4).forEach { file ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = fileIconForMime(file.mimeType, file.name),
                                contentDescription = null,
                                tint = LiquidBlue,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = file.name,
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = FormatUtils.formatBytes(file.sizeBytes),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (offer.files.size > 4) {
                        Text(
                            text = "+ ${offer.files.size - 4} more file(s)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            Button(
                onClick = onAccept,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
                shape = RoundedCornerShape(999.dp),
                colors = ButtonDefaults.buttonColors(containerColor = EmeraldMint)
            ) {
                Icon(Icons.Rounded.Download, contentDescription = null, tint = Color(0xFF022C16))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Accept & Download Now",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = Color(0xFF022C16)
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedButton(
                onClick = onDecline,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(999.dp)
            ) {
                Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Decline")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CrossPlatformAndSettingsSheet(
    deviceName: String,
    relayUrl: String,
    webPortalUrl: String,
    themeMode: AppThemeMode,
    isTestingRelay: Boolean = false,
    relayTestStatus: String? = null,
    onTestRelay: (String) -> Unit = {},
    onUpdateDeviceName: (String) -> Unit,
    onUpdateRelayUrl: (String) -> Unit,
    onSelectTheme: (AppThemeMode) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isDark = LocalIsDarkTheme.current
    val sheetBg = if (isDark) Color(0xFF0B1224).copy(alpha = 0.96f) else Color(0xFFF6F9FF).copy(alpha = 0.98f)
    val cardBg = if (isDark) Color.White.copy(alpha = 0.07f) else Color(0xFF0F294A).copy(alpha = 0.05f)
    val cardBorder = if (isDark) Color.White.copy(alpha = 0.20f) else Color(0xFF0F294A).copy(alpha = 0.12f)
    val clipboard = LocalClipboardManager.current
    var nameDraft by remember(deviceName) { mutableStateOf(deviceName) }
    var relayDraft by remember(relayUrl) { mutableStateOf(relayUrl) }
    val qrBitmap = remember(webPortalUrl) {
        if (webPortalUrl.startsWith("http")) QrCodeGenerator.generateQrBitmap(webPortalUrl, 360) else null
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetBg,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "AeroDrop Apple Bridge & Settings",
                style = MaterialTheme.typography.headlineSmall
            )

            Surface(
                shape = RoundedCornerShape(20.dp),
                color = cardBg,
                border = BorderStroke(1.dp, cardBorder)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.PhoneIphone, contentDescription = null, tint = CyberCyan)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Send/Receive with iPhone, iPad & Mac",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Text(
                        text = "Open Safari on any Apple device (same Wi-Fi or hotspot) and go to:",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = webPortalUrl,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = CyberCyan,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        IconButton(onClick = { clipboard.setText(AnnotatedString(webPortalUrl)) }) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy URL")
                        }
                    }
                    if (qrBitmap != null) {
                        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Image(
                                bitmap = qrBitmap,
                                contentDescription = "Scan with iPhone Camera",
                                modifier = Modifier
                                    .size(136.dp)
                                    .clip(RoundedCornerShape(16.dp))
                            )
                        }
                    }
                }
            }

            Text(text = "Liquid Glass Theme", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                AppThemeMode.entries.forEach { mode ->
                    val selected = mode == themeMode
                    Surface(
                        onClick = { onSelectTheme(mode) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) LiquidBlue.copy(alpha = 0.25f) else cardBg,
                        border = BorderStroke(
                            1.dp,
                            if (selected) CyberCyan else cardBorder
                        )
                    ) {
                        Box(
                            modifier = Modifier.padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = mode.name.lowercase().replaceFirstChar { it.uppercase() },
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            OutlinedTextField(
                value = nameDraft,
                onValueChange = { nameDraft = it },
                label = { Text("Device Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp)
            )

            OutlinedTextField(
                value = relayDraft,
                onValueChange = { relayDraft = it },
                label = { Text("Custom / Multi-Region Relays (wss://...)") },
                placeholder = { Text("wss://india-relay..., wss://sg-relay...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp)
            )

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { onTestRelay(relayDraft) },
                        enabled = !isTestingRelay,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.height(48.dp)
                    ) {
                        Text(
                            text = if (isTestingRelay) "Testing..." else "Test Relay",
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    Button(
                        onClick = {
                            onUpdateDeviceName(nameDraft)
                            onUpdateRelayUrl(relayDraft)
                            onDismiss()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(999.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = LiquidBlue)
                    ) {
                        Text("Save Settings", fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1)
                    }
                }
                Text(
                    text = relayTestStatus ?: "Supports one URL or comma-separated regional URLs. AeroDrop automatically picks the fastest nearest server.",
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        relayTestStatus?.startsWith("Connected") == true -> EmeraldMint
                        relayTestStatus?.startsWith("Failed") == true -> CoralRose
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NfcTapAndWriteSheet(
    nfcAvailability: NfcAvailability,
    hasActiveSendSession: Boolean,
    activeCode: String?,
    isWifiDirectActive: Boolean,
    nfcWriteModeReusable: Boolean,
    nfcWriteStatus: String?,
    onSetWriteModeReusable: (Boolean) -> Unit,
    onEnableWifiDirect: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isDark = LocalIsDarkTheme.current
    val sheetBg = if (isDark) Color(0xFF0B1224).copy(alpha = 0.96f) else Color(0xFFF6F9FF).copy(alpha = 0.98f)
    val cardBg = if (isDark) Color.White.copy(alpha = 0.07f) else Color(0xFF0F294A).copy(alpha = 0.05f)
    val cardBorder = if (isDark) Color.White.copy(alpha = 0.20f) else Color(0xFF0F294A).copy(alpha = 0.12f)

    val pulseTransition = rememberInfiniteTransition(label = "nfcPulse")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 0.72f,
        targetValue = 1.25f,
        animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Restart),
        label = "nfcRingScale"
    )
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.65f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Restart),
        label = "nfcRingAlpha"
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetBg,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier.size(88.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(82.dp)
                        .graphicsLayer {
                            scaleX = pulseScale
                            scaleY = pulseScale
                            alpha = pulseAlpha
                        }
                        .border(2.dp, CyberCyan, CircleShape)
                )
                Box(
                    modifier = Modifier
                        .size(58.dp)
                        .clip(CircleShape)
                        .background(Brush.linearGradient(listOf(LiquidBlue, CyberCyan))),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Nfc,
                        contentDescription = "NFC Tap & Share",
                        tint = Color.White,
                        modifier = Modifier.size(30.dp)
                    )
                }
            }

            Text(
                text = "NFC Tap & Share",
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                textAlign = TextAlign.Center
            )

            if (!nfcAvailability.hasHardware) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = CoralRose.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, CoralRose.copy(alpha = 0.35f))
                ) {
                    Text(
                        text = "This device does not have NFC hardware. You can still share via 5GHz Wi-Fi Direct, QR, or WhatsApp link!",
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center
                    )
                }
            } else if (!nfcAvailability.isEnabled) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = CoralRose.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, CoralRose.copy(alpha = 0.35f))
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "NFC is currently turned OFF on your phone.",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center
                        )
                        Button(
                            onClick = { NfcShareManager.openNfcSettings(context) },
                            shape = RoundedCornerShape(999.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = LiquidBlue)
                        ) {
                            Text("Enable NFC in Settings", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = cardBg,
                    border = BorderStroke(1.dp, cardBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "1. Phone-to-Phone Tap",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = EmeraldMint
                        )
                        Text(
                            text = if (hasActiveSendSession && activeCode != null) {
                                "Close this sheet and hold the receiver's unlocked phone back-to-back with yours. Key $activeCode streams immediately!"
                            } else {
                                "Start a Send session first, then touch phones back-to-back (even if receiver's AeroDrop app is closed!)."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (hasActiveSendSession && !isWifiDirectActive) {
                            Spacer(modifier = Modifier.height(4.dp))
                            OutlinedButton(
                                onClick = onEnableWifiDirect,
                                shape = RoundedCornerShape(999.dp)
                            ) {
                                Text("Boost with Router-Free 5GHz Wi-Fi Direct")
                            }
                        } else if (isWifiDirectActive) {
                            Text(
                                text = "5GHz Wi-Fi Direct credentials embedded in NFC tap!",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = EmeraldMint
                            )
                        }
                    }
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = cardBg,
                    border = BorderStroke(1.dp, cardBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "2. Write to Physical NFC Tag / Sticker",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = CyberCyan
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(
                                false to "Live Transfer",
                                true to "Reusable App Tag"
                            ).forEach { (isReusable, label) ->
                                val selected = nfcWriteModeReusable == isReusable
                                val enabled = isReusable || hasActiveSendSession
                                Surface(
                                    onClick = { if (enabled) onSetWriteModeReusable(isReusable) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(999.dp),
                                    color = if (selected) LiquidBlue.copy(alpha = 0.25f) else cardBg,
                                    border = BorderStroke(1.dp, if (selected) CyberCyan else cardBorder)
                                ) {
                                    Box(
                                        modifier = Modifier.padding(vertical = 9.dp, horizontal = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (enabled) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                        Text(
                            text = if (nfcWriteModeReusable || !hasActiveSendSession) {
                                "Tap any blank NTAG213/215/216 tag against the back of your phone to turn it into an instant AeroDrop launcher tag."
                            } else {
                                "Tap a physical NFC sticker to write key $activeCode directly onto it for 1-tap auto-download."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (!nfcWriteStatus.isNullOrBlank()) {
                            Text(
                                text = nfcWriteStatus,
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                color = if ("Written" in nfcWriteStatus || "Formatted" in nfcWriteStatus) EmeraldMint else CoralRose
                            )
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(999.dp)
            ) {
                Text("Done")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextNoteBeamSheet(
    onSendTextNote: (title: String, body: String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isDark = LocalIsDarkTheme.current
    val sheetBg = if (isDark) Color(0xFF0B1224).copy(alpha = 0.96f) else Color(0xFFF6F9FF).copy(alpha = 0.98f)
    val clipboard = LocalClipboardManager.current
    var titleDraft by remember { mutableStateOf("") }
    var textDraft by remember { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetBg,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.EditNote, contentDescription = null, tint = CyberCyan)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Beam Clipboard or Note",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold)
                    )
                }
                TextButton(
                    onClick = {
                        val pasted = clipboard.getText()?.text.orEmpty()
                        if (pasted.isNotBlank()) textDraft = pasted
                    }
                ) {
                    Icon(Icons.Rounded.ContentPaste, contentDescription = null, tint = CyberCyan, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Paste", color = CyberCyan)
                }
            }

            OutlinedTextField(
                value = titleDraft,
                onValueChange = { titleDraft = it },
                label = { Text("Note Title (optional)") },
                placeholder = { Text("Quick_Note") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp)
            )

            OutlinedTextField(
                value = textDraft,
                onValueChange = { textDraft = it },
                label = { Text("Text, Link, or Snippet") },
                placeholder = { Text("Paste or type anything to beam to Android, iPhone, or Mac...") },
                minLines = 4,
                maxLines = 8,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp)
            )

            Button(
                onClick = { onSendTextNote(titleDraft, textDraft) },
                enabled = textDraft.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(999.dp),
                colors = ButtonDefaults.buttonColors(containerColor = LiquidBlue)
            ) {
                Text("Create Key & Beam Note", fontWeight = FontWeight.Bold, color = Color.White)
            }
        }
    }
}

fun platformIcon(platform: DevicePlatform): ImageVector = when (platform) {
    DevicePlatform.APPLE_IOS -> Icons.Rounded.PhoneIphone
    DevicePlatform.APPLE_MAC -> Icons.Rounded.LaptopMac
    DevicePlatform.ANDROID -> Icons.Rounded.Android
    DevicePlatform.WEB_BROWSER -> Icons.Rounded.Public
    DevicePlatform.UNKNOWN -> Icons.Rounded.Devices
}

fun fileIconForMime(mimeType: String, fileName: String): ImageVector {
    val lower = mimeType.lowercase()
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return when {
        lower.startsWith("video/") || ext in setOf("mp4", "mkv", "mov", "avi") -> Icons.Rounded.Movie
        lower.startsWith("image/") || ext in setOf("jpg", "jpeg", "png", "webp", "heic") -> Icons.Rounded.Image
        lower.startsWith("audio/") || ext in setOf("mp3", "wav", "flac", "aac", "m4a") -> Icons.Rounded.MusicNote
        ext in setOf("zip", "rar", "7z", "tar", "gz", "apk") -> Icons.Rounded.FolderZip
        else -> Icons.Rounded.Description
    }
}
