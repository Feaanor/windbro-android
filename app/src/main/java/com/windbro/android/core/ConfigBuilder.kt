package com.windbro.android.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Generates sing-box 1.12+ JSON configs matching WindBro's config_builder.py.
 */
object ConfigBuilder {
    private const val PROXY_TAG = "proxy"
    private const val TUN_V4 = "172.19.0.1/30"
    private const val TUN_V6 = "fdfe:dcba:9876::1/126"
    private const val FAKE_IP_RANGE = "198.18.0.0/15"
    private val POISON_RANGES = listOf("10.10.34.0/24", "2001:4188:2:600:10:10:34:0/120")

    fun build(
        hosts: List<ResolvedHost>,
        username: String,
        password: String,
        packageName: String,
        mode: TlsMode,
        port: Int = 443
    ): JSONObject {
        require(hosts.isNotEmpty()) { "At least one proxy host is required." }

        val outbounds = JSONArray()
        val members = JSONArray()

        hosts.forEachIndexed { idx, h ->
            val tag = if (hosts.size == 1) PROXY_TAG else "ws-${idx + 1}"
            members.put(tag)
            val tls = JSONObject().apply {
                put("enabled", true)
                put("server_name", h.hostname)
                if (mode == TlsMode.RECORD || mode == TlsMode.BOTH) put("record_fragment", true)
                if (mode == TlsMode.TCP || mode == TlsMode.BOTH || mode == TlsMode.AUTO) put("fragment", true)
            }
            outbounds.put(JSONObject().apply {
                put("type", "http")
                put("tag", tag)
                put("server", h.address)
                put("server_port", port)
                put("username", username)
                put("password", password)
                put("tls", tls)
                put("connect_timeout", "8s")
            })
        }

        if (hosts.size > 1) {
            outbounds.put(JSONObject().apply {
                put("type", "urltest")
                put("tag", PROXY_TAG)
                put("outbounds", members)
                put("url", "https://www.gstatic.com/generate_204")
                put("interval", "3m")
                put("tolerance", 500)
                put("interrupt_exist_connections", false)
            })
        }
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))

        val dnsServers = JSONArray().apply {
            put(JSONObject().apply {
                put("type", "https")
                put("tag", "dns-remote")
                put("server", "1.1.1.1")
                put("detour", PROXY_TAG)
            })
            put(JSONObject().apply {
                put("type", "fakeip")
                put("tag", "dns-fake")
                put("inet4_range", FAKE_IP_RANGE)
            })
        }

        val realDomains = hosts.map { parentDomain(it.hostname) }.toSortedSet()
        val dnsRules = JSONArray().apply {
            put(JSONObject().apply {
                put("query_type", JSONArray().put("AAAA"))
                put("action", "predefined")
                put("rcode", "NOERROR")
            })
            put(JSONObject().apply {
                put("domain_suffix", JSONArray(realDomains.toList()))
                put("action", "route")
                put("server", "dns-remote")
            })
            put(JSONObject().apply {
                put("query_type", JSONArray().put("A"))
                put("action", "route")
                put("server", "dns-fake")
                put("rewrite_ttl", 60)
            })
        }

        val routeRules = JSONArray().apply {
            put(JSONObject().put("action", "sniff"))
            put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
            put(JSONObject().put("port", 53).put("action", "hijack-dns"))
            if (packageName.isNotBlank()) {
                put(JSONObject().put("package_name", JSONArray().put(packageName)).put("action", "route").put("outbound", "direct"))
            }
            put(JSONObject().put("ip_cidr", JSONArray(POISON_RANGES)).put("action", "reject"))
            put(JSONObject().put("ip_is_private", true).put("action", "route").put("outbound", "direct"))
            put(JSONObject().put("network", "udp").put("action", "reject").put("no_drop", true))
        }

        val inbounds = JSONArray().put(JSONObject().apply {
            put("type", "tun")
            put("tag", "tun-in")
            put("address", JSONArray().put(TUN_V4).put(TUN_V6))
            put("mtu", 9000)
            put("auto_route", true)
            put("strict_route", true)
            put("stack", "mixed")
        })

        return JSONObject().apply {
            put("log", JSONObject().put("level", "warn").put("timestamp", true))
            put("dns", JSONObject().apply {
                put("servers", dnsServers)
                put("rules", dnsRules)
                put("final", "dns-remote")
                put("strategy", "ipv4_only")
            })
            put("inbounds", inbounds)
            put("outbounds", outbounds)
            put("route", JSONObject().apply {
                put("rules", routeRules)
                put("final", PROXY_TAG)
                put("auto_detect_interface", true)
                put("find_process", true)
                put("default_domain_resolver", "dns-remote")
            })
        }
    }

    private fun parentDomain(host: String): String {
        val parts = host.trim('.').split('.')
        return if (parts.size > 2) parts.takeLast(2).joinToString(".") else host.trim('.')
    }
}
