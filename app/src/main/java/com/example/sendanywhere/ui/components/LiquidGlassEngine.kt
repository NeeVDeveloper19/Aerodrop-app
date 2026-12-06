package com.example.sendanywhere.ui.components

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceAtMost
import androidx.compose.ui.util.lerp
import com.example.sendanywhere.ui.theme.CyberCyan
import com.example.sendanywhere.ui.theme.EmeraldMint
import com.example.sendanywhere.ui.theme.IndigoPulse
import com.example.sendanywhere.ui.theme.LiquidBlue
import com.example.sendanywhere.ui.theme.LocalIsDarkTheme
import com.example.sendanywhere.ui.theme.SapphireDeep
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedCornerStyle
import com.kyant.shapes.RoundedRectangle
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

val LocalWallpaperBackdrop = staticCompositionLocalOf<Backdrop?> { null }
val LocalOverlayBackdrop = staticCompositionLocalOf<Backdrop?> { null }

enum class LiquidGlassTier {
    /** Sleek smoked-obsidian (dark) or crystal (light) primary cards */
    PRIMARY_CARD,
    /** Higher-luminance tactile glass capsules for floating bars, dock, and action pills */
    ELEVATED_CONTROL,
    /** Subtle recessed optical glass for nested dropzones and secondary chips */
    SUBTLE_INSET
}

/**
 * Dual `LayerBackdrop` host powered by `Kyant0/AndroidLiquidGlass`:
 * 1. `wallpaperBackdrop`: caches the rich mesh gradient wallpaper once in GPU memory (0fps idle cost).
 * 2. `overlayBackdrop`: captures wallpaper + scrolling content for floating TopBar & Bottom Dock.
 */
@Composable
fun LiquidGlassRootHost(
    modifier: Modifier = Modifier,
    wallpaperContent: @Composable BoxScope.() -> Unit,
    overlayChrome: @Composable BoxScope.() -> Unit,
) {
    val bgColor = MaterialTheme.colorScheme.background
    val wallpaperBackdrop = rememberLayerBackdrop {
        drawRect(bgColor)
        drawContent()
    }
    val overlayBackdrop = rememberLayerBackdrop {
        drawRect(bgColor)
        drawContent()
    }

    CompositionLocalProvider(
        LocalWallpaperBackdrop provides wallpaperBackdrop,
        LocalOverlayBackdrop provides overlayBackdrop
    ) {
        Box(modifier = modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdrop(overlayBackdrop)
            ) {
                LiquidMeshWallpaper(
                    modifier = Modifier
                        .fillMaxSize()
                        .layerBackdrop(wallpaperBackdrop)
                )
                wallpaperContent()
            }

            overlayChrome()
        }
    }
}

/**
 * Cached iOS 26 / Square-style luminous aurora mesh wallpaper.
 * Uses `drawWithCache` with zero per-frame infinite ticker so `wallpaperBackdrop` stays
 * cached in VRAM and tab switches / scrolling run at locked 120fps.
 */
