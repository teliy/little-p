package org.littlep.proxy

import java.util.Locale

/** Human-readable transfer speed, like "1.0 KB/s". */
object Format {

    fun bytesPerSec(bytesPerSecond: Long): String {
        val kb = bytesPerSecond / 1024.0
        val mb = kb / 1024.0
        return when {
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB/s", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.1f KB/s", kb)
            else -> "$bytesPerSecond B/s"
        }
    }
}
