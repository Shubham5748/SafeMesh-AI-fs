package com.safemesh.ai.data.ble

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Compact BLE SOS packet designed strictly for Android BLE legacy advertising frames (31 bytes max).
 *
 * BLE Legacy Advertising Frame Overhead Breakdown:
 *  - Total legacy advertising PDU capacity: 31 bytes
 *  - Flags AD structure: 3 bytes (Length: 0x02, Type: 0x01, Value: 0x06)
 *  - Manufacturer Data AD structure header: 2 bytes (Length: 1B, AD Type: 0xFF)
 *  - Manufacturer Company Identifier: 2 bytes (0xFFFE)
 *  - Total system & protocol overhead = 3 + 2 + 2 = 7 bytes
 *  - Maximum safe manufacturer payload = 31 - 7 = 24 bytes
 *
 * SafeMesh Compact Packet Layout (Binary structure):
 *  Offset [0..1]  : Magic Bytes (0x53, 0x4D = 'S', 'M' for SafeMesh) -> 2 bytes
 *  Offset [2]     : Protocol Version (0x01)                           -> 1 byte
 *  Offset [3..6]  : Packet ID (32-bit signed Int, deduplication key)   -> 4 bytes
 *  Offset [7]     : Hop Count (0..3, max MAX_HOPS)                    -> 1 byte
 *  Offset [8]     : Flags (Bit 0: SOS Active, Bit 1: GPS Present)     -> 1 byte
 *  Offset [9..12] : Timestamp (Unix epoch seconds, 32-bit uint)       -> 4 bytes
 *  Total Base Payload Size = 13 bytes (20 bytes total in BLE frame, leaving 11 bytes headroom)
 *
 * Optional GPS Extension (Only present when Flag bit 1 is set):
 *  Offset [13..16]: Latitude (Int: latitude * 1e5)                    -> 4 bytes
 *  Offset [17..20]: Longitude (Int: longitude * 1e5)                  -> 4 bytes
 *  Total GPS Payload Size = 21 bytes (28 bytes total in BLE frame, leaving 3 bytes headroom)
 *
 * Privacy Guarantees:
 *  - NO username, username hashes, phone numbers, contacts, or personal identifiers.
 *  - GPS is omitted by default and included only when explicitly consented.
 */
