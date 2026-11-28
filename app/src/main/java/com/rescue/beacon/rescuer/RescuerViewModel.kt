package com.rescue.beacon.rescuer

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rescue.beacon.ble.BlePermissions
import com.rescue.beacon.ble.BleProtocol
import com.rescue.beacon.ble.ProbeCrypto
import com.rescue.beacon.ble.ProbeProtocol
import com.rescue.beacon.ble.Telemetry
import com.rescue.beacon.ble.scanErrorName
import com.rescue.beacon.ble.toHex
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class ProbeAction(val label: String) {
    HAIL("HAIL"),
    CONTINUOUS("CONTINUOUS"),
    STOP("STOP ALARM"),
    FOUND("MARK FOUND"),
    UNAUTHORIZED("UNAUTHORIZED TEST"),
    STALE("STALE TIMESTAMP TEST"),
}

data class SurvivorSighting(
    val telemetry: Telemetry,
    val device: BluetoothDevice, // latest advertising address — used to connect for probes
    val rawHex: String,
    val address: String,      // rotates with MAC randomization — informational only
    val rssi: Int,            // latest raw RSSI (dBm)
    val kalman: KalmanRssi,   // filtered RSSI state
    val history: List<Pair<Long, Double>>, // recent (time, filtered RSSI) for the trend
    val trend: Trend,
    val urgency: Urgency,
    val packets: Int,
    val lastSeenMs: Long,     // SystemClock.elapsedRealtime()
    /** Simulated person from Demo mode (for judges with one phone). Always labelled on screen. */
    val demo: Boolean = false,
) {
    val rssiFiltered: Double get() = kalman.estimate
}

/** Demo mode: off by default, switched from the menu. Not saved, so a restart always turns it off. */
object DemoMode {
    val enabled = MutableStateFlow(false)
}

data class FoundRecord(val sessionId: Int, val timeMs: Long)

/** Which Passive Sweep devices to show. Offline-phone signals always pass the extra rules. */
data class SweepFilter(
    val shown: Set<DeviceCategory> = SEARCH,
    /** Hide devices heard only once or twice (passing cars, random blips). */
    val hideFleeting: Boolean = true,
    val nearOnly: Boolean = false,
) {
    fun accepts(d: DeviceSighting): Boolean {
        if (d.kind.category !in shown) return false
        if (d.kind.category == DeviceCategory.PRIORITY) return true
        if (hideFleeting && d.packets < 3) return false
        return !nearOnly || d.rssiFiltered >= NEAR_RSSI
    }

    companion object {
        const val NEAR_RSSI = -85.0
        val SEARCH = setOf(
            DeviceCategory.PRIORITY, DeviceCategory.PHONE, DeviceCategory.WEARABLE, DeviceCategory.UNKNOWN,
        )
        val PHONES = setOf(DeviceCategory.PRIORITY, DeviceCategory.PHONE)
        val ALL = DeviceCategory.entries.toSet()
    }
}

/** Tier 1 = only our app's survivor beacons. Tier 2 = every BLE device nearby. */
enum class ScanMode { BEACONS, SWEEP }

/** A nearby BLE device WITHOUT our app (phone, watch, earbuds…) seen by Passive Sweep. */
data class DeviceSighting(
    val address: String,
    val name: String?,
    val kind: DeviceKind,
    /** Advertised TX power (dBm) if the device includes it — improves the distance estimate. */
    val txPower: Int?,
    val rssi: Int,
    val kalman: KalmanRssi,
    val history: List<Pair<Long, Double>>,
    val trend: Trend,
    val packets: Int,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
) {
    val rssiFiltered: Double get() = kalman.estimate
}

sealed interface ScanState {
    data object Idle : ScanState
    data object Scanning : ScanState
    /** Android allows only 5 scan starts per 30 s; we wait instead of silently getting nothing. */
    data class Waiting(val untilMs: Long) : ScanState
    data class Failed(val reason: String) : ScanState
}

