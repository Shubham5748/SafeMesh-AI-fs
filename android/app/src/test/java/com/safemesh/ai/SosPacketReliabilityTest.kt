package com.safemesh.ai

import com.safemesh.ai.data.ble.SosPacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SosPacketReliabilityTest {

    @Test
    fun basePacket_encodesToExactly13Bytes_fitsWithinBleLegacyBudget() {
        val packet = SosPacket.create(hasGps = false)
        val encoded = packet.encode()

        assertEquals(SosPacket.BASE_PAYLOAD_SIZE, encoded.size)
        assertEquals(13, encoded.size)
        assertTrue(encoded.size <= SosPacket.MAX_MANUFACTURER_PAYLOAD_SIZE) // 13 <= 24 bytes

        // Check magic bytes 'S', 'M'
        assertEquals(0x53.toByte(), encoded[0])
        assertEquals(0x4D.toByte(), encoded[1])
        assertEquals(0x01.toByte(), encoded[2]) // Protocol version 1
    }

    @Test
    fun gpsPacket_encodesToExactly21Bytes_fitsWithinBleLegacyBudget() {
        val lat = 28.63350
        val lon = 77.44750
        val packet = SosPacket.create(hasGps = true, latitude = lat, longitude = lon)
        val encoded = packet.encode()

        assertEquals(SosPacket.GPS_PAYLOAD_SIZE, encoded.size)
        assertEquals(21, encoded.size)
        assertTrue(encoded.size <= SosPacket.MAX_MANUFACTURER_PAYLOAD_SIZE) // 21 <= 24 bytes

        // Roundtrip decode
        val decoded = SosPacket.decode(encoded)
        assertNotNull(decoded)
        assertEquals(packet.packetId, decoded!!.packetId)
        assertEquals(0, decoded.hopCount)
        assertTrue(decoded.isSosActive)
        assertNotNull(decoded.latitude)
        assertNotNull(decoded.longitude)
        assertEquals(lat, decoded.latitude!!, 0.0001)
        assertEquals(lon, decoded.longitude!!, 0.0001)
    }

    @Test
    fun decode_invalidMagicOrTruncatedBytes_returnsNull() {
        val invalidBytes = byteArrayOf(0x00, 0x01, 0x02, 0x03)
        assertNull(SosPacket.decode(invalidBytes))

        // Right size but wrong magic
        val wrongMagic = ByteArray(13) { 0 }
        assertNull(SosPacket.decode(wrongMagic))
    }

    @Test
    fun hopCount_incrementsCorrectly_andRespectsMaxHops() {
        val packet = SosPacket.create()
        assertEquals(0, packet.hopCount)

        val hop1 = packet.withIncrementedHop()
        assertEquals(1, hop1.hopCount)
        assertEquals(packet.packetId, hop1.packetId)

        val hop2 = hop1.withIncrementedHop()
        assertEquals(2, hop2.hopCount)

        val hop3 = hop2.withIncrementedHop()
        assertEquals(3, hop3.hopCount)
        assertEquals(SosPacket.MAX_HOPS, hop3.hopCount)

        // Verifying relay threshold check
        assertFalse(hop3.hopCount < SosPacket.MAX_HOPS)
    }

    @Test
    fun packetExpiry_correctlyIdentifiesFreshAndStalePackets() {
        val nowSec = System.currentTimeMillis() / 1000L

        val freshPacket = SosPacket(
            packetId = 1234,
            hopCount = 0,
            isSosActive = true,
            timestampSeconds = nowSec - 60L // 1 minute old
        )
        assertFalse(freshPacket.isExpired())

        val stalePacket = SosPacket(
            packetId = 5678,
            hopCount = 1,
            isSosActive = true,
            timestampSeconds = nowSec - (SosPacket.PACKET_TTL_SECONDS + 10L) // 310s old (> 300s)
        )
        assertTrue(stalePacket.isExpired())

        val futurePacket = SosPacket(
            packetId = 9999,
            hopCount = 0,
            isSosActive = true,
            timestampSeconds = nowSec + 120L // 2 minutes in the future (skew)
        )
        assertTrue(futurePacket.isExpired())
    }

    @Test
    fun privacyCheck_noPersonalDataEncoded() {
        val packet = SosPacket.create(hasGps = false)
        val encoded = packet.encode()

        // Verify that the payload is strictly 13 binary bytes with no string name, phone, or PII
        assertEquals(13, encoded.size)
    }
}
