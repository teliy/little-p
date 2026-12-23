package org.littlep.proxy.tunnel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.Notification as BoxNotification
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import org.littlep.proxy.LogJournal
import org.littlep.proxy.MainActivity
import org.littlep.proxy.R
import org.littlep.proxy.TorManager
import org.littlep.proxy.TorProxyService
import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface as JavaNetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * UI-visible tunnel state — polled by MainActivity exactly like TorManager.state.
 */
object TunnelState {
    enum class Phase { OFF, STARTING, ON, STOPPING }

    @Volatile var phase: Phase = Phase.OFF
    @Volatile var error: String? = null
}

/**
 * Android VPN (VpnService) that routes the traffic of selected applications
 * through the local Tor SOCKS5 proxy (per-app tunneling).
 *
 * The TUN device is fed to libbox (sing-box), which:
 *   - hijacks every DNS request (UDP/TCP port 53) and resolves it via
 *     DNS-over-TCP through Tor,
 *   - forwards all TCP to Tor SOCKS5 127.0.0.1:9050,
 *   - keeps LAN traffic direct.
 *
 * little-p itself is always excluded from the tunnel — otherwise Tor would
 * route its own traffic back into the VPN (a loop).
 */
class TunnelVpnService : VpnService(), PlatformInterface, CommandServerHandler {

