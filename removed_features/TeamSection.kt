package com.rescue.beacon.ui

import android.Manifest
import android.location.Location
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rescue.beacon.rescuer.SignalMath
import com.rescue.beacon.rescuer.TeamMate
import com.rescue.beacon.rescuer.TeamViewModel
import com.rescue.beacon.rescuer.compassName
import com.rescue.beacon.ui.theme.BigButton
import com.rescue.beacon.ui.theme.Tactical

/** Shown above every rescuer tab while a teammate is asking for my location. */
@Composable
internal fun TeamRequestBanner(vm: TeamViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val id = state.requestFrom ?: return
    Panel {
        Text("📍 Rescuer #%04X asks for your location".format(id), color = Tactical.Amber,
            fontSize = 20.sp, fontWeight = FontWeight.Black)
        BigButton("SHARE MY LOCATION", vm::share, container = Tactical.Green)
        BigButton("NO", vm::decline, container = Tactical.PanelHi, content = Tactical.Text)
        state.error?.let { Text(it, color = Tactical.Red, fontSize = 14.sp) }
    }
}

@Composable
internal fun TeamSection(vm: TeamViewModel, now: Long) {
    val state by vm.state.collectAsStateWithLifecycle()
    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.start()
        vm.startLocation()
    }
    fun join() {
        if (vm.hasLocationPermission()) vm.start()
        else askLocation.launch(
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Fellow rescuers with this tab ON can find each other. Your location is sent only after you " +
            "tap SHARE on a request.", color = Tactical.Dim, fontSize = 15.sp)
        if (!state.on) {
            BigButton("👥 JOIN TEAM", { join() }, container = Tactical.Green)
        } else {
            BigButton("LEAVE TEAM", vm::stop, container = Tactical.Red)
            Mono("You are rescuer #%04X".format(vm.myId))
            val fix = state.myFix
            Mono(if (fix == null) "GPS: waiting (turn Location ON)" else "GPS: ready, ±%.0f m".format(fix.accuracy))
        }
        state.error?.let { Text(it, color = Tactical.Red, fontSize = 15.sp) }
        if (state.on && state.mates.isEmpty()) Label("NO TEAMMATES IN BLUETOOTH RANGE YET")
        state.mates.values.sortedBy { it.id }.forEach { MateCard(it, state.myFix, now) { vm.ask(it.id) } }
        if (state.on || state.map.trails.isNotEmpty() || state.map.marks.isNotEmpty()) SearchMapPanel(vm, state)
    }
}

@Composable
private fun MateCard(mate: TeamMate, myFix: Location?, now: Long, onAsk: () -> Unit) {
    val inRange = now - mate.lastSeenMs < 8_000
    val waiting = mate.askedAtMs != null && now - mate.askedAtMs < 30_000 &&
        !mate.declined && (mate.fix == null || mate.fix.receivedMs < mate.askedAtMs)
    Panel {
        Value("RESCUER #%04X".format(mate.id), Tactical.Blue)
        if (inRange) {
            val m = SignalMath.distanceMeters(mate.kalman.estimate, SignalMath.DEFAULT_RSSI_AT_1M)
            Mono("Bluetooth: ${SignalMath.formatDistance(m)}")
        } else {
            Mono("Out of Bluetooth range")
        }
        mate.fix?.let { f ->
            Text("📍 %.5f, %.5f (±%d m)".format(f.lat, f.lon, f.accuracyM), color = Tactical.Green,
                fontSize = 17.sp, fontWeight = FontWeight.Bold)
            if (myFix != null) {
                val r = FloatArray(2)
                Location.distanceBetween(myFix.latitude, myFix.longitude, f.lat, f.lon, r)
                val bearing = (r[1] + 360f) % 360f
                Text("%.0f m to the %s of you (by GPS)".format(r[0], compassName(bearing)),
                    color = Tactical.Text, fontSize = 18.sp, fontWeight = FontWeight.Black)
            }
            Mono("shared %.0f s ago".format((SystemClock.elapsedRealtime() - f.receivedMs) / 1000.0))
        }
        if (mate.declined) Text("Declined to share", color = Tactical.Amber, fontSize = 16.sp)
        BigButton(if (waiting) "WAITING FOR REPLY…" else "ASK LOCATION", onAsk,
            container = Tactical.Amber, enabled = inRange && !waiting)
    }
}
