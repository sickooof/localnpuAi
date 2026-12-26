package com.orailnoor.privatelm.npu

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.URL

/**
 * Ported from Nightmare Mobile (`UnixHttpConnection.kt`): HTTP/1.1 over abstract-namespace
 * Unix socket so firewalls or mobile data restrictions never block loopback 127.0.0.1.
 */
internal class UnixHttpConnection(url: URL, private val socketName: String) : HttpURLConnection(url) {

    private var body: ByteArrayOutputStream? = null
    private var socket: LocalSocket? = null
    private var statusLine: String? = null
    private var code = -1
    private val heads = LinkedHashMap<String, String>()
    private var stream: InputStream? = null

    @Volatile
    private var closed = false

    override fun connect() = Unit

    override fun usingProxy() = false

    override fun getOutputStream(): OutputStream {
        if (!doOutput) throw ProtocolException("doOutput is false")
        return body ?: ByteArrayOutputStream().also { body = it }
    }

    override fun getResponseCode(): Int {
        exchange()
        return code
    }

    override fun getInputStream(): InputStream {
        exchange()
        if (code >= 400) throw FileNotFoundException("HTTP $code for ${url.file}")
        return stream!!
    }

    override fun getErrorStream(): InputStream? = if (statusLine != null && code >= 400) stream else null

    override fun getHeaderFields(): Map<String?, List<String>> {
        exchange()
        return LinkedHashMap<String?, List<String>>().apply {
            put(null, listOf(statusLine.orEmpty()))
            heads.forEach { (k, v) -> put(k, listOf(v)) }
        }
    }

    override fun getHeaderField(name: String?): String? {
        exchange()
        return if (name == null) statusLine else heads.entries.firstOrNull { it.key.equals(name, true) }?.value
    }

    override fun disconnect() {
        closed = true
        socket?.let { s ->
            runCatching { s.shutdownInput() }
            runCatching { s.shutdownOutput() }
            runCatching { s.close() }
        }
    }

    private fun exchange() {
        if (statusLine != null) return
        if (closed) throw IOException("Socket closed")
        val props = requestProperties
        val s = LocalSocket()
        socket = s
        try {
            s.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
        } catch (e: IOException) {
            throw java.net.ConnectException("failed to connect to @$socketName: ${e.message}")
        }
        connected = true
        try {
            s.soTimeout = readTimeout
            val out = s.outputStream
            val path = url.file.ifEmpty { "/" }
            val req = StringBuilder()
                .append(requestMethod).append(' ').append(path).append(" HTTP/1.1\r\n")
                .append("Host: ").append(url.host).append(':').append(url.port).append("\r\n")
                .append("Connection: close\r\n")
            val payload = body?.toByteArray()
            for ((k, vs) in props) {
                if (k == null) continue
                if (k.equals("Host", true) || k.equals("Connection", true) || k.equals("Content-Length", true)) continue
                for (v in vs) req.append(k).append(": ").append(v).append("\r\n")
            }
            if (payload != null) {
                req.append("Content-Length: ").append(payload.size).append("\r\n")
            }
            req.append("\r\n")
            out.write(req.toString().toByteArray(Charsets.US_ASCII))
            if (payload != null) out.write(payload)
            out.flush()

            val input = BufferedInputStream(s.inputStream)
            statusLine = readHeaderLine(input)
                ?: throw IOException("unexpected end of stream from @$socketName")
            val statusParts = statusLine!!.split(' ', limit = 3)
            code = statusParts.getOrNull(1)?.toIntOrNull()
                ?: throw IOException("malformed HTTP status line: $statusLine")

            while (true) {
                val line = readHeaderLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim()
                    val value = line.substring(colon + 1).trim()
                    heads[key] = value
                }
            }
            val te = heads.entries.firstOrNull { it.key.equals("Transfer-Encoding", true) }?.value
            stream = if (te != null && te.contains("chunked", true)) {
                ChunkedInputStream(input)
            } else {
                input
            }
        } catch (e: SocketTimeoutException) {
            runCatching { s.close() }
            throw e
        } catch (e: IOException) {
            runCatching { s.close() }
            throw e
        }
    }

    private fun readHeaderLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (buf.size() == 0) null else buf.toString("US-ASCII")
            }
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.US_ASCII)
            }
            buf.write(b)
        }
    }

    private class ChunkedInputStream(private val input: BufferedInputStream) : InputStream() {
        private var remaining = 0
        private var eof = false

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n < 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (eof || len == 0) return if (eof) -1 else 0
            if (remaining <= 0) {
                val sizeLine = readLineAscii() ?: run { eof = true; return -1 }
                val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                    ?: throw IOException("Invalid chunk size: $sizeLine")
                if (chunkSize == 0) {
                    eof = true
                    while (true) {
                        val trailer = readLineAscii()
                        if (trailer.isNullOrEmpty()) break
                    }
                    return -1
                }
                remaining = chunkSize
            }
            val toRead = minOf(len, remaining)
            val n = input.read(b, off, toRead)
            if (n < 0) {
                eof = true
                return -1
            }
            remaining -= n
            if (remaining == 0) {
                readLineAscii() // consume trailing CRLF after chunk payload
            }
            return n
        }

        private fun readLineAscii(): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val ch = input.read()
                if (ch < 0) return if (buf.size() == 0) null else buf.toString("US-ASCII")
                if (ch == '\n'.code) {
                    val bytes = buf.toByteArray()
                    val end = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                    return String(bytes, 0, end, Charsets.US_ASCII)
                }
                buf.write(ch)
            }
        }
    }
}
