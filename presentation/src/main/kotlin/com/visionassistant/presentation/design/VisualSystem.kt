package com.visionassistant.presentation.design

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FeatureMenu
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ThemeMode
import com.visionassistant.presentation.R

internal val Vietnam = FontFamily(
    Font(R.font.be_vietnam_regular, FontWeight.Normal),
    Font(R.font.be_vietnam_medium, FontWeight.Medium),
    Font(R.font.be_vietnam_semibold, FontWeight.SemiBold),
    Font(R.font.be_vietnam_bold, FontWeight.Bold),
    Font(R.font.be_vietnam_extrabold, FontWeight.ExtraBold),
)

internal data class Identity(
    val item: FeatureMenu.Item, val icon: Int,
    val darkInk: Color, val bright: Color, val tint: Color, val pale: Color,
) {
    val name get() = item.title
    val mode get() = item.mode
}

// Reading order matches the row-major home grid. Colour is redundant with label and icon.
internal val features = FeatureMenu.items.map { item ->
    when (item.mode) {
        FeatureMode.SCENE -> Identity(item, R.drawable.feature_scene,
            Color(0xFF0759C9), Color(0xFF1589FF), Color(0xFFDEEEFF), Color(0xFF92C7FF))
        FeatureMode.VQA -> Identity(item, R.drawable.feature_vqa,
            Color(0xFF006975), Color(0xFF00B4C1), Color(0xFFD6F5F6), Color(0xFF73E5EC))
        FeatureMode.OCR -> Identity(item, R.drawable.feature_ocr,
            Color(0xFF007043), Color(0xFF09C275), Color(0xFFD9F8E8), Color(0xFF83ECB5))
        FeatureMode.CURRENCY -> Identity(item, R.drawable.feature_currency,
            Color(0xFF914800), Color(0xFFFF9E0C), Color(0xFFFFF0CE), Color(0xFFFFD47E))
        FeatureMode.OBJECT_FINDER -> Identity(item, R.drawable.feature_finder,
            Color(0xFF7431CA), Color(0xFFA25AFF), Color(0xFFEFE3FF), Color(0xFFD5AEFF))
        FeatureMode.TRAFFIC_SIGN -> Identity(item, R.drawable.feature_sign,
            Color(0xFFC12440), Color(0xFFFF495B), Color(0xFFFFE2E6), Color(0xFFFFB1BC))
    }
}

internal val homeWidthLimit = 600.dp

/** Use exactly the same threshold to arrange the tiles and narrate their positions. */
internal fun homeIsLinear(width: Dp, fontScale: Float): Boolean =
    width.coerceAtMost(homeWidthLimit).value / fontScale < 230f

internal class Palette(val dark: Boolean, val strong: Boolean, val feature: Identity) {
    val base = when {
        strong -> if (dark) Color.Black else Color.White
        dark -> Color(0xFF091629)
        else -> Color(0xFFF5F8FD)
    }
    val panel = if (dark) (if (strong) Color.Black else Color(0xFF101F34)) else Color.White
    val text = when {
        strong -> if (dark) Color.White else Color.Black
        dark -> Color(0xFFF3F7FF)
        else -> Color(0xFF0B1D3B)
    }
    val secondary = if (strong) text else if (dark) Color(0xFFCBDAED) else Color(0xFF435777)
    val faint = if (strong) panel else if (dark) Color(0xFF1A2D48) else Color(0xFFF1F5FC)
    val line = if (strong) text else if (dark) Color(0xFF5D769C) else Color(0xFF758CA8)
    val accent = when {
        dark -> feature.pale
        strong -> lerp(feature.darkInk, Color.Black, .25f)
        else -> feature.darkInk
    }
    val logo = if (dark) features.first().pale else Color(0xFF0058CE)
    val tint = if (dark) lerp(panel, feature.pale, .16f) else feature.tint
    val wash = if (dark) lerp(panel, feature.pale, .09f) else lerp(panel, feature.darkInk, .078f)
    val filled = if (feature.mode == FeatureMode.CURRENCY && !dark && !strong) Color(0xFFFFB329) else accent
    val onFilled = if (dark || filled != accent) Color(0xFF08192F) else Color.White
    val switchOffTrack = if (strong) secondary else if (dark) Color(0xFF566B8C) else Color(0xFF677995)
    val viewfinderFill = if (strong) Color.Black else Color(0xFF102542)
    val viewfinderOkInk = Color.White
    val viewfinderWarningInk = Color(0xFFFFD693)
    val viewfinderErrorInk = Color(0xFFFFB5C2)
    // Light state is independent of the mode accent. Shape and spoken state also change.
    val torchGray = Color(0xFFD8DFE8)
    val torchYellow = Color(0xFFFFD128)
    val lightOnFill = when {
        !strong -> torchYellow
        dark -> Color.White
        else -> Color(0xFF003B99)
    }
    val lightOnInk = when {
        !strong -> Color(0xFF10203B)
        dark -> Color.Black
        else -> Color.White
    }
    val lightOffFill = if (strong) Color.Black else torchGray
    val lightOffInk = if (strong) Color.White else Color(0xFF162235)
    val danger = if (dark) Color(0xFFFFB5C2) else Color(0xFFAF1D3E)
    val warning = if (dark) Color(0xFFFFD693) else Color(0xFF7A3D00)
    val success = if (dark) Color(0xFF85EEC2) else Color(0xFF00683E)
    val outline get() = if (strong) 2.dp else 1.dp
}

