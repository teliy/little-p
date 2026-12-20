package org.littlep.proxy

import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/**
 * Tiny SOCKS5 client used to make plain HTTP requests through the local tor
 * SOCKS port (used to look up the exit node IP / country / ISP via ip-api.com).
 * DNS is resolved by the exit node (domain sent via ATYP=0x03).
 */
object SocksHttpClient {

    fun get(url: String, socksPort: Int, timeoutMs: Int = 20_000): String {
        val uri = URI(url)
        val host = requireNotNull(uri.host) { "no host in URL" }
        val port = if (uri.port > 0) uri.port else 80
        val path = (if (uri.path.isNullOrBlank()) "/" else uri.path) +
                (if (uri.rawQuery != null) "?" + uri.rawQuery else "")

        Socket().use { sock ->
            sock.connect(InetSocketAddress("127.0.0.1", socksPort), timeoutMs)
            sock.soTimeout = timeoutMs
            val out = sock.getOutputStream()
            val input = sock.getInputStream()

            // SOCKS5 greeting: no authentication
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greet = ByteArray(2)
            readFully(input, greet)
            if (greet[0] != 0x05.toByte() || greet[1] != 0x00.toByte()) {
                throw IOException("SOCKS5 handshake failed")
            }

            // CONNECT through domain name (so DNS goes through tor)
            val hostBytes = host.toByteArray(Charsets.US_ASCII)
            val req = ByteArray(7 + hostBytes.size)
            req[0] = 0x05
            req[1] = 0x01
            req[2] = 0x00
            req[3] = 0x03
            req[4] = hostBytes.size.toByte()
            System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
            req[req.size - 2] = ((port shr 8) and 0xFF).toByte()
            req[req.size - 1] = (port and 0xFF).toByte()
            out.write(req)
            out.flush()

            val head = ByteArray(4)
            readFully(input, head)
            if (head[1] != 0x00.toByte()) {
                throw IOException("SOCKS5 CONNECT failed, reply code ${head[1]}")
            }
            when (head[3]) {
                0x01.toByte() -> skipFully(input, 6)              // IPv4 + port
                0x03.toByte() -> {                                 // domain + port
                    val lenBuf = ByteArray(1)
                    readFully(input, lenBuf)
                    skipFully(input, lenBuf[0].toInt() + 2)
                }
                0x04.toByte() -> skipFully(input, 18)              // IPv6 + port
                else -> throw IOException("SOCKS5: bad address type")
            }

            val http = "GET $path HTTP/1.0\r\n" +
                    "Host: $host\r\n" +
                    "User-Agent: little-p/0.1\r\n" +
                    "Accept: */*\r\n" +
                    "Connection: close\r\n\r\n"
            out.write(http.toByteArray(Charsets.US_ASCII))
            out.flush()

            val resp = input.readBytes().toString(Charsets.UTF_8)
            val idx = resp.indexOf("\r\n\r\n")
            if (idx < 0) throw IOException("HTTP response has no body")
            return resp.substring(idx + 4)
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw IOException("EOF while reading SOCKS5 reply")
            off += n
        }
    }

    private fun skipFully(input: InputStream, count: Int) {
        var left = count
        val buf = ByteArray(256)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size, left))
            if (n < 0) throw IOException("EOF while skipping SOCKS5 reply")
            left -= n
        }
    }
}
