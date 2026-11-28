package com.rescue.beacon.rescuer

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rescue.beacon.ble.BlePermissions
import com.rescue.beacon.ble.BleProtocol
import com.rescue.beacon.ble.SessionIdStore
import com.rescue.beacon.ble.advertiseErrorName
import com.rescue.beacon.ble.scanErrorName
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class SharedFix(val lat: Double, val lon: Double, val accuracyM: Int, val receivedMs: Long)

data class TeamMate(
    val id: Int,
    val kalman: KalmanRssi,
    val lastSeenMs: Long,
    val askedAtMs: Long? = null,
    val declined: Boolean = false,
    val fix: SharedFix? = null,
)

data class TeamState(
    val on: Boolean = false,
    val mates: Map<Int, TeamMate> = emptyMap(),
    /** A teammate asking for MY location; nothing is sent until I tap SHARE. */
    val requestFrom: Int? = null,
    val myFix: Location? = null,
    val error: String? = null,
    /** Opt-in: while true, my walked path and my marks are broadcast to the team. */
    val sharingMap: Boolean = false,
    val map: SearchMapData = SearchMapData(),
)

/**
 * Rescuer ↔ rescuer location sharing, on request only. Works with no internet.
 *
 * Packet (manufacturer data, non-connectable advertisement, 17 bytes):
 *   'R' 'T' | type | sender id (2) | target id (2) | lat·1e6 (4) | lon·1e6 (4) | accuracy m | mark type
 *
 * Search map (opt-in): TRACK packets carry my position; MARK packets carry one map mark
 * (its number goes in the target field). They are broadcast in turn, a couple of seconds each.
 *
 * PROTOTYPE LIMIT: packets are not encrypted, so a shared position can be read by a nearby
 * Bluetooth sniffer during the few seconds it is broadcast.
 */
class TeamViewModel(app: Application) : AndroidViewModel(app) {

    companion object {
        private const val PRESENCE = 0
        private const val ASK = 1
        private const val SHARE = 2
        private const val DECLINE = 3
        private const val TRACK = 4
        private const val MARK = 5
        private const val MAP_SLOT_MS = 3_000L
        private const val MAX_GPS_ERROR_M = 30f
        private const val SIZE = 17
        private const val ASK_MS = 30_000L
        private const val REPLY_MS = 12_000L
        private const val STALE_MS = 20_000L

        /** True for team packets, so Passive Sweep can leave the rescue team's phones out. */
        fun isTeamPacket(data: ByteArray?): Boolean =
            data != null && data.size >= SIZE && data[0] == 'R'.code.toByte() && data[1] == 'T'.code.toByte()
    }

    val myId: Int = SessionIdStore.get(app)

    private val _state = MutableStateFlow(TeamState())
    val state: StateFlow<TeamState> = _state.asStateFlow()

    private val bt get() = getApplication<Application>().getSystemService(BluetoothManager::class.java)?.adapter
    private val locationManager = app.getSystemService(LocationManager::class.java)