    companion object {
        const val ACTION_START = "org.littlep.proxy.action.TUNNEL_START"
        const val ACTION_STOP = "org.littlep.proxy.action.TUNNEL_STOP"
        private const val TAG = "TunnelVpn"
        private const val CHANNEL_ID = "tunnel_status"
        private const val NOTIFICATION_ID = 2
        private const val LOG_MAX_BYTES = 2L * 1024 * 1024
        private const val LOG_KEEP_BYTES = 512L * 1024
        private const val LOG_POLL_MS = 5000L
        private const val LOG_DEDUP_MS = 30_000L

        val state = TunnelState

        @Volatile private var instance: TunnelVpnService? = null

        /** true while the tunnel is ON or starting. */
        val isOn: Boolean
            get() = state.phase == TunnelState.Phase.ON || state.phase == TunnelState.Phase.STARTING

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, TunnelVpnService::class.java).setAction(ACTION_START)
            )
        }

        fun stop(context: Context) {
            instance?.stopTunnel() ?: run { state.phase = TunnelState.Phase.OFF }
        }

        /** Re-applies the saved app list to a running tunnel (no visual restart). */
        fun reloadApps(context: Context) {
            instance?.reloadApps()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var commandServer: CommandServer? = null
    private var tunFd: ParcelFileDescriptor? = null
    /** sing-box writes its per-connection log here; the tailer surfaces
     *  ERROR/WARN lines in the journal so device problems are visible. */
    private val singBoxLogPath: String by lazy { File(filesDir, "tunnel_log.txt").absolutePath }
    /** Number of log lines already pushed to the journal (reset on rotation). */
    private var logTailOffset: Long = 0
    private var logTailThread: Thread? = null
    private val recentLogKeys = HashMap<String, Long>()
    private val setupLock = Any()
    private var setupDone = false
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var ifaceListener: InterfaceUpdateListener? = null
    private val stopping = AtomicBoolean(false)
    /**
     * Bumped on every stop: the in-flight start thread checks it before
     * installing the server / finishing setup, so a stop during STARTING
     * can never leave a dangling VPN interface behind.
     */
    private val tunnelGen = AtomicLong(0)
    /** Generation captured by the start thread right before startOrReloadService —
     *  openTun() compares it against tunnelGen to detect a concurrent stop. */
    @Volatile private var openTunGen: Long = -1

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        // DEFAULT importance keeps the tunnel notification visible on MIUI
        // (LOW is easily silenced / collapsed by aggressive battery optimization).
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_tunnel),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopTunnel()
            return START_NOT_STICKY
        }

        startForegroundCompat()
        instance = this

        if (state.phase == TunnelState.Phase.STARTING || state.phase == TunnelState.Phase.STOPPING) {
            return START_NOT_STICKY
        }
        if (state.phase == TunnelState.Phase.ON) {
            // started again while running: re-apply the (maybe changed) app list
            reloadApps()
            return START_NOT_STICKY
        }

        if (!TunnelPrefs.excludeMode(this) && TunnelPrefs.apps(this).isEmpty()) {
            state.error = getString(R.string.picker_empty)
            stopTunnel()
            return START_NOT_STICKY
        }

        state.phase = TunnelState.Phase.STARTING
        state.error = null
        updateNotification()
        LogJournal.i("tunnel", getString(R.string.log_tunnel_starting))

        val myGen = tunnelGen.incrementAndGet()
        Thread {
            try {
                // a fresh run starts with a fresh sing-box log
                File(singBoxLogPath).delete()
                synchronized(this@TunnelVpnService) { logTailOffset = 0 }
                setupOnce()
                ensureTorRunning()

                val server = Libbox.newCommandServer(this@TunnelVpnService, this@TunnelVpnService)
                try {
                    server.start()
                } catch (e: Exception) {
                    runCatching { server.close() }
                    throw e
                }

                // A stop happened while we were setting up — abort before the
                // server starts accepting connections and openTun() creates a
                // VPN interface nobody will ever close.
                if (myGen != tunnelGen.get() || stopping.get()) {
                    runCatching { server.close() }
                    return@Thread
                }

                commandServer = server
                openTunGen = myGen
                server.startOrReloadService(
                    TunnelConfig.build(singBoxLogPath),
                    buildOverrideOptions()
                )

                state.phase = TunnelState.Phase.ON
                updateNotification()
                LogJournal.i("tunnel", getString(R.string.log_tunnel_on))
                startLogTailer()
            } catch (e: Exception) {
                Log.e(TAG, "tunnel start failed", e)
                LogJournal.e(
                    "tunnel",
                    getString(R.string.log_tunnel_error, e.message ?: e.javaClass.simpleName)
                )
                dumpLogTail()
                if (myGen == tunnelGen.get()) {
                    state.error = e.message ?: e.javaClass.simpleName
                }
                stopTunnel()
            }
        }.start()

        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- lifecycle

    fun stopTunnel() {
        // Bump first so the in-flight start thread (if any) sees the abort
        // and never installs a new commandServer / VPN fd afterwards.
        tunnelGen.incrementAndGet()
        if (!stopping.compareAndSet(false, true)) return
        state.phase = TunnelState.Phase.STOPPING
        updateNotification()
        LogJournal.i("tunnel", getString(R.string.log_tunnel_stopping))

        Thread {
            try {
                val pfd = tunFd
                tunFd = null
                runCatching { pfd?.close() } // closing the TUN kills the VPN

                val server = commandServer
                commandServer = null
                if (server != null) {
                    runCatching { server.closeService() }
                    runCatching { server.close() }
                }

                ifaceListener?.let { closeDefaultInterfaceMonitor(it) }
            } finally {
                stopLogTailer()
                stopping.set(false)
                state.phase = TunnelState.Phase.OFF
                LogJournal.i("tunnel", getString(R.string.log_tunnel_off))
                mainHandler.post {
                    if (instance === this) instance = null
                    stopForegroundCompat()
                    stopSelf()
                }
            }
        }.start()
    }

    fun reloadApps() {
        val server = commandServer ?: return
        Thread {
            try {
                server.startOrReloadService(
                    TunnelConfig.build(singBoxLogPath),
                    buildOverrideOptions()
                )
            } catch (e: Exception) {
                Log.e(TAG, "tunnel reload failed", e)
                state.error = e.message ?: e.javaClass.simpleName
            }
        }.start()
    }

    private fun setupOnce() {
        synchronized(setupLock) {
            if (setupDone) return
            val opts = SetupOptions()
            opts.basePath = filesDir.absolutePath
            val work = File(filesDir, "box_work").apply { mkdirs() }
            val tmp = File(cacheDir, "box_tmp").apply { mkdirs() }
            opts.workingPath = work.absolutePath
            opts.tempPath = tmp.absolutePath
            // Same as the official sing-box app (Bugs.fixAndroidStack): the
            // Go network-stack workaround is required on modern Android.
            opts.fixAndroidStack = true
            opts.commandServerListenPort = 0
            opts.commandServerSecret = ""
            opts.logMaxLines = 3000
            opts.debug = false
            opts.crashReportSource = "Tunnel"
            opts.appVersion = packageManager.getPackageInfo(packageName, 0).let {
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode.toInt()
                else it.versionCode
            }.toString()
            opts.appMarketingVersion = "little-p"
            opts.oomKillerEnabled = false
            opts.oomKillerDisabled = false
            opts.oomMemoryLimit = 0L
            opts.powerReportEnabled = false
            opts.platformMetadata = "{}"
            Libbox.setup(opts)
            setupDone = true
        }
    }

    /** Tor must be up for the tunnel to be useful — start it automatically. */
    private fun ensureTorRunning() {
        val phase = TorManager.state.phase
        if (phase == TorManager.Phase.RUNNING || phase == TorManager.Phase.STARTING) return
        ContextCompat.startForegroundService(
            this,
            Intent(this, TorProxyService::class.java).setAction(TorProxyService.ACTION_START)
        )
    }

    private fun buildOverrideOptions(): OverrideOptions {
        val o = OverrideOptions()
        o.autoRedirect = false
        val apps = TunnelPrefs.apps(this)
        if (TunnelPrefs.excludeMode(this)) {
            // everything tunnels except the selected apps and little-p itself
            o.excludePackage = StringIteratorImpl(apps + packageName)
            o.includePackage = StringIteratorImpl(emptyList())
        } else {
            // only the selected apps tunnel; little-p itself never does
            o.includePackage = StringIteratorImpl(apps.filter { it != packageName })
            o.excludePackage = StringIteratorImpl(emptyList())
        }
        return o
    }

    // ---------------------------------------------------------------- openTun (called from Go)

    override fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("android: missing vpn permission")

        val builder = Builder()
            .setSession("little-p")
            .setMtu(options.mtu)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)

        val it4 = options.inet4Address
        while (it4.hasNext()) {
            val p = it4.next()
            builder.addAddress(p.address(), p.prefix())
        }
        val it6 = options.inet6Address
        while (it6.hasNext()) {
            val p = it6.next()
            builder.addAddress(p.address(), p.prefix())
        }

        if (options.autoRoute) {
            if (options.dnsMode?.value != Libbox.DNSModeDisabled) {
                val dns = options.dnsServerAddress
                while (dns.hasNext()) builder.addDnsServer(dns.next())
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val r4 = options.inet4RouteAddress
                var has4 = false
                while (r4.hasNext()) {
                    val p = r4.next()
                    builder.addRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                    has4 = true
                }
                if (!has4) builder.addRoute("0.0.0.0", 0)

                val r6 = options.inet6RouteAddress
                var has6 = false
                while (r6.hasNext()) {
                    val p = r6.next()
                    builder.addRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                    has6 = true
                }
                if (!has6) builder.addRoute("::", 0)

                val e4 = options.inet4RouteExcludeAddress
                while (e4.hasNext()) {
                    val p = e4.next()
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                }
                val e6 = options.inet6RouteExcludeAddress
                while (e6.hasNext()) {
                    val p = e6.next()
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                }
            } else {
                val rr4 = options.inet4RouteRange
                while (rr4.hasNext()) {
                    val p = rr4.next()
                    builder.addRoute(p.address(), p.prefix())
                }
                val rr6 = options.inet6RouteRange
                while (rr6.hasNext()) {
                    val p = rr6.next()
                    builder.addRoute(p.address(), p.prefix())
                }
            }

            val inc = options.includePackage
            while (inc.hasNext()) {
                val pkg = inc.next()
                try {
                    builder.addAllowedApplication(pkg)
                } catch (e: Exception) {
                    Log.w(TAG, "addAllowedApplication $pkg: ${e.message}")
                }
            }
            val exc = options.excludePackage
            while (exc.hasNext()) {
                val pkg = exc.next()
                try {
                    builder.addDisallowedApplication(pkg)
                } catch (e: Exception) {
                    Log.w(TAG, "addDisallowedApplication $pkg: ${e.message}")
                }
            }
        }

        val pfd = builder.establish()
            ?: error("android: the application is not prepared or is revoked")

        // The tunnel may have been stopped while establish() was running:
        // leaving the TUN alive would black-hole the traffic of the selected
        // apps with no service behind it. The generation check covers the
        // whole stop sequence (stopTunnel bumps the counter first).
        if (openTunGen != tunnelGen.get()) {
            runCatching { pfd.close() }
            error("android: tunnel was stopped during openTun")
        }

        runCatching { tunFd?.close() }
        tunFd = pfd
        return pfd.fd
    }

    // Sockets of little-p itself must bypass the VPN even in edge cases.
    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true
    override fun autoDetectInterfaceControl(fd: Int) {
        protect(fd)
    }

    // ---------------------------------------------------------------- default interface monitor

    @Synchronized
    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        ifaceListener = listener
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { pushDefaultInterface() }
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) { pushDefaultInterface() }
            override fun onLost(network: Network) { pushDefaultInterface() }
        }
        netCallback = cb
        try {
            cm.registerDefaultNetworkCallback(cb)
        } catch (e: Exception) {
            Log.w(TAG, "registerDefaultNetworkCallback: ${e.message}")
        }
        pushDefaultInterface()
    }

    private fun pushDefaultInterface() {
        val listener = ifaceListener ?: return
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val network = cm.activeNetwork
            if (network == null) {
                listener.updateDefaultInterface("", -1, false, false)
                return
            }
            val lp = cm.getLinkProperties(network) ?: return
            val name = lp.interfaceName ?: return
            val idx = JavaNetworkInterface.getByName(name)?.index ?: return
            listener.updateDefaultInterface(name, idx, false, false)
        } catch (e: Exception) {
            Log.w(TAG, "pushDefaultInterface: ${e.message}")
            logOnce("interfaces", "pushDefaultInterface failed: ${e.message}")
        }
    }

    @Synchronized
    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        ifaceListener = null
        netCallback?.let { cb ->
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
            } catch (e: Exception) { }
        }
        netCallback = null
        // nothing else to release on the Java side — Go releases its proxy itself
    }

    // ---------------------------------------------------------------- interfaces list

    override fun getInterfaces(): NetworkInterfaceIterator {
        val result = ArrayList<LibboxNetworkInterface>()
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val seen = HashSet<String>()
            for (network in cm.allNetworks) {
                val lp = cm.getLinkProperties(network) ?: continue
                val name = lp.interfaceName ?: continue
                if (!seen.add(name)) continue
                val jni = JavaNetworkInterface.getByName(name) ?: continue
                val caps = cm.getNetworkCapabilities(network)
                val type = when {
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> Libbox.InterfaceTypeWIFI
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> Libbox.InterfaceTypeCellular
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                }
                val ni = LibboxNetworkInterface()
                ni.index = jni.index
                ni.mtu = try { jni.mtu } catch (e: Exception) { 0 }
                ni.name = name
                // CRITICAL: libbox parses these with netip.MustParsePrefix, which
                // panics (a native crash) on a zone suffix. Android's
                // InetAddress.getHostAddress() returns link-local IPv6 as
                // "fe80::..%wlan0", so the zone must be stripped — rebuild the
                // address from raw bytes exactly like the official sing-box app.
                ni.addresses = StringIteratorImpl(
                    jni.interfaceAddresses.mapNotNull { ia ->
                        runCatching {
                            val host = if (ia.address is Inet6Address)
                                Inet6Address.getByAddress(ia.address.address).hostAddress
                            else
                                ia.address.hostAddress
                            if (host.isNullOrBlank()) null else "$host/${ia.networkPrefixLength}"
                        }.getOrNull()
                    }
                )
                // IFF_UP (0x1) always; IFF_RUNNING (0x40) for internet-capable
                // networks; IFF_LOOPBACK (0x8) and IFF_MULTICAST (0x1000) —
                // same as the official sing-box app.
                ni.flags = 1 or
                    (if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true) 0x40 else 0) or
                    (if (jni.isLoopback) 0x8 else 0) or
                    (if (jni.supportsMulticast()) 0x1000 else 0)
                ni.type = type
                ni.dnsServer = StringIteratorImpl(lp.dnsServers.mapNotNull { it.hostAddress })
                ni.gateway = StringIteratorImpl(lp.routes.mapNotNull { it.gateway?.hostAddress })
                ni.metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
                result.add(ni)
            }
        } catch (e: Exception) {
            Log.w(TAG, "getInterfaces: ${e.message}")
            // Surface it in the journal: an empty interface list makes every
            // sing-box dial fail with "no available network interface".
            logOnce("interfaces", "getInterfaces failed: ${e.message}")
        }
        return NetworkInterfaceIteratorImpl(result)
    }

    // ---------------------------------------------------------------- remaining PlatformInterface stubs

    override fun localDNSTransport(): LocalDNSTransport? = null

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String?,
        sourcePort: Int,
        destinationAddress: String?,
        destinationPort: Int
    ): ConnectionOwner = error("findConnectionOwner: not supported")

    override fun underNetworkExtension(): Boolean = false
    override fun underAppStore(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun readWIFIState(): WIFIState = WIFIState("", "")
    override fun clearDNSCache() {}
    override fun sendNotification(notification: BoxNotification?) { }
    override fun cancelNotification(identifier: String?, typeID: Int) { }
    override fun startNeighborMonitor(listener: NeighborUpdateListener) { }
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) { }
    override fun registerMyInterface(name: String?) { }
    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell() { }
    override fun openShellSession(
        user: PlatformUser?,
        command: String?,
        environ: StringIterator?,
        term: String?,
        rows: Int,
        cols: Int
    ): ShellSession = error("openShellSession: not supported")
    override fun lookupUser(username: String?): PlatformUser = error("lookupUser: not supported")
    override fun lookupSFTPServer(): String = error("lookupSFTPServer: not supported")
    override fun readSystemSSHHostKey(): String = error("readSystemSSHHostKey: not supported")
    override fun tailscaleHostname(): String = ""
    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions?): BridgeSession =
        error("createBridge: not supported")


    // ---------------------------------------------------------------- sing-box log tailer

    /**
     * Reads new sing-box log lines every LOG_POLL_MS and pushes ERROR/WARN
     * ones into the journal. Runs until the tunnel is stopped.
     */
    private fun startLogTailer() {
        stopLogTailer()
        val t = Thread {
            while (!stopping.get()) {
                try {
                    val f = File(singBoxLogPath)
                    if (f.exists()) {
                        truncateOversizedLog(f)
                        for (line in readNewLogLines(f)) {
                            val isErr = line.contains(" ERROR ")
                            val isWarn = line.contains(" WARN ")
                            if (!isErr && !isWarn) continue
                            logDeduped(line, isErr)
                        }
                    }
                } catch (e: Exception) {
                    // the file may be recreated mid-run — restart from zero
                    logTailOffset = 0
                }
                try {
                    Thread.sleep(LOG_POLL_MS)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }.apply { isDaemon = true; name = "tunnel-log-tailer" }
        logTailThread = t
        t.start()
    }

    /**
     * Journaling throttle: sing-box can emit the same error many times per
     * second (e.g. one per failed DNS exchange). The per-connection id and
     * the timestamp are stripped, and a repeated normalized message is
     * journaled at most once per 30 seconds.
     */
    private fun logDeduped(line: String, isError: Boolean) {
        val norm = line.trim()
            .replace(Regex("^\\+\\d{4} \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} "), "")
            .replace(Regex("\\[\\d+ \\d+ms\\]"), "")
        val now = System.currentTimeMillis()
        val last: Long
        synchronized(recentLogKeys) {
            last = recentLogKeys[norm] ?: 0
            if (recentLogKeys.size > 128) recentLogKeys.clear()
            recentLogKeys[norm] = now
        }
        if (now - last < LOG_DEDUP_MS) return
        if (isError) LogJournal.e("tunnel", norm) else LogJournal.w("tunnel", norm)
    }

    /** Like logDeduped but for one-off internal messages (no id/timestamp). */
    private fun logOnce(tag: String, message: String) {
        val now = System.currentTimeMillis()
        val last: Long
        synchronized(recentLogKeys) {
            last = recentLogKeys[message] ?: 0
            if (recentLogKeys.size > 128) recentLogKeys.clear()
            recentLogKeys[message] = now
        }
        if (now - last < LOG_DEDUP_MS) return
        LogJournal.w(tag, message)
    }

    private fun stopLogTailer() {
        val t = logTailThread
        logTailThread = null
        t?.interrupt()
    }

    /** Appends only lines beyond the last read offset; keeps the offset fresh. */
    private fun readNewLogLines(f: File): List<String> {
        val out = ArrayList<String>()
        val from = synchronized(this) { logTailOffset }
        f.useLines { lines ->
            var i = 0L
            for (raw in lines) {
                if (i >= from) out.add(raw)
                i++
                if (out.size > 400) break
            }
        }
        synchronized(this) { logTailOffset = from + out.size }
        return out
    }

    /** Keeps the sing-box log from growing without bound (rotates to the last 512 KB). */
    private fun truncateOversizedLog(f: File) {
        if (f.length() <= LOG_MAX_BYTES) return
        val lines = f.readLines()
        val keep = lines.takeLast((LOG_KEEP_BYTES / 120).toInt())
        val tmp = File(singBoxLogPath + ".tmp")
        tmp.writeText(keep.joinToString("\n", postfix = "\n"))
        if (tmp.renameTo(f)) synchronized(this) { logTailOffset = 0 }
    }

    /** Dumps the last sing-box log lines into the journal (used on start failure). */
    private fun dumpLogTail() {
        runCatching {
            val f = File(singBoxLogPath)
            if (!f.exists()) return
            val tail = f.readLines().takeLast(15)
            for (line in tail) LogJournal.i("tunnel", line.trim())
        }
    }

    // ---------------------------------------------------------------- CommandServerHandler

    override fun serviceStop() {
        mainHandler.post { stopTunnel() }
    }

    override fun serviceReload() {
        runCatching {
            commandServer?.startOrReloadService(
                TunnelConfig.build(singBoxLogPath),
                buildOverrideOptions()
            )
        }
    }

    override fun getSystemProxyStatus(): SystemProxyStatus {
        val s = SystemProxyStatus()
        s.available = false
        s.enabled = false
        return s
    }

    override fun setSystemProxyEnabled(enabled: Boolean) { }
    override fun triggerNativeCrash() { }
    override fun writeDebugMessage(message: String?) {
        Log.d(TAG, message ?: "")
    }
    override fun connectSSHAgent(): Int = -1

    // ---------------------------------------------------------------- VPN service events

    override fun onRevoke() {
        // the user switched off / replaced the VPN in system settings
        stopTunnel()
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- notification

    private fun startForegroundCompat() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else if (Build.VERSION.SDK_INT >= 29) {
            @Suppress("DEPRECATION")
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 33) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun updateNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun buildNotification(): Notification {
        val title = when (state.phase) {
            TunnelState.Phase.STARTING -> getString(R.string.notif_tunnel_starting)
            TunnelState.Phase.ON -> getString(R.string.notif_tunnel_on)
            TunnelState.Phase.STOPPING -> getString(R.string.notif_tunnel_starting)
            TunnelState.Phase.OFF -> getString(R.string.tunnel_status_off)
        }
        val pi = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_littlep)
            .setContentTitle(title)
            .setContentText(getString(R.string.notif_port))
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}

/** Minimal StringIterator implementation passed back into libbox. */
class StringIteratorImpl(values: Collection<String>) : StringIterator {
    private val items = ArrayList(values)
    private var idx = 0

    override fun len(): Int = items.size
    override fun hasNext(): Boolean = idx < items.size
    override fun next(): String = items[idx++]
}

/** Minimal NetworkInterfaceIterator implementation passed back into libbox. */
class NetworkInterfaceIteratorImpl(
    private val items: List<LibboxNetworkInterface>
) : NetworkInterfaceIterator {
    private var idx = 0

    override fun hasNext(): Boolean = idx < items.size
    override fun next(): LibboxNetworkInterface = items[idx++]
}