@Composable
fun LiquidMeshWallpaper(modifier: Modifier = Modifier) {
    val isDark = LocalIsDarkTheme.current
    val bgColor = MaterialTheme.colorScheme.background

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(bgColor)
            .drawWithCache {
                val w = size.width
                val h = size.height
                val alphaScale = if (isDark) 1.0f else 0.56f

                val orb1Center = Offset(w * 0.16f, h * 0.12f)
                val orb2Center = Offset(w * 0.88f, h * 0.28f)
                val orb3Center = Offset(w * 0.20f, h * 0.62f)
                val orb4Center = Offset(w * 0.84f, h * 0.84f)
                val orb5Center = Offset(w * 0.54f, h * 0.44f)

                val orb1Brush = Brush.radialGradient(
                    colors = listOf(
                        SapphireDeep.copy(alpha = 0.72f * alphaScale),
                        LiquidBlue.copy(alpha = 0.24f * alphaScale),
                        Color.Transparent
                    ),
                    center = orb1Center,
                    radius = w * 0.76f
                )
                val orb2Brush = Brush.radialGradient(
                    colors = listOf(
                        CyberCyan.copy(alpha = 0.48f * alphaScale),
                        Color.Transparent
                    ),
                    center = orb2Center,
                    radius = w * 0.62f
                )
                val orb3Brush = Brush.radialGradient(
                    colors = listOf(
                        IndigoPulse.copy(alpha = 0.56f * alphaScale),
                        Color.Transparent
                    ),
                    center = orb3Center,
                    radius = w * 0.72f
                )
                val orb4Brush = Brush.radialGradient(
                    colors = listOf(
                        EmeraldMint.copy(alpha = 0.30f * alphaScale),
                        Color.Transparent
                    ),
                    center = orb4Center,
                    radius = w * 0.58f
                )
                val orb5Brush = Brush.radialGradient(
                    colors = listOf(
                        LiquidBlue.copy(alpha = 0.38f * alphaScale),
                        Color.Transparent
                    ),
                    center = orb5Center,
                    radius = w * 0.54f
                )

                val highlightRibbon = Brush.linearGradient(
                    colors = listOf(
                        Color.Transparent,
                        CyberCyan.copy(alpha = if (isDark) 0.12f else 0.18f),
                        IndigoPulse.copy(alpha = if (isDark) 0.14f else 0.16f),
                        Color.Transparent
                    ),
                    start = Offset(0f, h * 0.22f),
                    end = Offset(w, h * 0.78f)
                )

                onDrawBehind {
                    drawRect(bgColor)
                    drawCircle(brush = orb1Brush, radius = w * 0.76f, center = orb1Center)
                    drawCircle(brush = orb2Brush, radius = w * 0.62f, center = orb2Center)
                    drawCircle(brush = orb3Brush, radius = w * 0.72f, center = orb3Center)
                    drawCircle(brush = orb5Brush, radius = w * 0.54f, center = orb5Center)
                    drawCircle(brush = orb4Brush, radius = w * 0.58f, center = orb4Center)
                    drawRect(brush = highlightRibbon)
                }
            }
    )
}

/**
 * True iOS 26 / Square-Style Liquid Glass Surface powered by `Kyant0/AndroidLiquidGlass` (`drawBackdrop`):
 * - Uses crisp optical `vibrancy()`, low-haze `blur()`, and `lens(..., depthEffect = true, chromaticAberration = true)`
 * - Uses `Highlight` precision specular edge bevels & `Shadow` depth separation
 * - Interactive glass surfaces react with fluid `InteractiveHighlight` viscous gel motion
 */
