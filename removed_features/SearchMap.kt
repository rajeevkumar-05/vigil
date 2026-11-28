package com.rescue.beacon.rescuer

import android.location.Location

/** A GPS point on the team search map. */
data class GeoPoint(val lat: Double, val lon: Double) {
    fun distanceTo(other: GeoPoint): Float {
        val r = FloatArray(1)
        Location.distanceBetween(lat, lon, other.lat, other.lon, r)
        return r[0]
    }
}

enum class MarkType(val code: Int, val label: String) {
    SIGNAL(1, "SURVIVOR SIGNAL"),
    HAZARD(2, "HAZARD"),
    BLOCKED(3, "BLOCKED"),
    CLEARED(4, "CLEARED");

    companion object {
        fun fromCode(code: Int) = entries.firstOrNull { it.code == code }
    }
}

data class MapMark(val owner: Int, val seq: Int, val type: MarkType, val point: GeoPoint)

/** What the team knows about the search area. Kept until the rescuer clears it. */
data class SearchMapData(
    /** rescuer id → walked path, oldest first */
    val trails: Map<Int, List<GeoPoint>> = emptyMap(),
    val marks: List<MapMark> = emptyList(),
) {
    /** Adds a path point, ignoring GPS jitter below [MIN_STEP_M]. */
    fun withPoint(id: Int, p: GeoPoint): SearchMapData {
        val path = trails[id].orEmpty()
        if (path.isNotEmpty() && path.last().distanceTo(p) < MIN_STEP_M) return this
        return copy(trails = trails + (id to (path + p).takeLast(MAX_POINTS)))
    }

    fun withMark(m: MapMark): SearchMapData =
        if (marks.any { it.owner == m.owner && it.seq == m.seq }) this else copy(marks = marks + m)

    private companion object {
        const val MIN_STEP_M = 3f
        const val MAX_POINTS = 800
    }
}
