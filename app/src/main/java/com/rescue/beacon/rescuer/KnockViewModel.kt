package com.rescue.beacon.rescuer

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

enum class KnockPhase { IDLE, CALLING, LISTENING }

/** One call-out / listen round. [peakDb] lets rescuers compare positions: louder = closer. */
data class KnockSession(
    val timeMs: Long,
    val knocks: Int,
    val peakDb: Float?,
)

data class KnockState(
    val phase: KnockPhase = KnockPhase.IDLE,
    val secondsLeft: Int = 0,
    val levelDb: Float = -90f,
    val knocks: Int = 0,
    val sessions: List<KnockSession> = emptyList(),
    val error: String? = null,
)

/**
 * "Call out & listen" for survivors WITHOUT the app (even with a dead or missing phone):
 * speak a prompt, then listen with the microphone and count knocks — short, sharp transients
 * well above the background noise that die away quickly (speech and engines last too long).
 */
class KnockViewModel(app: Application) : AndroidViewModel(app) {

    private companion object {
        const val TAG = "KnockListener"
        const val SAMPLE_RATE = 16_000
        const val FRAME = 160                 // 10 ms
        const val LISTEN_MS = 10_000L
        const val CALL_OUT =
            "This is the rescue team. If you can hear me, knock three times. Knock three times."

        const val ONSET_RATIO = 5.6           // ≈ +15 dB above the noise floor
        const val ABS_MIN_RMS = 0.003         // ignore anything quieter than ≈ −50 dBFS
        const val MAX_KNOCK_FRAMES = 12       // a knock dies away within ~120 ms
        const val GIVE_UP_FRAMES = 25         // longer than 250 ms = not a knock
        const val REFRACTORY_FRAMES = 15      // 150 ms between separate knocks
    }

    private val _state = MutableStateFlow(KnockState())
    val state: StateFlow<KnockState> = _state.asStateFlow()

    private var job: Job? = null
    private var ttsReady = false
    private val tts: TextToSpeech = TextToSpeech(app) { status ->
        if (status == TextToSpeech.SUCCESS) {
            val lang = tts.setLanguage(Locale.US)
            ttsReady = lang != TextToSpeech.LANG_MISSING_DATA && lang != TextToSpeech.LANG_NOT_SUPPORTED
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM) // loud, plays even if media is muted
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        }
    }

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Speak the prompt (or 3 beeps if no offline voice), then listen for knocks. */
    fun callOutAndListen() {
        if (_state.value.phase != KnockPhase.IDLE) return
        job = viewModelScope.launch {
            _state.update { it.copy(phase = KnockPhase.CALLING, error = null, knocks = 0) }
            if (ttsReady) speakAndWait() else beeps()
            delay(400) // let the room's echo die down before listening
            listen()
        }
    }

    fun listenOnly() {
        if (_state.value.phase != KnockPhase.IDLE) return
        job = viewModelScope.launch {
            _state.update { it.copy(error = null, knocks = 0) }
            listen()
        }
    }

    fun stop() {
        job?.cancel()
        tts.stop()
        _state.update { it.copy(phase = KnockPhase.IDLE, secondsLeft = 0) }
    }

    fun clearHistory() = _state.update { it.copy(sessions = emptyList()) }

    // ---------------------------------------------------------------- call out

    private suspend fun speakAndWait() {
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onDone(id: String?) { done.complete(Unit) }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { done.complete(Unit) }
        })
        tts.speak(CALL_OUT, TextToSpeech.QUEUE_FLUSH, Bundle(), "callout")
        // Fallback in case the engine never reports completion.
        kotlinx.coroutines.withTimeoutOrNull(12_000) { done.await() }
    }

    private suspend fun beeps() {
        val tone = try { ToneGenerator(AudioManager.STREAM_ALARM, 100) } catch (e: RuntimeException) { null }
        repeat(3) {
            tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 300)
            delay(600)
        }
        tone?.release()
    }

    // ---------------------------------------------------------------- listen & detect

    @SuppressLint("MissingPermission") // checked via hasMicPermission()
    private suspend fun listen() {
        if (!hasMicPermission()) {
            _state.update { it.copy(phase = KnockPhase.IDLE, error = "Microphone permission needed") }
            return
        }
        _state.update { it.copy(phase = KnockPhase.LISTENING, secondsLeft = (LISTEN_MS / 1000).toInt(), knocks = 0) }

        val result = kotlinx.coroutines.withContext(Dispatchers.Default) { detect() }

        _state.update { s ->
            if (result == null) s.copy(phase = KnockPhase.IDLE, error = "Could not open the microphone")
            else s.copy(
                phase = KnockPhase.IDLE,
                secondsLeft = 0,
                knocks = result.knocks,
                sessions = (listOf(result) + s.sessions).take(8),
            )
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun detect(): KnockSession? {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null
        val rec = try {
            // VOICE_RECOGNITION: less automatic gain/noise suppression, so knocks keep their shape.
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, FRAME * 2 * 20),
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord failed", e); return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }

        val totalFrames = (LISTEN_MS / 10).toInt()
        val buf = ShortArray(FRAME)
        var prevX = 0.0
        var prevY = 0.0
        var noise = -1.0
        var candidateStart = -1
        var candidatePeak = 0.0
        var lastKnockFrame = -1000
        var knocks = 0
        var peakKnockDb: Float? = null

        try {
            rec.startRecording()
            var frame = 0
            while (frame < totalFrames && kotlinx.coroutines.currentCoroutineContext().isActive) {
                val n = rec.read(buf, 0, FRAME)
                if (n <= 0) continue
                // High-pass filter removes rumble (traffic, generators) below ~80 Hz.
                var sum = 0.0
                for (i in 0 until n) {
                    val x = buf[i] / 32768.0
                    val y = x - prevX + 0.97 * prevY
                    prevX = x
                    prevY = y
                    sum += y * y
                }
                val rms = sqrt(sum / n)
                if (noise < 0) noise = rms

                if (candidateStart < 0) {
                    if (rms > max(noise * ONSET_RATIO, ABS_MIN_RMS) && frame - lastKnockFrame > REFRACTORY_FRAMES) {
                        candidateStart = frame
                        candidatePeak = rms
                    } else {
                        noise = noise * 0.98 + rms * 0.02 // learn the background only when it's quiet
                    }
                } else {
                    candidatePeak = max(candidatePeak, rms)
                    val length = frame - candidateStart
                    if (rms < candidatePeak / 4) {
                        if (length <= MAX_KNOCK_FRAMES) {
                            knocks++
                            lastKnockFrame = frame
                            val db = toDb(candidatePeak)
                            peakKnockDb = max(peakKnockDb ?: -120f, db)
                        }
                        candidateStart = -1
                    } else if (length > GIVE_UP_FRAMES) {
                        candidateStart = -1 // sustained sound (voice, engine) — not a knock
                    }
                }

                if (frame % 5 == 0) {
                    val left = ((totalFrames - frame) / 100.0).toInt() + 1
                    _state.update { it.copy(levelDb = toDb(rms), knocks = knocks, secondsLeft = left) }
                }
                frame++
            }
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
        }
        return KnockSession(System.currentTimeMillis(), knocks, peakKnockDb)
    }

    private fun toDb(rms: Double): Float = (20 * log10(rms + 1e-9)).toFloat()

    override fun onCleared() {
        job?.cancel()
        tts.shutdown()
        super.onCleared()
    }
}
