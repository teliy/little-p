package org.littlep.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for TorManager.parseBridgeLines — the piece that parses
 * user-provided and auto-fetched bridge lines before they are written to
 * torrc. A bad line here can abort the whole tor config, so the parser
 * deserves explicit coverage.
 */
class BridgeParserTest {

    @Test
    fun `obfs4 line is kept`() {
        val (kept, skipped) = TorManager.parseBridgeLines(
            "obfs4 198.51.100.1:443 ABCDEF0123456789ABCDEF0123456789ABCDEF01 cert=abcdef0123 iat-mode=1"
        )
        assertEquals(listOf("obfs4 198.51.100.1:443 ABCDEF0123456789ABCDEF0123456789ABCDEF01 cert=abcdef0123 iat-mode=1"), kept)
        assertEquals(0, skipped)
    }

    @Test
    fun `short snowflake line is completed with rendezvous args`() {
        val (kept, skipped) = TorManager.parseBridgeLines(
            "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72"
        )
        assertEquals(1, kept.size)
        assertEquals(0, skipped)
        assertTrue(
            kept[0].startsWith(
                "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 "
            )
        )
        assertTrue(kept[0].contains("url=https://snowflake-broker.torproject.net/"))
        assertTrue(kept[0].contains("ice=stun:"))
    }

    @Test
    fun `full snowflake line with url is kept as is`() {
        val line = "snowflake 192.0.2.5:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 " +
            "fingerprint=2B280B23E1107BB62ABFC40DDCC8824814F80A72 " +
            "url=https://snowflake-broker.torproject.net/ front=www.google.com ice=stun:stun.antisip.com:3478"
        val (kept, skipped) = TorManager.parseBridgeLines(line)
        assertEquals(listOf(line), kept)
        assertEquals(0, skipped)
    }

    @Test
    fun `bare snowflake maps to the built-in bridge`() {
        val (kept, skipped) = TorManager.parseBridgeLines("snowflake")
        assertEquals(listOf(TorManager.DEFAULT_BRIDGES.first()), kept)
        assertEquals(0, skipped)
    }

    @Test
    fun `meek_lite line is kept`() {
        val (kept, _) = TorManager.parseBridgeLines(
            "meek_lite 0.0.2.0:3 97700CC8B723E0E2C7D1F1DA0C7A7A0A url=https://meek.azureedge.net/ front=cdn.sstatic.net"
        )
        assertEquals(1, kept.size)
    }

    @Test
    fun `vanilla bridge without fingerprint is kept`() {
        val (kept, skipped) = TorManager.parseBridgeLines("203.0.113.5:443")
        assertEquals(listOf("203.0.113.5:443"), kept)
        assertEquals(0, skipped)
    }

    @Test
    fun `vanilla bridge with fingerprint is kept`() {
        val (kept, _) = TorManager.parseBridgeLines(
            "203.0.113.5:443 ABCDEF0123456789ABCDEF0123456789ABCDEF01"
        )
        assertEquals(1, kept.size)
    }

    @Test
    fun `unsupported transports are counted as skipped`() {
        val (kept, skipped) = TorManager.parseBridgeLines(
            "obfs2 198.51.100.1:443 abc\nwebtunnel 198.51.100.2:443 abc"
        )
        assertEquals(0, kept.size)
        assertEquals(2, skipped)
    }

    @Test
    fun `prose without host-port is silently ignored`() {
        val (kept, skipped) = TorManager.parseBridgeLines(
            "If it doesn't work, try requesting bridges again."
        )
        assertEquals(0, kept.size)
        assertEquals(0, skipped)
    }

    @Test
    fun `prose containing host-port is counted as skipped`() {
        val (_, skipped) = TorManager.parseBridgeLines(
            "Bridge not found at 192.168.1.1:9050, sorry."
        )
        assertEquals(1, skipped)
    }

    @Test
    fun `Bridge prefix is stripped`() {
        val (kept, _) = TorManager.parseBridgeLines(
            "Bridge obfs4 198.51.100.1:443 ABCDEF0123456789ABCDEF0123456789ABCDEF01 cert=abc iat-mode=1"
        )
        assertEquals(
            listOf("obfs4 198.51.100.1:443 ABCDEF0123456789ABCDEF0123456789ABCDEF01 cert=abc iat-mode=1"),
            kept
        )
    }

    @Test
    fun `url annotation in parens is stripped`() {
        val (kept, _) = TorManager.parseBridgeLines(
            "obfs4 198.51.100.1:443 ABCDEF0123456789ABCDEF0123456789ABCDEF01 cert=abc (http://198.51.100.1:443/)"
        )
        assertEquals(
            listOf("obfs4 198.51.100.1:443 ABCDEF0123456789ABCDEF0123456789ABCDEF01 cert=abc"),
            kept
        )
    }

    @Test
    fun `bot bullets are stripped`() {
        val (kept, _) = TorManager.parseBridgeLines(
            "- snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72"
        )
        assertEquals(1, kept.size)
        assertTrue(
            kept[0].startsWith(
                "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 "
            )
        )
        assertTrue(kept[0].contains("url="))
    }

    @Test
    fun `fetched short snowflake line is completed with rendezvous args`() {
        val text = "<pre>snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72</pre>"
        val lines = TorManager.parseFetchedSnowflakeLines(text)
        assertEquals(1, lines.size)
        assertTrue(
            lines[0].startsWith(
                "snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 "
            )
        )
        assertTrue(lines[0].contains("url=https://snowflake-broker.torproject.net/"))
    }

    @Test
    fun `fetched full snowflake line keeps its own args`() {
        val line = "snowflake 192.0.2.5:80 2B280B23E1107BB62ABFC40DDCC8824814F80A72 " +
            "fingerprint=2B280B23E1107BB62ABFC40DDCC8824814F80A72 url=https://example.org/ front=example.com"
        assertEquals(listOf(line), TorManager.parseFetchedSnowflakeLines(line))
    }

    @Test
    fun `duplicates are deduplicated`() {
        val line = "203.0.113.5:443"
        val (kept, _) = TorManager.parseBridgeLines("$line\n$line\n$line")
        assertEquals(listOf(line), kept)
    }

    @Test
    fun `empty and comment lines are ignored`() {
        val (kept, skipped) = TorManager.parseBridgeLines("\n# a comment\n  \n")
        assertEquals(0, kept.size)
        assertEquals(0, skipped)
    }

    @Test
    fun `mixed input keeps supported and counts the rest`() {
        val (kept, skipped) = TorManager.parseBridgeLines(
            """
            Here are your bridges:
            obfs4 198.51.100.1:443 ABCDEF0123456789ABCDEF0123456789ABCDEF01 cert=abc iat-mode=1
            snowflake 192.0.2.3:80 2B280B23E1107BB62ABFC40DDCC88248199F08A2
            obfs2 198.51.100.2:443 abc
            Just connect and enjoy!
            """.trimIndent()
        )
        assertEquals(2, kept.size)
        assertEquals(1, skipped)
    }
}
