package com.rescue.beacon.rescuer

import com.rescue.beacon.ble.Posture
import com.rescue.beacon.ble.SurvivorStatus
import com.rescue.beacon.ble.Telemetry

enum class UrgencyTier(val label: String) { CRITICAL("CRITICAL"), HIGH("HIGH"), STABLE("STABLE") }

data class Urgency(val score: Int, val tier: UrgencyTier, val reasons: List<String>)

/**
 * Triage score from the 5-byte telemetry. Higher = rescue first.
 *
 *   SOS active ............................ +50
 *   Not moving (STILL) .................... +25
 *   Minutes without movement .............. +0.5 per minute (max +30 at 60 min)
 *   Battery < 15 % / < 30 % / < 50 % ...... +25 / +15 / +5  (beacon may die soon)
 *   Hard to breathe / injured / trapped .... +30 / +20 / +20 (survivor-reported)
 *   People with them ........................ +5 each (up to 3)
 *   Fall / impact detected .................. +20
 *   Phone lying flat and not moving ......... +5
 *
 *   ≥ 60 → CRITICAL,  ≥ 40 → HIGH,  otherwise STABLE
 *
 *   e.g. SOS alone = 50 (HIGH); SOS + still 20 min = 60 (CRITICAL); SOS + battery 25 % = 65 (CRITICAL);
 *        not moving for 30 min without SOS = 40 (HIGH); walking around with good battery = 0 (STABLE).
 */
object UrgencyScorer {
    fun score(t: Telemetry): Urgency {
        var score = 0
        val reasons = mutableListOf<String>()

        if (t.status == SurvivorStatus.SOS) { score += 50; reasons += "SOS" }
        if (t.status == SurvivorStatus.STILL) { score += 25; reasons += "not moving" }

        // Sensed by the phone
        if (t.impact) { score += 20; reasons += "fall/impact" }
        if (t.posture == Posture.FLAT && t.status != SurvivorStatus.MOVING) { score += 5; reasons += "lying still?" }

        // Survivor-reported condition
        val c = t.conditions
        if (c.breathing) { score += 30; reasons += "hard to breathe" }
        if (c.injured) { score += 20; reasons += "injured" }
        if (c.trapped) { score += 20; reasons += "trapped" }
        if (c.companions > 0) {
            score += 5 * c.companions
            reasons += if (c.companions >= 3) "+3 or more people" else "+${c.companions} ${if (c.companions == 1) "person" else "people"}"
        }

        val stillPoints = (t.minutesStill.coerceAtMost(60) / 2)
        if (t.minutesStill > 0) {
            score += stillPoints
            reasons += "still ${t.minutesStill} min"
        }

        val batteryPoints = when {
            t.batteryPct < 15 -> 25
            t.batteryPct < 30 -> 15
            t.batteryPct < 50 -> 5
            else -> 0
        }
        if (batteryPoints > 0) { score += batteryPoints; reasons += "battery ${t.batteryPct}%" }

        val tier = when {
            score >= 60 -> UrgencyTier.CRITICAL
            score >= 40 -> UrgencyTier.HIGH
            else -> UrgencyTier.STABLE
        }
        return Urgency(score, tier, reasons.ifEmpty { listOf("moving, battery ${t.batteryPct}%") })
    }
}
