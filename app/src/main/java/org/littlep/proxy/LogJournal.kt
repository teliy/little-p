package org.littlep.proxy

import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * In-memory event journal shared by all app components: tor lifecycle,
 * control-protocol events, the VPN tunnel and the updater. Backed by a
 * bounded ring buffer (oldest entries are dropped first); the UI observes
 * changes through a single listener that is always invoked on the main
 * thread, so readers never see a partially mutated snapshot.
 *
 * Messages are pre-localized by the callers (they carry their own Context);
 * the journal itself only stores time/level/tag/message.
 */
object LogJournal {

    enum class Level { INFO, WARN, ERROR }

    data class Entry(
        val timeMillis: Long,
        val level: Level,
        val tag: String,
        val message: String
    )

    private const val MAX_ENTRIES = 500

    private val entries = ArrayDeque<Entry>(MAX_ENTRIES)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Set by the UI while the log tab is visible; invoked on the main thread. */
    @Volatile var listener: (() -> Unit)? = null

    fun i(tag: String, message: String) = add(Level.INFO, tag, message)
    fun w(tag: String, message: String) = add(Level.WARN, tag, message)
    fun e(tag: String, message: String) = add(Level.ERROR, tag, message)

    private fun add(level: Level, tag: String, message: String) {
        val entry = Entry(System.currentTimeMillis(), level, tag, message)
        synchronized(entries) {
            if (entries.size >= MAX_ENTRIES) entries.removeFirst()
            entries.addLast(entry)
        }
        when (level) {
            Level.INFO -> Log.i("littlep/$tag", message)
            Level.WARN -> Log.w("littlep/$tag", message)
            Level.ERROR -> Log.e("littlep/$tag", message)
        }
        mainHandler.post { listener?.invoke() }
    }

    /** Stable copy of all entries (oldest first). */
    fun snapshot(): List<Entry> = synchronized(entries) { entries.toList() }

    fun size(): Int = synchronized(entries) { entries.size }

    /** Drops every stored entry (the UI shows the empty hint afterwards). */
    fun clear() {
        synchronized(entries) { entries.clear() }
    }
}