class RescuerViewModel(app: Application) : AndroidViewModel(app) {

    private companion object {
        const val TAG = "RescuerScanner"
        const val STALE_AFTER_MS = 15_000L
        const val SWEEP_STALE_AFTER_MS = 30_000L
        const val IGNORE_AFTER_FOUND_MS = 10_000L
        const val KEY_RSSI_AT_1M = "rssi_at_1m"
        const val MAX_STARTS = 5
        const val START_WINDOW_MS = 30_000L
        /** Demo people: close / medium / far. */
        val DEMO_BASE_RSSI = mapOf(0xD301 to -60, 0xD302 to -72, 0xD303 to -84)
        val DEMO_IDS = DEMO_BASE_RSSI.keys
        /** No packet for this long counts as signal lost (matches the card's SIGNAL LOST). */
        const val SIGNAL_LOST_MS = 10_000L
    }

    // ---------------------------------------------------------------- scan mode & passive sweep

    private val _mode = MutableStateFlow(ScanMode.BEACONS)
    val mode: StateFlow<ScanMode> = _mode.asStateFlow()

    private val sweepDevices = MutableStateFlow<Map<String, DeviceSighting>>(emptyMap())
    private val _ignored = MutableStateFlow<Set<String>>(emptySet())
    private val _baselineAtMs = MutableStateFlow<Long?>(null)
    /** Wall-clock time the "ignore nearby gear" baseline was taken. */
    val baselineAtMs: StateFlow<Long?> = _baselineAtMs.asStateFlow()
    /** elapsedRealtime of the baseline — devices first seen after this are "NEW". */
    private val _baselineElapsed = MutableStateFlow<Long?>(null)
    val baselineElapsed: StateFlow<Long?> = _baselineElapsed.asStateFlow()

    private val _filter = MutableStateFlow(SweepFilter())
    val filter: StateFlow<SweepFilter> = _filter.asStateFlow()
    fun setFilter(f: SweepFilter) {
        _filter.value = f
        refreshList()
    }

    private val _sortNearest = MutableStateFlow(true)
    /** true = nearest first (by estimated distance); false = most useful device type first. */
    val sortNearest: StateFlow<Boolean> = _sortNearest.asStateFlow()
    fun setSortNearest(on: Boolean) {
        _sortNearest.value = on
        refreshList()
    }

    /**
     * Devices not in the baseline that pass the filter.
     * Nearest first: by estimated distance; devices not heard for a few seconds go to the end.
     * Phones first: offline Apple → phones → wearables → others; new since baseline; then closest.
     */
    private fun sortedDevices(): List<DeviceSighting> {
        val ignored = _ignored.value
        val f = _filter.value
        val baseline = _baselineElapsed.value
        val now = SystemClock.elapsedRealtime()
        val matching = sweepDevices.value.values.filter { it.address !in ignored && f.accepts(it) }
        val comparator = if (_sortNearest.value) {
            compareBy<DeviceSighting> { now - it.lastSeenMs > SIGNAL_LOST_MS }
                .thenBy { SignalMath.distanceMeters(it.rssiFiltered, SignalMath.rssiAt1mFor(it.txPower)) }
                .thenBy { it.address }
        } else {
            compareBy<DeviceSighting> { it.kind.category.rank }
                .thenByDescending { baseline != null && it.firstSeenMs > baseline }
                .thenByDescending { kotlin.math.floor(it.rssiFiltered / 5.0) }
                .thenBy { it.address }
        }
        return matching.sortedWith(comparator)
    }

    // The list on screen keeps its order so cards don't jump around under the rescuer's finger.
    private val _listed = MutableStateFlow<List<DeviceSighting>>(emptyList())
    /** Cards in a steady order; their readings still update live. */
    val listed: StateFlow<List<DeviceSighting>> = _listed.asStateFlow()

