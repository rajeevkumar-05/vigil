package com.rescue.beacon.ui

import android.os.Build
import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rescue.beacon.rescuer.DemoMode
import com.rescue.beacon.rescuer.ProbeAction
import com.rescue.beacon.rescuer.ProbeStatus
import com.rescue.beacon.rescuer.RescuerViewModel
import com.rescue.beacon.rescuer.ScanMode
import com.rescue.beacon.rescuer.ScanState
import com.rescue.beacon.rescuer.SignalMath
import com.rescue.beacon.rescuer.SurvivorSighting
import com.rescue.beacon.rescuer.Trend
import com.rescue.beacon.rescuer.UrgencyTier
import com.rescue.beacon.ui.theme.BigButton
import com.rescue.beacon.ui.theme.Tactical
import com.rescue.beacon.ui.theme.sentenceCase
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A survivor whose last packet is older than this is shown as "signal lost". */
// Power-saver scanning can go several seconds between readings, so only call it lost after 10 s.
internal const val SIGNAL_LOST_MS = 10_000L

/** Which rescuer page the bottom bar has selected. Both share one screen, so a scan keeps running. */
enum class RescuerSection { SCAN, LISTEN }

@Composable
fun RescuerScreen(section: RescuerSection, vm: RescuerViewModel = viewModel()) {
    val context = LocalContext.current
    val scanState by vm.scanState.collectAsStateWithLifecycle()
    val survivors by vm.survivors.collectAsStateWithLifecycle()
    val probeStatus by vm.probeStatus.collectAsStateWithLifecycle()
    val found by vm.found.collectAsStateWithLifecycle()
    val rssiAt1m by vm.rssiAt1m.collectAsStateWithLifecycle()
    val mode by vm.mode.collectAsStateWithLifecycle()
    val direction by vm.direction.collectAsStateWithLifecycle()
    val heading by vm.heading.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableStateOf<Int?>(null) }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val listening = section == RescuerSection.LISTEN && direction == null

    val now by produceState(SystemClock.elapsedRealtime()) {
        while (true) { delay(1_000); value = SystemClock.elapsedRealtime() }
    }

    DisposableEffect(Unit) { onDispose { vm.stopScan() } }

    // Save battery: pause scanning and the compass whenever the app is not on screen,
    // and pick up where we left off when the rescuer comes back.
    var resumeScan by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        resumeScan = vm.scanState.value == ScanState.Scanning || vm.scanState.value is ScanState.Waiting
        vm.stopScan()
        vm.stopDirection()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        if (resumeScan) vm.startScan()
        resumeScan = false
    }
    val powerSaver by vm.powerSaver.collectAsStateWithLifecycle()
    val demoOn by DemoMode.enabled.collectAsStateWithLifecycle()
    // Demo people appear in "With the app", so show that view when Demo mode is switched on.
    LaunchedEffect(demoOn) { if (demoOn) vm.setMode(ScanMode.BEACONS) }

    val locationOffWarning = Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
        context.getSystemService(android.location.LocationManager::class.java)
            ?.let { !LocationManagerCompat.isLocationEnabled(it) } == true

    Column(
        // The whole page scrolls: banners, tabs and buttons would otherwise squeeze the list off small screens.
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageTitle(if (listening) "Listen" else "Find people")

        if (demoOn && !listening) Panel {
            Text("🧪 Demo mode is on", color = Tactical.Amber, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Mono("The people marked \"Demo\" are simulated, so you can try the app with one phone. " +
                "\"Make it ring\" rings this phone. The security test runs the real checks.")
            Text("Turn off", color = Tactical.Blue, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable { DemoMode.enabled.value = false }.padding(vertical = 6.dp))
        }

        // Scan page: choose between people with the app and any Bluetooth device.
        if (!listening && direction == null) Row(
            Modifier.clip(RoundedCornerShape(percent = 50)).background(Tactical.PanelHi).padding(4.dp),
        ) {
            listOf(ScanMode.BEACONS to "With the app", ScanMode.SWEEP to "Any device").forEach { (m, text) ->
                TierTab(text, mode == m, Modifier.weight(1f)) { vm.setMode(m) }
            }
        }

        if (listening) KnockSection() else {

        val running = scanState == ScanState.Scanning || scanState is ScanState.Waiting
        if (running) {
            BigButton("Stop searching", vm::stopScan, container = Tactical.PanelHi, content = Tactical.Text)
        } else {
            BigButton("Start searching", vm::startScan, container = Tactical.Green)
        }

        // One short status line instead of several.
        when (val s = scanState) {
            ScanState.Idle -> Mono(
                if (mode == ScanMode.BEACONS) "Finds people who sent SOS with this app. The most urgent are shown first."
                else "Finds phones, watches and earbuds nearby, even without this app."
            )
            ScanState.Scanning -> Text(
                if (mode == ScanMode.BEACONS) {
                    if (survivors.isEmpty()) "● Searching… nobody found yet" else "● ${survivors.size} found · most urgent first"
                } else "● Searching for devices… keep the screen on",
                color = Tactical.Green, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            is ScanState.Waiting -> Text(
                "Restarting in %.0f s (Android limit)".format(((s.untilMs - now).coerceAtLeast(0)) / 1000.0),
                color = Tactical.Amber, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            is ScanState.Failed -> Text("Couldn't search: ${s.reason}", color = Tactical.Red,
                fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
        if (running) Text(
            when {
                vm.systemPowerSave() -> "🔋 Battery saver on"
                powerSaver -> "🔋 Battery saver on · tap for faster updates"
                else -> "⚡ Fast updates (uses more battery) · tap to save battery"
            },
            color = Tactical.Dim, fontSize = 14.sp,
            modifier = Modifier.clickable { vm.setPowerSaver(!powerSaver) }.padding(vertical = 4.dp),
        )

        if (locationOffWarning) {
            Text("Turn on Location — this phone needs it to search.",
                color = Tactical.Amber, fontSize = 15.sp)
        }

        direction?.let { d ->
            DirectionPanel(
                session = d,
                heading = heading,
                scanning = scanState == ScanState.Scanning,
                onSpinAgain = vm::restartDirection,
                onClose = vm::stopDirection,
            )
        }

        if (mode == ScanMode.SWEEP) {
            if (survivors.isNotEmpty()) {
                Text("${survivors.size} person(s) with SOS also nearby — see With the app",
                    color = Tactical.Red, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            SweepSection(vm, now)
        } else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (found.isNotEmpty()) {
                    Panel {
                        Text("✅ Found: ${found.size}", color = Tactical.Green,
                            fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        found.forEach { f ->
                            Mono("#%04X found at %s".format(f.sessionId, timeFmt.format(Date(f.timeMs))))
                        }
                    }
            }
            survivors.forEach { s -> key(s.telemetry.sessionId) {
                val id = s.telemetry.sessionId
                val isSelected = selected == id
                SurvivorCard(
                    s = s,
                    now = now,
                    expanded = isSelected,
                    probeStatus = probeStatus.takeIf { it.sessionId == id },
                    probeBusy = probeStatus.busy,
                    onToggle = { selected = if (isSelected) null else id },
                    onProbe = { action -> vm.probe(s, action) },
                    rssiAt1m = rssiAt1m,
                    onFindDirection = { vm.startDirection("s:$id", "Survivor #${s.telemetry.sessionIdHex}") },
                )
            } }
        }
        } // end of scanner content (hidden on the LISTEN tab)
    }
}

@Composable
private fun TierTab(text: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    // One half of a two-option switch: the selected half becomes a white (or dark) card.
    Box(
        modifier
            .height(52.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(if (selected) Tactical.Panel else Tactical.PanelHi)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (selected) Tactical.Text else Tactical.Dim, fontSize = 17.sp,
            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    }
}

/** Large page heading in the style of the home screen. */
@Composable
internal fun PageTitle(text: String) {
    Text(text, color = Tactical.Text, fontSize = 34.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp))
}

@Composable
private fun SurvivorCard(
    s: SurvivorSighting,
    now: Long,
    expanded: Boolean,
    probeStatus: ProbeStatus?,
    probeBusy: Boolean,
    onToggle: () -> Unit,
    onProbe: (ProbeAction) -> Unit,
    rssiAt1m: Double,
    onFindDirection: () -> Unit,
) {
    val t = s.telemetry
    val ageMs = (now - s.lastSeenMs).coerceAtLeast(0)
    val lost = ageMs > SIGNAL_LOST_MS
    val meters = SignalMath.distanceMeters(s.rssiFiltered, rssiAt1m)
    val tierColor = when (s.urgency.tier) {
        UrgencyTier.CRITICAL -> Tactical.Red
        UrgencyTier.HIGH -> Tactical.Amber
        UrgencyTier.STABLE -> Tactical.Green
    }

    Column(Modifier.clickable(onClick = onToggle)) {
        Panel {
            // Header: ID + urgency badge
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text((if (s.demo) "🧪 Demo #" else "Person #") + t.sessionIdHex, color = Tactical.Text, fontSize = 22.sp,
                    fontWeight = FontWeight.Bold)
                Box(
                    Modifier.background(tierColor, RoundedCornerShape(percent = 50))
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(sentenceCase(s.urgency.tier.label), color = Tactical.Black,
                        fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
            // Fixed two lines, so the card doesn't jump when the reasons change.
            Text(s.urgency.reasons.joinToString(" · ").replaceFirstChar { it.uppercase() }, color = tierColor,
                fontSize = 16.sp, fontWeight = FontWeight.Bold, minLines = 2, maxLines = 2)

            // How close: one bar and one number.
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    HotColdBar(rssi = s.rssiFiltered, label = SignalMath.proximity(meters).label, lost = lost)
                }
                Column(Modifier.padding(start = 14.dp), horizontalAlignment = Alignment.End) {
                    Text(if (lost) "—" else SignalMath.formatDistance(meters),
                        color = if (lost) Tactical.Dim else Tactical.Text, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    Text(if (lost) "signal lost" else "estimate", color = Tactical.Dim, fontSize = 13.sp)
                }
            }

            Text("Battery ${t.batteryPct}% · Not moved for ${t.minutesStillLabel}", color = Tactical.Dim, fontSize = 15.sp)

            if (expanded) {
                BigButton("🔔 Make it ring", { onProbe(ProbeAction.HAIL) },
                    container = Tactical.Amber, enabled = !probeBusy)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BigButton("Ring nonstop", { onProbe(ProbeAction.CONTINUOUS) }, Modifier.weight(1f),
                        container = Tactical.PanelHi, content = Tactical.Text, enabled = !probeBusy)
                    BigButton("Stop ringing", { onProbe(ProbeAction.STOP) }, Modifier.weight(1f),
                        container = Tactical.PanelHi, content = Tactical.Text, enabled = !probeBusy)
                }
                // Direction needs a real radio signal, so it isn't offered for simulated people.
                if (!s.demo) BigButton("🧭 Find direction", onFindDirection,
                    container = Tactical.PanelHi, content = Tactical.Text, enabled = !lost)

                // Two-tap confirm so a gloved slip can't shut down a survivor's beacon.
                var confirmFound by remember(t.sessionId) { mutableStateOf(false) }
                LaunchedEffect(confirmFound) {
                    if (confirmFound) { delay(4_000); confirmFound = false }
                }
                BigButton(
                    if (confirmFound) "Tap again to confirm" else "✅ Mark as found",
                    {
                        if (confirmFound) { confirmFound = false; onProbe(ProbeAction.FOUND) } else confirmFound = true
                    },
                    container = Tactical.Blue, enabled = !probeBusy,
                )

                // Security demo tucked away behind one link.
                var showSecurity by remember(t.sessionId) { mutableStateOf(false) }
                Text(if (showSecurity) "Hide security test" else "Security test ›", color = Tactical.Dim,
                    fontSize = 15.sp, modifier = Modifier.clickable { showSecurity = !showSecurity }.padding(vertical = 6.dp))
                if (showSecurity) {
                    Mono("Sends commands a real rescuer would never send. The survivor's phone should refuse both.")
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        BigButton("Fake rescuer", { onProbe(ProbeAction.UNAUTHORIZED) }, Modifier.weight(1f),
                            container = Tactical.PanelHi, content = Tactical.Text, enabled = !probeBusy)
                        BigButton("Old command", { onProbe(ProbeAction.STALE) }, Modifier.weight(1f),
                            container = Tactical.PanelHi, content = Tactical.Text, enabled = !probeBusy)
                    }
                }
            } else {
                Text("Tap for actions ›", color = Tactical.Blue, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }

            probeStatus?.takeIf { it.text.isNotEmpty() }?.let { p ->
                val color = when (p.success) {
                    true -> Tactical.Green
                    false -> Tactical.Red
                    null -> Tactical.Amber
                }
                Text(p.text, color = color, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/** Big proximity bar: fills and shifts blue → amber → red as the rescuer gets closer. */
@Composable
internal fun HotColdBar(rssi: Double, label: String, lost: Boolean) {
    val heat = SignalMath.heat(rssi)
    val animated by animateFloatAsState(targetValue = if (lost) 0f else heat, label = "heat")
    val color = when {
        lost -> Tactical.Dim
        animated < 0.5f -> lerp(Tactical.Blue, Tactical.Amber, animated * 2)
        else -> lerp(Tactical.Amber, Tactical.Red, (animated - 0.5f) * 2)
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Tactical.PanelHi),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(animated.coerceAtLeast(0.03f))
                .background(color)
        )
        Text(
            if (lost) "No signal" else label,
            modifier = Modifier.padding(start = 12.dp),
            color = Tactical.Text,
            fontSize = 17.sp,
            fontWeight = FontWeight.Black,
        )
    }
}
