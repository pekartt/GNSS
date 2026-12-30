package com.gnss.ntrip.gnss

import com.gnss.ntrip.geodesy.EcefCoordinate
import com.gnss.ntrip.geodesy.GeodeticCoordinate
import com.gnss.ntrip.geodesy.Sweref99TmConverter

/**
 * Information om referensstationen (ARP) extraherad ur RTCM 3 meddelande 1005 eller 1006.
 */
data class RtcmStationInfo(
    val stationId: Int,
    val ecef: EcefCoordinate,
    val geodetic: GeodeticCoordinate,
    val antennaHeightM: Double?
)

/**
 * Information om basstationens antenn (och ev. mottagare) extraherad ur RTCM 3 meddelande 1007, 1008 eller 1033.
 */
data class RtcmAntennaInfo(
    val stationId: Int,
    val antennaDescriptor: String,
    val setupId: Int,
    val antennaSerialNumber: String? = null,
    val receiverTypeDescriptor: String? = null
)

/**
 * Avkodat RTCM 3-paket med verifierad CRC-24Q.
 */
data class Rtcm3Message(
    val messageType: Int,
    val payloadLength: Int,
    val stationInfo: RtcmStationInfo? = null,
    val antennaInfo: RtcmAntennaInfo? = null
)

/**
 * Strömmande avkodare för RTCM 3.x-korrektionsdata från NTRIP-castern.
 * Verifierar synkbyte (0xD3), längd och CRC-24Q samt avkodar bl.a. meddelandetyp,
 * referensstationens ECEF-koordinater (1005 / 1006) och antennmodell (1007 / 1008 / 1033).
 */
class Rtcm3Parser {

