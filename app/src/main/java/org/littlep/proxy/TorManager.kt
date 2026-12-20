package org.littlep.proxy

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/**
 * Owns the little-t tor daemon process: writes torrc, exec()s libtor.so from
 * the app's nativeLibraryDir, connects to the control port (cookie auth),
 * watches bootstrap / traffic / exit-node info.
 *
 * The UI polls [state] — every field is @Volatile so cross-thread reads are safe.
 */
object TorManager {

    enum class Phase { STOPPED, STARTING, RUNNING, STOPPING }

    class State {
        @Volatile var phase: Phase = Phase.STOPPED
        @Volatile var bootstrapPercent = 0
        @Volatile var bootstrapSummary: String? = null
        @Volatile var pid: Int? = null
        @Volatile var exitIp: String? = null
        @Volatile var exitCountry: String? = null
        @Volatile var exitCountryCode: String? = null
        @Volatile var exitIsp: String? = null
        @Volatile var rxSpeed = 0L
        @Volatile var txSpeed = 0L
        @Volatile var bridgeCount = 0
        @Volatile var snowflakeMissing = false
        @Volatile var checking = false
        @Volatile var error: String? = null
    }

    val state = State()

    const val SOCKS_PORT = 9050
    const val CONTROL_HOST = "127.0.0.1"
    const val CONTROL_PORT = 9051

    // The standard, documented snowflake bridge line (Tor Browser default).
    const val DEFAULT_BRIDGE = "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC88248199F08A2"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newCachedThreadPool()
    private var process: Process? = null
    private var control: TorControlClient? = null
    private var statsExecutor: ScheduledExecutorService? = null

    @Volatile private var running = false
    @Volatile private var stopping = false
    @Volatile private var lastRx = 0L
    @Volatile private var lastTx = 0L

    val isRunning: Boolean get() = running

    // ---------------------------------------------------------------- start

    fun start(context: Context) {
        if (running) return
        running = true
        stopping = false
        resetState()
        state.phase = Phase.STARTING
        state.error = null
        executor.execute { runTor(context.applicationContext) }
    }

    private fun resetState() {
        state.bootstrapPercent = 0
        state.bootstrapSummary = null
        state.pid = null
        state.rxSpeed = 0
        state.txSpeed = 0
        state.checking = false
    }

    private fun runTor(context: Context) {
        try {
            val nativeDir = context.applicationInfo.nativeLibraryDir
            val torBin = File(nativeDir, "libtor.so")
            val ptBin = File(nativeDir, "libsnowflake-client.so")
            state.snowflakeMissing = !ptBin.exists()

            if (!torBin.exists()) {
                state.error = "libtor.so not found in $nativeDir"
                stopInternal(markStopped = true)
                return
            }

            val dataDir = File(context.filesDir, "tor_data").apply { mkdirs() }
            val torrc = writeTorrc(context, ptBin.absolutePath)

            val pb = ProcessBuilder(
                listOf(
                    torBin.absolutePath,
                    "-f", torrc.absolutePath,
                    "--DataDirectory", dataDir.absolutePath
                )
            )
                .redirectErrorStream(true)
                .directory(context.filesDir)

            val proc = pb.start()
            process = proc

            Thread({
                try {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { parseTorLog(it) }
                } catch (e: Exception) {
                    // process ended
                }
            }, "tor-stdout").apply {
                isDaemon = true
                start()
            }

            connectControl(dataDir)
        } catch (e: Exception) {
            state.error = e.message ?: e.javaClass.simpleName
            stopInternal(markStopped = true)
        }
    }

    // ---------------------------------------------------------------- control

