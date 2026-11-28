package com.rescue.beacon.ui

import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rescue.beacon.ble.SessionIdStore
import com.rescue.beacon.rescuer.RescuerViewModel
import com.rescue.beacon.rescuer.ScanMode
import com.rescue.beacon.rescuer.ScanState
import com.rescue.beacon.rescuer.SignalMath
import com.rescue.beacon.ui.theme.BigButton
import com.rescue.beacon.ui.theme.Tactical
import kotlinx.coroutines.delay

/**
 * Lets survivors find each other and group up. View only: no alarm or "found" controls.
 */
@Composable
internal fun NearbySurvivors(vm: RescuerViewModel = viewModel()) {
    val context = LocalContext.current
    val scanState by vm.scanState.collectAsStateWithLifecycle()
    val all by vm.survivors.collectAsStateWithLifecycle()
    val now by produceState(SystemClock.elapsedRealtime()) {
        while (true) { delay(1_000); value = SystemClock.elapsedRealtime() }
    }
    DisposableEffect(Unit) { onDispose { vm.stopScan() } }

    val myId = SessionIdStore.get(context)
    val others = all.filter { it.telemetry.sessionId != myId }
    val running = scanState == ScanState.Scanning || scanState is ScanState.Waiting

    // A survivor's battery is precious: look for one minute, then stop by itself.
    LaunchedEffect(running) {
        if (running) {
            delay(60_000)
            vm.stopScan()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.stopScan() }

    Panel {
        Label("SURVIVORS NEAR ME — GROUP UP IF IT IS SAFE TO MOVE")
        BigButton(
            if (running) "STOP LOOKING" else "👥 FIND SURVIVORS NEAR ME",
            { if (running) vm.stopScan() else { vm.setMode(ScanMode.BEACONS); vm.startScan() } },
            container = Tactical.Blue,
        )
        (scanState as? ScanState.Failed)?.let { Text(it.reason, color = Tactical.Red, fontSize = 15.sp) }
        if (running && others.isEmpty()) Mono("Looking… nobody found yet")
        if (running) Mono("Stops after 1 minute to save battery")
        if (running) others.sortedByDescending { it.rssiFiltered }.forEach { s ->
            val t = s.telemetry
            val lost = now - s.lastSeenMs > SIGNAL_LOST_MS
            val meters = SignalMath.distanceMeters(s.rssiFiltered, SignalMath.DEFAULT_RSSI_AT_1M)
            Text(
                "#${t.sessionIdHex}  ${SignalMath.formatDistance(meters)}  " +
                    if (lost) "signal lost" else "",
                color = if (lost) Tactical.Dim else Tactical.Amber, fontSize = 20.sp, fontWeight = FontWeight.Black,
            )
            val needs = listOfNotNull(
                t.status.label,
                "injured".takeIf { t.conditions.injured },
                "trapped".takeIf { t.conditions.trapped },
                "hard to breathe".takeIf { t.conditions.breathing },
            )
            Mono(needs.joinToString(" · "))
        }
    }
}
