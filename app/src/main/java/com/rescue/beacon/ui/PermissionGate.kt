package com.rescue.beacon.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.rescue.beacon.ble.BlePermissions
import com.rescue.beacon.ui.theme.BigButton
import com.rescue.beacon.ui.theme.Tactical

/**
 * Blocks [content] until the required BLE runtime permissions are granted and
 * Bluetooth is ON. Re-checks on every ON_RESUME (e.g. returning from Settings)
 * and listens for live Bluetooth on/off changes.
 */
@Composable
fun PermissionGate(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }

    var granted by remember { mutableStateOf(BlePermissions.hasAll(context)) }
    var btOn by remember { mutableStateOf(BlePermissions.isBluetoothOn(context)) }
    var askedOnce by rememberSaveable { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        askedOnce = true
        granted = BlePermissions.hasAll(context)
        btOn = BlePermissions.isBluetoothOn(context)
    }

    val enableBtLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { btOn = BlePermissions.isBluetoothOn(context) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        granted = BlePermissions.hasAll(context)
        btOn = BlePermissions.isBluetoothOn(context)
    }

    // Live Bluetooth state (user toggles BT from quick settings).
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                btOn = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) ==
                    BluetoothAdapter.STATE_ON
            }
        }
        ContextCompat.registerReceiver(
            context, receiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose { context.unregisterReceiver(receiver) }
    }

    // Ask automatically on first launch.
    LaunchedEffect(Unit) {
        if (!granted) permissionLauncher.launch(BlePermissions.required + BlePermissions.optional)
    }

    when {
        !granted -> {
            val permanentlyDenied = askedOnce && activity != null &&
                BlePermissions.required.none { ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }
            GateMessage(
                title = "BLUETOOTH PERMISSIONS NEEDED",
                body = "Vigil uses Bluetooth Low Energy to find and be found by nearby " +
                    "phones with no internet. Grant Nearby Devices (Android 12+) or Location " +
                    "(Android 11 and below).",
                buttonText = if (permanentlyDenied) "OPEN APP SETTINGS" else "GRANT PERMISSIONS",
                onClick = {
                    if (permanentlyDenied) {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                .setData(Uri.fromParts("package", context.packageName, null))
                        )
                    } else {
                        permissionLauncher.launch(BlePermissions.required + BlePermissions.optional)
                    }
                },
            )
        }
        !btOn -> GateMessage(
            title = "BLUETOOTH IS OFF",
            body = "Airplane Mode is fine — but Bluetooth must be ON.",
            buttonText = "TURN ON BLUETOOTH",
            onClick = { enableBtLauncher.launch(enableBluetoothIntent()) },
        )
        else -> content()
    }
}

@SuppressLint("MissingPermission") // only reachable after BLUETOOTH_CONNECT is granted
private fun enableBluetoothIntent() = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)

@Composable
private fun GateMessage(title: String, body: String, buttonText: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, color = Tactical.Amber, fontSize = 26.sp, fontWeight = FontWeight.Black)
        Spacer(Modifier.height(16.dp))
        Text(body, color = Tactical.Text, fontSize = 18.sp)
        Spacer(Modifier.height(32.dp))
        BigButton(buttonText, onClick)
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
