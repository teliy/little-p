package org.littlep.proxy

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Minimal Tor control protocol (v1) client.
 *
 * Supports what Little P needs: cookie authentication, GETINFO, SETEVENTS,
 * SIGNAL, and STATUS_CLIENT event parsing. All commands are serialized;
 * unsolicited event lines (650 ...) are forwarded to [eventListener].
 */
class TorControlClient(private val host: String, private val port: Int) {

    @Volatile var eventListener: ((String) -> Unit)? = null
    @Volatile var onDisconnected: (() -> Unit)? = null

    private var socket: Socket? = null
    private var reader: BufferedReader? = null
    private var writer: OutputStreamWriter? = null
    private val replies = ArrayDeque<List<String>>()
    private val current = mutableListOf<String>()
    @Volatile private var closed = false

    @Synchronized
    fun connect(cookieFile: File): Boolean {
        if (closed) return false
        return try {
            val s = Socket()
            s.connect(InetSocketAddress(host, port), 2000)
            socket = s
            reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            writer = OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8)

            val cookie = cookieFile.readBytes().joinToString("") { "%02X".format(it) }
            val auth = command("AUTHENTICATE $cookie")
            if (auth.none { it.startsWith("250") }) {
                close()
                return false
            }
            Thread({
                readLoop()
            }, "tor-control-reader").apply {
                isDaemon = true
                start()
            }
            true
        } catch (e: Exception) {
            closeQuiet()
            false
        }
    }

    private fun readLoop() {
        try {
            while (!closed) {
                val line = reader?.readLine() ?: break
                if (line.isEmpty()) continue
                if (line.startsWith("650")) {
                    // Unsolicited event (STATUS_CLIENT / BOOTSTRAP / CIRCUIT_ESTABLISHED ...)
                    eventListener?.invoke(line)
                } else {
                    synchronized(replies) {
                        current.add(line)
                        // "250 OK" / "250 key=value" / error codes terminate a reply
                        if (line.startsWith("250 ") || line == "250 OK" || line.startsWith("5")) {
                            replies.addLast(current.toList())
                            current.clear()
                            (replies as Object).notifyAll()
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // connection dropped
        } finally {
            closed = true
            synchronized(replies) { (replies as Object).notifyAll() }
            onDisconnected?.invoke()
        }
    }

    @Synchronized
    fun command(raw: String): List<String> {
        if (closed) return emptyList()
        val w = writer ?: return emptyList()
        return try {
            // Only one command can be in flight (this monitor). Any reply that
            // is already queued now is a late leftover of an earlier command
            // that timed out — drop it, otherwise the next command would read
            // a stale reply and desynchronize GETINFO results.
            synchronized(replies) { replies.clear() }
            w.write(raw.replace('\n', ' ') + "\r\n")
            w.flush()
            synchronized(replies) {
                val deadline = System.currentTimeMillis() + 10_000
                while (replies.isEmpty() && !closed && System.currentTimeMillis() < deadline) {
                    (replies as Object).wait(500)
                }
                if (replies.isNotEmpty()) replies.removeFirst() else emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun getInfo(key: String): String? {
        for (line in command("GETINFO $key")) {
            if (line.startsWith("250-$key=") || line.startsWith("250 $key=")) {
                return line.substringAfter('=')
            }
        }
        return null
    }

    fun setEvents(vararg events: String): Boolean {
        return command("SETEVENTS " + events.joinToString(" ")).any { it.startsWith("250") }
    }

    fun signal(sig: String): Boolean {
        return command("SIGNAL $sig").any { it.startsWith("250") }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        closeQuiet()
        synchronized(replies) { (replies as Object).notifyAll() }
    }

    private fun closeQuiet() {
        try { socket?.close() } catch (e: Exception) { }
    }
}
