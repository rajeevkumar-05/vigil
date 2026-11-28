package com.rescue.beacon.rescuer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.rescue.beacon.ble.BlePermissions
import com.rescue.beacon.ble.ProbeProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ProbeStatus(
    val sessionId: Int? = null,
    val busy: Boolean = false,
    val text: String = "",
    val success: Boolean? = null,
)

/**
 * One-shot GATT client: connect → request MTU → discover → write signed packet → disconnect.
 *
 * Error-133 hygiene:
 *  - always TRANSPORT_LE
 *  - only one BluetoothGatt at a time; the previous one is closed before reconnecting
 *  - operations are strictly sequential (each step starts in the previous step's callback)
 *  - one automatic retry on status 133, after a short pause
 */
class ProbeClient(private val context: Context) {

    private companion object {
        const val TAG = "ProbeClient"
        const val DESIRED_MTU = 185
        const val MTU_FALLBACK_MS = 1_500L
        const val OVERALL_TIMEOUT_MS = 15_000L
        const val RETRY_DELAY_MS = 600L
    }

    private val main = Handler(Looper.getMainLooper())
    private val _status = MutableStateFlow(ProbeStatus())
    val status: StateFlow<ProbeStatus> = _status.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var device: BluetoothDevice? = null
    private var packet: ByteArray? = null
    private var sessionId: Int? = null
    private var label: String = ""
    private var retried = false
    private var discoveryStarted = false
    private var finished = true

    private val timeout = Runnable { finish(false, "TIMED OUT") }
    private val mtuFallback = Runnable { startDiscovery() }

    /** Sends [packet] to [device]. Ignored while another probe is in flight. */
    fun probe(device: BluetoothDevice, sessionId: Int, packet: ByteArray, label: String) {
        main.post {
            if (!finished) return@post
            if (!BlePermissions.canConnect(context)) {
                _status.value = ProbeStatus(sessionId, false, "BLUETOOTH_CONNECT not granted", false); return@post
            }
            this.device = device
            this.packet = packet
            this.sessionId = sessionId
            this.label = label
            retried = false
            finished = false
            main.postDelayed(timeout, OVERALL_TIMEOUT_MS)
            connect()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connect() {
        closeGatt()
        discoveryStarted = false
        update("$label: connecting…")
        val d = device ?: return finish(false, "No device")
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            d.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        } else {
            d.connectGatt(context, false, callback)
        }
        if (gatt == null) finish(false, "connectGatt returned null")
    }

    private val callback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g != gatt || finished) return@post
                when {
                    status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED -> {
                        update("$label: connected, negotiating MTU…")
                        if (g.requestMtu(DESIRED_MTU)) {
                            main.postDelayed(mtuFallback, MTU_FALLBACK_MS)
                        } else {
                            startDiscovery()
                        }
                    }
                    status == 133 && !retried -> {
                        retried = true
                        Log.w(TAG, "GATT 133 — retrying once")
                        closeGatt()
                        update("$label: GATT 133, retrying…")
                        main.postDelayed({ if (!finished) connect() }, RETRY_DELAY_MS)
                    }
                    newState == BluetoothProfile.STATE_DISCONNECTED ->
                        finish(false, "Disconnected (${ProbeProtocol.errorName(status)})")
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            main.post {
                if (g != gatt || finished) return@post
                Log.i(TAG, "MTU = $mtu (status $status)")
                startDiscovery()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g != gatt || finished) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) return@post finish(false, "Service discovery failed ($status)")
                val ch = g.getService(ProbeProtocol.SERVICE_UUID)?.getCharacteristic(ProbeProtocol.PROBE_CHAR_UUID)
                    ?: return@post finish(false, "Probe service not found on survivor")
                write(g, ch)
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            main.post {
                if (g != gatt || finished) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) finish(true, "$label: ACCEPTED by survivor")
                else finish(false, "$label: REJECTED — ${ProbeProtocol.errorName(status)}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startDiscovery() {
        main.removeCallbacks(mtuFallback)
        if (discoveryStarted || finished) return
        discoveryStarted = true
        update("$label: discovering services…")
        if (gatt?.discoverServices() != true) finish(false, "discoverServices failed")
    }

    @SuppressLint("MissingPermission")
    private fun write(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        val data = packet ?: return finish(false, "No packet")
        update("$label: sending signed command (${data.size} bytes)…")
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                BluetoothGatt.GATT_SUCCESS
        } else {
            legacyWrite(g, ch, data)
        }
        if (!ok) finish(false, "writeCharacteristic refused")
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun legacyWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, data: ByteArray): Boolean {
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        ch.value = data
        return g.writeCharacteristic(ch)
    }

    private fun update(text: String) {
        _status.value = ProbeStatus(sessionId, busy = true, text = text)
    }

    private fun finish(success: Boolean, text: String) {
        if (finished) return
        finished = true
        main.removeCallbacks(timeout)
        main.removeCallbacks(mtuFallback)
        closeGatt()
        _status.value = ProbeStatus(sessionId, busy = false, text = text, success = success)
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        gatt?.let {
            try { it.disconnect() } catch (_: Exception) {}
            try { it.close() } catch (_: Exception) {}
        }
        gatt = null
    }

    fun release() {
        main.post { finish(false, "Cancelled") }
    }
}
