package com.gusdslara.wearphone.core

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Conexão WebSocket RFC 6455 expondo streams contínuos sobre frames binários. */
class WsConnection internal constructor(
    private val socket: Socket,
    rawIn: BufferedInputStream,
    private val rawOut: OutputStream,
    private val rawSocket: Socket = socket,
) : Closeable {
    private val outLock = Any()
    private val maskRnd = SecureRandom()
    @Volatile private var closed = false
    private val frames = AtomicInteger()

    /** Quadros recebidos, inclusive ping e pong: mostra se o servidor ainda está do outro lado. */
    val received get() = frames.get()

    fun ping() = writeFrame(OPCODE_PING, ByteArray(0), 0, 0)

    val output: OutputStream = WsOutputStream()
    val input: InputStream = WsInputStream(rawIn)

    private fun writeFrame(opcode: Int, data: ByteArray, off: Int, len: Int) {
        synchronized(outLock) {
            if (closed) throw IOException("Conexão WebSocket fechada")
            val mask = ByteArray(4)
            maskRnd.nextBytes(mask)

            val headerLen = when {
                len <= 125 -> 2
                len <= 65_535 -> 4
                else -> 10
            } + 4

            val chunkSize = minOf(len, 65_536)
            val buf = ByteArray(headerLen + chunkSize)
            buf[0] = (0x80 or (opcode and 0x0F)).toByte()
            var pos = 2
            when {
                len <= 125 -> buf[1] = (0x80 or len).toByte()
                len <= 65_535 -> {
                    buf[1] = (0x80 or 126).toByte()
                    buf[2] = (len ushr 8).toByte()
                    buf[3] = len.toByte()
                    pos = 4
                }
                else -> {
                    buf[1] = (0x80 or 127).toByte()
                    val longLen = len.toLong()
                    for (i in 0 until 8) {
                        buf[2 + i] = (longLen ushr ((7 - i) * 8)).toByte()
                    }
                    pos = 10
                }
            }
            System.arraycopy(mask, 0, buf, pos, 4)
            pos += 4

            for (i in 0 until chunkSize) {
                buf[pos + i] = (data[off + i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            rawOut.write(buf, 0, pos + chunkSize)

            var sent = chunkSize
            while (sent < len) {
                val n = minOf(len - sent, chunkSize)
                for (i in 0 until n) {
                    val idx = sent + i
                    buf[i] = (data[off + idx].toInt() xor mask[idx and 3].toInt()).toByte()
                }
                rawOut.write(buf, 0, n)
                sent += n
            }
            rawOut.flush()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        // Primeiro o TCP: fechar o TLS espera um envio preso, e um par que sumiu prende o envio por minutos.
        runCatching { rawSocket.close() }
        runCatching { socket.close() }
    }

    private inner class WsOutputStream : OutputStream() {
        override fun write(b: Int) {
            writeFrame(OPCODE_BINARY, byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (off < 0 || len < 0 || off + len > b.size) {
                throw IndexOutOfBoundsException("off=$off, len=$len, size=${b.size}")
            }
            if (len == 0) return
            writeFrame(OPCODE_BINARY, b, off, len)
        }

        override fun flush() {
            synchronized(outLock) {
                if (!closed) rawOut.flush()
            }
        }

        override fun close() {
            this@WsConnection.close()
        }
    }

    private inner class WsInputStream(private val rawIn: BufferedInputStream) : InputStream() {
        private val dataIn = DataInputStream(rawIn)
        private val frameMask = ByteArray(4)
        private val single = ByteArray(1)
        private var remaining = 0L
        private var frameMasked = false
        private var frameMaskIdx = 0
        private var eof = false

        private fun ensureDataFrame(): Boolean {
            if (eof) return false
            while (remaining == 0L) {
                val b0 = rawIn.read()
                if (b0 == -1) {
                    eof = true
                    return false
                }
                val b1 = dataIn.readUnsignedByte()
                frames.incrementAndGet()
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    len = dataIn.readUnsignedShort().toLong()
                } else if (len == 127L) {
                    len = dataIn.readLong()
                    if (len < 0L) throw IOException("Tamanho de frame inválido: $len")
                }
                if (masked) {
                    dataIn.readFully(frameMask)
                }

                when (opcode) {
                    OPCODE_CLOSE -> {
                        if (len in 1..125) {
                            dataIn.readFully(ByteArray(len.toInt()))
                        }
                        eof = true
                        return false
                    }
                    OPCODE_PING -> {
                        if (len > 125L) throw IOException("Frame Ping excede 125 bytes: $len")
                        val payload = ByteArray(len.toInt())
                        dataIn.readFully(payload)
                        if (masked) {
                            for (i in payload.indices) {
                                payload[i] = (payload[i].toInt() xor frameMask[i and 3].toInt()).toByte()
                            }
                        }
                        runCatching { writeFrame(OPCODE_PONG, payload, 0, payload.size) }
                    }
                    OPCODE_PONG -> {
                        if (len > 125L) throw IOException("Frame Pong excede 125 bytes: $len")
                        if (len > 0L) dataIn.readFully(ByteArray(len.toInt()))
                    }
                    OPCODE_BINARY, OPCODE_CONTINUATION -> {
                        if (len > 0L) {
                            remaining = len
                            frameMasked = masked
                            frameMaskIdx = 0
                            return true
                        }
                    }
                    else -> throw IOException("Opcode WebSocket não suportado: 0x${opcode.toString(16)}")
                }
            }
            return true
        }

        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n == -1) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || off + len > b.size) {
                throw IndexOutOfBoundsException("off=$off, len=$len, size=${b.size}")
            }
            if (len == 0) return 0
            if (!ensureDataFrame()) return -1

            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = rawIn.read(b, off, toRead)
            if (n == -1) {
                eof = true
                throw EOFException("Conexão WebSocket encerrada no meio do frame")
            }
            if (frameMasked) {
                for (i in 0 until n) {
                    b[off + i] = (b[off + i].toInt() xor frameMask[frameMaskIdx and 3].toInt()).toByte()
                    frameMaskIdx++
                }
            }
            remaining -= n
            return n
        }

        override fun available(): Int {
            if (eof || remaining <= 0L) return 0
            return minOf(remaining, rawIn.available().toLong()).toInt()
        }

        override fun close() {
            this@WsConnection.close()
        }
    }

    private companion object {
        const val OPCODE_CONTINUATION = 0x0
        const val OPCODE_BINARY = 0x2
        const val OPCODE_CLOSE = 0x8
        const val OPCODE_PING = 0x9
        const val OPCODE_PONG = 0xA
    }
}

/** Cliente WebSocket RFC 6455 leve usando apenas stdlib Kotlin/Java. */
object WsClient {
    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private val rnd = SecureRandom()

    fun connect(
        url: String,
        token: String? = null,
        socketFactory: SocketFactory? = null,
        connectTimeoutMs: Int = 6000,
        readTimeoutMs: Int = 30000,
        tls: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
        /** Pela rede escolhida, e não pela padrão: no relógio, a padrão pode ser o Bluetooth. */
        resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName,
        /** O socket em uso, para quem quiser desistir no meio. */
        onSocket: (Socket) -> Unit = {},
    ): WsConnection {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase() ?: throw IOException("Endereço sem wss://")
        val isWss = when (scheme) {
            "wss" -> true
            "ws" -> false
            else -> throw IOException("Scheme não suportado: $scheme")
        }
        val host = uri.host ?: throw IOException("Endereço sem servidor")
        val defaultPort = if (isWss) 443 else 80
        val port = if (uri.port != -1) uri.port else defaultPort
        val path = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        val target = "$path$query"
        val hostHeader = if (port == defaultPort) host else "$host:$port"

        val factory = socketFactory ?: SocketFactory.getDefault()
        val rawSocket = dial(factory, resolve(host), port, connectTimeoutMs, onSocket)
        var socket: Socket = rawSocket
        try {
            rawSocket.soTimeout = connectTimeoutMs
            if (isWss) {
                val sslSocket = tls.createSocket(rawSocket, host, port, true) as SSLSocket
                socket = sslSocket
                sslSocket.soTimeout = connectTimeoutMs
                // Sem isto o Java aceita o certificado de qualquer outro site, e a senha iria para ele.
                sslSocket.sslParameters = sslSocket.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                sslSocket.startHandshake()
            }
            runCatching { socket.tcpNoDelay = true }

            val keyBytes = ByteArray(16).also { rnd.nextBytes(it) }
            val secKey = Base64.getEncoder().encodeToString(keyBytes)

            val req = StringBuilder()
                .append("GET ").append(target).append(" HTTP/1.1\r\n")
                .append("Host: ").append(hostHeader).append("\r\n")
                .append("Upgrade: websocket\r\n")
                .append("Connection: Upgrade\r\n")
                .append("Sec-WebSocket-Key: ").append(secKey).append("\r\n")
                .append("Sec-WebSocket-Version: 13\r\n")
            if (!token.isNullOrEmpty()) {
                req.append("Authorization: Bearer ").append(token).append("\r\n")
            }
            req.append("\r\n")

            val rawOut = socket.getOutputStream()
            rawOut.write(req.toString().toByteArray(Charsets.US_ASCII))
            rawOut.flush()

            val rawIn = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val statusLine = readHttpLine(rawIn)
            val statusParts = statusLine.split(" ", limit = 3)
            if (statusParts.size < 2 || !statusParts[0].startsWith("HTTP/1.")) throw IOException("Resposta inesperada do servidor")

            val headers = HashMap<String, String>()
            while (true) {
                val line = readHttpLine(rawIn)
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[name] = value
                }
            }

            if (statusParts[1] != "101") {
                throw WsRefused(statusParts[1].toIntOrNull() ?: 0, headers["retry-after"]?.toIntOrNull())
            }

            val expectedAccept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1")
                    .digest((secKey + WS_GUID).toByteArray(Charsets.US_ASCII))
            )
            val actualAccept = headers["sec-websocket-accept"]
            if (actualAccept != expectedAccept) {
                throw IOException("Sec-WebSocket-Accept inválido: $actualAccept")
            }

            socket.soTimeout = readTimeoutMs
            return WsConnection(socket, rawIn, rawOut, rawSocket)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            if (socket !== rawSocket) runCatching { rawSocket.close() }
            throw t
        }
    }

    /** Tenta cada endereço do servidor: um IPv6 sem rota não pode esconder o IPv4 que funciona. */
    private fun dial(factory: SocketFactory, addresses: Array<InetAddress>, port: Int, timeoutMs: Int, onSocket: (Socket) -> Unit): Socket {
        var last: IOException? = null
        val each = if (addresses.size > 1) maxOf(2000, timeoutMs / 2) else timeoutMs
        for (a in addresses.take(4)) {
            val s = factory.createSocket()
            onSocket(s)
            try {
                s.connect(InetSocketAddress(a, port), each)
                return s
            } catch (e: IOException) {
                runCatching { s.close() }
                last = e
            }
        }
        throw last ?: IOException("Servidor sem endereço")
    }

    private fun readHttpLine(inp: InputStream): String {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = inp.read()
            if (b == -1) throw EOFException("Handshake HTTP WebSocket incompleto")
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (buf.size() >= 8192) throw IOException("Linha HTTP excede 8192 bytes")
                buf.write(b)
            }
        }
        return buf.toString(Charsets.ISO_8859_1.name())
    }
}
