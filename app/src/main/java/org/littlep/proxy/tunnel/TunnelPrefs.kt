package org.littlep.proxy.tunnel

import android.content.Context
import android.content.SharedPreferences

/**
 * Persisted per-app tunnel settings: the mode (include / exclude) and the
 * selected application package names.
 */
object TunnelPrefs {

    private const val FILE = "tunnel_prefs"
    private const val KEY_MODE = "mode" // "include" | "exclude"
    private const val KEY_APPS = "apps"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** true = the SELECTED apps are excluded, everything else goes through Tor. */
    fun excludeMode(context: Context): Boolean =
        prefs(context).getString(KEY_MODE, "include") == "exclude"

    fun setExcludeMode(context: Context, value: Boolean) {
        prefs(context).edit()
            .putString(KEY_MODE, if (value) "exclude" else "include")
            .apply()
    }

    fun apps(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_APPS, emptySet())?.toSet() ?: emptySet()

    fun setApps(context: Context, apps: Set<String>) {
        prefs(context).edit().putStringSet(KEY_APPS, apps).apply()
    }
}
