package com.rescue.beacon.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rescue.beacon.rescuer.KnockPhase
import com.rescue.beacon.rescuer.KnockSession
import com.rescue.beacon.rescuer.KnockViewModel
import com.rescue.beacon.ui.theme.BigButton
import com.rescue.beacon.ui.theme.Tactical
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Knocks needed before we call it a likely response (a single bang could be anything). */
private const val RESPONSE_KNOCKS = 2

@Composable
internal fun KnockSection(vm: KnockViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    var hasMic by remember { mutableStateOf(vm.hasMicPermission()) }
    var pendingCallOut by remember { mutableStateOf(true) }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasMic = granted
        if (granted) { if (pendingCallOut) vm.callOutAndListen() else vm.listenOnly() }
    }
    fun run(callOut: Boolean) {
        pendingCallOut = callOut
        if (!vm.hasMicPermission()) askMic.launch(Manifest.permission.RECORD_AUDIO)
        else if (callOut) vm.callOutAndListen() else vm.listenOnly()
    }

    val busy = state.phase != KnockPhase.IDLE
    val view = LocalView.current
    DisposableEffect(busy) {
        view.keepScreenOn = busy
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(Unit) { onDispose { vm.stop() } }

    Column(
        // Scrolling is handled by the rescuer screen.
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Finds people even without a phone. Ask everyone nearby to be quiet, " +
            "hold the rescuer phone close to the rubble, and don't touch the microphone.",
            color = Tactical.Dim, fontSize = 15.sp)

        if (!busy) {
            BigButton("📢 Call out & listen", { run(true) }, container = Tactical.Amber)
            BigButton("👂 Listen only (10 s)", { run(false) }, container = Tactical.PanelHi, content = Tactical.Text)
        } else {
            BigButton("Stop", vm::stop, container = Tactical.PanelHi, content = Tactical.Text)
        }
        if (!hasMic) Text("Microphone permission is requested on first use.", color = Tactical.Dim, fontSize = 13.sp)
        state.error?.let { Text(it, color = Tactical.Red, fontSize = 16.sp, fontWeight = FontWeight.Bold) }

        Panel {
            when (state.phase) {
                KnockPhase.CALLING -> Value("📢 Calling out…", Tactical.Amber)
                KnockPhase.LISTENING -> {
                    Value("👂 Listening… ${state.secondsLeft} s", Tactical.Green)
                    LevelBar(state.levelDb)
                    Text("${state.knocks} knocks", color = Tactical.Text, fontSize = 44.sp, fontWeight = FontWeight.Bold)
                }
                KnockPhase.IDLE -> {
                    val last = state.sessions.firstOrNull()
                    when {
                        last == null -> Value("Ready", Tactical.Dim)
                        last.knocks >= RESPONSE_KNOCKS -> {
                            Value("✅ Someone may be there", Tactical.Green)
                            Text("${last.knocks} knocks heard", color = Tactical.Text, fontSize = 28.sp,
                                fontWeight = FontWeight.Black)
                            Compare(state.sessions)
                            Mono("Call again to confirm: a real person answers every time.")
                        }
                        else -> {
                            Value("No clear answer", Tactical.Dim)
                            Mono("${last.knocks} knock(s). Move a few metres and call again.")
                        }
                    }
                }
            }
        }

        if (state.sessions.isNotEmpty()) {
            Panel {
                Label("Earlier tries — louder means closer")
                val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
                val loudest = state.sessions.filter { it.knocks >= RESPONSE_KNOCKS }.mapNotNull { it.peakDb }.maxOrNull()
                state.sessions.forEach { s ->
                    val best = s.peakDb != null && s.peakDb == loudest && s.knocks >= RESPONSE_KNOCKS
                    Text(
                        "${fmt.format(Date(s.timeMs))}  ${s.knocks} knock(s)" +
                            (s.peakDb?.let { "  %.0f dB".format(it) } ?: "") + if (best) "  ★ loudest" else "",
                        color = if (best) Tactical.Green else Tactical.Text, fontSize = 15.sp,
                    )
                }
                Text("Clear history", color = Tactical.Amber, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable(onClick = vm::clearHistory).padding(vertical = 8.dp))
            }
        }
    }
}

/** Compares the newest response with the previous one: a sound version of Hotter / Colder. */
@Composable
private fun Compare(sessions: List<KnockSession>) {
    val responses = sessions.filter { it.knocks >= RESPONSE_KNOCKS && it.peakDb != null }
    if (responses.size < 2) return
    val diff = responses[0].peakDb!! - responses[1].peakDb!!
    val (text, color) = when {
        diff >= 3f -> "▲ Louder than the last spot" to Tactical.Red
        diff <= -3f -> "▼ Quieter than the last spot" to Tactical.Blue
        else -> "● About the same" to Tactical.Dim
    }
    Text(text, color = color, fontSize = 24.sp, fontWeight = FontWeight.Black)
}

@Composable
private fun LevelBar(db: Float) {
    val level = ((db + 70f) / 60f).coerceIn(0.02f, 1f) // −70 dBFS … −10 dBFS
    Box(
        Modifier.fillMaxWidth().height(36.dp).clip(RoundedCornerShape(8.dp)).background(Tactical.PanelHi)
    ) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(level).background(Tactical.Green))
    }
}