    private val _pendingNew = MutableStateFlow(0)
    /** Devices that match the filter but aren't in the on-screen list yet. */
    val pendingNew: StateFlow<Int> = _pendingNew.asStateFlow()

    private val _autoUpdate = MutableStateFlow(true)
    val autoUpdate: StateFlow<Boolean> = _autoUpdate.asStateFlow()

    fun setAutoUpdate(on: Boolean) {
        _autoUpdate.value = on
        if (on) addNewAndDropGone()
    }

    /** REFRESH button: re-sort by priority and drop devices that are gone. */
    fun refreshList() {
        _listed.value = sortedDevices()
        _pendingNew.value = 0
    }

    /**
     * Auto update (every 8 s). Nearest first: re-sort by distance, since order is the point.
     * Phones first: existing cards stay where they are, new ones join at the bottom.
     */
    private fun addNewAndDropGone() {
        if (_sortNearest.value) return refreshList()
        val live = sortedDevices().associateBy { it.address }
        val current = _listed.value
        if (current.isEmpty()) return refreshList()
        val kept = current.mapNotNull { live[it.address] }
        val keptIds = kept.mapTo(HashSet()) { it.address }
        _listed.value = kept + live.values.filter { it.address !in keptIds }
        _pendingNew.value = 0
    }

    private val _categoryCounts = MutableStateFlow<Map<DeviceCategory, Int>>(emptyMap())
    /** All nearby, non-ignored devices per category, including ones the filter hides. */
    val categoryCounts: StateFlow<Map<DeviceCategory, Int>> = _categoryCounts.asStateFlow()

    /**
     * Updates readings in place without moving, adding or removing cards. The screen is refreshed on
     * this timer only, never per Bluetooth packet (hundreds per second made it stutter).
     */
    private fun updateReadings() {
        _categoryCounts.value = sweepDevices.value.values.filter { it.address !in _ignored.value }
            .groupingBy { it.kind.category }.eachCount()
        val devices = sweepDevices.value
        _listed.value = _listed.value.map { devices[it.address] ?: it } // gone ones show SIGNAL LOST
        val shownIds = _listed.value.mapTo(HashSet()) { it.address }
        _pendingNew.value = sortedDevices().count { it.address !in shownIds }
    }

    init {
        viewModelScope.launch {
            var tick = 0
            while (isActive) {
                delay(1_000)
                tick++
                if (_mode.value != ScanMode.SWEEP) continue
                updateReadings()
                // First fill after a few seconds; after that, auto update every 8 s.
                if (_listed.value.isEmpty() && tick % 3 == 0) refreshList()
                else if (_autoUpdate.value && tick % 8 == 0) addNewAndDropGone()
            }
        }
    }

    val ignoredCount: StateFlow<Int> = _ignored.map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** Switch tiers; restarts the scan with/without our UUID filter if it's running. */
    fun setMode(m: ScanMode) {
        if (_mode.value == m) return
        val wasScanning = _scanState.value == ScanState.Scanning || _scanState.value is ScanState.Waiting
        stopScan()
        _mode.value = m
        if (m == ScanMode.BEACONS) {
            sweepDevices.value = emptyMap()
            _listed.value = emptyList()
            _pendingNew.value = 0
        }
        if (wasScanning) startScan()
    }

    /** "Ignore Nearby Gear": hide everything visible right now (the rescue team's own devices). */
    fun ignoreAllVisible() {
        _ignored.update { it + sweepDevices.value.keys }
        _baselineAtMs.value = System.currentTimeMillis()
        _baselineElapsed.value = SystemClock.elapsedRealtime()
        refreshList()
    }

    fun ignore(address: String) {
        _ignored.update { it + address }
        _listed.update { list -> list.filter { it.address != address } }
    }

    fun clearIgnored() {
        _ignored.value = emptySet()
        _baselineAtMs.value = null
        _baselineElapsed.value = null
        refreshList()
    }

    // ---------------------------------------------------------------- direction finder ("spin to find")