    private fun connectControl(dataDir: File) {
        val cookie = File(dataDir, "control_auth_cookie")
        // tor may need a while to open the control listener (snowflake can be slow)
        repeat(120) {
            if (stopping || !running) return
            if (cookie.exists()) {
                val c = TorControlClient(CONTROL_HOST, CONTROL_PORT)
                if (c.connect(cookie)) {
                    control = c
                    c.eventListener = { handleControlEvent(it) }
                    c.onDisconnected = {
                        if (!stopping && running) {
                            executor.execute {
                                stopInternal(markStopped = true, reason = "control connection lost")
                            }
                        }
                    }
                    c.setEvents("STATUS_CLIENT")
                    state.pid = c.getInfo("process/pid")?.trim()?.toIntOrNull()
                    state.phase = Phase.RUNNING
                    startStats()
                    executor.execute { fetchExitInfo() }
                    return
                }
                try { c.close() } catch (e: Exception) { }
            }
            try {
                Thread.sleep(500)
            } catch (e: InterruptedException) {
                return
            }
        }
        state.error = "Control port not reachable"
        stopInternal(markStopped = true)
    }

    private val bootstrapLogRegex = Regex("Bootstrapped (\\d+)% \\(([^)]+)\\)")

    private fun parseTorLog(line: String) {
        bootstrapLogRegex.find(line)?.let { m ->
            state.bootstrapPercent = m.groupValues[1].toIntOrNull() ?: state.bootstrapPercent
            state.bootstrapSummary = m.groupValues[2]
        }
    }

    private fun handleControlEvent(line: String) {
        if (!line.contains("STATUS_CLIENT")) return
        if (line.contains("BOOTSTRAP")) {
            for (p in line.split(' ')) {
                when {
                    p.startsWith("PROGRESS=") ->
                        p.substringAfter('=').toIntOrNull()?.let { state.bootstrapPercent = it }
                    p.startsWith("SUMMARY=") ->
                        state.bootstrapSummary = p.substringAfter('=')
                }
            }
        } else if (line.contains("CIRCUIT_ESTABLISHED")) {
            executor.execute { fetchExitInfo() }
        } else if (line.contains("CIRCUIT_NOT_ESTABLISHED")) {
            state.error = line.substringAfter("CIRCUIT_NOT_ESTABLISHED").trim().ifEmpty { null }
        }
    }

    private fun startStats() {
        stopStats()
        lastRx = 0
        lastTx = 0
        val se = Executors.newSingleThreadScheduledExecutor()
        statsExecutor = se
        se.scheduleAtFixedRate({
            val c = control ?: return@scheduleAtFixedRate
            val rx = c.getInfo("traffic/read")?.trim()?.toLongOrNull() ?: return@scheduleAtFixedRate
            val tx = c.getInfo("traffic/written")?.trim()?.toLongOrNull() ?: return@scheduleAtFixedRate
            if (lastRx > 0 || lastTx > 0) {
                state.rxSpeed = (rx - lastRx).coerceAtLeast(0)
                state.txSpeed = (tx - lastTx).coerceAtLeast(0)
            }
            lastRx = rx
            lastTx = tx
        }, 1, 1, TimeUnit.SECONDS)
    }

    private fun stopStats() {
        try {
            statsExecutor?.shutdownNow()
        } catch (e: Exception) { }
        statsExecutor = null
    }

    // ---------------------------------------------------------------- exit info

    /** "Check connection": re-lookup the exit node through tor. Callback runs on the main thread. */
    fun checkConnection(callback: (Boolean) -> Unit) {
        executor.execute {
            val ok = fetchExitInfo()
            mainHandler.post { callback(ok) }
        }
    }

    private fun fetchExitInfo(): Boolean {
        state.checking = true
        try {
            val body = SocksHttpClient.get(
                "http://ip-api.com/json?fields=status,country,countryCode,isp,query",
                SOCKS_PORT
            )
            val json = JSONObject(body)
            if (json.optString("status") == "success") {
                state.exitIp = json.optString("query")
                state.exitCountry = json.optString("country")
                state.exitCountryCode = json.optString("countryCode")
                state.exitIsp = json.optString("isp")
                return true
            }
            return false
        } catch (e: Exception) {
            return false
        } finally {
            state.checking = false
        }
    }

