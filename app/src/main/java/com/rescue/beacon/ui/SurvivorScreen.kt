package com.rescue.beacon.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rescue.beacon.ble.SessionIdStore
import com.rescue.beacon.survivor.AlarmMode
import com.rescue.beacon.survivor.BeaconState
import com.rescue.beacon.survivor.SurvivorBeaconService
import com.rescue.beacon.ui.theme.BigButton
import com.rescue.beacon.ui.theme.sentenceCase
import com.rescue.beacon.ui.theme.Tactical
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SurvivorScreen() {
    val context = LocalContext.current
    val state by SurvivorBeaconService.state.collectAsStateWithLifecycle()
    val sos by SurvivorBeaconService.sosActive.collectAsStateWithLifecycle()
    val alarm by SurvivorBeaconService.alarmMode.collectAsStateWithLifecycle()
    val log by SurvivorBeaconService.probeLog.collectAsStateWithLifecycle()
    val impact by SurvivorBeaconService.impactDetected.collectAsStateWithLifecycle()
    val sessionHex = remember { "%04X".format(SessionIdStore.get(context)) }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PageTitle("I need help")
        when (val s = state) {
            // ---------------------------------------------------------- countdown
            is BeaconState.Countdown -> {
                Column(
                    Modifier.fillMaxWidth().background(Tactical.Panel, RoundedCornerShape(12.dp)).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("Are you okay?", color = Tactical.Amber, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                    Text("${s.secondsLeft}", color = Tactical.Text, fontSize = 120.sp, fontWeight = FontWeight.Black)
                    Text("If you don't answer, SOS starts by itself.",
                        color = Tactical.Dim, fontSize = 16.sp, textAlign = TextAlign.Center)
                }
                BigButton("I'M OKAY — CANCEL", { SurvivorBeaconService.stop(context) }, container = Tactical.Green)
                BigButton("SEND SOS NOW", { SurvivorBeaconService.sosNow(context) }, container = Tactical.Red)
            }

            // ---------------------------------------------------------- beacon running
            is BeaconState.Advertising, BeaconState.Starting -> {
                if (alarm != AlarmMode.OFF) {
                    Panel {
                        Value("🔊 Rescuers are calling", Tactical.Red)
                        Mono("Your phone is ringing so they can find you.")
                    }
                    BigButton("Silence alarm", { SurvivorBeaconService.silence(context) }, container = Tactical.Amber)
                }

                // One status card: is help on its way to finding me?
                Panel {
                    Value(
                        when {
                            s !is BeaconState.Advertising -> "Starting…"
                            sos -> "SOS is on"
                            else -> "Beacon is on"
                        },
                        if (sos) Tactical.Red else Tactical.Green,
                    )
                    Mono("Rescuers nearby can find this phone. Lock the screen to save battery — the beacon keeps working.")
                    if (impact) {
                        Text("💥 A fall or hard hit was detected and sent to rescuers.", color = Tactical.Red,
                            fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "Your ID $sessionHex" + ((s as? BeaconState.Advertising)?.let { " · Battery ${it.telemetry.batteryPct}%" } ?: ""),
                        color = Tactical.Dim, fontSize = 14.sp,
                    )
                }

                ConditionPanel()

                if (sos) {
                    BigButton("I'm okay — turn off SOS", { SurvivorBeaconService.setSos(context, false) },
                        container = Tactical.Green)
                } else {
                    BigButton("Send SOS", { SurvivorBeaconService.setSos(context, true) },
                        container = Tactical.Red)
                }

                // Only shown once something has happened, in plain words.
                if (log.isNotEmpty()) Panel {
                    Label("Rescuer activity")
                    log.take(3).forEach { e ->
                        Text("${timeFmt.format(Date(e.timeMs))}  ${e.text.lowercase().replaceFirstChar { it.uppercase() }}",
                            color = if (e.accepted) Tactical.Text else Tactical.Red, fontSize = 15.sp)
                    }
                }

                BigButton("Stop beacon", { SurvivorBeaconService.stop(context) },
                    container = Tactical.PanelHi, content = Tactical.Text)
            }

            // ---------------------------------------------------------- found by rescuers
            is BeaconState.Found -> {
                Column(
                    Modifier.fillMaxWidth().background(Tactical.Panel, RoundedCornerShape(12.dp)).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("✅", fontSize = 72.sp)
                    Text("You have been found", color = Tactical.Green, fontSize = 30.sp,
                        fontWeight = FontWeight.Black, textAlign = TextAlign.Center)
                    Text("Rescuers know where you are. Stay calm and keep still if it is safe.",
                        color = Tactical.Text, fontSize = 18.sp, textAlign = TextAlign.Center)
                    Text("Beacon turned off at ${timeFmt.format(Date(s.timeMs))} to save battery.",
                        color = Tactical.Dim, fontSize = 15.sp, textAlign = TextAlign.Center)
                }
                BigButton("OK", { SurvivorBeaconService.acknowledgeFound() }, container = Tactical.Green)
                BigButton("I still need help", { SurvivorBeaconService.sosNow(context) },
                    container = Tactical.Red)
            }

            // ---------------------------------------------------------- idle / failed
            BeaconState.Idle, is BeaconState.Failed -> {
                Panel {
                    Value("Beacon is off", Tactical.Text)
                    Mono("If you are trapped or hurt, send SOS. Rescuers nearby will see you on their phone — no internet needed.")
                    Text("Your ID $sessionHex", color = Tactical.Dim, fontSize = 14.sp)
                }
                if (s is BeaconState.Failed) {
                    Panel {
                        Value("Couldn't start", Tactical.Red)
                        Mono("Check that Bluetooth is on, then try again.")
                        Text(s.reason, color = Tactical.Dim, fontSize = 13.sp)
                    }
                }
                BigButton("Send SOS now", { SurvivorBeaconService.sosNow(context) }, container = Tactical.Red)
                BigButton("Start with a 30-second check", { SurvivorBeaconService.arm(context) },
                    container = Tactical.PanelHi, content = Tactical.Text)
                Mono("The check asks \"Are you okay?\" first and sends SOS only if you don't answer.")
            }
        }
    }
}

/** Big toggle buttons the survivor taps to tell rescuers their condition. */
@Composable
private fun ConditionPanel() {
    val c by SurvivorBeaconService.conditions.collectAsStateWithLifecycle()
    Panel {
        Label("How are you? Tap all that apply")
        ConditionToggle("🩸 INJURED", c.injured) { SurvivorBeaconService.setConditions(c.copy(injured = !c.injured)) }
        ConditionToggle("⛓ TRAPPED / CAN'T MOVE", c.trapped) {
            SurvivorBeaconService.setConditions(c.copy(trapped = !c.trapped))
        }
        ConditionToggle("🫁 HARD TO BREATHE", c.breathing) {
            SurvivorBeaconService.setConditions(c.copy(breathing = !c.breathing))
        }
        Label("People with me")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("0", "1", "2", "3+").forEachIndexed { n, text ->
                BigButton(
                    text,
                    { SurvivorBeaconService.setConditions(c.copy(companions = n)) },
                    modifier = Modifier.weight(1f),
                    container = if (c.companions == n) Tactical.Amber else Tactical.PanelHi,
                    content = if (c.companions == n) Tactical.Black else Tactical.Text,
                )
            }
        }
        if (c.any) Mono("✓ Sent to rescuers with your beacon")
    }
}

@Composable
private fun ConditionToggle(text: String, on: Boolean, onClick: () -> Unit) {
    BigButton(
        if (on) "✓ $text" else text,
        onClick,
        container = if (on) Tactical.Red else Tactical.PanelHi,
        content = if (on) Tactical.Black else Tactical.Text,
    )
}

@Composable
internal fun Panel(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Tactical.Panel, RoundedCornerShape(24.dp))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

@Composable
internal fun Label(text: String) =
    // Section heading: sentence case, not shouty capitals.
    Text(sentenceCase(text), color = Tactical.Dim, fontSize = 15.sp, fontWeight = FontWeight.Bold)

@Composable
internal fun Value(text: String, color: Color) =
    Text(text, color = color, fontSize = 28.sp, fontWeight = FontWeight.Black)

@Composable
internal fun Mono(text: String) =
    // Plain body text (was a typewriter font): easier to read and matches the clean layout.
    Text(text, color = Tactical.Text, fontSize = 16.sp, lineHeight = 22.sp)