    private val compass = Compass(app)
    /** Live compass heading while a direction session is active. */
    val heading: StateFlow<Float?> = compass.heading
    private var directionFinder: DirectionFinder? = null
    private val _direction = MutableStateFlow<DirectionSession?>(null)
    val direction: StateFlow<DirectionSession?> = _direction.asStateFlow()

    /** [key] is "s:<sessionId>" for an app survivor or "d:<address>" for a sweep device. */
    fun startDirection(key: String, label: String) {
        compass.start()
        val finder = DirectionFinder()
        directionFinder = finder
        _direction.value = DirectionSession(key, label, finder.snapshot(), compass.available)
        restartIfSpeedChanged() // direction finding needs full-speed scanning
    }

    fun restartDirection() {
        val s = _direction.value ?: return
        startDirection(s.key, s.label)
    }

    fun stopDirection() {
        compass.stop()
        directionFinder = null
        if (_direction.value == null) return
        _direction.value = null
        restartIfSpeedChanged()
    }

    private fun recordDirection(key: String, rssi: Int) {
        val session = _direction.value ?: return
        if (session.key != key) return
        val h = compass.heading.value ?: return
        val finder = directionFinder ?: return
        finder.add(h, rssi)
        _direction.value = session.copy(snapshot = finder.snapshot())
    }

    /** sessionId → elapsedRealtime when marked found. */
    private val recentlyFound = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    private val sightings = MutableStateFlow<Map<Int, SurvivorSighting>>(emptyMap())

    /** Simulated people shown while Demo mode is on (see [DemoMode]). */
    private val demoPeople = MutableStateFlow<Map<Int, SurvivorSighting>>(emptyMap())

