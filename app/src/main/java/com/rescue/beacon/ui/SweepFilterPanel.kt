package com.rescue.beacon.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rescue.beacon.rescuer.RescuerViewModel
import com.rescue.beacon.rescuer.SweepFilter
import com.rescue.beacon.ui.theme.Tactical

/**
 * One simple choice instead of many toggles: which devices to show.
 * "People's devices" (default) hides tags, TVs, PCs and brief blips.
 */
@Composable
internal fun SweepFilterPanel(vm: RescuerViewModel) {
    val filter by vm.filter.collectAsStateWithLifecycle()
    Row(
        Modifier.clip(RoundedCornerShape(percent = 50)).background(Tactical.PanelHi).padding(4.dp),
    ) {
        listOf(
            "People" to SweepFilter(SweepFilter.SEARCH),
            "Phones" to SweepFilter(SweepFilter.PHONES),
            "All" to SweepFilter(SweepFilter.ALL, hideFleeting = false),
        ).forEach { (name, preset) ->
            val on = filter.shown == preset.shown
            Box(
                Modifier.weight(1f).height(48.dp)
                    .clip(RoundedCornerShape(percent = 50))
                    .background(if (on) Tactical.Panel else Tactical.PanelHi)
                    .clickable { vm.setFilter(preset) },
                contentAlignment = Alignment.Center,
            ) {
                Text(name, color = if (on) Tactical.Text else Tactical.Dim, fontSize = 15.sp,
                    fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 1)
            }
        }
    }
}
