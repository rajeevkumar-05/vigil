package com.rescue.beacon.rescuer

import kotlin.math.pow

/**
 * 1D Kalman filter for RSSI.
 *
 * Model: the true signal level drifts slowly as the rescuer walks (process noise grows with
 * time between packets), while each RSSI reading is very noisy (multipath, body blocking).
 */
data class KalmanRssi(
    val estimate: Double,   // filtered RSSI (dBm)
    val variance: Double,   // uncertainty of the estimate (dB²)
    val updatedMs: Long,    // elapsedRealtime of last update
) {
    fun update(measurement: Int, nowMs: Long): KalmanRssi {
        val dtSec = ((nowMs - updatedMs).coerceAtLeast(0)) / 1000.0
        // Predict: the walker may have moved, so uncertainty grows with elapsed time.
        val predictedVar = variance + PROCESS_NOISE_PER_SEC * dtSec
        // Update: blend in the new reading according to the Kalman gain.
        val gain = predictedVar / (predictedVar + MEASUREMENT_NOISE)
        return KalmanRssi(
            estimate = estimate + gain * (measurement - estimate),
            variance = (1 - gain) * predictedVar,
            updatedMs = nowMs,
        )
    }

    companion object {
        /** dB² per second — how fast we let the estimate move (walking speed). */
        const val PROCESS_NOISE_PER_SEC = 6.0
        /** dB² — phone RSSI readings typically jitter by ±3–5 dB. */
        const val MEASUREMENT_NOISE = 16.0

        fun start(measurement: Int, nowMs: Long) =
            KalmanRssi(measurement.toDouble(), MEASUREMENT_NOISE, nowMs)
    }
}

enum class Trend(val label: String) {
    HOTTER("▲ HOTTER"),
    COLDER("▼ COLDER"),
    STEADY("● STEADY"),
    UNKNOWN("… MEASURING"),
}

enum class Proximity(val label: String) {
    VERY_CLOSE("Very close"),
    CLOSE("Close"),
    NEAR("Near"),
    FAR("Far"),
}

object SignalMath {
    private const val TREND_WINDOW_MS = 3_000L
    private const val HISTORY_MS = 6_000L
    private const val TREND_THRESHOLD_DB = 2.0

    /** Keeps (time, filtered RSSI) samples for the last few seconds. */
    fun appendHistory(history: List<Pair<Long, Double>>, nowMs: Long, value: Double): List<Pair<Long, Double>> =
        (history + (nowMs to value)).filter { nowMs - it.first <= HISTORY_MS }

    /** Compares the filtered signal now with ~3 s ago. */
    fun trend(history: List<Pair<Long, Double>>, nowMs: Long, current: Double): Trend {
        val reference = history.lastOrNull { nowMs - it.first >= TREND_WINDOW_MS } ?: return Trend.UNKNOWN
        val delta = current - reference.second
        return when {
            delta >= TREND_THRESHOLD_DB -> Trend.HOTTER
            delta <= -TREND_THRESHOLD_DB -> Trend.COLDER
            else -> Trend.STEADY
        }
    }

    /** Maps filtered RSSI to 0..1 for the proximity bar (−100 dBm → 0, −40 dBm → 1). */
    fun heat(rssi: Double): Float = ((rssi + 100.0) / 60.0).coerceIn(0.0, 1.0).toFloat()

    /** Typical RSSI of a phone advertising at high power, 1 m away, line of sight. */
    const val DEFAULT_RSSI_AT_1M = -59.0

    /** Path-loss exponent: 2.0 = open air, ~2.5 indoors, 3–4 through walls/rubble. */
    const val PATH_LOSS_EXPONENT = 2.5

    /**
     * Log-distance path-loss model: d = 10^((RSSI@1m − RSSI) / (10·n)).
     * It's an ESTIMATE — bodies, walls and rubble absorb signal, so real error is easily ±50 %.
     */
    fun distanceMeters(rssi: Double, rssiAt1m: Double, exponent: Double = PATH_LOSS_EXPONENT): Double =
        10.0.pow((rssiAt1m - rssi) / (10.0 * exponent))

    /**
     * Plausible range: open air (n = 2.0) gives the far end, cluttered/indoor (n = 3.0) the near end.
     * Through rubble the real distance is usually at the NEAR end — walls make things look farther.
     */
    fun distanceRange(rssi: Double, rssiAt1m: Double): Pair<Double, Double> =
        distanceMeters(rssi, rssiAt1m, 3.0) to distanceMeters(rssi, rssiAt1m, 2.0)

    fun formatDistance(meters: Double): String = when {
        meters < 1.0 -> "< 1 m"
        meters < 10.0 -> "≈ %.1f m".format(meters)
        else -> "≈ %.0f m".format(meters)
    }

    fun formatRange(range: Pair<Double, Double>): String {
        val (lo, hi) = range
        if (hi < 1.0) return "under 1 m"
        fun f(m: Double) = if (m < 10.0) "%.1f".format(m) else "%.0f".format(m)
        return "${f(lo)}–${f(hi)} m"
    }

    /**
     * Many devices advertise their transmit power (dBm). Free-space loss at 1 m on 2.4 GHz is ≈ 41 dB,
     * so RSSI at 1 m ≈ TX power − 41. Falls back to the generic phone value when not advertised.
     */
    fun rssiAt1mFor(txPowerDbm: Int?): Double =
        txPowerDbm?.takeIf { it in -40..20 }?.let { it - 41.0 } ?: DEFAULT_RSSI_AT_1M

    fun proximity(meters: Double): Proximity = when {
        meters < 1.0 -> Proximity.VERY_CLOSE
        meters < 3.0 -> Proximity.CLOSE
        meters < 8.0 -> Proximity.NEAR
        else -> Proximity.FAR
    }
}