data class SosPacket(
    val packetId: Int,
    val hopCount: Int,
    val isSosActive: Boolean,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val timestampSeconds: Long = System.currentTimeMillis() / 1000L
) {
    companion object {
        const val MAGIC_BYTE_0: Byte = 0x53.toByte() // 'S'
        const val MAGIC_BYTE_1: Byte = 0x4D.toByte() // 'M'
        const val PROTOCOL_VERSION: Byte = 0x01
        const val MANUFACTURER_ID: Int = 0xFFFE // Test / Reserved company identifier

        // Packet size constants
        const val BASE_PAYLOAD_SIZE: Int = 13
        const val GPS_PAYLOAD_SIZE: Int = 21
        const val MAX_MANUFACTURER_PAYLOAD_SIZE: Int = 24
        const val MAX_LEGACY_PDU_SIZE: Int = 31

        const val MAX_HOPS: Int = 3
        const val PACKET_TTL_SECONDS: Long = 300L // 5 minutes

        const val FLAG_SOS_ACTIVE: Int = 0x01
        const val FLAG_GPS_PRESENT: Int = 0x02

        /**
         * Create a new originating SOS packet.
         * By default, hasGps is false to ensure minimum advertisement size (13 bytes).
         * No personal information is ever included.
         */
        fun create(
            hasGps: Boolean = false,
            latitude: Double? = null,
            longitude: Double? = null
        ): SosPacket {
            val includeGps = hasGps && latitude != null && longitude != null
            return SosPacket(
                packetId = (Math.random() * Int.MAX_VALUE).toInt(),
                hopCount = 0,
                isSosActive = true,
                latitude = if (includeGps) latitude else null,
                longitude = if (includeGps) longitude else null,
                timestampSeconds = System.currentTimeMillis() / 1000L
            )
        }

        /**
         * Decode manufacturer data ByteArray to SosPacket.
         * Returns null if the data is not a valid SafeMesh packet.
         */
        fun decode(data: ByteArray): SosPacket? {
            if (data.size < BASE_PAYLOAD_SIZE) return null
            if (data[0] != MAGIC_BYTE_0 || data[1] != MAGIC_BYTE_1) return null
            if (data[2] != PROTOCOL_VERSION) return null

            return try {
                val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
                buf.position(3) // skip magic (2) + version (1)

                val packetId = buf.int
                val hopCount = buf.get().toInt() and 0xFF
                val flags = buf.get().toInt() and 0xFF
                val isSosActive = (flags and FLAG_SOS_ACTIVE) != 0
                val hasGps = (flags and FLAG_GPS_PRESENT) != 0
                val timestamp = buf.int.toLong() and 0xFFFFFFFFL

                var lat: Double? = null
                var lon: Double? = null
                if (hasGps && data.size >= GPS_PAYLOAD_SIZE) {
                    val latInt = buf.int
                    val lonInt = buf.int
                    lat = latInt / 1e5
                    lon = lonInt / 1e5
                }

                SosPacket(
                    packetId = packetId,
                    hopCount = hopCount,
                    isSosActive = isSosActive,
                    latitude = lat,
                    longitude = lon,
                    timestampSeconds = timestamp
                )
            } catch (e: Exception) {
                null
            }
        }
    }

    /**
     * Encode this packet into a compact binary ByteArray.
     * Returns 13 bytes if no GPS, or 21 bytes if GPS is included.
     * Both are guaranteed to be <= 24 bytes (legacy BLE limit).
     */
    fun encode(): ByteArray {
        val hasGps = isSosActive && latitude != null && longitude != null
        val payloadSize = if (hasGps) GPS_PAYLOAD_SIZE else BASE_PAYLOAD_SIZE
        val buf = ByteBuffer.allocate(payloadSize).order(ByteOrder.BIG_ENDIAN)

        val flags = (if (isSosActive) FLAG_SOS_ACTIVE else 0) or
                    (if (hasGps) FLAG_GPS_PRESENT else 0)

        buf.put(MAGIC_BYTE_0)
        buf.put(MAGIC_BYTE_1)
        buf.put(PROTOCOL_VERSION)
        buf.putInt(packetId)
        buf.put(hopCount.toByte())
        buf.put(flags.toByte())
        buf.putInt(timestampSeconds.toInt())

        if (hasGps) {
            buf.putInt(((latitude ?: 0.0) * 1e5).toInt())
            buf.putInt(((longitude ?: 0.0) * 1e5).toInt())
        }

        return buf.array()
    }

    /**
     * Returns true if the packet has expired.
     * Validates against positive age (> TTL) and clock skew tolerance.
     */
    fun isExpired(): Boolean {
        val nowSeconds = System.currentTimeMillis() / 1000L
        val age = nowSeconds - timestampSeconds
        return age > PACKET_TTL_SECONDS || age < -60L
    }

    /** Create a relay copy with hop count incremented by 1. */
    fun withIncrementedHop(): SosPacket = copy(hopCount = hopCount + 1)

    override fun toString(): String {
        val gpsStr = if (latitude != null && longitude != null) "GPS($latitude, $longitude)" else "No GPS"
        val payloadBytes = if (latitude != null && longitude != null) GPS_PAYLOAD_SIZE else BASE_PAYLOAD_SIZE
        return "SosPacket(id=${packetId.toUInt()}, hop=$hopCount, sos=$isSosActive, $gpsStr, len=${payloadBytes}B, ts=$timestampSeconds)"
    }
}

/** Represents a received and relayed hop event for display in the UI */
data class HopEvent(
    val packetId: Int,
    val hopCount: Int,
    val hasGps: Boolean,
    val receivedAtMs: Long = System.currentTimeMillis()
) {
    fun displayLabel(): String {
        val seconds = (System.currentTimeMillis() - receivedAtMs) / 1000
        return "SOS relay received — hop $hopCount of ${SosPacket.MAX_HOPS} (${seconds}s ago)"
    }
}
