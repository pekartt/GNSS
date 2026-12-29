package com.gnss.ntrip.gnss

import java.io.ByteArrayOutputStream

/**
 * Representerar en komplett, kontrollsummeverifierad u-blox UBX-ram:
 *   0xB5 0x62 | class (1B) | id (1B) | length (2B LE) | payload (length B) | CK_A | CK_B
 */
data class UbxFrame(
    val msgClass: Int,
    val msgId: Int,
    val rawBytes: ByteArray
) {
    val payloadLength: Int
        get() = (rawBytes.size - 8).coerceAtLeast(0)

    val isRxmRawx: Boolean
        get() = msgClass == CLASS_RXM && msgId == ID_RXM_RAWX

    val isRxmSfrbx: Boolean
        get() = msgClass == CLASS_RXM && msgId == ID_RXM_SFRBX

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UbxFrame) return false
        return msgClass == other.msgClass &&
            msgId == other.msgId &&
            rawBytes.contentEquals(other.rawBytes)
    }

    override fun hashCode(): Int {
        var result = msgClass
        result = 31 * result + msgId
        result = 31 * result + rawBytes.contentHashCode()
        return result
    }

    companion object {
        const val SYNC_1 = 0xB5
        const val SYNC_2 = 0x62

        const val CLASS_RXM = 0x02
        const val ID_RXM_SFRBX = 0x13
        const val ID_RXM_RAWX = 0x15
    }
}

data class DemuxResult(
    val ubxFrames: List<UbxFrame>,
    val nonUbxBytes: ByteArray
)

/**
 * Separerar en blandad seriell/BLE-byteström i:
 * 1. Kompletta, Fletcher-kontrollsummeverifierade UBX-ramar (för ren .ubx-loggning)
 * 2. Övriga bytes (t.ex. NMEA-0183) som skickas vidare till NMEA-tolkaren utan störning
 *    från binära UBX-bytes (t.ex. 0x24 '$' eller 0x0A '\n' inuti payload).
 */
class UbxStreamDemuxer(
    private val maxPayloadLength: Int = DEFAULT_MAX_PAYLOAD_LENGTH
) {
    private val lock = Any()
    private var buf = ByteArray(16_384)
    private var bufLen = 0

    fun feed(bytes: ByteArray): DemuxResult {
        if (bytes.isEmpty()) return DemuxResult(emptyList(), ByteArray(0))

        synchronized(lock) {
            ensureCapacity(bufLen + bytes.size)
            System.arraycopy(bytes, 0, buf, bufLen, bytes.size)
            bufLen += bytes.size

            val frames = mutableListOf<UbxFrame>()
            val nonUbx = ByteArrayOutputStream(bytes.size)

            var i = 0
            while (i < bufLen) {
                val b0 = buf[i].toInt() and 0xFF
                if (b0 != UbxFrame.SYNC_1) {
                    nonUbx.write(b0)
                    i++
                    continue
                }

                // Behöver minst 2 bytes för att verifiera 0xB5 0x62
                if (i + 1 >= bufLen) break

                val b1 = buf[i + 1].toInt() and 0xFF
                if (b1 != UbxFrame.SYNC_2) {
                    nonUbx.write(b0)
                    i++
                    continue
                }

                // Behöver fullständigt 6-byteshuvud (sync1, sync2, class, id, lenL, lenH)
                if (i + 6 > bufLen) break

                val msgClass = buf[i + 2].toInt() and 0xFF
                val msgId = buf[i + 3].toInt() and 0xFF
                val payloadLen = (buf[i + 4].toInt() and 0xFF) or
                    ((buf[i + 5].toInt() and 0xFF) shl 8)

                if (payloadLen > maxPayloadLength) {
                    // Orimlig längd -> falsk synksekvens
                    nonUbx.write(b0)
                    i++
                    continue
                }

                val frameLen = 6 + payloadLen + 2
                if (i + frameLen > bufLen) {
                    // Vänta på fler BLE-paket innan hela ramen anlänt
                    break
                }

                if (verifyChecksum(buf, i, frameLen)) {
                    val frameBytes = buf.copyOfRange(i, i + frameLen)
                    frames.add(UbxFrame(msgClass = msgClass, msgId = msgId, rawBytes = frameBytes))
                    i += frameLen
                } else {
                    // Kontrollsumman stämde inte (t.ex. tappat BLE-paket eller falsk 0xB5 0x62)
                    nonUbx.write(b0)
                    i++
                }
            }

            // Flytta oläst svans till början av bufferten
            val remaining = bufLen - i
            if (remaining > 0 && i > 0) {
                System.arraycopy(buf, i, buf, 0, remaining)
            }
            bufLen = remaining

            return DemuxResult(
                ubxFrames = frames,
                nonUbxBytes = nonUbx.toByteArray()
            )
        }
    }

    fun clear() {
        synchronized(lock) {
            bufLen = 0
        }
    }

    private fun ensureCapacity(required: Int) {
        if (required <= buf.size) return
        var newCap = buf.size * 2
        while (newCap < required) {
            newCap *= 2
        }
        buf = buf.copyOf(newCap)
    }

    companion object {
        const val DEFAULT_MAX_PAYLOAD_LENGTH = 8192

        /**
         * Beräknar u-blox 8-bitars Fletcher-kontrollsumma (CK_A, CK_B) över angivet intervall.
         */
        fun computeChecksum(data: ByteArray, offset: Int, length: Int): Pair<Int, Int> {
            var ckA = 0
            var ckB = 0
            val end = offset + length
            for (idx in offset until end) {
                ckA = (ckA + (data[idx].toInt() and 0xFF)) and 0xFF
                ckB = (ckB + ckA) and 0xFF
            }
            return Pair(ckA, ckB)
        }

        /**
         * Verifierar kontrollsumman på en komplett UBX-ram i data[offset .. offset+frameLen-1].
         */
        fun verifyChecksum(data: ByteArray, offset: Int, frameLen: Int): Boolean {
            if (frameLen < 8 || offset < 0 || offset + frameLen > data.size) return false
            if ((data[offset].toInt() and 0xFF) != UbxFrame.SYNC_1) return false
            if ((data[offset + 1].toInt() and 0xFF) != UbxFrame.SYNC_2) return false
            val (ckA, ckB) = computeChecksum(data, offset + 2, frameLen - 4)
            val expectedA = data[offset + frameLen - 2].toInt() and 0xFF
            val expectedB = data[offset + frameLen - 1].toInt() and 0xFF
            return ckA == expectedA && ckB == expectedB
        }

        /**
         * Bygger en komplett, giltig UBX-ram med synkbytes, längd och Fletcher-kontrollsumma.
         */
        fun buildFrame(msgClass: Int, msgId: Int, payload: ByteArray): ByteArray {
            val len = payload.size
            val frame = ByteArray(6 + len + 2)
            frame[0] = UbxFrame.SYNC_1.toByte()
            frame[1] = UbxFrame.SYNC_2.toByte()
            frame[2] = (msgClass and 0xFF).toByte()
            frame[3] = (msgId and 0xFF).toByte()
            frame[4] = (len and 0xFF).toByte()
            frame[5] = ((len ushr 8) and 0xFF).toByte()
            System.arraycopy(payload, 0, frame, 6, len)
            val (ckA, ckB) = computeChecksum(frame, 2, 4 + len)
            frame[6 + len] = ckA.toByte()
            frame[7 + len] = ckB.toByte()
            return frame
        }
    }
}
