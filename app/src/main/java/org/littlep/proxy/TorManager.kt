package org.littlep.proxy

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
        /** Epoch ms of the last change of bootstrapPercent — used for the stall hint. */
        @Volatile var bootstrapChangedAt = System.currentTimeMillis()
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
    /** Tor's built-in DNS listener (used by the VPN tunnel for name resolution). */
    const val DNS_PORT = 9053
    const val CONTROL_HOST = "127.0.0.1"
    const val CONTROL_PORT = 9051

    /** ICE (STUN) servers used by the built-in / completed Snowflake bridge lines. */
    private const val SNOWFLAKE_ICE =
        "stun:stun.antisip.com:3478,stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478," +
        "stun:stun.telnyx.com:3478,stun:stun.hot-chilli.net:3478,stun:stun.fitauto.ru:3478," +
        "stun:stun.m-online.net:3478"

    /** Broker rendezvous arguments for Snowflake (snowflake-client itself has no defaults). */
    private const val SNOWFLAKE_ARGS =
        "url=https://snowflake-broker.torproject.net/ ampcache=https://cdn.ampproject.org/ " +
        "front=www.google.com ice=$SNOWFLAKE_ICE utls-imitate=hellorandomizedalpn"

    /** Alternate broker route (CDN77 fronting) for networks where www.google.com is blocked. */
    private const val SNOWFLAKE_CDN77_ARGS =
        "url=https://1098762253.rsc.cdn77.org fronts=wiki.gnome.org,img.icons8.com,cdn.kde.org " +
        "ice=$SNOWFLAKE_ICE utls-imitate=hellorandomizedalpn"

    /**
     * Built-in Snowflake bridges (used while both «Мои мосты» and the fetched
     * list are empty). Every line MUST carry its rendezvous arguments (url=,
     * front=/fronts=, ice=): snowflake-client has no defaults of its own and
     * refuses to start with "No rendezvous method was specified" when url= is
     * missing — tor then retries the pluggable transport forever and stays
     * stuck at 2% (conn_done_pt).
     */
    val DEFAULT_BRIDGES: List<String> = listOf(
        "snowflake 192.0.2.5:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 " +
            "fingerprint=2B280B23E1107BB62ABFC40DDCC8824814F80A72 $SNOWFLAKE_ARGS",
        "snowflake 192.0.2.6:80 8838024498816A039FCBBAB14E6F40A0843051FA " +
            "fingerprint=8838024498816A039FCBBAB14E6F40A0843051FA $SNOWFLAKE_ARGS",
        "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 " +
            "fingerprint=2B280B23E1107BB62ABFC40DDCC8824814F80A72 $SNOWFLAKE_CDN77_ARGS",
        "snowflake 192.0.2.4:80 8838024498816A039FCBBAB14E6F40A0843051FA " +
            "fingerprint=8838024498816A039FCBBAB14E6F40A0843051FA $SNOWFLAKE_CDN77_ARGS"
    )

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
    /**
     * Bumped on every start() / stop() / relaunch(). Every start sequence
     * captures it and bails out as soon as it changes — this makes
     * stop→start and relaunch-during-STARTING safe (no zombie kills of a
     * freshly started tor, no duplicate control connections).
     */
    private val generation = AtomicLong(0)
    private fun gen(): Long = generation.get()

    /** Journal helpers: tor events go into the shared log with the "tor" tag.
     *  Messages are localized via appContext (set by start()); when it is not
     *  yet available the event is silently skipped — nothing critical. */
    private fun journal(resId: Int, vararg args: Any?) {
        val ctx = appContext ?: return
        LogJournal.i("tor", ctx.getString(resId, *args))
    }

    private fun journalWarn(resId: Int, vararg args: Any?) {
        val ctx = appContext ?: return
        LogJournal.w("tor", ctx.getString(resId, *args))
    }

    private fun journalErr(resId: Int, vararg args: Any?) {
        val ctx = appContext ?: return
        LogJournal.e("tor", ctx.getString(resId, *args))
    }

    @Volatile private var lastRx = 0L
    @Volatile private var lastTx = 0L
    @Volatile private var haveTrafficSample = false
    /** Last bootstrap percent that was written to the journal (dedupe). */
    @Volatile private var lastLoggedPercent = -1

    val isRunning: Boolean get() = running

    // ---------------------------------------------------------------- start

    fun start(context: Context) {
        val myGen: Long
        synchronized(lifecycleLock) {
            appContext = context.applicationContext
            if (running) return
            running = true
            stopping = false
            stopRequested = false
            myGen = generation.incrementAndGet()
            resetState()
            state.phase = Phase.STARTING
            state.error = null
        }
        journal(R.string.log_tor_starting)
        executor.execute { runTor(context.applicationContext, myGen) }
    }

    private fun resetState() {
        state.bootstrapPercent = 0
        lastLoggedPercent = -1
        state.bootstrapSummary = null
        state.bootstrapChangedAt = System.currentTimeMillis()
        state.pid = null
        state.rxSpeed = 0
        state.txSpeed = 0
        state.checking = false
    }

    private fun runTor(context: Context, myGen: Long) {
        try {
            // A stop()/relaunch() may have bumped the generation while we were
            // queued on the executor — do not even start then.
            if (myGen != gen() || stopRequested) return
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
                // the user pressed Stop / a relaunch happened while we were preparing
                if (stopRequested || myGen != gen()) null else pb.start().also { process = it }
            }
            if (proc == null || stopRequested || myGen != gen()) {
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

            connectControl(dataDir, myGen)
        } catch (e: Exception) {
            state.error = e.message ?: e.javaClass.simpleName
            journalErr(R.string.log_tor_error, state.error)
            stopInternal(markStopped = true)
        }
    }

    // ---------------------------------------------------------------- control

    private fun connectControl(dataDir: File, myGen: Long) {
        val cookie = File(dataDir, "control_auth_cookie")
        // tor may need a while to open the control listener (snowflake can be slow)
        var attempt = 0
        while (attempt < 120 && !stopRequested && myGen == gen()) {
            attempt++
            if (cookie.exists()) {
                val c = TorControlClient(CONTROL_HOST, CONTROL_PORT)
                if (c.connect(cookie)) {
                    // A stop()/relaunch() may have happened between connect() and now:
                    // do NOT install a stale connection onto the new lifecycle.
                    if (stopRequested || myGen != gen()) {
                        try { c.close() } catch (e: Exception) { }
                        return
                    }
                    control = c
                    journal(R.string.log_tor_control_connected)
                    c.eventListener = { line -> handleControlEvent(line) }
                    c.onDisconnected = {
                        executor.execute {
                            // Kill only when THIS connection is still the live one and
                            // belongs to the current generation — otherwise a dying
                            // old connection during a relaunch would stop the new tor.
                            if (control === c && myGen == gen() && !stopRequested && !stopping && running) {
                                stopInternal(
                                    markStopped = true,
                                    reason = appContext?.getString(R.string.reason_control_lost)
                                        ?: "control connection lost"
                                )
                            }
                        }
                    }
                    c.setEvents("STATUS_CLIENT")
                    state.pid = c.getInfo("process/pid")?.trim()?.toIntOrNull()
                    state.phase = Phase.RUNNING
                    journal(R.string.log_tor_running, state.pid?.toString() ?: "-")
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
        if (stopRequested || myGen != gen()) return
        state.error = appContext?.getString(R.string.reason_control_unreachable)
            ?: "Control port not reachable"
        journalErr(R.string.log_tor_error, state.error)
        stopInternal(markStopped = true)
    }

    private val bootstrapLogRegex = Regex("Bootstrapped (\\d+)% \\(([^)]+)\\)")

    private fun parseTorLog(line: String) {
        bootstrapLogRegex.find(line)?.let { m ->
            val p = m.groupValues[1].toIntOrNull()
            if (p != null && p != state.bootstrapPercent) {
                state.bootstrapPercent = p
                state.bootstrapChangedAt = System.currentTimeMillis()
            }
            state.bootstrapSummary = m.groupValues[2]
        }
    }

    /** Reads `KEY=value` from a control line, handling quoted values correctly:
     *  Tor control-spec sends values with spaces as quoted strings
     *  (e.g. SUMMARY="Loading directory information"), so a naive split(' ')
     *  would truncate them. */
    private fun controlValue(line: String, key: String): String? {
        val idx = line.indexOf("$key=")
        if (idx < 0) return null
        val rest = line.substring(idx + key.length + 1)
        if (rest.startsWith("\"")) {
            val sb = StringBuilder()
            var i = 1
            while (i < rest.length) {
                val ch = rest[i]
                if (ch == '\\' && i + 1 < rest.length) {
                    sb.append(rest[i + 1]); i += 2
                } else if (ch == '"') {
                    break
                } else {
                    sb.append(ch); i++
                }
            }
            return sb.toString()
        }
        return rest.substringBefore(' ').ifEmpty { null }
    }

    private fun handleControlEvent(line: String) {
        if (!line.contains("STATUS_CLIENT")) return
        if (line.contains("BOOTSTRAP")) {
            val progress = line.split(' ').firstOrNull { it.startsWith("PROGRESS=") }
                ?.substringAfter('=')?.toIntOrNull()
            if (progress != null && progress != state.bootstrapPercent) {
                state.bootstrapPercent = progress
                state.bootstrapChangedAt = System.currentTimeMillis()
            }
            controlValue(line, "SUMMARY")?.let { state.bootstrapSummary = it }
            if (progress != null && progress != lastLoggedPercent) {
                lastLoggedPercent = progress
                journal(R.string.log_bootstrap, progress, state.bootstrapSummary ?: "")
            }
        } else if (line.contains("CIRCUIT_ESTABLISHED")) {
            journal(R.string.log_circuit_established)
            executor.execute { fetchExitInfo() }
            // the tunnel works — the first successful opportunity to refresh
            // bridges through Tor itself when the direct attempt failed earlier
            if (autoFetchDirectFailed && !autoFetchViaTorTried) {
                val ctx = appContext
                if (ctx != null) autoUpdateBridges(ctx, viaTor = true)
            }
        } else if (line.contains("CIRCUIT_NOT_ESTABLISHED")) {
            state.error = line.substringAfter("CIRCUIT_NOT_ESTABLISHED").trim().ifEmpty { null }
        }
    }

    private fun startStats() {
        stopStats()
        lastRx = 0
        lastTx = 0
        haveTrafficSample = false
        val se = Executors.newSingleThreadScheduledExecutor()
        statsExecutor = se
        se.scheduleAtFixedRate({
            val c = control ?: return@scheduleAtFixedRate
            val rx = c.getInfo("traffic/read")?.trim()?.toLongOrNull() ?: return@scheduleAtFixedRate
            val tx = c.getInfo("traffic/written")?.trim()?.toLongOrNull() ?: return@scheduleAtFixedRate
            if (haveTrafficSample) {
                // tor may reset its counters on restart — clamp to zero,
                // never show a negative speed
                state.rxSpeed = (rx - lastRx).coerceAtLeast(0)
                state.txSpeed = (tx - lastTx).coerceAtLeast(0)
            }
            haveTrafficSample = true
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
                journal(
                    R.string.log_exit_ip,
                    state.exitIp,
                    state.exitCountry ?: "-",
                    state.exitIsp ?: "-"
                )
                return true
            }
            journalWarn(R.string.log_exit_check_failed)
            return false
        } catch (e: Exception) {
            journalWarn(R.string.log_exit_check_failed)
            return false
        } finally {
            state.checking = false
        }
    }

    // ---------------------------------------------------------------- bridges

    /**
     * Bridge storage (all persisted in filesDir, so they survive restarts):
     *  - bridges_manual.txt  — lines the user entered in «Мои мосты»;
     *  - bridges_fetched.txt — lines fetched from bridges.torproject.org
     *    (the "Update bridges" button and the automatic refresh);
     *  - fetch_stamp         — epoch millis of the last successful auto-fetch.
     * Both lists are merged (manual first) when torrc is written; the built-in
     * default snowflake bridge is used only while both are empty. The old
     * single bridges.txt is migrated to bridges_manual.txt once.
     */
    private const val AUTO_FETCH_INTERVAL_MS = 6 * 60 * 60 * 1000L

    @Volatile private var autoFetchDirectFailed = false
    @Volatile private var autoFetchViaTorTried = false
    @Volatile private var appContext: Context? = null
    private val fetchInFlight = AtomicBoolean(false)

    /** Fetches fresh snowflake AND obfs4 bridge lines from bridges.torproject.org and restarts tor. */
    fun updateBridges(context: Context, callback: (Boolean, Int) -> Unit) {
        executor.execute {
            val ctx = context.applicationContext
            var ok = false
            var count = 0
            try {
                // direct first; if the ISP blocks bridges.torproject.org and
                // tor is already up, retry the same request through Tor itself
                var lines = fetchBridges(direct = true)
                if (lines.isEmpty() && running) lines = fetchBridges(direct = false)
                if (lines.isNotEmpty()) {
                    saveFetchedBridges(ctx, lines)
                    count = lines.size
                    ok = true
                }
            } catch (e: Exception) {
                // keep ok=false
            }
            LogJournal.i(
                "tor",
                if (ok) ctx.getString(R.string.log_bridges_updated, count)
                else ctx.getString(R.string.log_bridges_failed)
            )
            // Relaunch only when tor is fully RUNNING: restarting during
            // STARTING would race with the in-flight start sequence.
            if (ok && state.phase == Phase.RUNNING) {
                relaunch(ctx)
            } else {
                state.bridgeCount = loadBridges(ctx).size
            }
            mainHandler.post { callback(ok, count) }
        }
    }

    /**
     * Automatic refresh "at the first successful opportunity" (silent):
     *  - the app opened → try bridges.torproject.org directly;
     *  - direct attempt failed this session → as soon as Tor has established
     *    a circuit, fetch through Tor itself (once per session).
     * Fresh lines are saved to bridges_fetched.txt and used from now on.
     */
    fun autoUpdateBridges(context: Context, viaTor: Boolean = false) {
        if (!fetchInFlight.compareAndSet(false, true)) return
        val ctx = context.applicationContext
        executor.execute {
            try {
                val lines = when {
                    viaTor -> {
                        autoFetchViaTorTried = true
                        fetchBridges(direct = false)
                    }
                    shouldAutoFetchNow(ctx) -> fetchBridges(direct = true).also {
                        if (it.isEmpty()) autoFetchDirectFailed = true
                    }
                    else -> emptyList()
                }
                if (lines.isNotEmpty()) applyFetchedBridges(ctx, lines)
            } catch (e: Exception) {
                // silent — the "Update bridges" button remains for manual refresh
            } finally {
                fetchInFlight.set(false)
            }
        }
    }

    /** No more than once per 6 hours — but always while nothing was fetched yet. */
    private fun shouldAutoFetchNow(ctx: Context): Boolean {
        val f = bridgesFetchedFile(ctx)
        if (!f.exists() || f.length() == 0L) return true
        val last = try {
            fetchStampFile(ctx).readText().trim().toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        }
        return System.currentTimeMillis() - last > AUTO_FETCH_INTERVAL_MS
    }

    /** Persists fetched lines. Tor is NEVER restarted automatically — an in-progress
     *  bootstrap (possibly slow, not dead) must not be interrupted; the fresh lines
     *  are picked up on the next start. The button restarts explicitly. */
    private fun applyFetchedBridges(ctx: Context, lines: List<String>) {
        saveFetchedBridges(ctx, lines)
        try { fetchStampFile(ctx).writeText(System.currentTimeMillis().toString()) } catch (e: Exception) { }
        state.bridgeCount = loadBridges(ctx).size
        computePtAvailability(ctx)
    }

    /** "snowflake host:port FINGERPRINT" plus whatever follows on the same line (url=… front=… ice=…). */
    private val bridgeLineRegex = Regex("snowflake\\s+([0-9.]+:\\d+)\\s+([0-9A-Fa-f]{40})([^\\r\\n<]*)")

    /** Snowflake bridge line with explicit rendezvous arguments. */
    private fun snowflakeBridgeLine(host: String, fingerprint: String): String =
        "snowflake $host $fingerprint fingerprint=$fingerprint $SNOWFLAKE_ARGS"

    /**
     * Extracts Snowflake lines from the bridges.torproject.org page. The page
     * may return full lines (with url=/front=/ice=) or the short
     * "snowflake host:port FINGERPRINT" form; the short form is completed with
     * the built-in rendezvous arguments, otherwise snowflake-client refuses to
     * start and tor stalls at 2%.
     */
    internal fun parseFetchedSnowflakeLines(text: String): List<String> =
        bridgeLineRegex.findAll(text).map { m ->
            val host = m.groupValues[1]
            val fp = m.groupValues[2]
            val rest = m.groupValues[3].replace(Regex("\\s+"), " ").trim()
            if (rest.contains("url=", ignoreCase = true)) "snowflake $host $fp $rest"
            else snowflakeBridgeLine(host, fp)
        }.toList()

    /** Full obfs4 line as served by bridges.torproject.org / bots: "obfs4 ip:port fingerprint cert=… [iat-mode=…]". */
    private val obfs4LineRegex = Regex(
        "obfs4\\s+(?:\\[[0-9A-Fa-f:]+]|[0-9.]+):\\d+\\s+[0-9A-Fa-f]{40}\\s+cert=\\S+(?:\\s+iat-mode=\\d+)?"
    )

    /** Vanilla bridge: "1.2.3.4:443" or "1.2.3.4:443 FINGERPRINT" (IPv4 or "[IPv6]:port"). */
    private val vanillaRegex = Regex("^(\\[[0-9A-Fa-f:]+]|[0-9.]+):\\d+(\\s+[0-9A-Fa-f]{40})?$")

    private fun fetchBridges(direct: Boolean): List<String> {
        val proxy: Proxy? = if (direct) null else
            Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", SOCKS_PORT))
        val out = ArrayList<String>()
        try {
            val text = fetchBridgesPage("snowflake", proxy)
            parseFetchedSnowflakeLines(text).forEach { out += it }
        } catch (e: Exception) { }
        try {
            val text = fetchBridgesPage("obfs4", proxy)
            obfs4LineRegex.findAll(text)
                .map { it.value }
                .forEach { out += it }
        } catch (e: Exception) { }
        return out.distinct()
    }

    private fun fetchBridgesPage(transport: String, proxy: Proxy?): String {
        val url = URL("https://bridges.torproject.org/bridges?transport=$transport")
        val conn = (if (proxy != null) url.openConnection(proxy) else url.openConnection())
            as HttpsURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (little-p)")
        try {
            return conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
    }

    private fun bridgesManualFile(context: Context) = File(context.filesDir, "bridges_manual.txt")
    private fun bridgesFetchedFile(context: Context) = File(context.filesDir, "bridges_fetched.txt")
    private fun fetchStampFile(context: Context) = File(context.filesDir, "fetch_stamp")

    /** bridges.txt used to hold both manual and fetched lines — treat it as manual, once. */
    private fun migrateOldBridgesFile(context: Context) {
        val old = File(context.filesDir, "bridges.txt")
        if (!old.exists()) return
        val manual = bridgesManualFile(context)
        if (!manual.exists()) {
            try {
                manual.writeText(old.readText())
                old.delete()
            } catch (e: Exception) { }
        }
        if (old.exists()) {
            try { old.delete() } catch (e: Exception) { }
        }
    }

    private fun saveFetchedBridges(ctx: Context, lines: List<String>) {
        bridgesFetchedFile(ctx).writeText(lines.joinToString("\n"))
    }

    /** Raw text of the user's own bridge list (used to prefill the manual-entry dialog). */
    fun manualBridgesText(context: Context): String {
        migrateOldBridgesFile(context)
        val f = bridgesManualFile(context)
        return if (f.exists()) f.readText().trim() else ""
    }

    /** "(http://157.211.214.37:9697/)" annotations that some bridge bots add to the line. */
    private val urlInParensRegex = Regex("\\(https?://[^)]*\\)")

    /** Snowflake line head: "snowflake host:port FINGERPRINT" followed by optional arguments. */
    private val snowflakeHeadRegex = Regex(
        "^snowflake\\s+((?:\\[[0-9A-Fa-f:]+]|[0-9.]+):\\d+)\\s+([0-9A-Fa-f]{40})(?:\\s+.*)?$",
        RegexOption.IGNORE_CASE
    )

    /**
     * Snowflake needs rendezvous arguments (url=, ice=) that older bridge lists
     * and bots often omit. Complete "snowflake host:port FP [extra args]" (and a
     * bare "snowflake") with the built-in rendezvous arguments; lines that
     * already have url= are returned unchanged.
     */
    private fun normalizeSnowflakeLine(line: String): String {
        if (!line.startsWith("snowflake", ignoreCase = true)) return line
        if (Regex("(?i)\\burl=").containsMatchIn(line)) return line
        snowflakeHeadRegex.matchEntire(line)?.let { m ->
            return snowflakeBridgeLine(m.groupValues[1], m.groupValues[2])
        }
        if (line.equals("snowflake", ignoreCase = true)) return DEFAULT_BRIDGES.first()
        return line
    }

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
                if (ok) kept += normalizeSnowflakeLine(line) else skipped++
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
            migrateOldBridgesFile(ctx)
            val (lines, skipped) = parseBridgeLines(text)
            if (lines.isEmpty()) {
                bridgesManualFile(ctx).delete()
            } else {
                bridgesManualFile(ctx).writeText(lines.joinToString("\n"))
            }
            state.bridgeCount = loadBridges(ctx).size
            LogJournal.i("tor", ctx.getString(R.string.log_manual_bridges, lines.size))
            if (state.phase == Phase.RUNNING) {
                relaunch(ctx)
            } else {
                computePtAvailability(ctx)
            }
            mainHandler.post { callback(lines.size, skipped) }
        }
    }

    /**
     * Manual lines win: if «Мои мосты» is non-empty, EXACTLY those lines go to
     * torrc — mixing in auto-fetched bridges makes Tor sample up to 3 of them
     * as entry guards, and if dead ones get sampled the bootstrap stalls at
     * 10% for a very long time even when the user's bridges are fine.
     * Fetched lines apply only while the manual list is empty (they are still
     * saved automatically as a fallback); the built-in bridge is the last resort.
     *
     * Snowflake is always kept available: when manual/fetched bridges contain
     * no Snowflake lines (e.g. fetched list has only dead obfs4 bridges), the
     * built-in DEFAULT_BRIDGES are appended so Tor is not stuck at 2% on
     * transports that cannot connect from this network.
     */
    private fun loadBridges(context: Context): List<String> {
        migrateOldBridgesFile(context)
        val manual = bridgesManualFile(context)
        if (manual.exists()) {
            val (lines, _) = parseBridgeLines(manual.readText())
            if (lines.isNotEmpty()) return lines
        }
        val fetched = bridgesFetchedFile(context)
        if (fetched.exists()) {
            val (lines, _) = parseBridgeLines(fetched.readText())
            if (lines.isNotEmpty()) {
                val hasSnowflake = lines.any { it.startsWith("snowflake", ignoreCase = true) }
                return if (hasSnowflake) lines else lines + DEFAULT_BRIDGES
            }
        }
        return DEFAULT_BRIDGES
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
        if (state.ptMissing.isNotEmpty()) {
            LogJournal.w(
                "tor",
                ctx.getString(R.string.log_pt_missing, state.ptMissing.joinToString(", "))
            )
        }
    }

    private fun writeTorrc(context: Context): File {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val bridges = loadBridges(context)
        state.bridgeCount = bridges.size
        val sb = StringBuilder()
        sb.append("SocksPort ").append(SOCKS_PORT).append("\n")
        // Native tor DNS resolver for the VPN tunnel (sing-box hijacks app
        // DNS and re-queries it here; resolution goes through tor circuits).
        sb.append("DNSPort 127.0.0.1:").append(DNS_PORT).append("\n")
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
            // Take over the lifecycle: bump the generation so any in-flight
            // start sequence and the OLD control connection abort cleanly.
            val myGen = generation.incrementAndGet()
            synchronized(lifecycleLock) {
                stopInternal(markStopped = false)
                state.phase = Phase.STOPPING
            }
            try { Thread.sleep(800) } catch (e: InterruptedException) { }
            if (myGen != gen() || stopRequested) {
                // the user pressed Stop while we were restarting — honour it
                stopInternal(markStopped = true)
                return@execute
            }
            synchronized(lifecycleLock) {
                running = true
                stopping = false
                stopRequested = false
                resetState()
                state.phase = Phase.STARTING
                state.error = null
            }
            journal(R.string.log_tor_starting)
            runTor(context, myGen)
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
        if (running) journal(R.string.log_tor_stopping)
        generation.incrementAndGet()
        stopRequested = true
        stopping = true
        state.phase = Phase.STOPPING
        executor.execute { stopInternal(markStopped = true) }
    }

    private fun stopInternal(markStopped: Boolean, reason: String? = null) {
        val wasAlive = running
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
            if (wasAlive) {
                if (reason != null) journal(R.string.log_tor_stopped_reason, reason)
                else journal(R.string.log_tor_stopped)
            }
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