    // ---------------------------------------------------------------- bridges

    /** Fetches fresh snowflake bridge lines from bridges.torproject.org and restarts tor. */
    fun updateBridges(context: Context, callback: (Boolean, Int) -> Unit) {
        executor.execute {
            var ok = false
            var count = 0
            try {
                val lines = fetchSnowflakeBridges()
                if (lines.isNotEmpty()) {
                    saveBridges(context.applicationContext, lines)
                    count = lines.size
                    ok = true
                }
            } catch (e: Exception) {
                // keep ok=false
            }
            if (ok && running) {
                stopInternal(markStopped = false)
                try { Thread.sleep(1200) } catch (e: InterruptedException) { }
                start(context.applicationContext)
            }
            mainHandler.post { callback(ok, count) }
        }
    }

    private val bridgeLineRegex = Regex("snowflake\\s+([0-9.]+:\\d+)\\s+([0-9A-Fa-f]{40})")

    private fun fetchSnowflakeBridges(): List<String> {
        val conn = URL("https://bridges.torproject.org/bridges?transport=snowflake")
            .openConnection() as HttpsURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (little-p)")
        try {
            val text = conn.inputStream.bufferedReader().readText()
            return bridgeLineRegex.findAll(text)
                .map { "snowflake ${it.groupValues[1]} ${it.groupValues[2]}" }
                .distinct()
                .toList()
        } finally {
            conn.disconnect()
        }
    }

    private fun bridgesFile(context: Context) = File(context.filesDir, "bridges.txt")

    private fun saveBridges(context: Context, lines: List<String>) {
        bridgesFile(context).writeText(lines.joinToString("\n"))
    }

    private fun loadBridges(context: Context): List<String> {
        val f = bridgesFile(context)
        if (f.exists()) {
            val text = f.readText()
            val found = bridgeLineRegex.findAll(text)
                .map { "snowflake ${it.groupValues[1]} ${it.groupValues[2]}" }
                .distinct()
                .toList()
            if (found.isNotEmpty()) return found
        }
        return listOf(DEFAULT_BRIDGE)
    }

    // ---------------------------------------------------------------- torrc

    private fun writeTorrc(context: Context, ptPath: String): File {
        val bridges = loadBridges(context)
        state.bridgeCount = bridges.size
        val sb = StringBuilder()
        sb.append("SocksPort ").append(SOCKS_PORT).append("\n")
        sb.append("ControlPort ").append(CONTROL_HOST).append(":").append(CONTROL_PORT).append("\n")
        sb.append("CookieAuthentication 1\n")
        sb.append("ClientOnly 1\n")
        sb.append("SafeLogging 1\n")
        sb.append("Log notice stdout\n")
        sb.append("UseBridges 1\n")
        sb.append("ClientTransportPlugin snowflake exec ").append(ptPath).append("\n")
        for (b in bridges) {
            sb.append("Bridge ").append(b).append("\n")
        }
        val f = File(context.filesDir, "torrc")
        f.writeText(sb.toString())
        return f
    }

    // ---------------------------------------------------------------- stop

    fun stop() {
        if (!running) {
            state.phase = Phase.STOPPED
            return
        }
        state.phase = Phase.STOPPING
        stopping = true
        executor.execute { stopInternal(markStopped = true) }
    }

    private fun stopInternal(markStopped: Boolean, reason: String? = null) {
        try { control?.signal("SHUTDOWN") } catch (e: Exception) { }
        try { control?.close() } catch (e: Exception) { }
        control = null
        stopStats()

        val proc = process
        if (proc != null) {
            try {
                if (!proc.waitFor(4, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                    proc.waitFor(2, TimeUnit.SECONDS)
                }
            } catch (e: Exception) { }
        }
        process = null

        if (reason != null) state.error = reason
        if (markStopped) {
            stopping = false
            running = false
            state.phase = Phase.STOPPED
            state.pid = null
            state.rxSpeed = 0
            state.txSpeed = 0
        }
    }
}