    /** Deduplicated by Session ID, most urgent first (Session ID as a stable tie-break). */
    val survivors: StateFlow<List<SurvivorSighting>> = combine(sightings, demoPeople) { real, demo ->
            (real + demo).values.sortedWith(
                compareByDescending<SurvivorSighting> { it.urgency.score }.thenBy { it.telemetry.sessionId }
            )
        }
        // At most ~2 screen updates a second, however many packets arrive.
        .conflate()
        .transform { emit(it); delay(500) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // ---------------------------------------------------------------- distance calibration

    private val calibrationPrefs = app.getSharedPreferences("rescuer_calibration", Application.MODE_PRIVATE)
    private val _rssiAt1m = MutableStateFlow(
        SignalMath.DEFAULT_RSSI_AT_1M // calibration UI removed: always use the standard reference
    )
    /** Reference RSSI at 1 m used for the distance estimate. */
    val rssiAt1m: StateFlow<Double> = _rssiAt1m.asStateFlow()
    private val _calibrated = MutableStateFlow(false)
    val calibrated: StateFlow<Boolean> = _calibrated.asStateFlow()

    /** Rescuer holds their phone 1 m from the survivor's phone and taps "calibrate". */
    fun calibrateAt1m(s: SurvivorSighting) {
        _rssiAt1m.value = s.rssiFiltered
        _calibrated.value = true
        calibrationPrefs.edit().putFloat(KEY_RSSI_AT_1M, s.rssiFiltered.toFloat()).apply()
    }

    fun resetCalibration() {
        _rssiAt1m.value = SignalMath.DEFAULT_RSSI_AT_1M
        _calibrated.value = false
        calibrationPrefs.edit().remove(KEY_RSSI_AT_1M).apply()
    }

    private val _scanState = MutableStateFlow<ScanState>(ScanState.Idle)
    val scanState: StateFlow<ScanState> = _scanState.asStateFlow()

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = handle(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::handle)
        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed: ${scanErrorName(errorCode)}")
            _scanState.value = ScanState.Failed(scanErrorName(errorCode))
        }
    }

    init {
        // Drop survivors we haven't heard from recently.
        viewModelScope.launch {
            while (isActive) {
                delay(1_000)
                val now = SystemClock.elapsedRealtime()
                sightings.update { map -> map.filterValues { it.lastSeenMs >= now - STALE_AFTER_MS } }
                sweepDevices.update { map -> map.filterValues { it.lastSeenMs >= now - SWEEP_STALE_AFTER_MS } }
            }
        }
    }

    private fun handle(result: ScanResult) {
        val record = result.scanRecord
        val isOurBeacon = record?.serviceUuids?.contains(BleProtocol.SERVICE_PARCEL_UUID) == true
        val raw = record?.getManufacturerSpecificData(BleProtocol.MANUFACTURER_ID)
        when {
            isOurBeacon && raw != null -> handleSurvivor(result, raw)
            isOurBeacon -> Unit // our beacon but no telemetry in this packet
            _mode.value == ScanMode.SWEEP -> handleSweep(result)
        }
    }

    private fun handleSweep(result: ScanResult) {
        val address = result.device.address ?: return
        val now = SystemClock.elapsedRealtime()
        sweepDevices.update { map ->
            val prev = map[address]
            val kalman = prev?.kalman?.update(result.rssi, now) ?: KalmanRssi.start(result.rssi, now)
            val history = SignalMath.appendHistory(prev?.history.orEmpty(), now, kalman.estimate)
            map + (address to DeviceSighting(
                address = address,
                // Advertised name from the packet itself — needs no extra permission.
                name = result.scanRecord?.deviceName ?: prev?.name,
                txPower = result.scanRecord?.txPowerLevel?.takeIf { it != Int.MIN_VALUE } ?: prev?.txPower,
                kind = DeviceClassifier.merge(prev?.kind, DeviceClassifier.classify(result.scanRecord)),
                rssi = result.rssi,
                kalman = kalman,
                history = history,
                trend = SignalMath.trend(history, now, kalman.estimate),
                packets = (prev?.packets ?: 0) + 1,
                firstSeenMs = prev?.firstSeenMs ?: now,
                lastSeenMs = now,
            ))
        }
        recordDirection("d:$address", result.rssi)
    }

    private fun handleSurvivor(result: ScanResult, raw: ByteArray) {
        val telemetry = Telemetry.decode(raw) ?: return
        val now = SystemClock.elapsedRealtime()
        // Ignore the last few packets a just-found survivor sends while shutting down.
        recentlyFound[telemetry.sessionId]?.let { if (now - it < IGNORE_AFTER_FOUND_MS) return }
        sightings.update { map ->
            val prev = map[telemetry.sessionId]
            val kalman = prev?.kalman?.update(result.rssi, now) ?: KalmanRssi.start(result.rssi, now)
            val history = SignalMath.appendHistory(prev?.history.orEmpty(), now, kalman.estimate)
            map + (telemetry.sessionId to SurvivorSighting(
                telemetry = telemetry,
                device = result.device,
                rawHex = raw.toHex(),
                address = result.device.address,
                rssi = result.rssi,
                kalman = kalman,
                history = history,
                trend = SignalMath.trend(history, now, kalman.estimate),
                urgency = UrgencyScorer.score(telemetry),
                packets = (prev?.packets ?: 0) + 1,
                lastSeenMs = now,
            ))
        }
        recordDirection("s:${telemetry.sessionId}", result.rssi)
    }

    private val _powerSaver = MutableStateFlow(true)
    /** ON: scan in bursts (about a quarter of the time). OFF: scan continuously for fastest updates. */
    val powerSaver: StateFlow<Boolean> = _powerSaver.asStateFlow()
    private var scanningFast = false

    fun setPowerSaver(on: Boolean) {
        _powerSaver.value = on
        restartIfSpeedChanged()
    }

    /** Restart the scan only if the required speed differs from the running one. */
    /** Android Battery Saver is on: stay in power-saver scanning even if the switch is off. */
    fun systemPowerSave(): Boolean =
        getApplication<Application>().getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode == true

    /** Full speed only while direction finding, or when power saver is off and Android isn't saving power. */
    private fun wantFast(): Boolean =
        _direction.value != null || (!_powerSaver.value && !systemPowerSave())

    private fun restartIfSpeedChanged() {
        if (_scanState.value != ScanState.Scanning) return
        val fast = wantFast()
        if (fast == scanningFast) return
        stopScan()
        startScan()
    }

    private val recentStarts = ArrayDeque<Long>()
    private var waitJob: kotlinx.coroutines.Job? = null

    @SuppressLint("MissingPermission") // checked via BlePermissions.canScan
    fun startScan() {
        if (_scanState.value == ScanState.Scanning || _scanState.value is ScanState.Waiting) return

        // Android silently returns NO results if an app starts scanning > 5 times in 30 s.
        val nowMs = SystemClock.elapsedRealtime()
        while (recentStarts.isNotEmpty() && nowMs - recentStarts.first() > START_WINDOW_MS) recentStarts.removeFirst()
        if (recentStarts.size >= MAX_STARTS) {
            val until = recentStarts.first() + START_WINDOW_MS + 500
            _scanState.value = ScanState.Waiting(until)
            waitJob = viewModelScope.launch {
                delay(until - SystemClock.elapsedRealtime())
                _scanState.value = ScanState.Idle
                startScan()
            }
            return
        }

        val ctx = getApplication<Application>()
        if (!BlePermissions.canScan(ctx)) {
            _scanState.value = ScanState.Failed("Scan permission not granted"); return
        }
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _scanState.value = ScanState.Failed("Bluetooth is OFF"); return
        }
        val scanner = adapter.bluetoothLeScanner ?: run {
            _scanState.value = ScanState.Failed("BLE scanner unavailable"); return
        }

        // Tier 1 filters on our UUID (works with the screen off, offloaded to the BT chip).
        // Tier 2 has no filter so EVERY nearby device is reported (needs the screen on).
        val filters = when (_mode.value) {
            ScanMode.BEACONS -> listOf(ScanFilter.Builder().setServiceUuid(BleProtocol.SERVICE_PARCEL_UUID).build())
            ScanMode.SWEEP -> emptyList()
        }
        // Full-speed scanning is the biggest battery cost: only use it when power saver is off or
        // while direction finding, which needs every packet.
        val fast = wantFast()
        scanningFast = fast
        val settings = ScanSettings.Builder()
            .setScanMode(if (fast) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES) // every packet -> live RSSI
            .setReportDelay(0)
            .build()

        try {
            scanner.startScan(filters, settings, scanCallback)
            recentStarts.addLast(SystemClock.elapsedRealtime())
            _scanState.value = ScanState.Scanning
        } catch (e: Exception) {
            _scanState.value = ScanState.Failed("startScan threw ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (_scanState.value is ScanState.Waiting) {
            waitJob?.cancel()
            _scanState.value = ScanState.Idle
            return
        }
        if (_scanState.value != ScanState.Scanning) return
        val ctx = getApplication<Application>()
        try {
            if (BlePermissions.canScan(ctx)) {
                ctx.getSystemService(BluetoothManager::class.java)?.adapter
                    ?.bluetoothLeScanner?.stopScan(scanCallback)
            }
        } catch (e: Exception) {
            Log.w(TAG, "stopScan failed (adapter likely off)", e)
        }
        _scanState.value = ScanState.Idle
    }

    // ---------------------------------------------------------------- targeted probe

    // Declared before the demo code below, which updates it as soon as the screen opens.
    private val _found = MutableStateFlow<List<FoundRecord>>(emptyList())
    /** Survivors confirmed found this session, newest first. */
    val found: StateFlow<List<FoundRecord>> = _found.asStateFlow()
    private var pendingFoundId: Int? = null

    private val probeClient = ProbeClient(app)
    private val _probeStatus = MutableStateFlow(ProbeStatus())
    /** Result line on the survivor card: real probes and demo probes share it. */
    val probeStatus: StateFlow<ProbeStatus> = _probeStatus.asStateFlow()

    init {
        viewModelScope.launch { probeClient.status.collect { _probeStatus.value = it } }
    }

    // ---------------------------------------------------------------- demo mode (one-phone judging)

    /** In Demo mode the "survivor's" alarm rings on THIS phone, so a judge can experience it. */
    private val demoAlarm = com.rescue.beacon.survivor.ProbeAlarm(app, viewModelScope)
    private val demoLastAcceptedTs = HashMap<Int, Long>()

    init {
        viewModelScope.launch {
            DemoMode.enabled.collect { on ->
                if (on) demoPeople.value = makeDemoPeople() else {
                    demoPeople.value = emptyMap()
                    demoAlarm.stop()
                    _found.update { list -> list.filter { it.sessionId !in DEMO_IDS } }
                }
            }
        }
        // Keep demo people "alive" with a little signal wobble, like real ones.
        viewModelScope.launch {
            val random = java.util.Random()
            while (isActive) {
                delay(1_000)
                if (demoPeople.value.isEmpty()) continue
                val now = SystemClock.elapsedRealtime()
                demoPeople.update { map ->
                    map.mapValues { (_, s) ->
                        val raw = (DEMO_BASE_RSSI[s.telemetry.sessionId] ?: -70) + random.nextInt(5) - 2
                        s.copy(rssi = raw, kalman = s.kalman.update(raw, now), lastSeenMs = now)
                    }
                }
            }
        }
    }

    private fun makeDemoPeople(): Map<Int, SurvivorSighting> {
        val adapter = getApplication<Application>().getSystemService(BluetoothManager::class.java)?.adapter
            ?: return emptyMap()
        val now = SystemClock.elapsedRealtime()
        val people = listOf(
            Telemetry(0xD301, batteryPct = 22, minutesStill = 18, status = com.rescue.beacon.ble.SurvivorStatus.SOS,
                conditions = com.rescue.beacon.ble.Conditions(injured = true, trapped = true, companions = 2),
                posture = com.rescue.beacon.ble.Posture.FLAT, impact = true),
            Telemetry(0xD302, batteryPct = 64, minutesStill = 4, status = com.rescue.beacon.ble.SurvivorStatus.SOS),
            Telemetry(0xD303, batteryPct = 91, minutesStill = 0, status = com.rescue.beacon.ble.SurvivorStatus.MOVING),
        )
        return people.mapIndexed { i, t ->
            val rssi = DEMO_BASE_RSSI.getValue(t.sessionId)
            t.sessionId to SurvivorSighting(
                telemetry = t,
                // A placeholder address: demo people are never contacted over Bluetooth.
                device = adapter.getRemoteDevice("02:00:00:00:00:0${i + 1}"),
                rawHex = t.encode().toHex(),
                address = "demo",
                rssi = rssi,
                kalman = KalmanRssi.start(rssi, now),
                history = emptyList(),
                trend = Trend.UNKNOWN,
                urgency = UrgencyScorer.score(t),
                packets = 1,
                lastSeenMs = now,
                demo = true,
            )
        }.toMap()
    }

    /**
     * Demo probe: builds and signs the command exactly like a real one, then runs the survivor's
     * real verification (signature, ±5 min, replay) locally — so the security test is genuine.
     */
    private fun demoProbe(s: SurvivorSighting, action: ProbeAction, packet: ByteArray) {
        val id = s.telemetry.sessionId
        viewModelScope.launch {
            _probeStatus.value = ProbeStatus(id, busy = true, text = "${action.label}: sending… (demo)")
            delay(600)
            when (val r = ProbeCrypto.verify(packet, System.currentTimeMillis(), demoLastAcceptedTs[id] ?: 0L)) {
                is ProbeCrypto.Result.Rejected -> _probeStatus.value = ProbeStatus(
                    id, busy = false, success = false,
                    text = "${action.label}: REJECTED — ${ProbeProtocol.errorName(r.errorCode)} (demo)",
                )
                is ProbeCrypto.Result.Accepted -> {
                    demoLastAcceptedTs[id] = r.parsed.timestampMs
                    when (r.parsed.cmd) {
                        ProbeProtocol.CMD_HAIL -> demoAlarm.start(com.rescue.beacon.survivor.AlarmMode.HAIL)
                        ProbeProtocol.CMD_CONTINUOUS -> demoAlarm.start(com.rescue.beacon.survivor.AlarmMode.CONTINUOUS)
                        ProbeProtocol.CMD_FOUND -> {
                            demoAlarm.stop()
                            demoPeople.update { it - id }
                            _found.update { list -> listOf(FoundRecord(id, System.currentTimeMillis())) + list }
                        }
                        else -> demoAlarm.stop()
                    }
                    _probeStatus.value = ProbeStatus(
                        id, busy = false, success = true,
                        text = if (r.parsed.cmd == ProbeProtocol.CMD_HAIL || r.parsed.cmd == ProbeProtocol.CMD_CONTINUOUS)
                            "${action.label}: ACCEPTED — ringing this phone (demo)"
                        else "${action.label}: ACCEPTED (demo)",
                    )
                }
            }
        }
    }

    init {
        // When a MARK FOUND probe is accepted, move that survivor from the live list to "found".
        viewModelScope.launch {
            probeClient.status.collect { st ->
                val id = st.sessionId ?: return@collect
                if (st.busy || id != pendingFoundId) return@collect
                pendingFoundId = null
                if (st.success == true) {
                    recentlyFound[id] = SystemClock.elapsedRealtime()
                    sightings.update { it - id }
                    _found.update { list ->
                        listOf(FoundRecord(id, System.currentTimeMillis())) + list.filter { it.sessionId != id }
                    }
                }
            }
        }
    }

    fun probe(sighting: SurvivorSighting, action: ProbeAction) {
        val now = System.currentTimeMillis()
        if (action == ProbeAction.FOUND) pendingFoundId = sighting.telemetry.sessionId
        val packet = when (action) {
            ProbeAction.FOUND -> ProbeCrypto.buildPacket(ProbeProtocol.CMD_FOUND, now, ProbeCrypto.rescuerPrivateKey)
            ProbeAction.HAIL -> ProbeCrypto.buildPacket(ProbeProtocol.CMD_HAIL, now, ProbeCrypto.rescuerPrivateKey)
            ProbeAction.CONTINUOUS ->
                ProbeCrypto.buildPacket(ProbeProtocol.CMD_CONTINUOUS, now, ProbeCrypto.rescuerPrivateKey)
            ProbeAction.STOP -> ProbeCrypto.buildPacket(ProbeProtocol.CMD_STOP, now, ProbeCrypto.rescuerPrivateKey)
            // Signed with a key the survivor does not trust → must be rejected.
            ProbeAction.UNAUTHORIZED ->
                ProbeCrypto.buildPacket(ProbeProtocol.CMD_CONTINUOUS, now, ProbeCrypto.attackerPrivateKey)
            // Valid signature but 10 minutes old → must be rejected.
            ProbeAction.STALE ->
                ProbeCrypto.buildPacket(ProbeProtocol.CMD_CONTINUOUS, now - 10 * 60_000L, ProbeCrypto.rescuerPrivateKey)
        }
        if (sighting.demo) {
            pendingFoundId = null
            demoProbe(sighting, action, packet)
            return
        }
        probeClient.probe(sighting.device, sighting.telemetry.sessionId, packet, action.label)
    }

    override fun onCleared() {
        demoAlarm.stop()
        compass.stop()
        probeClient.release()
        stopScan()
        super.onCleared()
    }
}
