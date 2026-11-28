package com.rescue.beacon.ble

import android.content.Context
import android.os.ParcelUuid
import java.security.SecureRandom
import java.util.UUID

/**
 * Over-the-air contract shared by Survivor (advertiser) and Rescuer (scanner).
 *
 * Legacy advertising packet budget (31 bytes max):
 *   Flags (added by Android when connectable) .......  3 bytes
 *   Complete 128-bit Service UUID list .............. 18 bytes (2 hdr + 16)
 *   Manufacturer Specific Data ......................  9 bytes (2 hdr + 2 company ID + 5 payload)
 *   TOTAL ........................................... 30 / 31 bytes
 * => Device name and TX power MUST stay excluded or advertising fails with DATA_TOO_LARGE.
 */
object BleProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("5a7e0001-3c1d-4b8e-9f2a-0e5c1d0a5051")
    val SERVICE_PARCEL_UUID: ParcelUuid = ParcelUuid(SERVICE_UUID)

    /** 0xFFFF = Bluetooth SIG "reserved for internal use / testing" company ID. */
    const val MANUFACTURER_ID: Int = 0xFFFF

    const val PAYLOAD_SIZE: Int = 5
}

enum class SurvivorStatus(val code: Int, val label: String) {
    MOVING(0, "MOVING"),
    STILL(1, "STILL"),
    SOS(2, "SOS ACTIVE"),
    UNKNOWN(-1, "UNKNOWN");

    companion object {
        fun fromCode(code: Int): SurvivorStatus = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/**
 * Survivor-reported condition, packed into the spare upper bits of byte 4 (no extra bytes —
 * the advertisement is already at 30 of 31 bytes).
 *
 *   bit 0–1  status (MOVING / STILL / SOS)
 *   bit 2    INJURED
 *   bit 3    TRAPPED / can't move
 *   bit 4    BREATHING DIFFICULTY
 *   bit 5–6  people with me: 0, 1, 2, 3 (= 3 or more)
 *   bit 7    posture bit 1 (see [Telemetry])
 */
data class Conditions(
    val injured: Boolean = false,
    val trapped: Boolean = false,
    val breathing: Boolean = false,
    val companions: Int = 0,
) {
    fun toBits(): Int =
        (if (injured) 0x04 else 0) or
            (if (trapped) 0x08 else 0) or
            (if (breathing) 0x10 else 0) or
            (companions.coerceIn(0, 3) shl 5)

    val any: Boolean get() = injured || trapped || breathing || companions > 0

    companion object {
        fun fromBits(b: Int) = Conditions(
            injured = (b and 0x04) != 0,
            trapped = (b and 0x08) != 0,
            breathing = (b and 0x10) != 0,
            companions = (b shr 5) and 0x03,
        )
    }
}

/**
 * How the survivor's PHONE is oriented (from gravity / gyroscope). Usually hints at body
 * position — upright in a pocket when standing/sitting, flat when lying — but not always.
 */
enum class Posture(val code: Int, val label: String) {
    UNKNOWN(0, "UNKNOWN"),
    UPRIGHT(1, "UPRIGHT — standing / sitting?"),
    FLAT(2, "FLAT — lying down?"),
    SIDEWAYS(3, "ON SIDE / UPSIDE DOWN");

    companion object {
        fun fromCode(code: Int) = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/**
 * 5-byte telemetry carried in Manufacturer Data (the advertisement is at 30 of 31 bytes, so new
 * fields go into spare bits):
 *
 *   byte 0–1  session ID (big-endian)
 *   byte 2    bits 0–6 battery % (0–100)      bit 7  FALL / IMPACT detected
 *   byte 3    bits 0–6 minutes still (0–127)  bit 7  posture bit 0
 *   byte 4    bits 0–1 status, bits 2–6 [Conditions], bit 7  posture bit 1
 */
data class Telemetry(
    val sessionId: Int,
    val batteryPct: Int,
    val minutesStill: Int,
    val status: SurvivorStatus,
    val conditions: Conditions = Conditions(),
    val posture: Posture = Posture.UNKNOWN,
    val impact: Boolean = false,
) {
    fun encode(): ByteArray = byteArrayOf(
        ((sessionId shr 8) and 0xFF).toByte(),
        (sessionId and 0xFF).toByte(),
        (batteryPct.coerceIn(0, 100) or (if (impact) 0x80 else 0)).toByte(),
        (minutesStill.coerceIn(0, MAX_MINUTES) or ((posture.code and 0x01) shl 7)).toByte(),
        ((status.code.coerceAtLeast(0) and 0x03) or conditions.toBits() or (((posture.code shr 1) and 0x01) shl 7)).toByte(),
    )

    val sessionIdHex: String get() = "%04X".format(sessionId)

    /** "12 min", or "127+ min" once the 7-bit counter saturates (~2 hours). */
    val minutesStillLabel: String get() = if (minutesStill >= MAX_MINUTES) "$MAX_MINUTES+ min" else "$minutesStill min"

    companion object {
        const val MAX_MINUTES = 127

        /** [bytes] is the manufacturer data AFTER the 2-byte company ID (as returned by ScanRecord). */
        fun decode(bytes: ByteArray?): Telemetry? {
            if (bytes == null || bytes.size < BleProtocol.PAYLOAD_SIZE) return null
            val u = { i: Int -> bytes[i].toInt() and 0xFF }
            return Telemetry(
                sessionId = (u(0) shl 8) or u(1),
                batteryPct = u(2) and 0x7F,
                minutesStill = u(3) and 0x7F,
                status = SurvivorStatus.fromCode(u(4) and 0x03),
                conditions = Conditions.fromBits(u(4)),
                posture = Posture.fromCode(((u(3) shr 7) and 0x01) or (((u(4) shr 7) and 0x01) shl 1)),
                impact = (u(2) and 0x80) != 0,
            )
        }
    }
}

fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

/** Persistent 2-byte Session ID so the rescuer can dedupe across MAC address rotation. */
object SessionIdStore {
    private const val PREFS = "survivor_prefs"
    private const val KEY = "session_id"

    fun get(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getInt(KEY, -1)
        if (existing in 0..0xFFFF) return existing
        val fresh = SecureRandom().nextInt(0x10000)
        prefs.edit().putInt(KEY, fresh).apply()
        return fresh
    }
}

fun advertiseErrorName(code: Int): String = when (code) {
    1 -> "ADVERTISE_FAILED_DATA_TOO_LARGE"
    2 -> "ADVERTISE_FAILED_TOO_MANY_ADVERTISERS"
    3 -> "ADVERTISE_FAILED_ALREADY_STARTED"
    4 -> "ADVERTISE_FAILED_INTERNAL_ERROR"
    5 -> "ADVERTISE_FAILED_FEATURE_UNSUPPORTED"
    else -> "ADVERTISE_FAILED($code)"
}

fun scanErrorName(code: Int): String = when (code) {
    1 -> "SCAN_FAILED_ALREADY_STARTED"
    2 -> "SCAN_FAILED_APPLICATION_REGISTRATION_FAILED"
    3 -> "SCAN_FAILED_INTERNAL_ERROR"
    4 -> "SCAN_FAILED_FEATURE_UNSUPPORTED"
    5 -> "SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES"
    6 -> "SCAN_FAILED_SCANNING_TOO_FREQUENTLY (max 5 starts / 30 s)"
    else -> "SCAN_FAILED($code)"
}
