package com.rescue.beacon.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rescue.beacon.rescuer.DemoMode
import com.rescue.beacon.ui.theme.Tactical
import com.rescue.beacon.ui.theme.ThemeState

/**
 * Small top bar (app name + menu), the current page, and a bottom bar with the five main places.
 * Help pages are drawn ON TOP of the content, so an active scan or team session keeps running.
 */
@Composable
fun AppShell(content: @Composable (tab: Tab, open: (Tab) -> Unit) -> Unit) {
    val context = LocalContext.current
    var menuOpen by remember { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf<HelpPage?>(null) }
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    val demoOn by DemoMode.enabled.collectAsStateWithLifecycle()

    // Phone back button: help page → close it; any tab → Home; Home → leave the app as usual.
    BackHandler(enabled = page == null && tab != Tab.HOME) { tab = Tab.HOME }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Vigil", color = Tactical.Dim, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            ThemeSwitch(ThemeState.dark) { ThemeState.set(context, !ThemeState.dark) }
            Box(Modifier.padding(start = 10.dp)) {
                Box(
                    Modifier.size(48.dp).clip(CircleShape).background(Tactical.PanelHi)
                        .clickable { menuOpen = true },
                    contentAlignment = Alignment.Center,
                ) { Text("☰", color = Tactical.Text, fontSize = 22.sp) }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    HelpPage.entries.forEach { p ->
                        DropdownMenuItem(
                            text = { Text(p.menuLabel, fontSize = 18.sp) },
                            onClick = { page = p; menuOpen = false },
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = {
                            Text(if (demoOn) "🧪 Demo mode: ON (tap to turn off)" else "🧪 Demo mode (try with one phone)",
                                fontSize = 18.sp)
                        },
                        onClick = {
                            DemoMode.enabled.value = !demoOn
                            menuOpen = false
                            if (!demoOn) { tab = Tab.FIND; page = null } // just switched on: show the demo people
                        },
                    )
                }
            }
        }

        Box(Modifier.fillMaxWidth().weight(1f)) {
            Column(Modifier.fillMaxSize()) { content(tab) { tab = it; page = null } }
            page?.let { current ->
                BackHandler { page = null }
                // Surface also stops taps from reaching the screen underneath.
                Surface(Modifier.fillMaxSize(), color = Tactical.Bg) {
                    HelpScreen(current) { page = null }
                }
            }
        }

        BottomBar(tab) { tab = it; page = null }
    }
}

/**
 * Day/night switch: outlined pill; dark = navy knob with a moon on the left,
 * light = orange knob with a sun on the right.
 */
@Composable
private fun ThemeSwitch(dark: Boolean, onToggle: () -> Unit) {
    val knobX by animateDpAsState(if (dark) 0.dp else 34.dp, label = "knob") // short, one-off slide
    val outline = Color(0xFF8A8F98)
    Box(
        Modifier
            .size(width = 84.dp, height = 48.dp)
            .clip(RoundedCornerShape(percent = 50))
            .border(3.dp, outline, RoundedCornerShape(percent = 50))
            .clickable(onClickLabel = if (dark) "Switch to light mode" else "Switch to dark mode", onClick = onToggle)
            .semantics { contentDescription = if (dark) "Dark mode on" else "Light mode on" }
            .padding(6.dp),
    ) {
        // Track
        Box(Modifier.matchParentSize().clip(RoundedCornerShape(percent = 50)).background(Color(0xFFD5D8DD)))
        // Knob
        Box(
            Modifier.offset(x = knobX).size(36.dp).clip(CircleShape)
                .background(if (dark) Color(0xFF1E1F5C) else Color(0xFFF4A51C)),
            contentAlignment = Alignment.Center,
        ) {
            if (dark) {
                Text("☾", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            } else {
                // White sun: a disc with eight short rays.
                Canvas(Modifier.size(24.dp)) {
                    val r = size.minDimension / 2
                    drawCircle(Color.White, radius = r * 0.42f, center = center)
                    for (i in 0 until 8) {
                        val a = Math.toRadians(i * 45.0)
                        val dx = kotlin.math.cos(a).toFloat()
                        val dy = kotlin.math.sin(a).toFloat()
                        drawLine(
                            Color.White,
                            Offset(center.x + dx * r * 0.62f, center.y + dy * r * 0.62f),
                            Offset(center.x + dx * r * 0.95f, center.y + dy * r * 0.95f),
                            strokeWidth = 4f, cap = StrokeCap.Round,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BottomBar(selected: Tab, onSelect: (Tab) -> Unit) {
    Column(Modifier.fillMaxWidth().background(Tactical.Panel)) {
        HorizontalDivider(color = Tactical.PanelHi)
        Row(Modifier.fillMaxWidth().height(72.dp), verticalAlignment = Alignment.CenterVertically) {
            Tab.entries.forEach { t ->
                val on = t == selected
                Column(
                    Modifier.weight(1f).fillMaxSize().clickable { onSelect(t) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(t.icon, contentDescription = null, modifier = Modifier.size(28.dp),
                        tint = if (on) Tactical.Text else Tactical.Dim)
                    Text(
                        t.label, fontSize = 12.sp,
                        fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                        color = if (on) Tactical.Text else Tactical.Dim,
                    )
                    // Small dot under the selected tab.
                    Box(
                        Modifier.padding(top = 3.dp).size(5.dp).clip(CircleShape)
                            .background(if (on) Tactical.Text else Tactical.Panel)
                    )
                }
            }
        }
    }
}
