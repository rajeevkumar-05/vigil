package com.rescue.beacon.rescuer

/**
 * "Spin to find" direction finding with ONE phone and NO app on the target.
 *
 * The rescuer holds the phone flat against their chest and turns slowly on the spot. The
 * human body absorbs 2.4 GHz radio, so the signal is noticeably weaker when the target is
 * behind them. We bin RSSI by compass heading into 8 sectors (N, NE, E…); the strongest
 * sector is the direction to walk.
 */
class DirectionFinder {

    companion object {
        const val SECTORS = 8
        const val SECTOR_DEG = 360f / SECTORS
        private const val MAX_PER_SECTOR = 40
        /** Sectors that must have data before we give an answer. */
        const val MIN_COVERED = SECTORS - 1
    }

    private val samples = Array(SECTORS) { ArrayDeque<Int>() }

    @Synchronized
    fun add(headingDeg: Float, rssi: Int) {
        val i = (((headingDeg + SECTOR_DEG / 2f) % 360f) / SECTOR_DEG).toInt().coerceIn(0, SECTORS - 1)
        samples[i].addLast(rssi)
        if (samples[i].size > MAX_PER_SECTOR) samples[i].removeFirst()
    }

    @Synchronized
    fun snapshot(): DirectionSnapshot {
        val medians = samples.map { s -> if (s.isEmpty()) null else s.sorted().let { it[it.size / 2].toDouble() } }
        val covered = medians.count { it != null }
        return DirectionSnapshot(medians, samples.map { it.size }, covered, if (covered >= MIN_COVERED) solve(medians) else null)
    }

    private fun solve(medians: List<Double?>): DirectionResult {
        val n = SECTORS
        // Fill any single missing sector from its neighbours.
        val filled = DoubleArray(n) { i ->
            medians[i] ?: listOfNotNull(medians[(i + n - 1) % n], medians[(i + 1) % n]).average()
        }
        // Light circular smoothing: one noisy reading shouldn't win.
        val smooth = DoubleArray(n) { i -> (filled[(i + n - 1) % n] + 2 * filled[i] + filled[(i + 1) % n]) / 4.0 }
        val best = smooth.indices.maxBy { smooth[it] }
        val l = smooth[(best + n - 1) % n]
        val c = smooth[best]
        val r = smooth[(best + 1) % n]
        // Parabolic interpolation between neighbouring sectors for a finer bearing.
        val denom = l - 2 * c + r
        val offset = if (denom != 0.0) (0.5 * (l - r) / denom).coerceIn(-0.5, 0.5) else 0.0
        val bearing = (((best + offset) * SECTOR_DEG + 360.0) % 360.0).toFloat()
        val spread = smooth.max() - smooth.min()
        val confidence = when {
            spread >= 6.0 -> DirectionConfidence.GOOD
            spread >= 3.0 -> DirectionConfidence.FAIR
            else -> DirectionConfidence.UNCLEAR
        }
        return DirectionResult(bearing, spread, confidence)
    }
}

data class DirectionSnapshot(
    val medians: List<Double?>,
    val counts: List<Int>,
    val covered: Int,
    val result: DirectionResult?,
)

data class DirectionResult(val bearingDeg: Float, val spreadDb: Double, val confidence: DirectionConfidence)

enum class DirectionConfidence(val label: String) { GOOD("GOOD"), FAIR("FAIR"), UNCLEAR("UNCLEAR") }

/** An active "spin to find" session for one target (survivor "s:<id>" or device "d:<address>"). */
data class DirectionSession(
    val key: String,
    val label: String,
    val snapshot: DirectionSnapshot,
    val compassAvailable: Boolean,
)