    private var advertiseCallback: AdvertiseCallback? = null
    private var onAir: ByteArray? = null
    private var broadcastJob: Job? = null
    private var overrideUntil = 0L
    private var nextMarkSeq = (System.currentTimeMillis() / 1000L % 60_000L).toInt()
    private var pruneJob: Job? = null
    private var answeredAt = mutableMapOf<Int, Long>()

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) = _state.update { s ->
            val map = if (location.accuracy <= MAX_GPS_ERROR_M) {
                s.map.withPoint(myId, GeoPoint(location.latitude, location.longitude))
            } else s.map
            s.copy(myFix = location, map = map)
        }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = handle(result)
        override fun onScanFailed(errorCode: Int) =
            _state.update { it.copy(error = scanErrorName(errorCode)) }
    }

    fun hasLocationPermission(): Boolean =
        BlePermissions.has(getApplication(), Manifest.permission.ACCESS_FINE_LOCATION)

    @SuppressLint("MissingPermission")
    fun start() {
        if (_state.value.on) return
        val app = getApplication<Application>()
        if (!BlePermissions.canScan(app) || !BlePermissions.canAdvertise(app)) {
            _state.update { it.copy(error = "Bluetooth permission missing") }; return
        }
        val scanner = bt?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (scanner == null) { _state.update { it.copy(error = "Bluetooth is OFF") }; return }

        val filter = ScanFilter.Builder().setManufacturerData(
            BleProtocol.MANUFACTURER_ID,
            byteArrayOf('R'.code.toByte(), 'T'.code.toByte()),
            byteArrayOf(0xFF.toByte(), 0xFF.toByte()),
        ).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build() // team chatter needs no full speed
        try {
            scanner.startScan(listOf(filter), settings, scanCallback)
        } catch (e: Exception) {
            _state.update { it.copy(error = "Scan failed: ${e.message}") }; return
        }
        _state.update { TeamState(on = true, map = it.map) }
        startLocation()
        startBroadcasting()
        pruneJob = viewModelScope.launch {
            while (isActive) {
                delay(2_000)
                val now = SystemClock.elapsedRealtime()
                // Keep teammates who already shared a position, even if they walk out of range.
                _state.update { s ->
                    s.copy(mates = s.mates.filterValues { it.fix != null || now - it.lastSeenMs < STALE_MS })
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!_state.value.on) return
        broadcastJob?.cancel()
        pruneJob?.cancel()
        overrideUntil = 0L
        try { bt?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
        stopAdvertising()
        try { locationManager?.removeUpdates(locationListener) } catch (_: Exception) {}
        _state.update { TeamState(map = it.map) } // the map survives leaving the team
    }

    fun setMapSharing(on: Boolean) {
        _state.update { it.copy(sharingMap = on) }
        startLocation() // GPS updates faster while sharing the map
    }

    /** Drop a mark where I am standing. */
    fun addMark(type: MarkType) {
        val fix = _state.value.myFix
        if (fix == null) {
            _state.update { it.copy(error = "No GPS position yet, so the mark has nowhere to go") }
            return
        }
        nextMarkSeq = (nextMarkSeq + 1) and 0xFFFF
        val mark = MapMark(myId, nextMarkSeq, type, GeoPoint(fix.latitude, fix.longitude))
        _state.update { it.copy(map = it.map.withMark(mark), error = null) }
    }

    fun clearMap() = _state.update { it.copy(map = SearchMapData()) }

    /** Ask one teammate for their location. */
    fun ask(id: Int) {
        val now = SystemClock.elapsedRealtime()
        _state.update { s ->
            val mate = s.mates[id] ?: return@update s
            s.copy(mates = s.mates + (id to mate.copy(askedAtMs = now, declined = false)))
        }
        broadcastFor(packet(ASK, id, null), ASK_MS)
    }

    /** I agree: send my position to the teammate who asked. */
    fun share() {
        val id = _state.value.requestFrom ?: return
        val fix = _state.value.myFix
        if (fix == null) {
            _state.update { it.copy(error = "No GPS position yet — turn Location ON and wait under open sky") }
            return
        }
        answered(id)
        broadcastFor(packet(SHARE, id, fix), REPLY_MS)
    }

    fun decline() {
        val id = _state.value.requestFrom ?: return
        answered(id)
        broadcastFor(packet(DECLINE, id, null), REPLY_MS)
    }

    private fun answered(id: Int) {
        answeredAt[id] = SystemClock.elapsedRealtime()
        _state.update { it.copy(requestFrom = null, error = null) }
    }

    private fun handle(result: ScanResult) {
        val data = result.scanRecord?.getManufacturerSpecificData(BleProtocol.MANUFACTURER_ID)
        if (data == null || !isTeamPacket(data)) return
        fun u(i: Int) = data[i].toInt() and 0xFF
        fun int(i: Int) = (u(i) shl 24) or (u(i + 1) shl 16) or (u(i + 2) shl 8) or u(i + 3)
        val type = u(2)
        val sender = (u(3) shl 8) or u(4)
        val target = (u(5) shl 8) or u(6)
        if (sender == myId) return
        val now = SystemClock.elapsedRealtime()

        _state.update { s ->
            val prev = s.mates[sender]
            var mate = prev?.copy(kalman = prev.kalman.update(result.rssi, now), lastSeenMs = now)
                ?: TeamMate(sender, KalmanRssi.start(result.rssi, now), now)
            var request = s.requestFrom
            var map = s.map
            if (type == TRACK || type == MARK) {
                val point = GeoPoint(int(7) / 1e6, int(11) / 1e6)
                if (type == TRACK) map = map.withPoint(sender, point)
                else MarkType.fromCode(u(16))?.let { map = map.withMark(MapMark(sender, target, it, point)) }
            }
            if (type in ASK..DECLINE && target == myId) {
                // Replies only count if I actually asked this teammate recently.
                val iAsked = mate.askedAtMs?.let { now - it < ASK_MS + REPLY_MS } == true
                when (type) {
                    ASK -> if (now - (answeredAt[sender] ?: -ASK_MS) >= ASK_MS) request = sender
                    SHARE -> if (iAsked) mate = mate.copy(
                        fix = SharedFix(int(7) / 1e6, int(11) / 1e6, u(15), now), declined = false,
                    )
                    DECLINE -> if (iAsked) mate = mate.copy(declined = true)
                }
            }
            s.copy(mates = s.mates + (sender to mate), requestFrom = request, map = map)
        }
    }

    private fun packet(type: Int, target: Int, fix: Location?): ByteArray {
        val out = ByteArray(SIZE)
        out[0] = 'R'.code.toByte()
        out[1] = 'T'.code.toByte()
        out[2] = type.toByte()
        out[3] = (myId shr 8).toByte()
        out[4] = myId.toByte()
        out[5] = (target shr 8).toByte()
        out[6] = target.toByte()
        if (fix != null) {
            fun put(at: Int, v: Int) { for (i in 0..3) out[at + i] = (v shr (24 - 8 * i)).toByte() }
            put(7, (fix.latitude * 1e6).toInt())
            put(11, (fix.longitude * 1e6).toInt())
            out[15] = fix.accuracy.toInt().coerceIn(0, 255).toByte()
        }
        return out
    }

    /** Broadcast a request or reply for a while; the normal rotation resumes afterwards. */
    private fun broadcastFor(data: ByteArray, durationMs: Long) {
        if (!_state.value.on) return
        overrideUntil = SystemClock.elapsedRealtime() + durationMs
        advertise(data, urgent = true) // requests and replies go out fast, for a few seconds only
    }

    /** "I'm here" normally; while map sharing is on, cycles through my position and my marks. */
    private fun startBroadcasting() {
        broadcastJob?.cancel()
        onAir = null
        broadcastJob = viewModelScope.launch {
            var slot = 0
            while (isActive) {
                if (SystemClock.elapsedRealtime() >= overrideUntil) {
                    val next = idlePacket(slot++)
                    if (!next.contentEquals(onAir) || onAirUrgent) advertise(next, urgent = false)
                }
                delay(MAP_SLOT_MS)
            }
        }
    }

    private fun idlePacket(slot: Int): ByteArray {
        val s = _state.value
        if (!s.sharingMap) return packet(PRESENCE, 0, null)
        val mine = s.map.marks.filter { it.owner == myId }
        // Every second slot is my position; the others take turns between my marks.
        if (mine.isNotEmpty() && slot % 2 == 1) {
            val m = mine[(slot / 2) % mine.size]
            val at = Location("mark").apply { latitude = m.point.lat; longitude = m.point.lon }
            return packet(MARK, m.seq, at).also { it[16] = m.type.code.toByte() }
        }
        val fix = s.myFix?.takeIf { it.accuracy <= MAX_GPS_ERROR_M } ?: return packet(PRESENCE, 0, null)
        return packet(TRACK, 0, fix)
    }

    @SuppressLint("MissingPermission")
    private var onAirUrgent = false

    /** Urgent: 4×/s. Otherwise ("I'm here", map updates) 1×/s, which saves a lot of battery. */
    private fun advertise(data: ByteArray, urgent: Boolean) {
        stopAdvertising()
        val advertiser = bt?.bluetoothLeAdvertiser
            ?: return _state.update { it.copy(error = "This phone can't advertise") }
        val callback = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) =
                _state.update { it.copy(error = advertiseErrorName(errorCode)) }
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(
                if (urgent) AdvertiseSettings.ADVERTISE_MODE_BALANCED else AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
            )
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .setTimeout(0)
            .build()
        val adData = AdvertiseData.Builder()
            .addManufacturerData(BleProtocol.MANUFACTURER_ID, data)
            .build()
        try {
            advertiser.startAdvertising(settings, adData, callback)
            advertiseCallback = callback
            onAir = data
            onAirUrgent = urgent
        } catch (e: Exception) {
            _state.update { it.copy(error = "Advertise failed: ${e.message}") }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertising() {
        val callback = advertiseCallback ?: return
        try { bt?.bluetoothLeAdvertiser?.stopAdvertising(callback) } catch (_: Exception) {}
        advertiseCallback = null
        onAir = null
    }

    /** GPS works in Airplane Mode as long as Location is ON. */
    @SuppressLint("MissingPermission")
    fun startLocation() {
        if (!_state.value.on || !hasLocationPermission()) return
        val lm = locationManager ?: return
        try {
            val providers = lm.getProviders(true)
            val last = providers.mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
            if (last != null) _state.update { it.copy(myFix = it.myFix ?: last) }
            if (LocationManager.GPS_PROVIDER in providers) {
                // GPS is a big battery cost: every 5 s while sharing the map, otherwise every 15 s.
                // Android Battery Saver doubles both. Re-requesting replaces the previous request.
                val saver = getApplication<Application>()
                    .getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode == true
                val baseMs = if (_state.value.sharingMap) 5_000L else 15_000L
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, if (saver) baseMs * 2 else baseMs, 5f,
                    locationListener, Looper.getMainLooper(),
                )
            }
        } catch (e: Exception) {
            _state.update { it.copy(error = "Location unavailable: ${e.message}") }
        }
    }

    override fun onCleared() {
        stop()
        super.onCleared()
    }
}
