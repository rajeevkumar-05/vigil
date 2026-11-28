package com.rescue.beacon.ui

import android.hardware.GeomagneticField
import android.location.Location
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rescue.beacon.rescuer.Compass
import com.rescue.beacon.rescuer.GeoPoint
import com.rescue.beacon.rescuer.MarkType
import com.rescue.beacon.rescuer.TeamState
import com.rescue.beacon.rescuer.TeamViewModel
import com.rescue.beacon.rescuer.compassName
import com.rescue.beacon.ui.theme.BigButton
import com.rescue.beacon.ui.theme.Tactical
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.max

private const val METERS_PER_DEGREE = 111_320.0
/** Width of the shaded "searched" band either side of a walked path. */
private const val SWEPT_RADIUS_M = 5f

private val teammateColors = listOf(Tactical.Blue, Color(0xFFB388FF), Color(0xFFFF8A65), Color(0xFF64FFDA))

private fun markColor(t: MarkType) = when (t) {
    MarkType.SIGNAL -> Tactical.Red
    MarkType.HAZARD -> Tactical.Amber
    MarkType.BLOCKED -> Color(0xFFE040FB)
    MarkType.CLEARED -> Tactical.Green
}

@Composable
internal fun SearchMapPanel(vm: TeamViewModel, state: TeamState) {
    // The compass runs only while the map is on screen.
    val context = LocalContext.current
    val compass = remember { Compass(context) }
    DisposableEffect(compass) {
        compass.start()
        onDispose { compass.stop() }
    }
    // Don't keep the compass sensors running while the app is in the background.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { compass.stop() }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { compass.start() }
    val magnetic by compass.heading.collectAsStateWithLifecycle()
    // The compass reads magnetic north; the GPS map uses true north, so correct for declination.
    val declination = state.myFix?.let {
        GeomagneticField(it.latitude.toFloat(), it.longitude.toFloat(), it.altitude.toFloat(), it.time).declination
    } ?: 0f
    val heading = magnetic?.let { (it + declination + 360f) % 360f }
    var headingUp by rememberSaveable { mutableStateOf(false) }

    Panel {
        Value("🗺 SEARCH MAP", Tactical.Blue)
        Text(
            if (state.sharingMap) "SHARING: your path and marks are broadcast to rescuers in Bluetooth range."
            else "Private: your path and marks stay on this phone until you turn sharing on.",
            color = if (state.sharingMap) Tactical.Amber else Tactical.Dim, fontSize = 14.sp,
        )
        if (state.on) {
            BigButton(
                if (state.sharingMap) "STOP SHARING MY MAP" else "SHARE MY MAP WITH TEAM",
                { vm.setMapSharing(!state.sharingMap) },
                container = if (state.sharingMap) Tactical.Red else Tactical.Blue,
            )
        }

        val me = state.myFix?.let { GeoPoint(it.latitude, it.longitude) }

        if (heading != null) {
            Text("🧭 FACING ${compassName(heading)}  %.0f°".format(heading), color = Tactical.Text,
                fontSize = 24.sp, fontWeight = FontWeight.Black)
            BigButton(
                if (headingUp) "MAP: TURNS WITH ME" else "MAP: NORTH AT TOP",
                { headingUp = !headingUp },
                container = Tactical.PanelHi, content = Tactical.Text,
            )
        } else if (!compass.available) {
            Mono("This phone has no compass; the map stays north-up.")
        }

        MapCanvas(state, vm.myId, me, heading, headingUp && heading != null && me != null)

        if (state.on) {
            Label("MARK WHERE I AM STANDING")
            MarkType.entries.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { type ->
                        BigButton(type.label, { vm.addMark(type) }, modifier = Modifier.weight(1f),
                            container = markColor(type))
                    }
                }
            }
        }

        if (me != null) {
            state.map.marks.filter { it.type != MarkType.CLEARED }
                .sortedBy { me.distanceTo(it.point) }.take(8).forEach { m ->
                    val r = FloatArray(2)
                    Location.distanceBetween(me.lat, me.lon, m.point.lat, m.point.lon, r)
                    val bearing = (r[1] + 360f) % 360f
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Arrow points to the mark relative to where the phone is facing.
                        if (heading != null) {
                            Text("⬆", color = markColor(m.type), fontSize = 30.sp,
                                modifier = Modifier.padding(end = 10.dp).rotate(bearing - heading))
                        }
                        Text(
                            "${m.type.label}: %.0f m %s  (by #%04X)".format(r[0], compassName(bearing), m.owner),
                            color = markColor(m.type), fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        )
                    }
                }
        }

        if (state.map.trails.isNotEmpty() || state.map.marks.isNotEmpty()) {
            var confirm by remember { mutableStateOf(false) }
            LaunchedEffect(confirm) { if (confirm) { delay(4_000); confirm = false } }
            BigButton(
                if (confirm) "TAP AGAIN TO ERASE MAP" else "CLEAR MAP",
                { if (confirm) { vm.clearMap(); confirm = false } else confirm = true },
                container = Tactical.PanelHi, content = Tactical.Text,
            )
        }
    }
}

