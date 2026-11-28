package com.rescue.beacon.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rescue.beacon.rescuer.DirectionConfidence
import com.rescue.beacon.rescuer.DirectionFinder
import com.rescue.beacon.rescuer.DirectionSession
import com.rescue.beacon.rescuer.DirectionSnapshot
import com.rescue.beacon.rescuer.SignalMath
import com.rescue.beacon.rescuer.compassName
import com.rescue.beacon.ui.theme.BigButton
import com.rescue.beacon.ui.theme.Tactical
import kotlin.math.cos
import kotlin.math.sin

/** "Spin to find": shows progress while the rescuer turns, then a big arrow to walk towards. */
@Composable
internal fun DirectionPanel(
    session: DirectionSession,
    heading: Float?,
    scanning: Boolean,
    onSpinAgain: () -> Unit,
    onClose: () -> Unit,
) {
    val snap = session.snapshot
    val result = snap.result
    Panel {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("🧭 Find direction", color = Tactical.Text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text("Close", color = Tactical.Blue, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable(onClick = onClose).padding(8.dp))
        }
        Text(session.label, color = Tactical.Amber, fontSize = 16.sp, fontWeight = FontWeight.Bold)

        when {
            !session.compassAvailable ->
                Text("This phone has no compass sensor — direction finding isn't possible.", color = Tactical.Red)
            !scanning ->
                Text("Start the scan first.", color = Tactical.Red, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }

        if (result == null) {
            Text(
                "Hold the phone flat against your chest, top pointing forward. " +
                    "Turn slowly on the spot in a full circle (about 30 s). " +
                    "Your body blocks the signal from behind, so it's strongest when you face the target.",
                color = Tactical.Text, fontSize = 16.sp,
            )
            Text("Keep turning… ${snap.covered} of ${DirectionFinder.SECTORS} directions done",
                color = Tactical.Amber, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                CompassRose(snap, heading, sizeDp = 170)
            }
        } else {
            val rel = heading?.let { (result.bearingDeg - it + 360f) % 360f }
            val color = when (result.confidence) {
                DirectionConfidence.GOOD -> Tactical.Green
                DirectionConfidence.FAIR -> Tactical.Amber
                DirectionConfidence.UNCLEAR -> Tactical.Dim
            }
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (rel != null && result.confidence != DirectionConfidence.UNCLEAR) {
                    Text("⬆", color = color, fontSize = 96.sp, modifier = Modifier.rotate(rel))
                    Text("Walk this way", color = color, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                }
                Text(
                    when (result.confidence) {
                        DirectionConfidence.GOOD -> "Strongest towards ${compassName(result.bearingDeg)} · clear result"
                        DirectionConfidence.FAIR -> "Probably towards ${compassName(result.bearingDeg)} · spin again to check"
                        DirectionConfidence.UNCLEAR -> "Unclear"
                    },
                    color = Tactical.Text, fontSize = 17.sp, textAlign = TextAlign.Center,
                )
                if (result.confidence == DirectionConfidence.UNCLEAR) {
                    Text("The signal is about the same all around. Move 5–10 m and spin again — " +
                        "or the person may be very close, or directly below you.",
                        color = Tactical.Amber, fontSize = 15.sp, textAlign = TextAlign.Center)
                }
                CompassRose(snap, heading, sizeDp = 120)
            }
            BigButton("🔄 Spin again", onSpinAgain, container = Tactical.PanelHi, content = Tactical.Text)
        }
    }
}

/** North-up rose: each of the 8 sectors coloured by signal strength; white needle = where you face. */
@Composable
private fun CompassRose(snap: DirectionSnapshot, heading: Float?, sizeDp: Int) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("N", color = Tactical.Text, fontSize = 16.sp, fontWeight = FontWeight.Black)
        Canvas(Modifier.size(sizeDp.dp)) {
            val stroke = size.minDimension * 0.18f
            val inset = stroke / 2
            val arcSize = Size(size.width - stroke, size.height - stroke)
            val sweep = DirectionFinder.SECTOR_DEG
            snap.medians.forEachIndexed { i, m ->
                val color = if (m == null) Tactical.PanelHi else {
                    val h = SignalMath.heat(m)
                    if (h < 0.5f) lerp(Tactical.Blue, Tactical.Amber, h * 2) else lerp(Tactical.Amber, Tactical.Red, (h - 0.5f) * 2)
                }
                // Compose arcs: 0° = 3 o'clock, clockwise. Sector 0 (north) is centred on −90°.
                drawArc(
                    color = color,
                    startAngle = -90f + i * sweep - sweep / 2 + 2f,
                    sweepAngle = sweep - 4f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke),
                )
            }
            heading?.let { h ->
                val rad = Math.toRadians((h - 90f).toDouble())
                val r = size.minDimension / 2 - stroke
                drawLine(
                    color = Tactical.Text,
                    start = center,
                    end = Offset(center.x + (r * cos(rad)).toFloat(), center.y + (r * sin(rad)).toFloat()),
                    strokeWidth = 8f,
                )
            }
            snap.result?.let { res ->
                val rad = Math.toRadians((res.bearingDeg - 90f).toDouble())
                val r = size.minDimension / 2 - stroke / 2
                drawCircle(
                    color = Tactical.Green,
                    radius = stroke * 0.45f,
                    center = Offset(center.x + (r * cos(rad)).toFloat(), center.y + (r * sin(rad)).toFloat()),
                )
            }
        }
    }
}