    private val buffer = ArrayList<Byte>(2048)

    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size): List<Rtcm3Message> {
        for (i in offset until (offset + length)) {
            buffer.add(data[i])
        }

        val decoded = mutableListOf<Rtcm3Message>()
        var pos = 0

        while (pos < buffer.size) {
            // Hitta preamble 0xD3
            if ((buffer[pos].toInt() and 0xFF) != 0xD3) {
                pos++
                continue
            }
            if (buffer.size - pos < 6) {
                break // Vänta på mer data
            }

            val b1 = buffer[pos + 1].toInt() and 0xFF
            val b2 = buffer[pos + 2].toInt() and 0xFF
            if ((b1 and 0xFC) != 0) {
                // De 6 reserverade bitarna måste vara 0 i RTCM 3
                pos++
                continue
            }

            val payloadLen = ((b1 and 0x03) shl 8) or b2
            val totalFrameLen = 3 + payloadLen + 3 // header(3) + payload + crc24q(3)

            if (buffer.size - pos < totalFrameLen) {
                break // Hela paketet har inte kommit ännu
            }

            val frame = ByteArray(totalFrameLen)
            for (k in 0 until totalFrameLen) {
                frame[k] = buffer[pos + k]
            }

            val computedCrc = crc24q(frame, 0, 3 + payloadLen)
            val expectedCrc = ((frame[3 + payloadLen].toInt() and 0xFF) shl 16) or
                ((frame[3 + payloadLen + 1].toInt() and 0xFF) shl 8) or
                (frame[3 + payloadLen + 2].toInt() and 0xFF)

            if (computedCrc == expectedCrc && payloadLen >= 2) {
                val msgType = readUnsignedBits(frame, 24, 12).toInt()
                val stationInfo = when (msgType) {
                    1005 -> parseStationArp(frame, hasAntennaHeight = false)
                    1006 -> parseStationArp(frame, hasAntennaHeight = true)
                    else -> null
                }
                val antennaInfo = when (msgType) {
                    1007 -> parseAntennaDescriptor(frame, payloadLen, hasSerial = false, hasReceiver = false)
                    1008 -> parseAntennaDescriptor(frame, payloadLen, hasSerial = true, hasReceiver = false)
                    1033 -> parseAntennaDescriptor(frame, payloadLen, hasSerial = true, hasReceiver = true)
                    else -> null
                }
                decoded.add(Rtcm3Message(msgType, payloadLen, stationInfo, antennaInfo))
                pos += totalFrameLen
            } else {
                // Falsk synkbyte, gå fram en byte
                pos++
            }
        }

        if (pos > 0) {
            if (pos >= buffer.size) {
                buffer.clear()
            } else {
                val remaining = buffer.subList(pos, buffer.size).toList()
                buffer.clear()
                buffer.addAll(remaining)
            }
        }

        // Skydd mot obegränsad bufferttillväxt vid korrupt data
        if (buffer.size > 8192) {
            buffer.clear()
        }

        return decoded
    }

    fun reset() {
        buffer.clear()
    }

    private fun parseStationArp(frame: ByteArray, hasAntennaHeight: Boolean): RtcmStationInfo? {
        val minPayloadBytes = if (hasAntennaHeight) 21 else 19
        if (frame.size < 3 + minPayloadBytes + 3) return null

        // Payload börjar vid bit 24 (efter 3 bytes header)
        var bitPos = 24
        bitPos += 12 // Message Number (1005/1006)
        val stationId = readUnsignedBits(frame, bitPos, 12).toInt()
        bitPos += 12
        bitPos += 6 // Reserved for ITRF Realization Year
        bitPos += 4 // GPS, GLONASS, Galileo, Reference-Station indicators

        val ecefXRaw = readSignedBits(frame, bitPos, 38)
        bitPos += 38
        bitPos += 2 // Single Receiver Oscillator + Reserved
        val ecefYRaw = readSignedBits(frame, bitPos, 38)
        bitPos += 38
        bitPos += 2 // Quarter Cycle Indicator
        val ecefZRaw = readSignedBits(frame, bitPos, 38)
        bitPos += 38

        val antennaHeight = if (hasAntennaHeight) {
            readUnsignedBits(frame, bitPos, 16) * 0.0001
        } else {
            null
        }

        val ecef = EcefCoordinate(
            x = ecefXRaw * 0.0001,
            y = ecefYRaw * 0.0001,
            z = ecefZRaw * 0.0001
        )
        val geodetic = Sweref99TmConverter.ecefToGeodetic(ecef)
        return RtcmStationInfo(stationId, ecef, geodetic, antennaHeight)
    }

    /**
     * Avkodar RTCM 3 meddelande 1007 (antennbeskrivning), 1008 (+ serienummer) och 1033 (+ mottagartyp).
     * Efter 12-bitars meddelandenummer + 12-bitars stations-ID (3 bytes) är alla fält byte-justerade.
     */
    private fun parseAntennaDescriptor(
        frame: ByteArray,
        payloadLen: Int,
        hasSerial: Boolean,
        hasReceiver: Boolean
    ): RtcmAntennaInfo? {
        val payloadEnd = 3 + payloadLen
        if (payloadLen < 5 || payloadEnd > frame.size - 3) return null

        val stationId = readUnsignedBits(frame, 36, 12).toInt()
        var idx = 6 // 3 bytes RTCM-header + 3 bytes (msgType 12b + stationId 12b)

        val descLen = frame[idx].toInt() and 0xFF
        idx++
        if (descLen > 31 || idx + descLen + 1 > payloadEnd) return null
        val descriptor = String(frame, idx, descLen, Charsets.US_ASCII).trim()
        idx += descLen

        val setupId = frame[idx].toInt() and 0xFF
        idx++

        var serial: String? = null
        if (hasSerial && idx < payloadEnd) {
            val serialLen = frame[idx].toInt() and 0xFF
            idx++
            if (serialLen > 31 || idx + serialLen > payloadEnd) return null
            serial = String(frame, idx, serialLen, Charsets.US_ASCII).trim().ifEmpty { null }
            idx += serialLen
        }

        var receiver: String? = null
        if (hasReceiver && idx < payloadEnd) {
            val rcvLen = frame[idx].toInt() and 0xFF
            idx++
            if (rcvLen > 31 || idx + rcvLen > payloadEnd) return null
            receiver = String(frame, idx, rcvLen, Charsets.US_ASCII).trim().ifEmpty { null }
        }

        if (descriptor.isEmpty()) return null
        return RtcmAntennaInfo(
            stationId = stationId,
            antennaDescriptor = descriptor,
            setupId = setupId,
            antennaSerialNumber = serial,
            receiverTypeDescriptor = receiver
        )
    }

    companion object {
        private const val CRC24Q_POLY = 0x1864CFB

        fun crc24q(data: ByteArray, offset: Int, length: Int): Int {
            var crc = 0
            for (i in offset until offset + length) {
                crc = crc xor ((data[i].toInt() and 0xFF) shl 16)
                repeat(8) {
                    crc = crc shl 1
                    if ((crc and 0x1000000) != 0) {
                        crc = crc xor CRC24Q_POLY
                    }
                }
            }
            return crc and 0xFFFFFF
        }

        private fun readUnsignedBits(data: ByteArray, bitOffset: Int, bitLength: Int): Long {
            var value = 0L
            for (i in 0 until bitLength) {
                val bitIndex = bitOffset + i
                val byteIndex = bitIndex ushr 3
                val bitInByte = 7 - (bitIndex and 7)
                val bit = (data[byteIndex].toInt() ushr bitInByte) and 1
                value = (value shl 1) or bit.toLong()
            }
            return value
        }

        private fun readSignedBits(data: ByteArray, bitOffset: Int, bitLength: Int): Long {
            val unsigned = readUnsignedBits(data, bitOffset, bitLength)
            val signBit = 1L shl (bitLength - 1)
            return if ((unsigned and signBit) != 0L) {
                unsigned - (1L shl bitLength)
            } else {
                unsigned
            }
        }
    }
}
