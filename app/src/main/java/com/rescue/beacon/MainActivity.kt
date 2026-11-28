package com.rescue.beacon

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.rescue.beacon.ui.AppShell
import com.rescue.beacon.ui.HomeScreen
import com.rescue.beacon.ui.PermissionGate
import com.rescue.beacon.ui.RescuerScreen
import com.rescue.beacon.ui.RescuerSection
import com.rescue.beacon.ui.SurvivorScreen
import com.rescue.beacon.ui.Tab
import com.rescue.beacon.ui.theme.TacticalTheme
import com.rescue.beacon.ui.theme.ThemeState

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ThemeState.load(this)
        setContent {
            TacticalTheme {
                // Dark status-bar icons on the light theme, light icons on the dark theme.
                val view = LocalView.current
                LaunchedEffect(ThemeState.dark) {
                    WindowCompat.getInsetsController(window, view).apply {
                        isAppearanceLightStatusBars = !ThemeState.dark
                        isAppearanceLightNavigationBars = !ThemeState.dark
                    }
                }
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        AppShell { tab, open -> PermissionGate { AppRoot(tab, open) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppRoot(tab: Tab, open: (Tab) -> Unit) {
    when (tab) {
        Tab.HOME -> HomeScreen(open)
        Tab.HELP_ME -> SurvivorScreen()
        // One call site for the three rescuer pages, so a scan or team session survives switching between them.
        Tab.FIND, Tab.LISTEN -> RescuerScreen(
            if (tab == Tab.LISTEN) RescuerSection.LISTEN else RescuerSection.SCAN
        )
    }
}
