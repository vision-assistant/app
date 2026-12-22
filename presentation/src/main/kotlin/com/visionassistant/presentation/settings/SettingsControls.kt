package com.visionassistant.presentation.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.domain.task.ThemeMode
import com.visionassistant.presentation.R
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.panel
import com.visionassistant.presentation.guidance.LocalCurrentTip
import com.visionassistant.presentation.guidance.hintAnchor

@Composable
internal fun SettingsLink(name: String, icon: Int, target: Target, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().hintAnchor(target).heightIn(min = 68.dp).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        BadgeIcon(icon)
        Label(name, Modifier.weight(1f), 17, FontWeight.SemiBold)
        Glyph(R.drawable.ic_next, tint = palette.text, size = 20.dp)
    }
}

@Composable
internal fun SettingsHeading(title: String) {
    Label(title, Modifier.semantics { heading() }.padding(start = 4.dp, top = 20.dp, bottom = 9.dp),
        size = 18, weight = FontWeight.Bold, color = palette.logo)
}

@Composable
internal fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().panel(21.dp).padding(vertical = 2.dp), content = content)

@Composable
internal fun SettingsDivider() = HorizontalDivider(Modifier.padding(start = if (largeText) 16.dp else 58.dp, end = 14.dp),
    color = palette.line)

@Composable
internal fun BadgeIcon(icon: Int) {
    val colors = palette
    val shape = RoundedCornerShape(14.dp)
    Box(Modifier.size(40.dp).clip(shape).background(colors.tint)
        .then(if (colors.strong) Modifier.border(colors.outline, colors.text, shape) else Modifier),
        contentAlignment = Alignment.Center) {
        Glyph(icon, size = 23.dp)
    }
    Spacer(Modifier.width(12.dp))
}

@Composable
internal fun SettingName(text: String, icon: Int) {
    BadgeIcon(icon)
    Label(text, size = 17, weight = FontWeight.SemiBold)
    Spacer(Modifier.width(9.dp))
}

@Composable
internal fun SettingToggle(title: String, icon: Int, value: Boolean, target: Target?,
                           line: Boolean = true, enabled: Boolean = true, change: () -> Unit) {
    val colors = palette
    Row(Modifier.fillMaxWidth().hintAnchor(target).heightIn(min = 68.dp).toggleable(value, enabled = enabled, role = Role.Switch) { change() }
        .padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        BadgeIcon(icon)
        Label(title, Modifier.weight(1f).padding(end = 6.dp), size = 17, weight = FontWeight.SemiBold)
        if (!enabled) Label("Không có", size = 15, color = colors.secondary)
        else Box(Modifier.size(52.dp, 30.dp).clip(CircleShape)
            .background(if (value) colors.accent else colors.switchOffTrack)
            .then(if (colors.strong) Modifier.border(colors.outline, colors.text, CircleShape) else Modifier)
            .padding(4.dp),
            contentAlignment = if (value) Alignment.CenterEnd else Alignment.CenterStart) {
            Box(Modifier.size(22.dp).clip(CircleShape)
                .background(if (colors.dark && (value || colors.strong)) Color.Black else Color.White))
        }
    }
    if (line) SettingsDivider()
}

@Composable
internal fun ThemeChooser(selected: ThemeMode, send: (Action) -> Unit, modifier: Modifier) {
    val colors = palette
    val systemDark = isSystemInDarkTheme()
    val options = listOf(
        Triple(ThemeMode.LIGHT, "Sáng", R.drawable.ic_sun),
        Triple(ThemeMode.DARK, "Tối", R.drawable.ic_moon),
        Triple(ThemeMode.AUTO, "Tự động", R.drawable.ic_system),
    )
    val target = LocalCurrentTip.current?.tip?.tip?.target
    val enabled = target == null || target == Target.THEME
    val outerShape = RoundedCornerShape(16.dp)
    val itemShape = RoundedCornerShape(13.dp)
    val stacked = largeText
    val containerModifier = modifier.clip(outerShape).background(colors.faint)
        .then(if (colors.strong) Modifier.border(colors.outline, colors.line, outerShape) else Modifier)
        .padding(3.dp).selectableGroup()
    @Composable
    fun ThemeOption(itemMod: Modifier, mode: ThemeMode, name: String, icon: Int) {
        val on = selected == mode
        val color = if (on) colors.onFilled else colors.text
        Column(itemMod.clip(itemShape)
            .background(if (on) colors.filled else Color.Transparent)
            .then(if (on && colors.strong) Modifier.border(colors.outline, colors.text, itemShape) else Modifier)
            .selectable(on, enabled = enabled, role = Role.RadioButton) {
                send(Action.SetTheme(mode, systemDark.takeIf { mode == ThemeMode.AUTO }))
            }.semantics {
                if (on && mode == ThemeMode.AUTO) {
                    stateDescription = if (systemDark) "Đang dùng giao diện tối" else "Đang dùng giao diện sáng"
                }
            }
            .padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Glyph(icon, tint = color, size = 18.dp)
            Label(name, size = 14, weight = FontWeight.Bold, color = color, align = TextAlign.Center)
        }
    }
    if (stacked) {
        Column(containerModifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            options.forEach { (mode, name, icon) ->
                ThemeOption(Modifier.fillMaxWidth().heightIn(min = 56.dp), mode, name, icon)
            }
        }
    } else {
        Row(containerModifier.height(IntrinsicSize.Min)) {
            options.forEach { (mode, name, icon) ->
                ThemeOption(Modifier.weight(1f).fillMaxHeight().heightIn(min = 60.dp), mode, name, icon)
            }
        }
    }
}
