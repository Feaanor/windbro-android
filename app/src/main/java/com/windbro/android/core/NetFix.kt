package com.windbro.android.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Encrypted DNS (DoH) lookup & filtering-poisoning protection.
 * Ported from WindBro's netfix.py.
 */
object NetFix {
    private val DOH_SERVERS = listOf(
        "https://1.1.1.1/dns-query",
        "https://8.8.8.8/resolve",
        "https://9.9.9.9:5053/dns-query"
    )

    private val cache = ConcurrentHashMap<String, Pair<String, Long>>()
    private const val CACHE_TTL_MS = 10 * 60 * 1000L

    fun isUsableIp(ip: String): Boolean = try {
        val addr = InetAddress.getByName(ip)
        val b = addr.address
        val isPoisoned = addr is Inet4Address &&
            (b[0].toInt() and 0xFF) == 10 &&
            (b[1].toInt() and 0xFF) == 10 &&
            (b[2].toInt() and 0xFF) == 34
        !addr.isAnyLocalAddress &&
            !addr.isLoopbackAddress &&
            !addr.isSiteLocalAddress &&
            !addr.isLinkLocalAddress &&
            !addr.isMulticastAddress &&
            !isPoisoned
    } catch (_: Exception) {
        false
    }

    suspend fun lookup(host: String): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        cache[host]?.let { (ip, ts) ->
            if (now - ts < CACHE_TTL_MS) return@withContext ip
        }

        for (server in DOH_SERVERS) {
            val ip = queryDoh(server, host)
            if (ip != null) {
                cache[host] = ip to now
                return@withContext ip
            }
        }

        val sysIp = systemLookup(host)
        if (sysIp != null && isUsableIp(sysIp)) {
            cache[host] = sysIp to now
            return@withContext sysIp
        }
        null
    }

    suspend fun resolveHosts(hostnames: List<String>): List<ResolvedHost> =
        hostnames.mapNotNull { hn ->
            lookup(hn)?.let { ip -> ResolvedHost(hostname = hn, address = ip) }
        }

    private val DOH_TXT_SERVERS = listOf(
        "https://1.1.1.1/dns-query",
        "https://8.8.8.8/resolve"
    )

    /**
     * TXT lookup over DoH. Tries Cloudflare (1.1.1.1) first, then Google (8.8.8.8).
     * Used to discover Windscribe's dynamic API host when the static domains fail.
     */
    suspend fun lookupTxt(record: String): String? = withContext(Dispatchers.IO) {
        for (server in DOH_TXT_SERVERS) {
            try {
                val url = URL("$server?name=$record&type=TXT")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("Accept", "application/dns-json")
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val answers = JSONObject(body).optJSONArray("Answer") ?: continue
                for (i in 0 until answers.length()) {
                    val ans = answers.optJSONObject(i) ?: continue
                    if (ans.optInt("type") == 16) { // TXT
                        val data = ans.optString("data").replace("\"", "").trim()
                        if (data.isNotBlank()) return@withContext data
                    }
                }
            } catch (_: Exception) {
                // try the next DoH server
            }
        }
        null
    }

    private fun queryDoh(server: String, host: String): String? {
        return try {
            val url = URL("$server?name=$host&type=A")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("Accept", "application/dns-json")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val answers = JSONObject(body).optJSONArray("Answer") ?: return null
            for (i in 0 until answers.length()) {
                val obj = answers.getJSONObject(i)
                if (obj.optInt("type") == 1) {
                    val data = obj.optString("data")
                    if (isUsableIp(data)) return data
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun systemLookup(host: String): String? = try {
        InetAddress.getAllByName(host)
            .firstOrNull { it is Inet4Address }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }

    suspend fun runNetworkTest(): List<Pair<String, Boolean>> = withContext(Dispatchers.IO) {
        val results = mutableListOf<Pair<String, Boolean>>()
        val dohOk = queryDoh("https://1.1.1.1/dns-query", "windscribe.com") != null
        results.add("Encrypted DNS (1.1.1.1 DoH)" to dohOk)

        val apiOk = try {
            val conn = (URL("https://api.windscribe.com").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                requestMethod = "HEAD"
            }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..499
        } catch (_: Exception) {
            false
        }
        results.add("Windscribe API (windscribe.com)" to apiOk)

        val cdnOk = try {
            val conn = (URL("https://api.totallyacdn.com").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                requestMethod = "HEAD"
            }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..499
        } catch (_: Exception) {
            false
        }
        results.add("Fallback API (totallyacdn.com)" to cdnOk)
        results
    }
}
