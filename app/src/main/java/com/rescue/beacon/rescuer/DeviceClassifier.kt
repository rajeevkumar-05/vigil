package com.rescue.beacon.rescuer

import android.bluetooth.le.ScanRecord
import android.os.ParcelUuid

/** How useful a device is for finding a person. Lower [rank] is listed first. */
enum class DeviceCategory(val rank: Int, val label: String) {
    /** A phone that looks like it has lost its network (e.g. iPhone sending Find My signals). */
    PRIORITY(0, "Offline Apple"),
    PHONE(1, "Phones"),
    /** Watches, bands, earbuds: worn or carried by a person. */
    WEARABLE(2, "Wearables"),
    UNKNOWN(3, "Unknown"),
    /** Tags on keys, bags and objects. */
    TRACKER(4, "Tags"),
    /** PCs, TVs, speakers, beacons, appliances: stay in buildings. */
    FIXED(5, "Fixed junk"),
}

data class DeviceKind(val label: String, val category: DeviceCategory)

/**
 * Best-effort guess at what an unknown BLE device is, from public advertisement fields only.
 * It can be wrong, and many Android phones advertise nothing recognisable (they stay UNKNOWN).
 */
object DeviceClassifier {

    private const val APPLE = 0x004C
    private const val MICROSOFT = 0x0006
    private const val SAMSUNG = 0x0075
    private const val GOOGLE = 0x00E0
    private const val GARMIN = 0x0087

    private fun uuid(short: String) = ParcelUuid.fromString("0000$short-0000-1000-8000-00805f9b34fb")

    private val FAST_PAIR = uuid("fe2c")
    private val HEART_RATE = uuid("180d")
    private val INPUT_DEVICE = uuid("1812")
    private val TAGS = listOf(uuid("feed"), uuid("fd84"), uuid("fd5a"), uuid("feaa"))

    private val FIXED_NAMES = Regex(
        """\b(tv|bravia|chromecast|speaker|soundbar|printer|laptop|desktop|router|projector|fridge|washer|bulb|light|lamp|camera|keyboard|mouse)\b"""
    )
    private val WEARABLE_NAMES = Regex(
        """watch|\bband\b|\bfit\b|buds|airpods|earbud|airdopes|headphone|headset|neckband|rockerz|\bw[hf]-"""
    )
    private val PHONE_NAMES = Regex(
        """phone|galaxy [asmzf]\d|redmi|realme|oppo|\bvivo\b|oneplus|\bpixel\b|\bmoto\b|\bpoco\b"""
    )

    fun classify(record: ScanRecord?): DeviceKind {
        if (record == null) return DeviceKind("Unknown device", DeviceCategory.UNKNOWN)
        val mfr = record.manufacturerSpecificData
        val apple = mfr?.get(APPLE)
        // The offline signal matters more than anything the name says.
        if (apple?.firstOrNull()?.toInt() == 0x12) return appleKind(apple)

        // A device's own name is the next most reliable clue. Watches come before phones
        // so that "Galaxy Watch" is not read as a phone.
        val name = record.deviceName?.lowercase().orEmpty()
        when {
            FIXED_NAMES.containsMatchIn(name) -> return DeviceKind("TV / PC / speaker / appliance", DeviceCategory.FIXED)
            WEARABLE_NAMES.containsMatchIn(name) -> return DeviceKind("Watch / band / earbuds", DeviceCategory.WEARABLE)
            PHONE_NAMES.containsMatchIn(name) -> return DeviceKind("Phone", DeviceCategory.PHONE)
        }

        val services = record.serviceUuids.orEmpty() + record.serviceData?.keys.orEmpty()
        if (HEART_RATE in services) return DeviceKind("Heart-rate wearable", DeviceCategory.WEARABLE)
        if (TAGS.any { it in services }) return DeviceKind("Tracker tag / beacon", DeviceCategory.TRACKER)
        if (INPUT_DEVICE in services) return DeviceKind("Keyboard / mouse / remote", DeviceCategory.FIXED)

        if (apple != null) return appleKind(apple)
        if (mfr?.get(GARMIN) != null) return DeviceKind("Garmin watch", DeviceCategory.WEARABLE)
        if (mfr?.get(MICROSOFT) != null) return DeviceKind("Windows PC / Microsoft device", DeviceCategory.FIXED)
        if (FAST_PAIR in services) return DeviceKind("Audio accessory (Fast Pair)", DeviceCategory.WEARABLE)
        if (mfr?.get(SAMSUNG) != null) return DeviceKind("Samsung device (type unclear)", DeviceCategory.UNKNOWN)
        if (mfr?.get(GOOGLE) != null) return DeviceKind("Google device (type unclear)", DeviceCategory.UNKNOWN)
        if (mfr != null && mfr.size() > 0) {
            return DeviceKind("Device (maker ID 0x%04X)".format(mfr.keyAt(0)), DeviceCategory.UNKNOWN)
        }
        return DeviceKind("Unknown device", DeviceCategory.UNKNOWN)
    }

    /** Devices rotate packet types: keep the most useful recognised classification seen so far. */
    fun merge(previous: DeviceKind?, latest: DeviceKind): DeviceKind = when {
        previous == null -> latest
        latest.category == DeviceCategory.UNKNOWN -> previous
        previous.category == DeviceCategory.UNKNOWN -> latest
        latest.category.rank < previous.category.rank -> latest
        else -> previous
    }

    /** First byte of Apple's manufacturer data is a message type (publicly documented by researchers). */
    private fun appleKind(data: ByteArray): DeviceKind = when (data.firstOrNull()?.toInt()?.and(0xFF)) {
        // Find My "offline finding": sent by Apple devices that have no internet connection,
        // which is what an iPhone under rubble would do. AirTags send it too.
        0x12 -> DeviceKind("Apple device OFFLINE (Find My): iPhone with no signal?", DeviceCategory.PRIORITY)
        0x10 -> DeviceKind("Apple iPhone / iPad / Watch", DeviceCategory.PHONE)
        0x0C -> DeviceKind("Apple iPhone / Mac (Handoff)", DeviceCategory.PHONE)
        0x07 -> DeviceKind("Apple AirPods / Beats", DeviceCategory.WEARABLE)
        0x09 -> DeviceKind("Apple TV / Mac (AirPlay)", DeviceCategory.FIXED)
        0x02 -> DeviceKind("Fixed iBeacon", DeviceCategory.FIXED)
        else -> DeviceKind("Apple device", DeviceCategory.PHONE)
    }
}
