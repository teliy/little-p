package org.littlep.proxy

import org.junit.Assert.assertEquals
import org.junit.Test

class FormatTest {
    @Test
    fun `bytes`() {
        assertEquals("512 B/s", Format.bytesPerSec(512))
    }
    @Test
    fun `kilobytes`() {
        assertEquals("2.0 KB/s", Format.bytesPerSec(2048))
    }
    @Test
    fun `megabytes`() {
        assertEquals("1.5 MB/s", Format.bytesPerSec((1.5 * 1024 * 1024).toLong()))
    }
    @Test
    fun `zero`() {
        assertEquals("0 B/s", Format.bytesPerSec(0))
    }
}
