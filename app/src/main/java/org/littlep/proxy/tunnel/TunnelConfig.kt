package org.littlep.proxy.tunnel

import org.json.JSONArray
import org.json.JSONObject
import org.littlep.proxy.TorManager

/**
 * Builds the sing-box configuration used by the per-app VPN tunnel.
 *
 * Flow: TUN -> (hijack DNS -> DNS-over-TCP through Tor) / (TCP through Tor
 * SOCKS5 127.0.0.1:9050). LAN traffic stays direct; non-DNS UDP is rejected
 * explicitly (Tor SOCKS5 has no UDP support), everything else is routed
 * through the local Tor daemon, which itself connects via the configured
 * bridges (snowflake / obfs4).
 */
object TunnelConfig {

    fun build(): String {
        val root = JSONObject()

        root.put("log", JSONObject().put("level", "warn"))

        // DNS: resolve through Tor with DNS-over-TCP (Tor's SOCKS5 carries TCP only).
        val dnsServer = JSONObject()
            .put("type", "tcp")
            .put("tag", "dns-tor")
            .put("server", "1.1.1.1")
            .put("server_port", 53)
            .put("detour", "tor-out")
        val dns = JSONObject()
            .put("servers", JSONArray().put(dnsServer))
            .put("final", "dns-tor")
            .put("strategy", "prefer_ipv4")
        root.put("dns", dns)

        // TUN inbound; sing-box asks the VPN service for the fd via openTun().
        val tun = JSONObject()
            .put("type", "tun")
            .put("tag", "tun-in")
            .put("address", JSONArray().put("172.18.0.1/30").put("fdfe:dcba:9876::1/126"))
            .put("mtu", 8500)
            .put("auto_route", true)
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
