package com.rescue.beacon.survivor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.SystemClock
import com.rescue.beacon.ble.Posture
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Real telemetry for the beacon:
 *  - battery %
 *  - minutes since the phone last moved (accelerometer + gyroscope)
 *  - phone posture from the gravity vector (gyro-fused TYPE_GRAVITY when available)
 *  - fall / impact: brief free-fall followed by a hard hit
 */
class TelemetrySource(context: Context) : SensorEventListener {

    private companion object {
        /** |acceleration − gravity| above this (m/s²) counts as movement. */
        const val MOVEMENT_THRESHOLD = 1.2f
        /** Rotation faster than this (rad/s, ≈ 20°/s) counts as movement. */
        const val ROTATION_THRESHOLD = 0.35f
        /** No movement for this long → status STILL. */
        const val STILL_AFTER_MS = 2 * 60 * 1000L

        /** Free-fall: total acceleration well below 1 g. */
        const val FREE_FALL_MS2 = 3.0f
        /** Impact: total acceleration above ~2.5 g. */
        const val IMPACT_MS2 = 25.0f
        /** Impact must follow free-fall within this window to count as a fall. */
        const val FALL_WINDOW_MS = 1_000L
        /** A very hard hit counts even without free-fall (e.g. debris striking). */
        const val HARD_IMPACT_MS2 = 40.0f
        /** Deliver sensor readings in batches up to 10 s late (fine for a beacon refreshed every 30 s). */
        const val BATCH_US = 10_000_000
    }

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val batteryManager = context.getSystemService(BatteryManager::class.java)

    @Volatile private var lastMovementMs = SystemClock.elapsedRealtime()
    @Volatile private var lastFreeFallMs = 0L
    private var running = false

    // Gravity estimate: from TYPE_GRAVITY if the phone has it, else low-passed accelerometer.
    private val gravity = FloatArray(3)
    private var hasGravitySensor = false
    private var gravityInitialized = false

    private val _posture = MutableStateFlow(Posture.UNKNOWN)
    val posture: StateFlow<Posture> = _posture.asStateFlow()

    private val _impact = MutableStateFlow(false)
    /** Sticky until [clearImpact] (survivor says "I'm okay"). */
    val impact: StateFlow<Boolean> = _impact.asStateFlow()

    /** Low power: accelerometer only (still detects movement, falls and posture). */
    private var lowPower = false

    fun start() {
        if (running) return
        running = true
        lastMovementMs = SystemClock.elapsedRealtime()
        register()
    }

    /** Switch to accelerometer-only when the battery is low or Android Battery Saver is on. */
    fun setLowPower(on: Boolean) {
        if (on == lowPower) return
        lowPower = on
        if (!running) return
        sensorManager?.unregisterListener(this)
        register()
    }

    private fun register() {
        val sm = sensorManager ?: return
        // Batching: the sensor chip collects readings and hands them over every few seconds,
        // so the main processor can sleep instead of waking 50 times a second.
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            // ~25 Hz is still enough to catch the short free-fall + impact of a fall.
            sm.registerListener(this, it, 40_000, BATCH_US)
        }
        val gravitySensor = if (lowPower) null else sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
        // Without the gravity sensor, posture is worked out from the accelerometer instead.
        hasGravitySensor = gravitySensor != null
        gravitySensor?.let { sm.registerListener(this, it, 500_000, BATCH_US) }
        if (!lowPower) {
            sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
                sm.registerListener(this, it, 200_000, BATCH_US)
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        sensorManager?.unregisterListener(this)
    }

    fun clearImpact() {
        _impact.value = false
    }

    fun batteryPct(): Int =
        batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 } ?: 0

    fun minutesStill(): Int =
        ((SystemClock.elapsedRealtime() - lastMovementMs) / 60_000L).toInt().coerceAtLeast(0)

    fun isStill(): Boolean = SystemClock.elapsedRealtime() - lastMovementMs >= STILL_AFTER_MS

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        // Batched readings arrive together, so use the time each was measured, not delivered.
        val now = event.timestamp / 1_000_000L
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val magnitude = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
                if (abs(magnitude - SensorManager.GRAVITY_EARTH) > MOVEMENT_THRESHOLD) lastMovementMs = now
                detectFall(magnitude, now)
                if (!hasGravitySensor) updateGravity(v, alpha = 0.1f)
            }
            Sensor.TYPE_GRAVITY -> updateGravity(v, alpha = 1f)
            Sensor.TYPE_GYROSCOPE -> {
                val rate = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
                if (rate > ROTATION_THRESHOLD) lastMovementMs = now
            }
        }
    }

    private fun detectFall(magnitude: Float, now: Long) {
        if (magnitude < FREE_FALL_MS2) lastFreeFallMs = now
        val fell = magnitude > IMPACT_MS2 && now - lastFreeFallMs < FALL_WINDOW_MS
        if (fell || magnitude > HARD_IMPACT_MS2) _impact.value = true
    }

    private fun updateGravity(v: FloatArray, alpha: Float) {
        for (i in 0..2) gravity[i] = if (gravityInitialized) gravity[i] + alpha * (v[i] - gravity[i]) else v[i]
        gravityInitialized = true
        _posture.value = postureFrom(gravity[0], gravity[1], gravity[2])
    }

    /**
     * Phone axes: x = right edge, y = top edge, z = out of the screen.
     * Gravity mostly on z → lying flat; mostly on +y → top edge up (upright);
     * otherwise on its side or upside down.
     */
    private fun postureFrom(x: Float, y: Float, z: Float): Posture {
        val ax = abs(x)
        val ay = abs(y)
        val az = abs(z)
        if (sqrt(x * x + y * y + z * z) < 5f) return Posture.UNKNOWN // mid-fall / unreliable
        return when {
            az >= ax && az >= ay -> Posture.FLAT
            y > 0 && ay >= ax -> Posture.UPRIGHT
            else -> Posture.SIDEWAYS
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
