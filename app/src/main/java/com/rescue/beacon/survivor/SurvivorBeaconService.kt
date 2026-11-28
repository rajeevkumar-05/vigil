package com.rescue.beacon.survivor

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.rescue.beacon.MainActivity
import com.rescue.beacon.ble.BlePermissions
import com.rescue.beacon.ble.BleProtocol
import com.rescue.beacon.ble.Conditions
import com.rescue.beacon.ble.Posture
import com.rescue.beacon.ble.ProbeCrypto
import com.rescue.beacon.ble.ProbeProtocol
import com.rescue.beacon.ble.SessionIdStore
import com.rescue.beacon.ble.SurvivorStatus
import com.rescue.beacon.ble.Telemetry
import com.rescue.beacon.ble.advertiseErrorName
import com.rescue.beacon.ble.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

sealed interface BeaconState {
    data object Idle : BeaconState
    data class Countdown(val secondsLeft: Int) : BeaconState
    data object Starting : BeaconState
    data class Advertising(val telemetry: Telemetry, val payloadHex: String) : BeaconState
    data class Failed(val reason: String) : BeaconState
    /** A verified rescuer marked this survivor as found; beacon and alarm are off. */
    data class Found(val timeMs: Long) : BeaconState
}

data class ProbeEvent(val timeMs: Long, val accepted: Boolean, val text: String)

/**
 * Survivor foreground service:
 *  - 30 s "Are you okay?" countdown → SOS beacon (or immediate SOS)
 *  - BLE advertising of real telemetry (battery, minutes still, status), refreshed every 15 s
 *  - GATT server with a writable Probe characteristic; signed commands trigger [ProbeAlarm]
 */
class SurvivorBeaconService : Service() {

    companion object {
        private const val TAG = "SurvivorBeacon"
        private const val CHANNEL_ID = "survivor_beacon"
        private const val NOTIFICATION_ID = 1001
        private const val COUNTDOWN_SECONDS = 30
        private const val REFRESH_MS = 30_000L
        /** Below this battery %, the beacon slows down and drops the extra sensors. */
        private const val LOW_BATTERY = 30

        private val _powerStatus = MutableStateFlow("")
        /** Short line for the survivor screen describing how the beacon is saving power. */
        val powerStatus: StateFlow<String> = _powerStatus.asStateFlow()

        private const val ACTION_ARM = "arm"
        private const val ACTION_SOS_NOW = "sos_now"
        private const val ACTION_SET_SOS = "set_sos"
        private const val ACTION_SILENCE = "silence"
        private const val EXTRA_SOS = "sos"
        private const val PREFS = "probe_security"
        private const val KEY_LAST_TS = "last_accepted_ts"

        private val _state = MutableStateFlow<BeaconState>(BeaconState.Idle)
        val state: StateFlow<BeaconState> = _state.asStateFlow()

        private val _sosActive = MutableStateFlow(false)
        val sosActive: StateFlow<Boolean> = _sosActive.asStateFlow()

        private val _alarmMode = MutableStateFlow(AlarmMode.OFF)
        val alarmMode: StateFlow<AlarmMode> = _alarmMode.asStateFlow()

        private val _probeLog = MutableStateFlow<List<ProbeEvent>>(emptyList())
        val probeLog: StateFlow<List<ProbeEvent>> = _probeLog.asStateFlow()

        private val _conditions = MutableStateFlow(Conditions())
        /** Survivor-reported condition; broadcast in the beacon and picked up by rescuers. */
        val conditions: StateFlow<Conditions> = _conditions.asStateFlow()

        /** Safe to call any time; a running beacon re-broadcasts within a moment. */
        fun setConditions(c: Conditions) {
            _conditions.value = c
        }

        private val _posture = MutableStateFlow(Posture.UNKNOWN)
        /** Live phone posture (for the survivor's own screen). */
        val posture: StateFlow<Posture> = _posture.asStateFlow()

        private val _impactDetected = MutableStateFlow(false)
        val impactDetected: StateFlow<Boolean> = _impactDetected.asStateFlow()

        // All of these are called from button taps (app visible) → FGS start is allowed.
        fun arm(context: Context) = send(context, ACTION_ARM)
        fun sosNow(context: Context) = send(context, ACTION_SOS_NOW)
        fun setSos(context: Context, on: Boolean) = send(context, ACTION_SET_SOS) { putExtra(EXTRA_SOS, on) }
        fun silence(context: Context) = send(context, ACTION_SILENCE)

        fun stop(context: Context) {
            context.stopService(Intent(context, SurvivorBeaconService::class.java))
        }

        /** Dismiss the "You have been found" screen. */
        fun acknowledgeFound() {
            if (_state.value is BeaconState.Found) _state.value = BeaconState.Idle
        }

        private fun send(context: Context, action: String, extras: Intent.() -> Unit = {}) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, SurvivorBeaconService::class.java).setAction(action).apply(extras),
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var alarm: ProbeAlarm
    private lateinit var telemetrySource: TelemetrySource

