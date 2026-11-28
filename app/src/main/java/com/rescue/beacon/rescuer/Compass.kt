package com.rescue.beacon.rescuer

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Compass heading (0° = north, clockwise) of the direction the TOP of the phone points,
 * with the phone held flat. Uses accelerometer + magnetometer, which almost every phone has.
 */
class Compass(context: Context) : SensorEventListener {

    private val sm = context.getSystemService(SensorManager::class.java)
    private val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val magnet = sm?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

    val available: Boolean = accel != null && magnet != null

    private val gravity = FloatArray(3)
    private val geomagnetic = FloatArray(3)
    private var hasGravity = false
    private var hasGeomagnetic = false
    private val rotation = FloatArray(9)
    private val orientation = FloatArray(3)

    private val _heading = MutableStateFlow<Float?>(null)
    val heading: StateFlow<Float?> = _heading.asStateFlow()

    private var running = false

    fun start() {
        if (running || !available) return
        running = true
        hasGravity = false
        hasGeomagnetic = false
        sm?.registerListener(this, accel, SensorManager.SENSOR_DELAY_NORMAL) // ~5 updates/s is plenty for a heading
        sm?.registerListener(this, magnet, SensorManager.SENSOR_DELAY_NORMAL) // ~5 updates/s is plenty for a heading
    }

    fun stop() {
        if (!running) return
        running = false
        sm?.unregisterListener(this)
        _heading.value = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> { lowPass(event.values, gravity, hasGravity); hasGravity = true }
            Sensor.TYPE_MAGNETIC_FIELD -> { lowPass(event.values, geomagnetic, hasGeomagnetic); hasGeomagnetic = true }
            else -> return
        }
        if (!hasGravity || !hasGeomagnetic) return
        if (!SensorManager.getRotationMatrix(rotation, null, gravity, geomagnetic)) return
        SensorManager.getOrientation(rotation, orientation)
        val raw = ((Math.toDegrees(orientation[0].toDouble()) + 360.0) % 360.0).toFloat()
        val prev = _heading.value
        _heading.value = if (prev == null) raw else {
            // Smooth along the shortest way round the circle (359° → 1° is +2°, not −358°).
            val diff = ((raw - prev + 540f) % 360f) - 180f
            (prev + 0.25f * diff + 360f) % 360f
        }
    }

    private fun lowPass(input: FloatArray, out: FloatArray, initialized: Boolean) {
        for (i in 0..2) out[i] = if (initialized) out[i] + 0.2f * (input[i] - out[i]) else input[i]
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

fun compassName(deg: Float): String {
    val names = listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    return names[(((deg + 22.5f) % 360f) / 45f).toInt().coerceIn(0, 7)]
}
