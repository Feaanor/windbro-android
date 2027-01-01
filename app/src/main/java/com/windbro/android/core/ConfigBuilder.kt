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

    /**
     * Windscribe tunnel: resolved data-center hosts connected by IP with SNI set to the hostname.
     */
    fun build(
        hosts: List<ResolvedHost>,
        username: String,
        password: String,
        packageName: String,
        mode: TlsMode,
        port: Int = 443
    ): JSONObject {
        require(hosts.isNotEmpty()) { "At least one proxy host is required." }

        val outbounds = mutableListOf<JSONObject>()
        val members = JSONArray()

        hosts.forEachIndexed { idx, h ->
            val tag = if (hosts.size == 1) PROXY_TAG else "ws-${idx + 1}"
            members.put(tag)
            outbounds.add(
                httpOutbound(
                    tag = tag,
                    server = h.address,
                    port = port,
                    serverName = h.hostname,
                    username = username,
                    password = password,
                    mode = mode
                )
            )
        }

        if (hosts.size > 1) {
            outbounds.add(JSONObject().apply {
                put("type", "urltest")
                put("tag", PROXY_TAG)
                put("outbounds", members)
                put("url", "https://www.gstatic.com/generate_204")
                put("interval", "3m")
                put("tolerance", 500)
                put("interrupt_exist_connections", false)
            })
        }

        val realDomains = hosts.map { parentDomain(it.hostname) }
            .filterNot { isIpLiteral(it) }
            .toSortedSet()
        return assemble(outbounds, realDomains, packageName)
    }

    /**
     * Manual HTTPS proxy: works with just host/port and optional credentials, no Windscribe API.
     * Hostnames are resolved through DoH first so sing-box never needs DNS to reach its own proxy.
     */
    suspend fun buildManual(
        host: String,
        port: Int = 443,
        username: String = "",
        password: String = "",
        packageName: String,
        mode: TlsMode = TlsMode.AUTO
    ): JSONObject {
        val cleanHost = sanitizeHost(host)
        require(cleanHost.isNotBlank()) { "Proxy host is required." }
        require(port in 1..65535) { "Port must be between 1 and 65535." }

        val ipLiteral = isIpLiteral(cleanHost)
        val address = if (ipLiteral) {
            cleanHost
        } else {
            NetFix.lookup(cleanHost)
                ?: throw IllegalStateException(
                    "Could not resolve proxy host $cleanHost via DoH. Check the hostname or use its IP address."
                )
        }

        val outbounds = mutableListOf(
            httpOutbound(
                tag = PROXY_TAG,
                server = address,
                port = port,
                serverName = if (ipLiteral) "" else cleanHost,
                username = username.trim(),
                password = password,
                mode = mode
            )
        )
        val realDomains = if (ipLiteral) emptySet() else setOf(parentDomain(cleanHost))
        return assemble(outbounds, realDomains, packageName)
    }

    private fun httpOutbound(
        tag: String,
        server: String,
        port: Int,
        serverName: String,
        username: String,
        password: String,
        mode: TlsMode
    ): JSONObject {
        val tls = JSONObject().apply {
            put("enabled", true)
            if (serverName.isNotBlank()) put("server_name", serverName)
            if (mode == TlsMode.RECORD || mode == TlsMode.BOTH) put("record_fragment", true)
            if (mode == TlsMode.TCP || mode == TlsMode.BOTH || mode == TlsMode.AUTO) put("fragment", true)
        }
        return JSONObject().apply {
            put("type", "http")
            put("tag", tag)
            put("server", server)
            put("server_port", port)
            if (username.isNotBlank()) put("username", username)
            if (password.isNotBlank()) put("password", password)
            put("tls", tls)
            put("connect_timeout", "8s")
        }
    }

    private fun assemble(
        proxyOutbounds: List<JSONObject>,
        realDomains: Set<String>,
        packageName: String
    ): JSONObject {
        val outbounds = JSONArray()
        proxyOutbounds.forEach { outbounds.put(it) }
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

        val dnsRules = JSONArray().apply {
            put(JSONObject().apply {
                put("query_type", JSONArray().put("AAAA"))
                put("action", "predefined")
                put("rcode", "NOERROR")
            })
            if (realDomains.isNotEmpty()) {
                put(JSONObject().apply {
                    put("domain_suffix", JSONArray(realDomains.toList()))
                    put("action", "route")
                    put("server", "dns-remote")
                })
            }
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

    private fun sanitizeHost(raw: String): String =
        raw.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
            .trim()
            .trimEnd('.')

    private fun isIpLiteral(value: String): Boolean {
        val v = value.trim().removeSurrounding("[", "]")
        if (v.isEmpty()) return false
        if (v.contains(':')) return v.matches(Regex("[0-9a-fA-F:]+"))
        val parts = v.split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } && (p.toIntOrNull() ?: 256) in 0..255
        }
    }

    private fun parentDomain(host: String): String {
        val parts = host.trim('.').split('.')
        return if (parts.size > 2) parts.takeLast(2).joinToString(".") else host.trim('.')
    }
}