    private var countdownJob: Job? = null
    private var refreshJob: Job? = null
    private var beaconRunning = false

    private var advertiser: BluetoothLeAdvertiser? = null
    private var isAdvertising = false
    private var currentPayload: ByteArray? = null

    private var gattServer: BluetoothGattServer? = null
    private val preparedWrites = ConcurrentHashMap<String, ByteArrayOutputStream>()
    @Volatile private var lastAcceptedTs = 0L

    override fun onCreate() {
        super.onCreate()
        alarm = ProbeAlarm(this, scope)
        telemetrySource = TelemetrySource(this)
        // Persisted so replay protection survives beacon restarts (e.g. "SOS again" after FOUND).
        lastAcceptedTs = getSharedPreferences(PREFS, MODE_PRIVATE).getLong(KEY_LAST_TS, 0L)
        scope.launch {
            alarm.mode.collect {
                _alarmMode.value = it
                refreshAdvertisement(force = false) // faster beacon while ringing, slower after
            }
        }
        // Re-broadcast immediately when the survivor taps a condition button or a fall is detected.
        scope.launch { _conditions.collect { refreshAdvertisement(force = false) } }
        scope.launch {
            telemetrySource.impact.collect { hit ->
                _impactDetected.value = hit
                if (hit) refreshAdvertisement(force = false)
            }
        }
        scope.launch { telemetrySource.posture.collect { _posture.value = it } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService() must be followed by startForeground().
        if (!promoteToForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        val active = beaconRunning || countdownJob?.isActive == true
        when (intent?.action) {
            ACTION_ARM -> if (!active) startCountdown()
            ACTION_SOS_NOW -> {
                countdownJob?.cancel()
                _sosActive.value = true
                if (beaconRunning) refreshAdvertisement(force = true) else enterBeaconMode()
            }
            ACTION_SET_SOS -> if (active) {
                _sosActive.value = intent.getBooleanExtra(EXTRA_SOS, false)
                // "I'm okay" also clears a detected fall/impact.
                if (!_sosActive.value) telemetrySource.clearImpact()
                if (beaconRunning) refreshAdvertisement(force = true)
            } else stopSelf()
            ACTION_SILENCE -> if (active) {
                alarm.stop()
                log(true, "Alarm silenced on this phone")
            } else stopSelf()
            else -> if (!active) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        countdownJob?.cancel()
        refreshJob?.cancel()
        alarm.stop()
        telemetrySource.stop()
        stopAdvertising()
        closeGattServer()
        beaconRunning = false
        _sosActive.value = false
        _alarmMode.value = AlarmMode.OFF
        _impactDetected.value = false
        _posture.value = Posture.UNKNOWN
        scope.cancel()
        val s = _state.value
        if (s !is BeaconState.Failed && s !is BeaconState.Found) _state.value = BeaconState.Idle
        super.onDestroy()
    }

    // ---------------------------------------------------------------- countdown & beacon mode

    private fun startCountdown() {
        _sosActive.value = false
        _probeLog.value = emptyList()
        telemetrySource.start() // start sensing (falls, posture) during the countdown too
        countdownJob = scope.launch {
            for (s in COUNTDOWN_SECONDS downTo 1) {
                _state.value = BeaconState.Countdown(s)
                delay(1_000)
            }
            _sosActive.value = true // nobody answered "I'm okay"
            enterBeaconMode()
        }
    }

    private fun enterBeaconMode() {
        if (beaconRunning) return
        beaconRunning = true
        telemetrySource.start()
        openGattServer()
        startAdvertising()
        refreshJob?.cancel()
        refreshJob = scope.launch {
            while (isActive) {
                delay(REFRESH_MS)
                refreshAdvertisement(force = false)
            }
        }
    }

    private fun currentTelemetry() = Telemetry(
        sessionId = SessionIdStore.get(this),
        batteryPct = telemetrySource.batteryPct(),
        minutesStill = telemetrySource.minutesStill(),
        status = when {
            _sosActive.value -> SurvivorStatus.SOS
            telemetrySource.isStill() -> SurvivorStatus.STILL
            else -> SurvivorStatus.MOVING
        },
        conditions = _conditions.value,
        posture = telemetrySource.posture.value,
        impact = telemetrySource.impact.value,
    )

    // ---------------------------------------------------------------- foreground

    private fun promoteToForeground(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Survivor Beacon", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Survivor beacon active")
            .setContentText("Session ${"%04X".format(SessionIdStore.get(this))} — tap to open")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp)
            .build()

        return try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            _state.value = BeaconState.Failed("startForeground: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    // ---------------------------------------------------------------- advertising

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            val payload = currentPayload ?: return
            Telemetry.decode(payload)?.let { _state.value = BeaconState.Advertising(it, payload.toHex()) }
        }

        override fun onStartFailure(errorCode: Int) {
            isAdvertising = false
            fail("Advertise failed: ${advertiseErrorName(errorCode)}")
        }
    }

    @SuppressLint("MissingPermission") // checked via BlePermissions.canAdvertise
    private fun startAdvertising() {
        if (isAdvertising) return
        if (!BlePermissions.canAdvertise(this)) return fail("BLUETOOTH_ADVERTISE not granted")
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            ?: return fail("No Bluetooth adapter")
        if (!adapter.isEnabled) return fail("Bluetooth is OFF")
        val adv = adapter.bluetoothLeAdvertiser
            ?: return fail("This device does not support BLE advertising")

        val payload = currentTelemetry().encode()
        val mode = advertiseMode()
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(mode)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true) // rescuers connect to the GATT probe server
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(BleProtocol.SERVICE_PARCEL_UUID)
            .addManufacturerData(BleProtocol.MANUFACTURER_ID, payload)
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build()

        advertiser = adv
        currentPayload = payload
        currentMode = mode
        isAdvertising = true
        if (_state.value !is BeaconState.Advertising) _state.value = BeaconState.Starting
        try {
            adv.startAdvertising(settings, data, advertiseCallback)
        } catch (e: Exception) {
            isAdvertising = false
            fail("startAdvertising threw ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertising() {
        if (!isAdvertising) return
        isAdvertising = false
        try {
            if (BlePermissions.canAdvertise(this)) advertiser?.stopAdvertising(advertiseCallback)
        } catch (e: Exception) {
            Log.w(TAG, "stopAdvertising failed (adapter likely off)", e)
        }
    }

    private var currentMode = -1

    /**
     * How often to broadcast. The survivor's battery has to last for hours, so:
     *   alarm ringing → 4×/s (rescuer is right there, tracking needs it)
     *   SOS           → 4×/s, or 1×/s once battery is below 30 %
     *   no SOS        → 1×/s
     * Rescuers still pick up a 1×/s beacon fine; distance just updates a little slower.
     */
    private fun advertiseMode(): Int {
        val battery = telemetrySource.batteryPct()
        val saving = battery < LOW_BATTERY || isSystemPowerSave()
        // Sensors drop to accelerometer-only at the same time.
        telemetrySource.setLowPower(saving)
        val mode = when {
            _alarmMode.value != AlarmMode.OFF -> AdvertiseSettings.ADVERTISE_MODE_BALANCED
            _sosActive.value && !saving -> AdvertiseSettings.ADVERTISE_MODE_BALANCED
            else -> AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
        }
        _powerStatus.value = when {
            mode == AdvertiseSettings.ADVERTISE_MODE_BALANCED -> "Beacon 4×/s (SOS)"
            saving -> "Saving battery: beacon 1×/s, fewer sensors"
            else -> "Beacon 1×/s"
        }
        return mode
    }

    private fun isSystemPowerSave(): Boolean =
        getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode == true

    /** Legacy advertising can't change data in place, so restart it when the payload or rate changes. */
    private fun refreshAdvertisement(force: Boolean) {
        if (!beaconRunning) return
        val next = currentTelemetry().encode()
        if (!force && isAdvertising && next.contentEquals(currentPayload) && advertiseMode() == currentMode) return
        stopAdvertising()
        startAdvertising()
    }

    // ---------------------------------------------------------------- GATT probe server

    @SuppressLint("MissingPermission") // checked via BlePermissions.canConnect
    private fun openGattServer() {
        if (gattServer != null) return
        if (!BlePermissions.canConnect(this)) {
            log(false, "Probe server off: BLUETOOTH_CONNECT not granted"); return
        }
        val server = getSystemService(BluetoothManager::class.java)?.openGattServer(this, gattCallback)
        if (server == null) {
            log(false, "Probe server could not start"); return
        }
        val service = BluetoothGattService(ProbeProtocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                ProbeProtocol.PROBE_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
        )
        server.addService(service)
        gattServer = server
    }

    @SuppressLint("MissingPermission")
    private fun closeGattServer() {
        try { gattServer?.close() } catch (_: Exception) {}
        gattServer = null
        preparedWrites.clear()
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                preparedWrites.remove(device.address)
                // Some stacks stop connectable advertising once a central connects — restart it.
                scope.launch { refreshAdvertisement(force = true) }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            if (characteristic.uuid != ProbeProtocol.PROBE_CHAR_UUID) {
                respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null, responseNeeded)
                return
            }
            val bytes = value ?: ByteArray(0)
            if (preparedWrite) {
                // Long write: buffer chunks until onExecuteWrite.
                val buf = preparedWrites.getOrPut(device.address) { ByteArrayOutputStream() }
                if (offset != buf.size() || buf.size() + bytes.size > ProbeProtocol.MAX_PACKET_SIZE) {
                    preparedWrites.remove(device.address)
                    respond(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null, responseNeeded)
                    return
                }
                buf.write(bytes)
                respond(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, bytes, responseNeeded)
            } else {
                respond(device, requestId, handleProbe(bytes), 0, null, responseNeeded)
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            val buf = preparedWrites.remove(device.address)
            val status = if (execute && buf != null) handleProbe(buf.toByteArray()) else BluetoothGatt.GATT_SUCCESS
            respond(device, requestId, status, 0, null, true)
        }
    }

    /** Verifies the signed command and drives the alarm. Returns the ATT status for the rescuer. */
    @Synchronized
    private fun handleProbe(packet: ByteArray): Int {
        return when (val r = ProbeCrypto.verify(packet, System.currentTimeMillis(), lastAcceptedTs)) {
            is ProbeCrypto.Result.Accepted -> {
                lastAcceptedTs = r.parsed.timestampMs
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putLong(KEY_LAST_TS, lastAcceptedTs).apply()
                val cmd = r.parsed.cmd
                scope.launch {
                    when (cmd) {
                        ProbeProtocol.CMD_HAIL -> alarm.start(AlarmMode.HAIL)
                        ProbeProtocol.CMD_CONTINUOUS -> alarm.start(AlarmMode.CONTINUOUS)
                        ProbeProtocol.CMD_FOUND -> {
                            alarm.stop()
                            // Give the "accepted" reply time to reach the rescuer, then shut down.
                            delay(800)
                            _state.value = BeaconState.Found(System.currentTimeMillis())
                            stopSelf()
                        }
                        else -> alarm.stop()
                    }
                }
                log(true, "ACCEPTED ${ProbeProtocol.commandName(cmd)}")
                BluetoothGatt.GATT_SUCCESS
            }
            is ProbeCrypto.Result.Rejected -> {
                log(false, "REJECTED: ${ProbeProtocol.errorName(r.errorCode)}")
                r.errorCode
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun respond(
        device: BluetoothDevice, requestId: Int, status: Int, offset: Int, value: ByteArray?, needed: Boolean,
    ) {
        if (!needed) return
        try { gattServer?.sendResponse(device, requestId, status, offset, value) } catch (e: Exception) {
            Log.w(TAG, "sendResponse failed", e)
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun log(accepted: Boolean, text: String) {
        Log.i(TAG, text)
        _probeLog.update { (listOf(ProbeEvent(System.currentTimeMillis(), accepted, text)) + it).take(6) }
    }

    private fun fail(reason: String) {
        Log.e(TAG, reason)
        _state.value = BeaconState.Failed(reason)
        stopSelf()
    }
}
