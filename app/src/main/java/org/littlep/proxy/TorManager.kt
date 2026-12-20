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
        /** Transports used by the current bridges whose PT binary is not in this APK. */
        @Volatile var ptMissing: List<String> = emptyList()
        @Volatile var checking = false
        @Volatile var error: String? = null
    }

    val state = State()

    const val SOCKS_PORT = 9050
    const val CONTROL_HOST = "127.0.0.1"
    const val CONTROL_PORT = 9051

    // The standard, documented snowflake bridge line (Tor Browser default).
    const val DEFAULT_BRIDGE = "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC88248199F08A2"

    /** Pluggable-transport binaries shipped in the APK (packed into jniLibs, exec()d from nativeLibraryDir). */
    private val TRANSPORT_BINARIES = mapOf(
        "snowflake" to "libsnowflake-client.so",
        "obfs4" to "libobfs4proxy.so",
        "meek_lite" to "libobfs4proxy.so"
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newCachedThreadPool()

    /** Serializes start/stop/restart so they can never interleave. */
    private val lifecycleLock = Object()

    private var process: Process? = null
    private var control: TorControlClient? = null
    private var statsExecutor: ScheduledExecutorService? = null

    @Volatile private var running = false
    @Volatile private var stopping = false
    /** Abort flag for the start sequence (checked between every step). */
    @Volatile private var stopRequested = false
    /** Bumped on every stop(); lets relaunch() notice that the user intervened. */
    @Volatile private var generation = 0

    @Volatile private var lastRx = 0L
    @Volatile private var lastTx = 0L

    val isRunning: Boolean get() = running

    // ---------------------------------------------------------------- start

    fun start(context: Context) {
        synchronized(lifecycleLock) {
            if (running) return
            running = true
            stopping = false
            stopRequested = false
            resetState()
            state.phase = Phase.STARTING
            state.error = null
        }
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

            if (!torBin.exists()) {
                state.error = "libtor.so not found in $nativeDir"
                stopInternal(markStopped = true)
                return
            }

            computePtAvailability(context)
            val dataDir = File(context.filesDir, "tor_data").apply { mkdirs() }
            val torrc = writeTorrc(context)

            val pb = ProcessBuilder(
                listOf(
                    torBin.absolutePath,
                    "-f", torrc.absolutePath,
                    "--DataDirectory", dataDir.absolutePath
                )
            )
                .redirectErrorStream(true)
                .directory(context.filesDir)

            val proc: Process? = synchronized(lifecycleLock) {
                // the user pressed Stop while we were preparing — do not spawn
                if (stopRequested) null else pb.start().also { process = it }
            }
            if (proc == null || stopRequested) {
                stopInternal(markStopped = true)
                return
            }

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
        var attempt = 0
        while (attempt < 120 && !stopRequested) {
            attempt++
            if (cookie.exists()) {
                val c = TorControlClient(CONTROL_HOST, CONTROL_PORT)
                if (c.connect(cookie)) {
                    if (stopRequested) {
                        try { c.close() } catch (e: Exception) { }
                        return
                    }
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
        if (stopRequested) return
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

    /** Fetches fresh snowflake AND obfs4 bridge lines from bridges.torproject.org and restarts tor. */
    fun updateBridges(context: Context, callback: (Boolean, Int) -> Unit) {
        executor.execute {
            var ok = false
            var count = 0
            try {
                val lines = fetchBridges()
                if (lines.isNotEmpty()) {
                    saveBridges(context.applicationContext, lines)
                    count = lines.size
                    ok = true
                }
            } catch (e: Exception) {
                // keep ok=false
            }
            if (ok && running) {
                relaunch(context.applicationContext)
            }
            mainHandler.post { callback(ok, count) }
        }
    }

    private val bridgeLineRegex = Regex("snowflake\\s+([0-9.]+:\\d+)\\s+([0-9A-Fa-f]{40})")

    /** Full obfs4 line as served by bridges.torproject.org / bots: "obfs4 ip:port fingerprint cert=… [iat-mode=…]". */
    private val obfs4LineRegex = Regex(
        "obfs4\\s+(?:\\[[0-9A-Fa-f:]+]|[0-9.]+):\\d+\\s+[0-9A-Fa-f]{40}\\s+cert=\\S+(?:\\s+iat-mode=\\d+)?"
    )

    /** Vanilla bridge: "1.2.3.4:443" or "1.2.3.4:443 FINGERPRINT" (IPv4 or "[IPv6]:port"). */
    private val vanillaRegex = Regex("^(\\[[0-9A-Fa-f:]+]|[0-9.]+):\\d+(\\s+[0-9A-Fa-f]{40})?$")

    private fun fetchBridges(): List<String> {
        val out = ArrayList<String>()
        try {
            val text = fetchBridgesPage("snowflake")
            bridgeLineRegex.findAll(text)
                .map { "snowflake ${it.groupValues[1]} ${it.groupValues[2]}" }
                .forEach { out += it }
        } catch (e: Exception) { }
        try {
            val text = fetchBridgesPage("obfs4")
            obfs4LineRegex.findAll(text)
                .map { it.value }
                .forEach { out += it }
        } catch (e: Exception) { }
        return out.distinct()
    }

    private fun fetchBridgesPage(transport: String): String {
        val conn = URL("https://bridges.torproject.org/bridges?transport=$transport")
            .openConnection() as HttpsURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (little-p)")
        try {
            return conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
    }

    private fun bridgesFile(context: Context) = File(context.filesDir, "bridges.txt")

    private fun saveBridges(context: Context, lines: List<String>) {
        bridgesFile(context).writeText(lines.joinToString("\n"))
    }

    /** Raw text of the custom bridges file (used to prefill the manual-entry dialog). */
    fun manualBridgesText(context: Context): String {
        val f = bridgesFile(context)
        return if (f.exists()) f.readText().trim() else ""
    }

    /** "(http://157.211.214.37:9697/)" annotations that some bridge bots add to the line. */
    private val urlInParensRegex = Regex("\\(https?://[^)]*\\)")

    /** Any host:port-ish token — used to tell bridge lines from the prose around them. */
    private val anyHostPortRegex = Regex("(?:\\[[0-9A-Fa-f:]+]|[0-9]{1,3}(?:\\.[0-9]{1,3}){3}|[A-Za-z0-9.-]+):\\d+")

    /**
     * Parses user-entered / fetched bridge lines.
     * Returns (normalized bridge lines, number of unsupported bridge lines).
     * Supported: obfs4, snowflake, meek_lite lines (the PT binaries ship with
     * the app) and vanilla "host:port [fingerprint]" lines. Prose around the
     * bridge list is ignored silently; junk like "(http://ip:port/)" is
     * stripped automatically.
     */
    fun parseBridgeLines(text: String): Pair<List<String>, Int> {
        val kept = ArrayList<String>()
        var skipped = 0
        for (raw in text.lines()) {
            var line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("Bridge ", ignoreCase = true)) line = line.substring(7).trim()
            line = line.replace(urlInParensRegex, " ").trim()
            // bullets / dashes some bots put in front of every bridge
            line = line.trimStart('-', '*', '\u2022').trim()
            if (line.isEmpty()) continue
            val first = line.substringBefore(' ').lowercase()
            val supported = when (first) {
                "snowflake", "obfs4", "meek_lite" -> true
                "obfs2", "obfs3", "scramblesuit", "webtunnel" -> false
                else -> vanillaRegex.matches(line)
            }
            if (supported) {
                // minimal shape validation so a garbage line can never produce an
                // invalid "Bridge …" line that would abort tor's config parsing:
                //   obfs4/meek_lite need "transport host:port …"
                //   snowflake accepts a bare "snowflake" or args (url=/ice=…)
                val rest = line.substringAfter(' ', "").trim()
                val ok = when (first) {
                    "snowflake" -> rest.isEmpty() ||
                        anyHostPortRegex.containsMatchIn(rest) || rest.contains('=')
                    else -> rest.isNotEmpty() &&
                        rest.substringBefore(' ')
                            .matches(Regex("(?:\\[[0-9A-Fa-f:]+]|[0-9.]+):\\d+"))
                }
                if (ok) kept += line else skipped++
            } else if (anyHostPortRegex.containsMatchIn(line)) {
                skipped++
            }
            // else: a sentence around the bridges ("If it doesn't work...") — ignore
        }
        return kept.distinct() to skipped
    }

    /**
     * Saves user-entered bridge lines. Empty text clears the custom list —
     * the built-in default snowflake bridge is used again. Restarts tor if active.
     * Callback (runs on the main thread): (accepted lines, skipped lines).
     */
    fun setManualBridges(context: Context, text: String, callback: (Int, Int) -> Unit) {
        executor.execute {
            val ctx = context.applicationContext
            val (lines, skipped) = parseBridgeLines(text)
            if (lines.isEmpty()) {
                bridgesFile(ctx).delete()
                state.bridgeCount = 1 // the built-in default bridge
            } else {
                saveBridges(ctx, lines)
                state.bridgeCount = lines.size
            }
            if (running) {
                relaunch(ctx)
            } else {
                computePtAvailability(ctx)
            }
            mainHandler.post { callback(lines.size, skipped) }
        }
    }

    private fun loadBridges(context: Context): List<String> {
        val f = bridgesFile(context)
        if (f.exists()) {
            val (lines, _) = parseBridgeLines(f.readText())
            if (lines.isNotEmpty()) return lines
        }
        return listOf(DEFAULT_BRIDGE)
    }

    // ---------------------------------------------------------------- torrc

    /** Marks transports used by the current bridges whose PT binary is missing from this APK. */
    fun computePtAvailability(context: Context) {
        val ctx = context.applicationContext
        val nativeDir = ctx.applicationInfo.nativeLibraryDir
        val used = loadBridges(ctx)
            .map { it.substringBefore(' ').lowercase() }
            .distinct()
        state.ptMissing = used.mapNotNull { t ->
            val bin = TRANSPORT_BINARIES[t] ?: return@mapNotNull null
            if (File(nativeDir, bin).exists()) null else t
        }
    }

    private fun writeTorrc(context: Context): File {
        val nativeDir = context.applicationInfo.nativeLibraryDir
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
        for ((transport, bin) in TRANSPORT_BINARIES) {
            sb.append("ClientTransportPlugin ").append(transport)
                .append(" exec ").append(File(nativeDir, bin).absolutePath)
                .append("\n")
        }
        for (b in bridges) {
            sb.append("Bridge ").append(b).append("\n")
        }
        val f = File(context.filesDir, "torrc")
        f.writeText(sb.toString())
        return f
    }

    // ---------------------------------------------------------------- restart

    /** stop → start with a fresh torrc (used after the bridge list changes). */
    private fun relaunch(context: Context) {
        executor.execute {
            val gen = generation
            stopInternal(markStopped = false)
            state.phase = Phase.STOPPING
            try { Thread.sleep(800) } catch (e: InterruptedException) { }
            if (gen != generation || stopRequested) {
                // the user pressed Stop while we were restarting — honour it
                stopInternal(markStopped = true)
                return@execute
            }
            synchronized(lifecycleLock) {
                running = false
                stopping = false
                stopRequested = false
                resetState()
                state.phase = Phase.STARTING
                state.error = null
            }
            runTor(context)
        }
    }

    // ---------------------------------------------------------------- stop

    /**
     * Stops everything in ANY phase (STARTING included, e.g. stuck at "conn_done_pt"):
     * sends SIGNAL SHUTDOWN when the control port is already up, then SIGTERM/SIGKILL
     * to the tor process and to any leftover snowflake child processes, so the app
     * never stays half-started.
     */
    fun stop() {
        generation++
        stopRequested = true
        stopping = true
        state.phase = Phase.STOPPING
        executor.execute { stopInternal(markStopped = true) }
    }

    private fun stopInternal(markStopped: Boolean, reason: String? = null) {
        synchronized(lifecycleLock) {
            try { control?.signal("SHUTDOWN") } catch (e: Exception) { }
            try { control?.close() } catch (e: Exception) { }
            control = null
            stopStats()

            val proc = process
            if (proc != null) {
                try {
                    proc.destroy() // SIGTERM — tor shuts down gracefully
                    if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                        proc.destroyForcibly()
                        proc.waitFor(2, TimeUnit.SECONDS)
                    }
                } catch (e: Exception) { }
            }
            process = null

            // tor spawns snowflake-client as a child; killing tor does not kill
            // the child, so sweep /proc for leftovers of our uid.
            killLeftoverProcesses()
        }
        if (reason != null) state.error = reason
        if (markStopped) {
            stopping = false
            running = false
            state.phase = Phase.STOPPED
            state.pid = null
            state.rxSpeed = 0
            state.txSpeed = 0
            state.bootstrapPercent = 0
            state.bootstrapSummary = null
        }
    }

    /** SIGTERM (then SIGKILL for survivors) to every tor/snowflake process of our uid. */
    private fun killLeftoverProcesses() {
        val myUid = android.os.Process.myUid()
        val myPid = android.os.Process.myPid()

        fun matches(pid: Int): Boolean {
            if (pid <= 0 || pid == myPid) return false
            val cmdline = try {
                File("/proc/$pid/cmdline").readText().substringBefore('\u0000')
            } catch (e: Exception) {
                return false
            }
            if (!cmdline.contains("libtor") && !cmdline.contains("snowflake") && !cmdline.contains("obfs4")) return false
            return try {
                File("/proc/$pid/status").bufferedReader().useLines { lines ->
                    lines.firstOrNull { it.startsWith("Uid:") }
                        ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull() == myUid
                }
            } catch (e: Exception) {
                false
            }
        }

        val victims = ArrayList<Int>()
        val pids = File("/proc").list()?.mapNotNull { it.toIntOrNull() } ?: emptyList()
        for (pid in pids) {
            if (matches(pid)) victims += pid
        }
        if (victims.isEmpty()) return
        for (pid in victims) android.os.Process.killProcess(pid)
        // survivors get SIGKILL after a short grace period
        val deadline = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < deadline) {
            val alive = victims.filter { matches(it) }
            if (alive.isEmpty()) return
            try { Thread.sleep(200) } catch (e: InterruptedException) { break }
            for (pid in alive) android.os.Process.sendSignal(pid, 9)
        }
    }
}
