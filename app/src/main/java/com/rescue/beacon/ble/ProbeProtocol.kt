package com.rescue.beacon.ble

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID
import kotlin.math.abs

/**
 * Signed probe command written by the Rescuer to the Survivor's GATT server.
 *
 * Packet layout (≈ 80 bytes):
 *   [0]      command   0x00 = STOP, 0x01 = HAIL (3 s on / 5 s off), 0x02 = CONTINUOUS,
 *                      0x03 = FOUND (stop alarm + shut beacon down)
 *   [1..8]   timestamp Unix epoch milliseconds, big-endian
 *   [9..]    ECDSA P-256 / SHA-256 signature (DER) over bytes [0..8]
 *
 * The packet is larger than the default 20-byte BLE write, so the Rescuer requests a
 * bigger MTU, and the Survivor also accepts Android's automatic "long write" (prepared writes).
 */
object ProbeProtocol {
    val SERVICE_UUID: UUID = BleProtocol.SERVICE_UUID
    val PROBE_CHAR_UUID: UUID = UUID.fromString("5a7e0002-3c1d-4b8e-9f2a-0e5c1d0a5051")

    const val CMD_STOP: Byte = 0x00
    const val CMD_HAIL: Byte = 0x01
    const val CMD_CONTINUOUS: Byte = 0x02
    /** Survivor has been found: stop alarm, shut the beacon down to save battery. */
    const val CMD_FOUND: Byte = 0x03

    const val HEADER_SIZE = 9
    const val MAX_PACKET_SIZE = 512
    const val MAX_CLOCK_SKEW_MS = 5 * 60 * 1000L

    // ATT application error codes (0x80–0x9F) sent back to the Rescuer on rejection.
    const val ERR_MALFORMED = 0x80
    const val ERR_BAD_SIGNATURE = 0x81
    const val ERR_STALE_TIMESTAMP = 0x82
    const val ERR_REPLAY = 0x83
    const val ERR_UNKNOWN_COMMAND = 0x84

    fun commandName(cmd: Byte): String = when (cmd) {
        CMD_STOP -> "STOP"
        CMD_HAIL -> "HAIL"
        CMD_CONTINUOUS -> "CONTINUOUS"
        CMD_FOUND -> "FOUND"
        else -> "UNKNOWN(0x%02X)".format(cmd.toInt() and 0xFF)
    }

    fun errorName(code: Int): String = when (code) {
        0 -> "ACCEPTED"
        ERR_MALFORMED -> "MALFORMED PACKET"
        ERR_BAD_SIGNATURE -> "INVALID SIGNATURE"
        ERR_STALE_TIMESTAMP -> "TIMESTAMP OUTSIDE ±5 MIN"
        ERR_REPLAY -> "REPLAYED COMMAND"
        ERR_UNKNOWN_COMMAND -> "UNKNOWN COMMAND"
        133 -> "GATT ERROR 133"
        else -> "GATT STATUS $code"
    }
}

/**
 * PROTOTYPE KEYS. In a real deployment the private key would live only on rescue-team
 * devices (ideally in the Android Keystore), never inside the survivor app.
 */
object ProbeCrypto {
    private const val RESCUER_PUBLIC_KEY_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEHfORJQYebiPEN6Vq/3Xz3ZoAXJiCZZsVEKH91AKpnAFju2cy5r14Ly17kkw3P39Dkz59T+9q6gow3m/AJT7U3Q=="
    private const val RESCUER_PRIVATE_KEY_B64 =
        "MEECAQAwEwYHKoZIzj0CAQYIKoZIzj0DAQcEJzAlAgEBBCCKJk3h1EbVlGtXkGZaQ96FQ9kYFfXrD290BFTq9vUh3A=="

    private const val SIG_ALG = "SHA256withECDSA"

    val trustedPublicKey: PublicKey by lazy {
        KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(RESCUER_PUBLIC_KEY_B64)))
    }

    val rescuerPrivateKey: PrivateKey by lazy {
        KeyFactory.getInstance("EC")
            .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(RESCUER_PRIVATE_KEY_B64)))
    }

    /** A random key the survivor does NOT trust — used for the "unauthorized probe" demo. */
    val attackerPrivateKey: PrivateKey by lazy {
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair().private
    }

    fun buildPacket(cmd: Byte, timestampMs: Long, key: PrivateKey): ByteArray {
        val header = ByteBuffer.allocate(ProbeProtocol.HEADER_SIZE).put(cmd).putLong(timestampMs).array()
        val sig = Signature.getInstance(SIG_ALG).run {
            initSign(key); update(header); sign()
        }
        return header + sig
    }

    data class Parsed(val cmd: Byte, val timestampMs: Long)

    /**
     * Verifies a probe packet. Returns the parsed command, or an ATT error code.
     * [lastAcceptedTs] blocks replays of a captured packet inside the ±5 min window.
     */
    fun verify(packet: ByteArray, nowMs: Long, lastAcceptedTs: Long): Result {
        if (packet.size <= ProbeProtocol.HEADER_SIZE + 8 || packet.size > ProbeProtocol.MAX_PACKET_SIZE) {
            return Result.Rejected(ProbeProtocol.ERR_MALFORMED)
        }
        val header = packet.copyOfRange(0, ProbeProtocol.HEADER_SIZE)
        val sig = packet.copyOfRange(ProbeProtocol.HEADER_SIZE, packet.size)
        val ok = try {
            Signature.getInstance(SIG_ALG).run {
                initVerify(trustedPublicKey); update(header); verify(sig)
            }
        } catch (e: Exception) {
            false
        }
        if (!ok) return Result.Rejected(ProbeProtocol.ERR_BAD_SIGNATURE)

        val buf = ByteBuffer.wrap(header)
        val cmd = buf.get()
        val ts = buf.getLong()
        if (abs(nowMs - ts) > ProbeProtocol.MAX_CLOCK_SKEW_MS) return Result.Rejected(ProbeProtocol.ERR_STALE_TIMESTAMP)
        if (ts <= lastAcceptedTs) return Result.Rejected(ProbeProtocol.ERR_REPLAY)
        val known = listOf(
            ProbeProtocol.CMD_STOP, ProbeProtocol.CMD_HAIL, ProbeProtocol.CMD_CONTINUOUS, ProbeProtocol.CMD_FOUND,
        )
        if (cmd !in known) {
            return Result.Rejected(ProbeProtocol.ERR_UNKNOWN_COMMAND)
        }
        return Result.Accepted(Parsed(cmd, ts))
    }

    sealed interface Result {
        data class Accepted(val parsed: Parsed) : Result
        data class Rejected(val errorCode: Int) : Result
    }
}