internal val LocalPalette = staticCompositionLocalOf { Palette(false, false, features.first()) }
internal val palette: Palette @Composable get() = LocalPalette.current
internal val largeText: Boolean @Composable get() = LocalDensity.current.fontScale >= 1.28f

@Composable
fun useDarkTheme(state: AssistantState) = useDarkTheme(state.settings.preferences)

@Composable
private fun useDarkTheme(preferences: AppPreferences): Boolean = when (preferences.themeMode) {
    ThemeMode.DARK -> true
    ThemeMode.LIGHT -> false
    ThemeMode.AUTO -> isSystemInDarkTheme()
}

@Composable
internal fun AssistantTheme(prefs: AppPreferences, mode: FeatureMode?, content: @Composable () -> Unit) {
    val dark = useDarkTheme(prefs)
    val colors = remember(dark, prefs.highContrast, mode) {
        Palette(dark, prefs.highContrast, features.first { it.mode == (mode ?: FeatureMode.SCENE) })
    }
    val density = LocalDensity.current
    val selected = prefs.fontScale
    // Preserve the user's system enlargement. Smaller app steps never disable system magnification.
    val scale = if (density.fontScale > 1f) maxOf(density.fontScale, selected) else density.fontScale * selected
    val scheme = if (dark) darkColorScheme(primary = colors.accent, surface = colors.panel, onSurface = colors.text)
        else lightColorScheme(primary = colors.accent, surface = colors.panel, onSurface = colors.text)
    val still = !android.animation.ValueAnimator.areAnimatorsEnabled()
    CompositionLocalProvider(
        LocalPalette provides colors,
        LocalReducedMotion provides (still || prefs.highContrast),
        LocalStillGuide provides still,
        LocalDensity provides Density(density.density, scale),
    ) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}

internal fun textLineHeight(size: Int) = (size * if (size >= 22) 1.24f else 1.38f).sp

internal fun type(size: Int, weight: FontWeight, tint: Color, align: TextAlign = TextAlign.Start) =
    TextStyle(fontFamily = Vietnam, fontSize = size.sp, fontWeight = weight,
        lineHeight = textLineHeight(size),
        color = tint, letterSpacing = 0.sp, textAlign = align)

@Composable
internal fun Label(
    value: String, modifier: Modifier = Modifier, size: Int = 17, weight: FontWeight = FontWeight.Medium,
    color: Color = palette.text, align: TextAlign = TextAlign.Start,
) = Text(value, modifier, style = type(size, weight, color, align))

internal fun titleStyle(size: Int, color: Color, align: TextAlign = TextAlign.Center) =
    type(size, FontWeight.ExtraBold, color, align).copy(
        letterSpacing = (-.033).em, lineHeight = 1.24.em, lineBreak = androidx.compose.ui.text.style.LineBreak.Heading,
    )

@Composable
internal fun DualTitle(start: String, end: String, size: Int, modifier: Modifier = Modifier,
                      accent: Color = palette.accent, align: TextAlign = TextAlign.Center) {
    val text = buildAnnotatedString {
        append(start)
        append(" ")
        withStyle(SpanStyle(color = accent)) { append(end) }
    }
    Text(text, modifier, style = titleStyle(size, palette.text, align))
}

