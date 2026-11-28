package com.rescue.beacon.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rescue.beacon.rescuer.DeviceCategory
import com.rescue.beacon.rescuer.DeviceSighting
import com.rescue.beacon.rescuer.RescuerViewModel
import com.rescue.beacon.rescuer.SignalMath
import com.rescue.beacon.ui.theme.BigButton
import com.rescue.beacon.ui.theme.Tactical

/**
 * "Any device": every Bluetooth device nearby (phones, watches, earbuds WITHOUT our app).
 * "Hide my team's devices" removes the rescue team's own gear so only unknowns remain.
 */
@Composable
internal fun SweepSection(vm: RescuerViewModel, now: Long) {
    val devices by vm.listed.collectAsStateWithLifecycle()
    val pendingNew by vm.pendingNew.collectAsStateWithLifecycle()
    val ignoredCount by vm.ignoredCount.collectAsStateWithLifecycle()
    val baselineElapsed by vm.baselineElapsed.collectAsStateWithLifecycle()
    var showCount by rememberSaveable { mutableStateOf(PAGE) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (ignoredCount == 0) {
            Mono("First, with only your team nearby, hide your own phones and radios. Anything new after that could be a person.")
            BigButton("Hide my team's devices", vm::ignoreAllVisible, container = Tactical.Amber)
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("$ignoredCount of your devices hidden", color = Tactical.Dim, fontSize = 15.sp)
                Text("Undo", color = Tactical.Blue, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable(onClick = vm::clearIgnored).padding(8.dp))
            }
        }

        SweepFilterPanel(vm)

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("${devices.size} nearby · closest first", color = Tactical.Text, fontSize = 18.sp,
                fontWeight = FontWeight.Bold)
            if (pendingNew > 0) {
                Text("Show $pendingNew new", color = Tactical.Blue, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable(onClick = vm::refreshList).padding(8.dp))
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // Only a page of cards is drawn, so a crowded area doesn't make the screen lag.
            devices.take(showCount).forEach { d -> key(d.address) {
                val expanded = selected == d.address
                DeviceCard(
                    d = d,
                    now = now,
                    expanded = expanded,
                    isNew = baselineElapsed?.let { d.firstSeenMs > it } == true,
                    onToggle = { selected = if (expanded) null else d.address },
                    onIgnore = { vm.ignore(d.address) },
                    onFindDirection = {
                        vm.startDirection("d:${d.address}", d.name?.let { "\"$it\" — ${d.kind.label}" } ?: d.kind.label)
                    },
                )
            } }
            if (devices.size > showCount) {
                BigButton("Show more (${devices.size - showCount})", { showCount += PAGE },
                    container = Tactical.PanelHi, content = Tactical.Text)
            }
        }
    }
}

private const val PAGE = 15

@Composable
private fun DeviceCard(
    d: DeviceSighting,
    now: Long,
    expanded: Boolean,
    isNew: Boolean,
    onToggle: () -> Unit,
    onIgnore: () -> Unit,
    onFindDirection: () -> Unit,
) {
    val priority = d.kind.category == DeviceCategory.PRIORITY
    val lost = now - d.lastSeenMs > SIGNAL_LOST_MS
    // Use the device's own advertised TX power when it has one; otherwise a typical phone value.
    val meters = SignalMath.distanceMeters(d.rssiFiltered, SignalMath.rssiAt1mFor(d.txPower))

    Column(Modifier.clickable(onClick = onToggle)) {
        Panel {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Fixed line counts so cards never change height while the list updates.
                Column(Modifier.weight(1f)) {
                    Text(
                        listOfNotNull(if (isNew) "New" else null, if (priority) "Possibly offline phone" else null)
                            .joinToString(" · "),
                        color = Tactical.Red, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                    )
                    Text(d.kind.label, color = Tactical.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                        minLines = 2, maxLines = 2)
                    Text(d.name ?: " ", color = Tactical.Dim, fontSize = 15.sp, maxLines = 1)
                }
                Column(Modifier.width(110.dp), horizontalAlignment = Alignment.End) {
                    Text(if (lost) "—" else SignalMath.formatDistance(meters),
                        color = if (lost) Tactical.Dim else Tactical.Text, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    Text(if (lost) "signal lost" else "estimate", color = Tactical.Dim, fontSize = 13.sp)
                }
            }
            HotColdBar(rssi = d.rssiFiltered, label = SignalMath.proximity(meters).label, lost = lost)
            if (expanded) {
                BigButton("🧭 Find direction", onFindDirection, container = Tactical.Blue, enabled = !lost)
                BigButton("Hide this device", onIgnore, container = Tactical.PanelHi, content = Tactical.Text)
            }
        }
    }
}
