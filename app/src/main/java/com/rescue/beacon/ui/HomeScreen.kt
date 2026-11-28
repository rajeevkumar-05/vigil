package com.rescue.beacon.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rescue.beacon.survivor.AlarmMode
import com.rescue.beacon.survivor.BeaconState
import com.rescue.beacon.survivor.SurvivorBeaconService
import com.rescue.beacon.ui.theme.BigButton
import com.rescue.beacon.ui.theme.Tactical

/** Where the bottom bar can go. Simple outline icons, like the rest of the clean layout. */
enum class Tab(val icon: ImageVector, val label: String) {
    HOME(Icons.Outlined.Home, "Home"),
    HELP_ME(Icons.Outlined.Warning, "Help me"),
    FIND(Icons.Outlined.Search, "Find"),
    LISTEN(Icons.Outlined.Notifications, "Listen"),
}

/**
 * Home: one status card that answers "is my beacon on?" with the two most urgent actions, then
 * a grid of large tiles, one per job. Static content only, so it costs almost no battery.
 */
@Composable
fun HomeScreen(onOpen: (Tab) -> Unit) {
    val context = LocalContext.current
    val state by SurvivorBeaconService.state.collectAsStateWithLifecycle()
    val sos by SurvivorBeaconService.sosActive.collectAsStateWithLifecycle()
    val alarm by SurvivorBeaconService.alarmMode.collectAsStateWithLifecycle()
    val power by SurvivorBeaconService.powerStatus.collectAsStateWithLifecycle()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PageTitle("Rescue")

        // ---------------------------------------------------------------- status card
        Panel {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("My beacon", color = Tactical.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text("Details ›", color = Tactical.Dim, fontSize = 16.sp,
                    modifier = Modifier.clickable { onOpen(Tab.HELP_ME) }.padding(6.dp))
            }
            val (headline, color) = when {
                alarm != AlarmMode.OFF -> "Alarm ringing" to Tactical.Red
                state is BeaconState.Countdown -> "Are you okay?" to Tactical.Amber
                state is BeaconState.Found -> "You were found" to Tactical.Green
                state is BeaconState.Advertising && sos -> "SOS is on" to Tactical.Red
                state is BeaconState.Advertising || state is BeaconState.Starting -> "On" to Tactical.Green
                else -> "Off" to Tactical.Text
            }
            Text(headline, color = color, fontSize = 44.sp, fontWeight = FontWeight.Bold)
            Text(
                when {
                    state is BeaconState.Advertising -> power.ifEmpty { "Rescuers nearby can find this phone." }
                    state is BeaconState.Countdown -> "SOS starts by itself if nobody answers."
                    else -> "Turn it on if you are trapped or need help."
                },
                color = Tactical.Dim, fontSize = 16.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 8.dp)) {
                val running = state is BeaconState.Advertising || state is BeaconState.Starting ||
                    state is BeaconState.Countdown
                if (running) {
                    BigButton("Open", { onOpen(Tab.HELP_ME) }, Modifier.weight(1f),
                        container = Tactical.PanelHi, content = Tactical.Text)
                    BigButton("Stop", { SurvivorBeaconService.stop(context) }, Modifier.weight(1f),
                        container = Tactical.PanelHi, content = Tactical.Text)
                } else {
                    BigButton("SOS now", {
                        SurvivorBeaconService.sosNow(context)
                        onOpen(Tab.HELP_ME)
                    }, Modifier.weight(1f), container = Tactical.Red)
                    BigButton("Start", {
                        SurvivorBeaconService.arm(context)
                        onOpen(Tab.HELP_ME)
                    }, Modifier.weight(1f), container = Tactical.PanelHi, content = Tactical.Text)
                }
            }
        }

        // ---------------------------------------------------------------- tiles
        Text("Rescue tools", color = Tactical.Dim, fontSize = 15.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Tile("Find people", "Phones and watches nearby", "📡", Tactical.Blue,
                Modifier.weight(1f)) { onOpen(Tab.FIND) }
            Tile("Listen", "Call out and hear knocking", "👂", Tactical.Amber,
                Modifier.weight(1f)) { onOpen(Tab.LISTEN) }
        }
        Text("Works without internet. Keep Bluetooth on.", color = Tactical.Dim, fontSize = 14.sp,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
    }
}

@Composable
private fun Tile(
    title: String,
    subtitle: String,
    icon: String,
    accent: Color,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(24.dp))
            .background(Tactical.Panel)
            .clickable(onClick = onClick)
            .padding(18.dp)
            .height(180.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, color = Tactical.Text, fontSize = 19.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            Text("›", color = Tactical.Dim, fontSize = 20.sp)
        }
        Box(
            Modifier.size(64.dp).clip(CircleShape).background(accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) { Text(icon, fontSize = 30.sp) }
        Text(subtitle, color = Tactical.Dim, fontSize = 14.sp, maxLines = 2, lineHeight = 18.sp)
    }
}