/**
 * Plot on a metre grid. No map tiles, so it needs no internet. North is up, or, in heading-up
 * mode, the map is centred on me and turns so that what I face is at the top.
 */
@Composable
private fun MapCanvas(state: TeamState, myId: Int, me: GeoPoint?, heading: Float?, headingUp: Boolean) {
    val points = state.map.trails.values.flatten() + state.map.marks.map { it.point } + listOfNotNull(me)
    if (points.isEmpty()) {
        Mono("Nothing to draw yet. Turn Location ON and walk under open sky.")
        return
    }
    val minLat = points.minOf { it.lat }
    val maxLat = points.maxOf { it.lat }
    val minLon = points.minOf { it.lon }
    val maxLon = points.maxOf { it.lon }
    val centre = if (headingUp && me != null) me else GeoPoint((minLat + maxLat) / 2, (minLon + maxLon) / 2)
    val lonScale = METERS_PER_DEGREE * cos(Math.toRadians(centre.lat))
    val spanM: Double = if (headingUp && me != null) {
        max(points.maxOf { me.distanceTo(it) } * 2.2, 40.0)
    } else {
        max(max((maxLat - minLat) * METERS_PER_DEGREE, (maxLon - minLon) * lonScale) * 1.25, 40.0)
    }
    val gridM = listOf(10, 25, 50, 100, 250, 500, 1000).firstOrNull { spanM / it <= 8 } ?: 5000
    val turn = if (headingUp && heading != null) -heading else 0f

    val gridColor = Tactical.Dim.copy(alpha = 0.25f)
    Canvas(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp)).background(Tactical.Bg).clipToBounds()) {
        val pxPerM = (size.width / spanM).toFloat()
        fun at(p: GeoPoint) = Offset(
            center.x + ((p.lon - centre.lon) * lonScale).toFloat() * pxPerM,
            center.y - ((p.lat - centre.lat) * METERS_PER_DEGREE).toFloat() * pxPerM,
        )

        rotate(turn) {
            val step = gridM * pxPerM
            var offset = 0f
            while (offset <= size.width * 0.75f) { // reaches the corners when the map is turned
                for (x in listOf(center.x - offset, center.x + offset)) {
                    drawLine(gridColor, Offset(x, -size.height), Offset(x, size.height * 2), 2f)
                }
                for (y in listOf(center.y - offset, center.y + offset)) {
                    drawLine(gridColor, Offset(-size.width, y), Offset(size.width * 2, y), 2f)
                }
                offset += step
            }

            val mates = state.map.trails.keys.filter { it != myId }.sorted()
            state.map.trails.forEach { (id, trail) ->
                val color = if (id == myId) Tactical.Text else teammateColors[mates.indexOf(id) % teammateColors.size]
                val path = Path()
                trail.forEachIndexed { i, p ->
                    val o = at(p)
                    if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
                }
                drawPath(path, color.copy(alpha = 0.22f), style = Stroke(
                    width = 2 * SWEPT_RADIUS_M * pxPerM, cap = StrokeCap.Round, join = StrokeJoin.Round))
                drawPath(path, color, style = Stroke(width = 4f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                if (id != myId) trail.lastOrNull()?.let { drawCircle(color, 12f, at(it)) }
            }

            state.map.marks.forEach { m ->
                val o = at(m.point)
                drawCircle(Tactical.Panel, 18f, o)
                drawCircle(markColor(m.type), 14f, o)
            }

            me?.let {
                val o = at(it)
                drawCircle(Tactical.Text, 22f, o, style = Stroke(width = 5f))
                if (heading == null) {
                    drawCircle(Tactical.Text, 8f, o)
                } else {
                    // Arrow showing which way I face.
                    rotate(heading, pivot = o) {
                        val arrow = Path().apply {
                            moveTo(o.x, o.y - 46f)
                            lineTo(o.x + 17f, o.y + 14f)
                            lineTo(o.x, o.y + 4f)
                            lineTo(o.x - 17f, o.y + 14f)
                            close()
                        }
                        drawPath(arrow, Tactical.Text)
                    }
                }
            }
        }

        // Compass dial in the corner: the red half of the needle points north.
        val dial = Offset(size.width - 54f, 54f)
        drawCircle(Tactical.Panel, 44f, dial)
        drawCircle(Tactical.Dim, 44f, dial, style = Stroke(width = 3f))
        rotate(turn, pivot = dial) {
            drawLine(Tactical.Red, dial, Offset(dial.x, dial.y - 36f), 10f, StrokeCap.Round)
            drawLine(Tactical.Text, dial, Offset(dial.x, dial.y + 36f), 6f, StrokeCap.Round)
        }
    }
    Mono("red needle = north   grid $gridM m   ○ you")
    Mono("shaded = walked (±${SWEPT_RADIUS_M.toInt()} m), colours = teammates")
}
