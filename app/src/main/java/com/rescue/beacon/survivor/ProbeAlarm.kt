package com.rescue.beacon.survivor

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

enum class AlarmMode { OFF, HAIL, CONTINUOUS }

/**
 * Multi-sensory locator: 3.5 kHz tone on the ALARM stream (max volume), torch strobe and
 * max-amplitude vibration. HAIL = 3 s on / 5 s off (rescuers listen for tapping in the gaps).
 */
class ProbeAlarm(private val context: Context, private val scope: CoroutineScope) {

    private companion object {
        const val TAG = "ProbeAlarm"
        const val SAMPLE_RATE = 44_100
        const val TONE_HZ = 3_500.0
        // 63 samples = exactly 5 cycles of 3.5 kHz at 44.1 kHz → seamless loop.
        const val LOOP_SAMPLES = 63 * 200
        const val MAX_ALARM_MS = 15 * 60 * 1000L // safety cap to protect the survivor's battery
        const val HAIL_ON_MS = 3_000L
        const val HAIL_OFF_MS = 5_000L
        const val STROBE_MS = 120L
    }

    private val _mode = MutableStateFlow(AlarmMode.OFF)
    val mode: StateFlow<AlarmMode> = _mode.asStateFlow()

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val vibrator: Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
    private val torchCameraId: String? = try {
        cameraManager?.cameraIdList?.firstOrNull { id ->
            val c = cameraManager.getCameraCharacteristics(id)
            c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
    } catch (e: Exception) {
        null
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var track: AudioTrack? = null
    private var savedAlarmVolume: Int? = null
    private var patternJob: Job? = null
    private var strobeJob: Job? = null

    fun start(newMode: AlarmMode) {
        if (newMode == AlarmMode.OFF) return stop()
        stopOutputs()
        _mode.value = newMode
        acquireWakeLock()
        boostAlarmVolume()

        patternJob?.cancel()
        patternJob = scope.launch {
            val endAt = System.currentTimeMillis() + MAX_ALARM_MS
            while (isActive && System.currentTimeMillis() < endAt) {
                outputsOn()
                if (newMode == AlarmMode.CONTINUOUS) {
                    delay(endAt - System.currentTimeMillis())
                } else {
                    delay(HAIL_ON_MS)
                    stopOutputs()
                    delay(HAIL_OFF_MS)
                }
            }
            stop()
        }
    }

    fun stop() {
        patternJob?.cancel()
        patternJob = null
        stopOutputs()
        restoreAlarmVolume()
        releaseWakeLock()
        _mode.value = AlarmMode.OFF
    }

    // ---------------------------------------------------------------- outputs

    private fun outputsOn() {
        startTone()
        startVibration()
        startStrobe()
    }

    private fun stopOutputs() {
        strobeJob?.cancel()
        strobeJob = null
        setTorch(false)
        try { vibrator?.cancel() } catch (_: Exception) {}
        track?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        track = null
    }

    private fun startTone() {
        try {
            val pcm = ShortArray(LOOP_SAMPLES) { i ->
                (sin(2.0 * PI * TONE_HZ * i / SAMPLE_RATE) * Short.MAX_VALUE * 0.95).toInt().toShort()
            }
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM) // ALARM stream: ignores silent mode
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            t.write(pcm, 0, pcm.size)
            t.setLoopPoints(0, pcm.size, -1)
            t.play()
            track = t
        } catch (e: Exception) {
            Log.e(TAG, "Tone failed", e)
        }
    }

    private fun startVibration() {
        val v = vibrator ?: return
        try {
            val effect = VibrationEffect.createWaveform(
                longArrayOf(0, 800, 200), intArrayOf(0, 255, 0), 1 // repeat from index 1
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(
                    effect,
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Vibration failed", e)
        }
    }

    private fun startStrobe() {
        if (torchCameraId == null) return
        strobeJob?.cancel()
        strobeJob = scope.launch {
            var on = false
            while (isActive) {
                on = !on
                setTorch(on)
                delay(STROBE_MS)
            }
        }
    }

    private fun setTorch(on: Boolean) {
        val id = torchCameraId ?: return
        try { cameraManager?.setTorchMode(id, on) } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- volume & wake lock

    private fun boostAlarmVolume() {
        val am = audioManager ?: return
        try {
            if (savedAlarmVolume == null) savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (e: Exception) {
            Log.w(TAG, "Could not raise alarm volume", e)
        }
    }

    private fun restoreAlarmVolume() {
        val am = audioManager ?: return
        val v = savedAlarmVolume ?: return
        try { am.setStreamVolume(AudioManager.STREAM_ALARM, v, 0) } catch (_: Exception) {}
        savedAlarmVolume = null
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RescueBeacon:probe")
            ?.apply { acquire(MAX_ALARM_MS + 60_000) }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }
}