@Composable
fun LiquidLensBox(
    modifier: Modifier = Modifier,
    tier: LiquidGlassTier = LiquidGlassTier.PRIMARY_CARD,
    cornerRadius: Dp = 26.dp,
    blurRadius: Dp? = null,
    refractionHeight: Dp? = null,
    refractionStrength: Dp? = null,
    chromaticAberration: Boolean = true,
    elevation: Dp? = null,
    tintColor: Color = Color.Unspecified,
    tintAlpha: Float? = null,
    useOverlayBackdrop: Boolean = false,
    highlightBorder: Boolean = false,
    viscousInteractive: Boolean = true,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val isDark = LocalIsDarkTheme.current
    val isPreview = LocalInspectionMode.current

    val backdrop = if (useOverlayBackdrop) {
        LocalOverlayBackdrop.current
    } else {
        LocalWallpaperBackdrop.current
    }

    val resolvedBlur = blurRadius ?: when (tier) {
        LiquidGlassTier.PRIMARY_CARD -> 0.dp
        LiquidGlassTier.ELEVATED_CONTROL -> if (useOverlayBackdrop) 3.dp else 0.dp
        LiquidGlassTier.SUBTLE_INSET -> 0.dp
    }
    val resolvedRefractHeight = refractionHeight ?: when (tier) {
        LiquidGlassTier.PRIMARY_CARD -> 16.dp
        LiquidGlassTier.ELEVATED_CONTROL -> 14.dp
        LiquidGlassTier.SUBTLE_INSET -> 10.dp
    }
    val resolvedRefractAmount = refractionStrength ?: when (tier) {
        LiquidGlassTier.PRIMARY_CARD -> 28.dp
        LiquidGlassTier.ELEVATED_CONTROL -> 26.dp
        LiquidGlassTier.SUBTLE_INSET -> 18.dp
    }
    val resolvedElevation = elevation ?: when (tier) {
        LiquidGlassTier.PRIMARY_CARD -> 0.dp
        LiquidGlassTier.ELEVATED_CONTROL -> if (useOverlayBackdrop) 12.dp else 0.dp
        LiquidGlassTier.SUBTLE_INSET -> 0.dp
    }

    val surfaceColor = when (tier) {
        LiquidGlassTier.PRIMARY_CARD ->
            if (isDark) Color(0xFF091022).copy(alpha = tintAlpha ?: 0.36f)
            else Color(0xFFFFFFFF).copy(alpha = tintAlpha ?: 0.50f)
        LiquidGlassTier.ELEVATED_CONTROL ->
            if (isDark) Color(0xFF131D38).copy(alpha = tintAlpha ?: 0.32f)
            else Color(0xFFFFFFFF).copy(alpha = tintAlpha ?: 0.56f)
        LiquidGlassTier.SUBTLE_INSET ->
            if (isDark) Color(0xFF0D162C).copy(alpha = tintAlpha ?: 0.24f)
            else Color(0xFFFFFFFF).copy(alpha = tintAlpha ?: 0.38f)
    }

    val isInteractive = onClick != null && viscousInteractive && tier != LiquidGlassTier.SUBTLE_INSET
    val interactiveHighlight = if (isInteractive) {
        val animationScope = rememberCoroutineScope()
        remember(animationScope) {
            InteractiveHighlight(animationScope = animationScope)
        }
    } else {
        null
    }

    val shapeProvider: () -> Shape = remember(cornerRadius) {
        {
            if (cornerRadius >= 500.dp) Capsule()
            else RoundedRectangle(cornerRadius, RoundedCornerStyle.Continuous)
        }
    }

    val resolvedChromaticAberration = chromaticAberration && (
        tier == LiquidGlassTier.ELEVATED_CONTROL || highlightBorder
    )

    val glassModifier = if (tier == LiquidGlassTier.SUBTLE_INSET) {
        val insetShape = RoundedCornerShape(cornerRadius)
        val fillColor = if (tintColor.isSpecified) {
            tintColor.copy(alpha = tintAlpha ?: 0.16f)
        } else {
            surfaceColor
        }
        val rimBrush = Brush.linearGradient(
            colors = if (isDark) {
                listOf(
                    if (highlightBorder) CyberCyan.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.34f),
                    Color.White.copy(alpha = 0.08f),
                    if (highlightBorder) LiquidBlue.copy(alpha = 0.48f) else Color.White.copy(alpha = 0.18f)
                )
            } else {
                listOf(
                    if (highlightBorder) LiquidBlue.copy(alpha = 0.58f) else Color.White.copy(alpha = 0.88f),
                    Color(0xFF1E3A5F).copy(alpha = 0.09f),
                    Color.White.copy(alpha = 0.55f)
                )
            }
        )
        Modifier
            .clip(insetShape)
            .background(fillColor)
            .border(
                width = if (highlightBorder) 1.05.dp else 0.75.dp,
                brush = rimBrush,
                shape = insetShape
            )
    } else if (!isPreview && backdrop != null) {
        Modifier.drawBackdrop(
            backdrop = backdrop,
            shape = shapeProvider,
            effects = {
                vibrancy()
                val blurPx = resolvedBlur.toPx()
                if (blurPx > 0.5f) {
                    blur(blurPx)
                }
                lens(
                    refractionHeight = resolvedRefractHeight.toPx(),
                    refractionAmount = resolvedRefractAmount.toPx(),
                    depthEffect = true,
                    chromaticAberration = resolvedChromaticAberration
                )
            },
            highlight = {
                Highlight(
                    width = if (highlightBorder) 0.85.dp else 0.55.dp,
                    blurRadius = 0.dp,
                    alpha = if (isDark) (if (highlightBorder) 0.95f else 0.82f) else 0.92f
                )
            },
            shadow = if (resolvedElevation > 0.dp) {
                {
                    Shadow(
                        radius = resolvedElevation,
                        color = if (isDark) Color.Black.copy(alpha = 0.38f) else Color(0xFF122B52).copy(alpha = 0.12f)
                    )
                }
            } else {
                null
            },
            layerBlock = if (interactiveHighlight != null) {
                {
                    val width = size.width
                    val height = size.height
                    val progress = interactiveHighlight.pressProgress
                    val scale = lerp(1f, 1f + 4f.dp.toPx() / height.coerceAtLeast(1f), progress)

                    val maxOffset = size.minDimension.coerceAtLeast(1f)
                    val offset = interactiveHighlight.offset
                    translationX = maxOffset * tanh(0.05f * offset.x / maxOffset)
                    translationY = maxOffset * tanh(0.05f * offset.y / maxOffset)

                    val maxDragScale = 4f.dp.toPx() / height.coerceAtLeast(1f)
                    val offsetAngle = atan2(offset.y, offset.x)
                    scaleX = scale + maxDragScale * abs(cos(offsetAngle) * offset.x / size.maxDimension.coerceAtLeast(1f)) * (width / height.coerceAtLeast(1f)).fastCoerceAtMost(1f)
                    scaleY = scale + maxDragScale * abs(sin(offsetAngle) * offset.y / size.maxDimension.coerceAtLeast(1f)) * (height / width.coerceAtLeast(1f)).fastCoerceAtMost(1f)
                }
            } else {
                null
            },
            onDrawSurface = {
                if (tintColor.isSpecified) {
                    drawRect(tintColor, blendMode = BlendMode.Hue)
                    drawRect(tintColor.copy(alpha = tintAlpha ?: 0.24f))
                } else {
                    drawRect(surfaceColor)
                }
            }
        )
    } else {
        val fallbackShape = RoundedCornerShape(cornerRadius)
        Modifier
            .clip(fallbackShape)
            .background(surfaceColor)
            .border(
                width = 0.75.dp,
                color = Color.White.copy(alpha = if (isDark) 0.28f else 0.70f),
                shape = fallbackShape
            )
    }

    Box(
        modifier = modifier
            .then(glassModifier)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = null,
                        indication = if (interactiveHighlight != null) null else LocalIndication.current,
                        role = Role.Button,
                        onClick = onClick
                    )
                } else {
                    Modifier
                }
            )
            .then(
                if (interactiveHighlight != null) {
                    Modifier
                        .then(interactiveHighlight.modifier)
                        .then(interactiveHighlight.gestureModifier)
                } else {
                    Modifier
                }
            )
    ) {
        content()
    }
}

@Composable
fun LiquidGlassCard(
    modifier: Modifier = Modifier,
    tier: LiquidGlassTier = LiquidGlassTier.PRIMARY_CARD,
    cornerRadius: Dp = 26.dp,
    highlightBorder: Boolean = false,
    useOverlayBackdrop: Boolean = false,
    tintColor: Color = Color.Unspecified,
    tintAlpha: Float? = null,
    contentPadding: PaddingValues = PaddingValues(18.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    LiquidLensBox(
        modifier = modifier.fillMaxWidth(),
        tier = tier,
        cornerRadius = cornerRadius,
        highlightBorder = highlightBorder,
        useOverlayBackdrop = useOverlayBackdrop,
        tintColor = tintColor,
        tintAlpha = tintAlpha,
        onClick = onClick
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(contentPadding),
            content = content
        )
    }
}
