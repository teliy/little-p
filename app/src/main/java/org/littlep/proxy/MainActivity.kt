package org.littlep.proxy

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Status screen (phone + Android TV, D-pad friendly):
 * tor state/PID, bootstrap progress, exit IP/country/ISP, RX/TX speed,
 * snowflake bridge count, the SOCKS5 port clients must connect to,
 * and the three actions: check connection / update bridges / stop tor.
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
    private lateinit var btnCheck: Button
    private lateinit var btnBridges: Button
    private lateinit var btnStartStop: Button

    private val handler = Handler(Looper.getMainLooper())

    private val pollRunnable = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 500)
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
        btnCheck = findViewById(R.id.btnCheck)
        btnBridges = findViewById(R.id.btnBridges)
        btnStartStop = findViewById(R.id.btnStartStop)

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

        requestNotificationPermissionIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        render()
        handler.postDelayed(pollRunnable, 500)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(pollRunnable)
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
                btnStartStop.isEnabled = false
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
                btnStartStop.isEnabled = false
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

        txtWarning.visibility =
            if (st.snowflakeMissing && st.phase != TorManager.Phase.STOPPED) View.VISIBLE else View.GONE
        txtError.visibility = if (st.error != null) View.VISIBLE else View.GONE
        if (st.error != null) {
            txtError.text = getString(R.string.error_prefix, st.error)
        }

        val locale = resources.configuration.locales[0]
        val langName = locale.displayLanguage
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
        txtLanguage.text = getString(R.string.language, langName)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}
