package org.littlep.proxy

import android.Manifest
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.ScrollView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.littlep.proxy.tunnel.AppPickerActivity
import org.littlep.proxy.tunnel.TunnelState
import org.littlep.proxy.tunnel.TunnelVpnService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Status screen (phone + Android TV, D-pad friendly):
 * tor state/PID, bootstrap progress, exit IP/country/ISP, RX/TX speed,
 * bridge count, the SOCKS5 port clients must connect to,
 * and the actions: check connection / update bridges / manual bridges /
 * check updates / start & stop tor (stop works in any phase, even when
 * bootstrap is stuck).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var txtStatus: TextView
    private lateinit var progressBootstrap: ProgressBar
    private lateinit var txtBootstrap: TextView
    private lateinit var txtError: TextView
    private lateinit var txtWarning: TextView
    private lateinit var txtExitIp: TextView
    private lateinit var txtExitCountry: TextView
    private lateinit var txtExitIsp: TextView
    private lateinit var txtRx: TextView
    private lateinit var txtTx: TextView
    private lateinit var txtBridges: TextView
    private lateinit var txtPort: TextView
    private lateinit var txtLanguage: TextView
    private lateinit var txtVersion: TextView
    private lateinit var btnCheck: Button
    private lateinit var btnBridges: Button
    private lateinit var btnBridgesManual: Button
    private lateinit var btnUpdate: Button
    private lateinit var btnStartStop: Button
    private lateinit var txtTunnelStatus: TextView
    private lateinit var btnTunnelApps: Button
    private lateinit var btnTunnelToggle: Button

    // ---------------- tabs / journal ----------------
    private lateinit var btnTabMain: Button
    private lateinit var btnTabLog: Button
    private lateinit var contentMain: View
    private lateinit var contentLog: View
    private lateinit var scrollLog: ScrollView
    private lateinit var txtLog: TextView
    private lateinit var txtLogInfo: TextView
    private lateinit var btnLogClear: Button
    private var showLog = false

    /** Remembered “don’t show again” for the MIUI background-setup dialog. */
    private val bgPrefs: SharedPreferences by lazy {
        getSharedPreferences("littlep_bg", Context.MODE_PRIVATE)
    }

    private val handler = Handler(Looper.getMainLooper())

    private val pollRunnable = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 500)
        }
    }

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
            if (id > 0 && id == Updater.pendingDownloadId) {
                if (Updater.isDownloadOk(this@MainActivity, id)) {
                    LogJournal.i("update", getString(R.string.log_update_downloaded))
                    Updater.promptInstall(this@MainActivity)
                } else {
                    Updater.clearPending()
                    LogJournal.w("update", getString(R.string.log_update_download_failed))
                    Toast.makeText(this@MainActivity, R.string.update_install_error, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        txtStatus = findViewById(R.id.txtStatus)
        progressBootstrap = findViewById(R.id.progressBootstrap)
        txtBootstrap = findViewById(R.id.txtBootstrap)
        txtError = findViewById(R.id.txtError)
        txtWarning = findViewById(R.id.txtWarning)
        txtExitIp = findViewById(R.id.txtExitIp)
        txtExitCountry = findViewById(R.id.txtExitCountry)
        txtExitIsp = findViewById(R.id.txtExitIsp)
        txtRx = findViewById(R.id.txtRx)
        txtTx = findViewById(R.id.txtTx)
        txtBridges = findViewById(R.id.txtBridges)
        txtPort = findViewById(R.id.txtPort)
        txtLanguage = findViewById(R.id.txtLanguage)
        txtVersion = findViewById(R.id.txtVersion)
        btnCheck = findViewById(R.id.btnCheck)
        btnBridges = findViewById(R.id.btnBridges)
        btnBridgesManual = findViewById(R.id.btnBridgesManual)
        btnUpdate = findViewById(R.id.btnUpdate)
        btnStartStop = findViewById(R.id.btnStartStop)
        txtTunnelStatus = findViewById(R.id.txtTunnelStatus)
        btnTunnelApps = findViewById(R.id.btnTunnelApps)
        btnTunnelToggle = findViewById(R.id.btnTunnelToggle)

        btnTabMain = findViewById(R.id.btnTabMain)
        btnTabLog = findViewById(R.id.btnTabLog)
        contentMain = findViewById(R.id.contentMain)
        contentLog = findViewById(R.id.contentLog)
        scrollLog = findViewById(R.id.scrollLog)
        txtLog = findViewById(R.id.txtLog)
        txtLogInfo = findViewById(R.id.txtLogInfo)
        btnLogClear = findViewById(R.id.btnLogClear)

        btnTabMain.setOnClickListener { selectTab(showLogTab = false) }
        btnTabLog.setOnClickListener { selectTab(showLogTab = true) }
        btnLogClear.setOnClickListener {
            LogJournal.clear()
            renderLog()
        }
        selectTab(showLogTab = false)

        txtVersion.text = currentVersionLabel()
        TorManager.computePtAvailability(this)
        // refresh bridges at the first successful opportunity (silent,
        // the fresh lines are persisted and survive restarts)
        TorManager.autoUpdateBridges(applicationContext)

        // Stop must work from every phase (STOPPED does nothing, it is a no-op inside).
        btnStartStop.setOnClickListener {
            if (TorManager.state.phase == TorManager.Phase.STOPPED) startTor() else stopTor()
        }

        btnCheck.setOnClickListener {
            btnCheck.isEnabled = false
            txtExitIp.text = getString(R.string.checking)
            TorManager.checkConnection { ok ->
                btnCheck.isEnabled = true
                Toast.makeText(
                    this,
                    getString(if (ok) R.string.toast_check_ok else R.string.toast_check_fail),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        btnBridges.setOnClickListener {
            btnBridges.isEnabled = false
            TorManager.updateBridges(this) { ok, count ->
                btnBridges.isEnabled = true
                Toast.makeText(
                    this,
                    if (ok) getString(R.string.toast_bridges_ok, count)
                    else getString(R.string.toast_bridges_fail),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        btnBridgesManual.setOnClickListener { showManualBridgesDialog() }

        btnUpdate.setOnClickListener { checkForUpdates(manual = true) }

        // ---------------- per-app VPN tunnel ----------------
        btnTunnelApps.setOnClickListener {
            startActivity(Intent(this, AppPickerActivity::class.java))
        }
        btnTunnelToggle.setOnClickListener {
            if (TunnelVpnService.isOn) {
                TunnelVpnService.stop(this)
            } else {
                startTunnel()
            }
        }

        requestNotificationPermissionIfNeeded()

        // silent update check on every launch; the dialog appears only when
        // a newer build is actually available
        checkForUpdates(manual = false)
    }

    override fun onStart() {
        super.onStart()
        render()
        handler.postDelayed(pollRunnable, 500)
        ContextCompat.registerReceiver(
            this, downloadReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        // A download may have finished while the app was in the background —
        // offer the install right away.
        Updater.consumePendingInstall(this)

        // Live journal updates while the log tab is on screen.
        LogJournal.listener = { renderLog() }
        // a previous run may have died with an uncaught exception — the
        // in-memory journal is lost, so re-show the saved stack trace here
        CrashGuard.consumePending(this)?.let { trace ->
            LogJournal.e("crash", trace)
            selectTab(true)
        }
        if (showLog) renderLog()
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(pollRunnable)
        LogJournal.listener = null
        try { unregisterReceiver(downloadReceiver) } catch (e: Exception) { }
    }

    private fun startTor() {
        val i = Intent(this, TorProxyService::class.java)
            .setAction(TorProxyService.ACTION_START)
        ContextCompat.startForegroundService(this, i)
    }

    private fun stopTor() {
        val i = Intent(this, TorProxyService::class.java)
            .setAction(TorProxyService.ACTION_STOP)
        startService(i)
    }

    // ---------------------------------------------------------------- tunnel

    private fun startTunnel() {
        // Show the MIUI background-setup dialog once (unless the user opted out).
        if (bgPrefs.getBoolean("tunnel_bg_dont_show", false)) {
            startTunnelInner()
        } else if (!bgPrefs.getBoolean("tunnel_bg_shown", false)) {
            showTunnelSetupDialog()
        } else {
            startTunnelInner()
        }
    }

    private fun startTunnelInner() {
        try {
            val consent = VpnService.prepare(this)
            if (consent != null) {
                @Suppress("DEPRECATION")
                startActivityForResult(consent, REQ_VPN)
            } else {
                TunnelVpnService.start(this)
            }
        } catch (e: Exception) {
            Toast.makeText(this, R.string.tunnel_vpn_denied, Toast.LENGTH_LONG).show()
        }
    }

    /** One-shot dialog explaining the MIUI battery/autostart settings needed for a stable tunnel. */
    private fun showTunnelSetupDialog() {
        val openSettings = bgPrefs.getBoolean("tunnel_bg_opened_settings", false)
        val builder = AlertDialog.Builder(this)
        builder.setTitle(R.string.tunnel_bg_title)
        builder.setMessage(R.string.tunnel_bg_msg)
        builder.setCancelable(false)

        val checks = ArrayList<String>()
        if (!openSettings) checks.add(getString(R.string.tunnel_bg_open_settings))
        checks.add(getString(R.string.tunnel_bg_understand))
        if (!bgPrefs.getBoolean("tunnel_bg_dont_show", false)) {
            checks.add(getString(R.string.tunnel_bg_dont_show))
        }

        builder.setItems(checks.toTypedArray() as Array<CharSequence>) { _, which ->
            val choice = checks[which]
            when {
                choice == getString(R.string.tunnel_bg_open_settings) -> {
                    bgPrefs.edit()
                        .putBoolean("tunnel_bg_opened_settings", true)
                        .putBoolean("tunnel_bg_shown", true)
                        .apply()
                    val intent = Intent(Settings.ACTION_APP_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:${packageName}"))
                    startActivity(intent)
                }
                choice == getString(R.string.tunnel_bg_understand) -> {
                    bgPrefs.edit().putBoolean("tunnel_bg_shown", true).apply()
                    startTunnelInner()
                }
                choice == getString(R.string.tunnel_bg_dont_show) -> {
                    bgPrefs.edit()
                        .putBoolean("tunnel_bg_dont_show", true)
                        .putBoolean("tunnel_bg_shown", true)
                        .apply()
                    startTunnelInner()
                }
            }
        }
        builder.show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                TunnelVpnService.start(this)
            } else {
                Toast.makeText(this, R.string.tunnel_vpn_denied, Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        private const val REQ_VPN = 42
    }

    // ---------------------------------------------------------------- bridges dialog

    /**
     * «Мои мосты»: the Сохранить / Очистить buttons sit ABOVE the input field —
     * with a large pasted list the field scrolls internally, while the buttons
     * always stay visible and reachable (phone + Android TV D-pad).
     */
    private fun showManualBridgesDialog() {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val dp = { v: Int -> (v * density).toInt() }

        val input = EditText(this).apply {
            gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 6
            setText(TorManager.manualBridgesText(applicationContext))
            setSelection(text.length)
        }

        val hint = TextView(this).apply {
            setText(R.string.bridges_manual_hint)
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
        }

        val btnSave = Button(this).apply { setText(R.string.bridges_save) }
        val btnClear = Button(this).apply { setText(R.string.bridges_clear) }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btnSave, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(
                btnClear,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(8) }
            )
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(btnRow)
            addView(
                hint,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(10) }
            )
            addView(
                input,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(8) }
            )
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.bridges_manual_title)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .show()

        btnSave.setOnClickListener {
            dialog.dismiss()
            TorManager.setManualBridges(applicationContext, input.text.toString()) { count, skipped ->
                val base = if (count == 0) getString(R.string.toast_manual_default)
                else getString(R.string.toast_manual_saved, count)
                val full = if (skipped > 0) base + " " + getString(R.string.toast_manual_skipped, skipped)
                else base
                Toast.makeText(this, full, Toast.LENGTH_LONG).show()
            }
        }
        btnClear.setOnClickListener {
            // wipe the saved list, keep the dialog open so new lines can be pasted
            input.setText("")
            TorManager.setManualBridges(applicationContext, "") { _, _ -> }
            Toast.makeText(this, R.string.toast_manual_default, Toast.LENGTH_SHORT).show()
            input.requestFocus()
        }
    }

    // ---------------------------------------------------------------- updates

    private fun currentVersionLabel(): String = getString(
        R.string.version_label,
        Updater.installedVersionName(this),
        Updater.installedVersionCode(this)
    )

    private fun checkForUpdates(manual: Boolean) {
        btnUpdate.isEnabled = false
        txtVersion.text = getString(R.string.update_checking)
        Updater.check(applicationContext) { result ->
            btnUpdate.isEnabled = true
            when (result) {
                is Updater.Result.UpToDate -> {
                    txtVersion.text = currentVersionLabel()
                    if (manual) {
                        Toast.makeText(this, R.string.update_none, Toast.LENGTH_SHORT).show()
                    }
                }
                is Updater.Result.UpdateAvailable -> {
                    txtVersion.text = currentVersionLabel()
                    showUpdateDialog(result.info)
                }
                is Updater.Result.Error -> {
                    txtVersion.text = currentVersionLabel()
                    if (manual) {
                        Toast.makeText(
                            this,
                            getString(R.string.update_failed, result.message),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun showUpdateDialog(info: Updater.Info) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_available_title, info.versionName))
            .setMessage(getString(R.string.update_available_msg, info.versionName, info.notes ?: ""))
            .setPositiveButton(R.string.update_download) { _, _ -> downloadUpdate(info) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun downloadUpdate(info: Updater.Info) {
        if (!packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, R.string.update_need_permission, Toast.LENGTH_LONG).show()
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Exception) {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            }
            return
        }
        if (Updater.download(applicationContext, info)) {
            Toast.makeText(this, R.string.update_downloading, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, R.string.update_install_error, Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------- tabs / journal

    private fun selectTab(showLogTab: Boolean) {
        showLog = showLogTab
        contentMain.visibility = if (showLogTab) View.GONE else View.VISIBLE
        contentLog.visibility = if (showLogTab) View.VISIBLE else View.GONE
        val selected = ContextCompat.getColor(this, R.color.purple)
        val idle = ContextCompat.getColor(this, R.color.text_secondary)
        btnTabMain.setTextColor(if (showLogTab) idle else selected)
        btnTabLog.setTextColor(if (showLogTab) selected else idle)
        if (showLogTab) renderLog()
    }

    /** True while the log view sits at (or near) the bottom edge. */
    private fun isLogAtBottom(): Boolean {
        val child = scrollLog.getChildAt(0) ?: return true
        return scrollLog.height + scrollLog.scrollY >= child.bottom - 120
    }

    private fun renderLog() {
        if (!showLog) return
        val entries = LogJournal.snapshot()
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val atBottom = isLogAtBottom()
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)

        if (entries.isEmpty()) {
            txtLog.text = getString(R.string.log_empty)
            txtLog.setTextColor(secondary)
        } else {
            val info = ContextCompat.getColor(this, R.color.text_primary)
            val warn = ContextCompat.getColor(this, R.color.yellow)
            val err = ContextCompat.getColor(this, R.color.red)
            val sb = SpannableStringBuilder()
            for (e in entries) {
                val start = sb.length
                sb.append(fmt.format(Date(e.timeMillis)))
                    .append("  [").append(e.tag).append("]  ")
                    .append(e.message)
                    .append('\n')
                sb.setSpan(
                    ForegroundColorSpan(
                        when (e.level) {
                            LogJournal.Level.INFO -> info
                            LogJournal.Level.WARN -> warn
                            LogJournal.Level.ERROR -> err
                        }
                    ),
                    start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            txtLog.setTextColor(info)
            txtLog.text = sb
        }
        txtLogInfo.text = getString(R.string.log_count, entries.size)
        if (atBottom) scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------------------------------------------------------------- render

    private fun render() {
        val st = TorManager.state

        when (st.phase) {
            TorManager.Phase.STOPPED -> {
                txtStatus.text = getString(R.string.status_stopped)
                txtStatus.setTextColor(ContextCompat.getColor(this, R.color.red))
                btnStartStop.text = getString(R.string.btn_start)
                btnStartStop.isEnabled = true
            }
            TorManager.Phase.STARTING -> {
                txtStatus.text = getString(R.string.status_starting)
                txtStatus.setTextColor(ContextCompat.getColor(this, R.color.yellow))
                // the button stays active: if bootstrap hangs (e.g. "conn_done_pt")
                // the user must be able to stop right away
                btnStartStop.text = getString(R.string.btn_stop)
                btnStartStop.isEnabled = true
            }
            TorManager.Phase.RUNNING -> {
                txtStatus.text = getString(R.string.status_running, st.pid?.toString() ?: "—")
                txtStatus.setTextColor(ContextCompat.getColor(this, R.color.green))
                btnStartStop.text = getString(R.string.btn_stop)
                btnStartStop.isEnabled = true
            }
            TorManager.Phase.STOPPING -> {
                txtStatus.text = getString(R.string.status_stopping)
                txtStatus.setTextColor(ContextCompat.getColor(this, R.color.yellow))
                btnStartStop.text = getString(R.string.btn_stop)
                btnStartStop.isEnabled = true
            }
        }

        progressBootstrap.progress = st.bootstrapPercent
        txtBootstrap.text = st.bootstrapSummary?.let {
            getString(R.string.bootstrap, st.bootstrapPercent, it)
        } ?: getString(R.string.bootstrap_unknown)

        if (st.exitIp == null) {
            txtExitIp.text =
                if (st.checking) getString(R.string.checking) else getString(R.string.exit_unknown)
            txtExitCountry.text = ""
            txtExitIsp.text = ""
        } else {
            txtExitIp.text = getString(R.string.exit_ip, st.exitIp)
            txtExitCountry.text = getString(
                R.string.exit_country,
                st.exitCountry ?: "—",
                st.exitCountryCode ?: "—"
            )
            txtExitIsp.text = getString(R.string.exit_isp, st.exitIsp ?: "—")
        }

        txtRx.text = getString(R.string.speed_rx, Format.bytesPerSec(st.rxSpeed))
        txtTx.text = getString(R.string.speed_tx, Format.bytesPerSec(st.txSpeed))
        txtBridges.text = getString(R.string.bridges_info, st.bridgeCount)

        if (st.ptMissing.isNotEmpty()) {
            txtWarning.text = getString(R.string.warning_pt_missing, st.ptMissing.joinToString(", "))
            txtWarning.visibility = View.VISIBLE
        } else if (bootstrapStallMinutes(st) >= 2) {
            // Tor sits at a low bootstrap for minutes — most likely the bridges
            // are unreachable (dead / blocked); tell the user what to do
            txtWarning.text = getString(
                R.string.warning_bootstrap_stuck,
                st.bootstrapPercent,
                bootstrapStallMinutes(st)
            )
            txtWarning.visibility = View.VISIBLE
        } else {
            txtWarning.visibility = View.GONE
        }
        txtError.visibility = if (st.error != null) View.VISIBLE else View.GONE
        if (st.error != null) {
            txtError.text = getString(R.string.error_prefix, st.error)
        }

        renderTunnel()

        val locale = resources.configuration.locales[0]
        val langName = locale.displayLanguage
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
        txtLanguage.text = getString(R.string.language, langName)
    }

    /** Minutes since the last bootstrap progress change (0 while not bootstrapping slowly). */
    private fun bootstrapStallMinutes(st: TorManager.State): Long {
        if (st.phase != TorManager.Phase.RUNNING || st.bootstrapPercent !in 1..99) return 0
        return (System.currentTimeMillis() - st.bootstrapChangedAt) / 60_000
    }

    private fun renderTunnel() {
        when (TunnelState.phase) {
            TunnelState.Phase.OFF -> {
                txtTunnelStatus.text = getString(R.string.tunnel_status_off)
                txtTunnelStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                btnTunnelToggle.text = getString(R.string.btn_tunnel_on)
                btnTunnelToggle.isEnabled = true
            }
            TunnelState.Phase.STARTING -> {
                txtTunnelStatus.text = getString(R.string.tunnel_status_starting)
                txtTunnelStatus.setTextColor(ContextCompat.getColor(this, R.color.yellow))
                btnTunnelToggle.text = getString(R.string.btn_tunnel_off)
                btnTunnelToggle.isEnabled = true
            }
            TunnelState.Phase.ON -> {
                txtTunnelStatus.text = getString(R.string.tunnel_status_on)
                txtTunnelStatus.setTextColor(ContextCompat.getColor(this, R.color.green))
                btnTunnelToggle.text = getString(R.string.btn_tunnel_off)
                btnTunnelToggle.isEnabled = true
            }
            TunnelState.Phase.STOPPING -> {
                txtTunnelStatus.text = getString(R.string.tunnel_status_stopping)
                txtTunnelStatus.setTextColor(ContextCompat.getColor(this, R.color.yellow))
                btnTunnelToggle.text = getString(R.string.btn_tunnel_off)
                btnTunnelToggle.isEnabled = true
            }
        }
        TunnelState.error?.let {
            txtTunnelStatus.text = getString(R.string.tunnel_status_error, it)
            txtTunnelStatus.setTextColor(ContextCompat.getColor(this, R.color.red))
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}
