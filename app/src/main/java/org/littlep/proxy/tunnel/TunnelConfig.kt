package org.littlep.proxy.tunnel

import org.json.JSONArray
import org.json.JSONObject
import org.littlep.proxy.TorManager

/**
 * Builds the sing-box configuration used by the per-app VPN tunnel.
 *
 * Flow: TUN -> (hijack DNS -> tor's own DNSPort 127.0.0.1:9053, resolved
 * through the tor circuits — the same path Telegram uses via SOCKS) /
 * (TCP through Tor SOCKS5 127.0.0.1:9050). LAN traffic stays direct;
 * non-DNS UDP is rejected explicitly (Tor SOCKS5 has no UDP support),
 * everything else is routed through the local Tor daemon, which itself
 * connects via the configured bridges (snowflake / obfs4).
 */
object TunnelConfig {

    /**
     * @param logPath optional absolute path for the sing-box log file
     * (used by TunnelVpnService to surface engine errors in the journal).
     */
    fun build(logPath: String? = null): String {
        val root = JSONObject()

        // Info level: per-connection lines let the journal show WHY the tunnel
        // is silent on a device (e.g. a socks rejection from the tor process).
        val log = JSONObject().put("level", "info").put("timestamp", true)
        if (logPath != null) log.put("output", logPath)
        root.put("log", log)

        // DNS: resolve through Tor's built-in DNSPort. This is what Orbot uses:
        // the resolution goes over the tor circuit itself (like a hostname sent
        // through SOCKS5), so no public resolver port can block it. DNS-over-TCP
        // to 1.1.1.1 was unreliable here: many tor exits reject TCP port 53, and
        // each failed lookup silently killed the tunnelled apps' name resolution.
        // No detour on purpose: sing-box 1.14 rejects a detour to a plain
        // direct outbound ("makes no sense"), and a bare DNS server dials
        // straight out of the app process — for 127.0.0.1 that is exactly
        // what we need (loopback to the local tor DNS listener; little-p
        // itself is excluded from the VPN, so there is no routing loop).
        val dnsServer = JSONObject()
            .put("type", "udp")
            .put("tag", "dns-tor")
            .put("server", "127.0.0.1")
            .put("server_port", TorManager.DNS_PORT)
        val dns = JSONObject()
            .put("servers", JSONArray().put(dnsServer))
            .put("final", "dns-tor")
            .put("strategy", "prefer_ipv4")
        root.put("dns", dns)

        // TUN inbound; sing-box asks the VPN service for the fd via openTun().
        // MTU 9000 matches sing-box's own Android default (large packets are
        // re-segmented by the engine, never by the physical link).
        val tun = JSONObject()
            .put("type", "tun")
            .put("tag", "tun-in")
            .put("address", JSONArray().put("172.18.0.1/30").put("fdfe:dcba:9876::1/126"))
            .put("mtu", 9000)
            .put("auto_route", true)
            // TCP must be handled inside gVisor, not by the system stack.
            // The default "mixed" stack hands TCP to a local listener bound to
            // the tunnel address; its SYN-ACK is sent by little-p itself, which
            // is excluded from the VPN, so Android routes it via wlan0 instead
            // of back into tun0. The handshake never completes and apps hang in
            // SYN-SENT. UDP (DNS) already went through gVisor, which is why
            // resolution worked while no TCP connection was ever established.
            .put("stack", "gvisor")
        root.put("inbounds", JSONArray().put(tun))

        val socks = JSONObject()
            .put("type", "socks")
            .put("tag", "tor-out")
            .put("server", "127.0.0.1")
            .put("server_port", TorManager.SOCKS_PORT)
            .put("version", "5")
        val direct = JSONObject()
            .put("type", "direct")
            .put("tag", "direct-out")
        root.put("outbounds", JSONArray().put(socks).put(direct))

        // DNS to ANY server (also hardcoded 8.8.8.8 etc.) is hijacked into the
        // DNS module, so no app can leak DNS around the tunnel.
        val dnsRule = JSONObject()
            .put("port", JSONArray().put(53))
            .put("action", "hijack-dns")
        val lanRule = JSONObject()
            .put("ip_is_private", true)
            .put("outbound", "direct-out")
        // Tor's SOCKS5 carries TCP only: any other UDP (QUIC, WebRTC, NTP…)
        // would die inside the socks outbound with opaque errors. Reject it
        // explicitly so clients see a clean failure and fall back to TCP.
        val udpRule = JSONObject()
            .put("network", "udp")
            .put("action", "reject")
        val route = JSONObject()
            .put("rules", JSONArray().put(dnsRule).put(lanRule).put(udpRule))
            .put("final", "tor-out")
            .put("auto_detect_interface", true)
        root.put("route", route)

        return root.toString()
    }
}