@Composable
internal fun Glyph(id: Int, modifier: Modifier = Modifier, tint: Color = palette.accent, size: Dp = 23.dp) =
    Icon(painterResource(id), null, modifier.size(size), tint = tint)

/** Treat the wordmark like the adjacent symbol. Controls and page text retain their full scale. */
@Composable
internal fun Wordmark(size: Int, modifier: Modifier = Modifier, maxHeight: Dp? = null) {
    val colors = palette
    val text = buildAnnotatedString {
        append("Vision ")
        withStyle(SpanStyle(color = colors.logo)) { append("Assistant") }
    }
    val maximum = with(LocalDensity.current) {
        minOf(size.toFloat(), maxHeight?.toSp()?.value ?: size.toFloat()).sp
    }
    BasicText(text, modifier.semantics { contentDescription = "Trợ lý thị giác" },
        style = type(size, FontWeight.ExtraBold, colors.text).copy(lineHeight = 1.23.em, letterSpacing = (-.025).em),
        maxLines = 1, softWrap = false, autoSize = TextAutoSize.StepBased(
            minFontSize = minOf(11f, maximum.value).sp, maxFontSize = maximum, stepSize = .5.sp,
        ))
}

@Composable
internal fun Mark(width: Dp, modifier: Modifier = Modifier) {
    Image(painterResource(R.drawable.va_logo), null, modifier.width(width).aspectRatio(220f / 101f))
}

@Composable
internal fun Modifier.panel(radius: Dp = 20.dp, fill: Color = palette.panel, stroke: Color = palette.line) =
    clip(RoundedCornerShape(radius)).background(fill).border(palette.outline, stroke, RoundedCornerShape(radius))

/** Flat toolbar action with a stable touch region, including when the symbol is smaller. */
@Composable
internal fun ActionIcon(
    name: String, icon: Int, action: () -> Unit, modifier: Modifier = Modifier, color: Color = palette.text,
) {
    Box(modifier.size(48.dp).clip(RoundedCornerShape(16.dp))
        .semantics { contentDescription = name }
        .clickable(role = Role.Button, onClick = action), contentAlignment = Alignment.Center) {
        Glyph(icon, tint = color, size = 24.dp)
    }
}

@Composable
internal fun Square(
    name: String, icon: Int, action: () -> Unit, modifier: Modifier = Modifier,
    side: Dp = 50.dp, color: Color = palette.text, fill: Color = palette.panel,
    holdLabel: String? = null, hold: (() -> Unit)? = null, hapticOnHold: Boolean = false,
) {
    Box(modifier.size(side.coerceAtLeast(48.dp)).panel(16.dp, fill)
        .semantics {
            contentDescription = name
            if (hold != null && holdLabel != null) {
                customActions = listOf(CustomAccessibilityAction(holdLabel) { hold(); true })
            }
        }
        .then(if (hold == null) Modifier.clickable(role = Role.Button, onClick = action)
            else Modifier.combinedClickable(role = Role.Button, onClick = action,
                hapticFeedbackEnabled = hapticOnHold, onLongClickLabel = holdLabel, onLongClick = hold)), contentAlignment = Alignment.Center) {
        Glyph(icon, tint = color, size = 24.dp)
    }
}

@Composable
internal fun WideButton(
    label: String, action: () -> Unit, modifier: Modifier = Modifier, icon: Int? = null,
    primary: Boolean = true, danger: Boolean = false,
) {
    val colors = palette
    val fill = if (danger) colors.danger else if (primary) colors.filled else colors.tint
    val ink = if (danger) (if (colors.dark) Color.Black else Color.White) else if (primary) colors.onFilled else colors.accent
    val shape = RoundedCornerShape(17.dp)
    Row(modifier.heightIn(min = 54.dp).shadow(if (primary) 2.dp else 0.dp, shape)
        .clip(shape).background(fill)
        .then(if (colors.strong) Modifier.border(colors.outline, colors.text, shape) else Modifier)
        .clickable(role = Role.Button, onClick = action)
        .padding(vertical = 10.dp, horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        if (icon != null && !largeText) {
            Glyph(icon, tint = ink, size = 22.dp)
            Spacer(Modifier.width(8.dp))
        }
        Label(label, size = 17, weight = FontWeight.Bold, color = ink, align = TextAlign.Center)
    }
}
