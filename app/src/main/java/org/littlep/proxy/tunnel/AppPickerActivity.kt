package org.littlep.proxy.tunnel

import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.littlep.proxy.R

/**
 * App picker for the per-app VPN tunnel (phone + Android TV, D-pad friendly).
 *
 * Two modes:
 *  - include (default): ONLY the selected apps go through Tor;
 *  - exclude (switch on): everything goes through Tor EXCEPT the selected apps.
 */
class AppPickerActivity : AppCompatActivity() {

    private class AppEntry(val pkg: String, val label: String, val icon: Drawable?)

    private val entries = ArrayList<AppEntry>()
    private val shown = ArrayList<AppEntry>()
    private val selected = LinkedHashSet<String>()

    private lateinit var adapter: AppsAdapter
    private lateinit var listApps: ListView
    private lateinit var swExclude: Switch
    private lateinit var txtMode: TextView
    private lateinit var txtSelected: TextView
    private lateinit var search: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_picker)

        swExclude = findViewById(R.id.swExclude)
        txtMode = findViewById(R.id.txtMode)
        txtSelected = findViewById(R.id.txtSelected)
        search = findViewById(R.id.txtSearch)
        listApps = findViewById(R.id.listApps)

        swExclude.isChecked = TunnelPrefs.excludeMode(this)
        selected.addAll(TunnelPrefs.apps(this))
        updateModeLabel()
        updateSelectedLabel()

        adapter = AppsAdapter()
        listApps.adapter = adapter
        listApps.setOnItemClickListener { _, _, position, _ ->
            val entry = shown[position]
            if (selected.contains(entry.pkg)) selected.remove(entry.pkg) else selected.add(entry.pkg)
            adapter.notifyDataSetChanged()
            updateSelectedLabel()
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { }
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { }
            override fun afterTextChanged(s: Editable?) { refilter() }
        })

        swExclude.setOnCheckedChangeListener { _, _ -> updateModeLabel() }

        findViewById<View>(R.id.btnSave).setOnClickListener { save() }

        // loading the app list takes a moment (icons) — do it off the UI thread
        Thread {
            val loaded = loadApps()
            runOnUiThread {
                entries.clear()
                entries.addAll(loaded)
                refilter()
            }
        }.start()
    }

    private fun loadApps(): List<AppEntry> {
        val pm = packageManager
        val merged = LinkedHashMap<String, AppEntry>()

        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val leanback = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)

        val queries = ArrayList(pm.queryIntentActivities(launcher, 0))
        queries.addAll(pm.queryIntentActivities(leanback, 0))
        for (ri in queries) {
            val pkg = ri.activityInfo.packageName
            if (pkg == packageName) continue // little-p itself is never tunnelled
            if (merged.containsKey(pkg)) continue
            val label = try { ri.loadLabel(pm)?.toString() ?: pkg } catch (e: Exception) { pkg }
            val icon = try { ri.loadIcon(pm) } catch (e: Exception) { null }
            merged[pkg] = AppEntry(pkg, label, icon)
        }
        return merged.values.sortedBy { it.label.lowercase() }
    }

    private fun refilter() {
        val q = search.text.toString().trim().lowercase()
        shown.clear()
        for (e in entries) {
            if (q.isEmpty() || e.label.lowercase().contains(q) || e.pkg.lowercase().contains(q)) {
                shown.add(e)
            }
        }
        adapter.notifyDataSetChanged()
        listApps.post {
            findViewById<TextView>(R.id.txtEmpty).visibility =
                if (shown.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun updateModeLabel() {
        txtMode.text = getString(
            if (swExclude.isChecked) R.string.picker_mode_exclude else R.string.picker_mode_include
        )
    }

    private fun updateSelectedLabel() {
        txtSelected.text = getString(R.string.picker_selected, selected.size)
    }

    private fun save() {
        TunnelPrefs.setApps(this, selected)
        TunnelPrefs.setExcludeMode(this, swExclude.isChecked)
        if (TunnelVpnService.isOn) TunnelVpnService.reloadApps(this)
        Toast.makeText(this, R.string.tunnel_toast_saved, Toast.LENGTH_SHORT).show()
        finish()
    }

    private inner class AppsAdapter : BaseAdapter() {
        override fun getCount(): Int = shown.size
        override fun getItem(position: Int): Any = shown[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(this@AppPickerActivity)
                .inflate(R.layout.item_app, parent, false)
            val entry = shown[position]
            val icon = view.findViewById<ImageView>(R.id.appIcon)
            val label = view.findViewById<TextView>(R.id.appLabel)
            val pkg = view.findViewById<TextView>(R.id.appPackage)
            val box = view.findViewById<CheckBox>(R.id.appCheck)

            if (entry.icon != null) {
                icon.setImageDrawable(entry.icon)
            } else {
                icon.setImageResource(android.R.drawable.ic_menu_manage)
            }
            label.text = entry.label
            pkg.text = entry.pkg
            box.isChecked = selected.contains(entry.pkg)
            return view
        }
    }
}
