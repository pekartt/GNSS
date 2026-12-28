package com.gnss.ntrip.ntrip

import android.util.Base64
import com.gnss.ntrip.data.NtripSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * NTRIP-klient (stödjer NTRIP v1 och v2 inkl. chunked transfer encoding).
 * - Hämtar Sourcetable (lista över tillgängliga stationer / mountpoints)
 * - Ansluter till vald mountpoint, skickar NMEA GGA-strängar och tar emot RTCM-korrektionsdata
 */
class NtripClient(private val scope: CoroutineScope) {

    interface Listener {
        fun onConnected(mountpoint: String, protocolInfo: String)
        fun onRtcmDataReceived(data: ByteArray)
        fun onDisconnected(reason: String)
        fun onError(message: String)
    }

    @Volatile
    var isConnected: Boolean = false
        private set

    private var connectionJob: Job? = null
    private var socket: Socket? = null
    private var outputStream: OutputStream? = null
    private val writeLock = Any()

    /**
     * Hämtar lista över tillgängliga stationer (mountpoints) från NTRIP-casterns Sourcetable.
     */
    suspend fun fetchSourcetable(
        host: String,
        port: Int,
        username: String = "",
        password: String = ""
    ): Result<List<NtripMountpoint>> = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Ange adress till NTRIP-caster."))
        }
        if (port !in 1..65535) {
            return@withContext Result.failure(IllegalArgumentException("Ogiltig port: $port"))
        }

        var sock: Socket? = null
        try {
            sock = Socket()
            sock.connect(InetSocketAddress(cleanHost, port), CONNECT_TIMEOUT_MS)
            sock.soTimeout = SOURCETABLE_TIMEOUT_MS

            val req = buildString {
                append("GET / HTTP/1.0\r\n")
                append("Host: ").append(cleanHost).append(":").append(port).append("\r\n")
                append("Ntrip-Version: Ntrip/2.0\r\n")
                append("User-Agent: NTRIP GnssNtripApp/1.0\r\n")
                if (username.isNotBlank()) {
                    append("Authorization: Basic ").append(encodeBasicAuth(username, password)).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }

            sock.getOutputStream().apply {
                write(req.toByteArray(Charsets.US_ASCII))
                flush()
            }

            val input = sock.getInputStream()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                val n = try {
                    input.read(buf)
                } catch (_: java.net.SocketTimeoutException) {
                    break
                }
                if (n <= 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_SOURCETABLE_BYTES) break
                val preview = out.toString(Charsets.ISO_8859_1.name())
                if (preview.contains("ENDSOURCETABLE")) break
            }

            val raw = out.toString(Charsets.ISO_8859_1.name())
            val stations = SourcetableParser.parse(raw)
            if (stations.isEmpty()) {
                Result.failure(IllegalStateException("Inga stationer hittades i Sourcetable från $cleanHost:$port."))
            } else {
                Result.success(stations)
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Ansluter till NTRIP-castern och börjar strömma RTCM-data från vald station.
     */
    fun connect(settings: NtripSettings, initialGga: String?, listener: Listener) {
        disconnect(notifyListener = false)

        val host = settings.casterHost.trim()
        val mountpoint = settings.mountpoint.trim().removePrefix("/")
        if (host.isEmpty() || settings.port !in 1..65535 || mountpoint.isEmpty()) {
            listener.onError("Ofullständiga NTRIP-inställningar. Öppna Inställningar och välj caster, port och station.")
            return
        }

        connectionJob = scope.launch(Dispatchers.IO) {
            var localSocket: Socket? = null
            try {
                localSocket = Socket()
                localSocket.tcpNoDelay = true
                localSocket.connect(InetSocketAddress(host, settings.port), CONNECT_TIMEOUT_MS)
                localSocket.soTimeout = STREAM_READ_TIMEOUT_MS
                socket = localSocket

                val out = localSocket.getOutputStream()
                synchronized(writeLock) {
                    outputStream = out
                }

                val request = buildString {
                    append("GET /").append(mountpoint).append(" HTTP/1.1\r\n")
                    append("Host: ").append(host).append(":").append(settings.port).append("\r\n")
                    append("Ntrip-Version: Ntrip/2.0\r\n")
                    append("User-Agent: NTRIP GnssNtripApp/1.0\r\n")
                    if (settings.username.isNotBlank()) {
                        append("Authorization: Basic ")
                            .append(encodeBasicAuth(settings.username, settings.password))
                            .append("\r\n")
                    }
                    if (!initialGga.isNullOrBlank()) {
                        append("Ntrip-GGA: ").append(initialGga.trim()).append("\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }

                synchronized(writeLock) {
                    out.write(request.toByteArray(Charsets.US_ASCII))
                    out.flush()
                }

                val input = localSocket.getInputStream()
                val headerText = readHttpHeaders(input)
                    ?: throw IllegalStateException("Ingen svarsheader mottogs från NTRIP-castern.")

                val headerLines = headerText.split("\r\n")
                val statusLine = headerLines.firstOrNull().orEmpty().trim()
                val isOk = statusLine.contains("200 OK", ignoreCase = true) &&
                    !statusLine.startsWith("SOURCETABLE", ignoreCase = true)

                if (!isOk) {
                    val reason = when {
                        statusLine.contains("401") -> "Autentisering misslyckades (401). Kontrollera användarnamn och lösenord."
                        statusLine.startsWith("SOURCETABLE", ignoreCase = true) ->
                            "Stationen '$mountpoint' finns inte på castern."
                        else -> "NTRIP-castern svarade: $statusLine"
                    }
                    throw IllegalStateException(reason)
                }

                val isChunked = headerLines.any {
                    it.startsWith("Transfer-Encoding:", ignoreCase = true) &&
                        it.contains("chunked", ignoreCase = true)
                }

                isConnected = true
                listener.onConnected(
                    mountpoint,
                    if (isChunked) "NTRIP v2 (chunked)" else "NTRIP (${statusLine.substringBefore(' ')})"
                )

                // Skicka initial GGA direkt på strömmen (krävs för många NTRIP v1 VRS-castrar)
                if (!initialGga.isNullOrBlank()) {
                    sendGga(initialGga)
                }

                if (isChunked) {
                    readChunkedStream(input, listener)
                } else {
                    readRawStream(input, listener)
                }

                if (isActive && isConnected) {
                    isConnected = false
                    listener.onDisconnected("NTRIP-anslutningen avslutades av servern.")
                }
            } catch (e: Exception) {
                val wasRunning = isActive
                isConnected = false
                if (wasRunning) {
                    listener.onError(e.message ?: "NTRIP-anslutningsfel.")
                }
            } finally {
                synchronized(writeLock) {
                    outputStream = null
                }
                try {
                    localSocket?.close()
                } catch (_: Exception) {
                }
                if (socket === localSocket) {
                    socket = null
                }
                isConnected = false
            }
        }
    }

    /**
     * Skickar en NMEA GGA-sträng till NTRIP-castern (för VRS / nätverks-RTK som SWEPOS).
     */
    fun sendGga(ggaSentence: String) {
        if (!isConnected) return
        val clean = ggaSentence.trim()
        if (clean.isEmpty()) return
        val payload = (clean + "\r\n").toByteArray(Charsets.US_ASCII)
        scope.launch(Dispatchers.IO) {
            synchronized(writeLock) {
                try {
                    outputStream?.let { out ->
                        out.write(payload)
                        out.flush()
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    fun disconnect(notifyListener: Boolean = false, listener: Listener? = null) {
        isConnected = false
        connectionJob?.cancel()
        connectionJob = null
        synchronized(writeLock) {
            outputStream = null
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        if (notifyListener) {
            listener?.onDisconnected("NTRIP frånkopplad.")
        }
    }

    private fun readRawStream(input: InputStream, listener: Listener) {
        val buf = ByteArray(2048)
        while (isConnected) {
            val read = try {
                input.read(buf)
            } catch (_: java.net.SocketTimeoutException) {
                continue
            }
            if (read < 0) break
            if (read > 0) {
                listener.onRtcmDataReceived(buf.copyOf(read))
            }
        }
    }

    private fun readChunkedStream(input: InputStream, listener: Listener) {
        while (isConnected) {
            val sizeLine = readAsciiLine(input) ?: break
            val cleanSize = sizeLine.substringBefore(';').trim()
            if (cleanSize.isEmpty()) continue
            val chunkSize = cleanSize.toIntOrNull(16)
                ?: throw IllegalStateException("Ogiltig NTRIP v2 chunk-storlek: $cleanSize")
            if (chunkSize == 0) break

            val chunk = ByteArray(chunkSize)
            var offset = 0
            while (offset < chunkSize && isConnected) {
                val n = try {
                    input.read(chunk, offset, chunkSize - offset)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                if (n < 0) return
                offset += n
            }
            if (offset == chunkSize) {
                listener.onRtcmDataReceived(chunk)
            }
            // Läs avslutande CRLF efter chunken
            readAsciiLine(input)
        }
    }

    /**
     * Läser HTTP/ICY-headers byte-för-byte fram till \r\n\r\n (eller \r\n för ICY 200 OK utan headers)
     * utan att buffra förbi binär RTCM-data.
     */
    private fun readHttpHeaders(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        var firstLineRead = false
        var firstLine = ""
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0

        while (baos.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) {
                return if (baos.size() > 0) baos.toString(Charsets.ISO_8859_1.name()) else null
            }
            baos.write(b)

            if (!firstLineRead && prev1 == '\r'.code && b == '\n'.code) {
                firstLineRead = true
                firstLine = baos.toString(Charsets.ISO_8859_1.name()).trim()
            }

            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                return baos.toString(Charsets.ISO_8859_1.name())
            }

            // Vissa NTRIP v1-castrar skickar enbart "ICY 200 OK\r\n" följt direkt av 0xD3 (RTCM 3)
            if (firstLineRead && firstLine.startsWith("ICY 200", ignoreCase = true) &&
                baos.size() == firstLine.length + 2
            ) {
                // Kontrollera om castern skickar en tom rad till (\r\n) eller direkt binärdata
                if (input.available() == 0) {
                    // Vänta kort eller fortsätt tills \r\n\r\n (standard NTRIP v1 har \r\n\r\n)
                }
            }

            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        return baos.toString(Charsets.ISO_8859_1.name())
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = try {
                input.read()
            } catch (_: java.net.SocketTimeoutException) {
                if (!isConnected) return null
                continue
            }
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > 1024) return sb.toString()
        }
    }

    private fun encodeBasicAuth(username: String, password: String): String {
        val raw = "$username:$password".toByteArray(Charsets.UTF_8)
        return Base64.encodeToString(raw, Base64.NO_WRAP)
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val SOURCETABLE_TIMEOUT_MS = 8_000
        private const val STREAM_READ_TIMEOUT_MS = 10_000
        private const val MAX_SOURCETABLE_BYTES = 2 * 1024 * 1024
        private const val MAX_HEADER_BYTES = 16 * 1024
    }
}
