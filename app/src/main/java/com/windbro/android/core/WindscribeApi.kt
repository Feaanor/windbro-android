package com.windbro.android.core

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

class WindscribeApiException(
    override val message: String,
    val code: String? = null,
    val description: String? = null
) : Exception(message)

/** The API domain could not be reached or did not answer with JSON; another domain may work. */
private class RetryableApiException(message: String) : Exception(message)

/**
 * Pure-Kotlin Windscribe private client API (no OkHttp/Retrofit overhead).
 * Mirrors WindBro's windscribe_api.py (ported from acylicide/access).
 */
class WindscribeApi(private var cachedDomain: String? = null) {

    companion object {
        private const val CLIENT_AUTH_SALT = "952b4412f002315aa50751032fcaab03"
        private const val SECURE_TOKEN_SALT = "if_you_copy_this_you_might_die_a_painful_death"
        private val STATIC_DOMAINS = listOf("windscribe.com", "totallyacdn.com")
        private const val DYNAMIC_HOST_RECORD = "dynamic-api-host.windscribe.com"
        private const val RATE_LIMIT_MESSAGE =
            "Rate limited by Windscribe (HTTP 429). Try another IP or wait 15–60 min."

        // Desktop Chrome UA, matched to the `platform=chrome` query param the API signs.
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val MAX_DIAGNOSTICS = 24
    }

    var workingDomain: String?
        get() = cachedDomain
        private set(value) {
            cachedDomain = value
            if (value != null && value.isNotBlank()) {
                recordDiagnostic("Using API domain: $value")
            }
        }

    private val diagnosticsLock = Any()
    private val _diagnostics = ArrayDeque<String>()

    /** Recent human-readable transport/API diagnostics (newest last). */
    val diagnostics: List<String>
        get() = synchronized(diagnosticsLock) { _diagnostics.toList() }

    private fun recordDiagnostic(message: String) {
        synchronized(diagnosticsLock) {
            _diagnostics.addLast(message)
            while (_diagnostics.size > MAX_DIAGNOSTICS) _diagnostics.removeFirst()
        }
    }

    suspend fun requestAuthToken(username: String, password: String): AuthToken {
        val body = JSONObject().apply {
            put("username", username)
            put("password", password)
        }
        val data = call("POST", { t -> signedPath("AuthToken/login", t, false) }, body)
        val obj = data as? JSONObject ?: JSONObject()
        val cap = obj.optJSONObject("captcha")
        val bg = cap?.optString("background").orEmpty()
        val slider = cap?.optString("slider").orEmpty()
        val captcha = if (cap != null && bg.isNotBlank() && slider.isNotBlank()) {
            Captcha(
                top = cap.optInt("top", 0),
                backgroundBase64 = bg,
                sliderBase64 = slider
            )
        } else null
        val token = if (obj.has("token") && !obj.isNull("token")) obj.optString("token") else null
        return AuthToken(token, captcha)
    }

    suspend fun createSession(
        username: String,
        password: String,
        secureToken: String?,
        captchaSolution: Int? = null,
        captchaTrailX: List<Int>? = null,
        captchaTrailY: List<Int>? = null,
        twoFactor: String? = null
    ): Session {
        val body = JSONObject().apply {
            put("username", username)
            put("password", password)
            put("session_type_id", 2)
            if (!secureToken.isNullOrBlank()) {
                put("secure_token", secureToken)
                put("secure_token_sig", sha256(secureToken + SECURE_TOKEN_SALT))
            }
            if (captchaSolution != null) {
                put("captcha_solution", captchaSolution)
            }
            if (captchaSolution != null && !captchaTrailX.isNullOrEmpty() && !captchaTrailY.isNullOrEmpty()) {
                put(
                    "captcha_trail",
                    JSONObject().apply {
                        put("x", JSONArray().apply { captchaTrailX.forEach { put(it) } })
                        put("y", JSONArray().apply { captchaTrailY.forEach { put(it) } })
                    }
                )
            }
            if (!twoFactor.isNullOrBlank()) {
                put("2fa_code", twoFactor)
            }
        }
        val data = call("POST", { t -> signedPath("Session", t, false) }, body)
        return parseSession(data as? JSONObject ?: JSONObject(), "")
    }

    suspend fun getSession(sessionAuthHash: String): Session {
        val data = call("GET", { t -> signedPath("Session", t, true) }, null, bearer = sessionAuthHash)
        return parseSession(data as? JSONObject ?: JSONObject(), sessionAuthHash)
    }

    suspend fun deleteSession(sessionAuthHash: String) {
        try {
            val body = JSONObject().put("session_type_id", 2)
            call("DELETE", { t -> signedPath("Session", t, true) }, body, bearer = sessionAuthHash)
        } catch (_: Exception) {
            // Session already expired or gone
        }
    }

    suspend fun getServerCredentials(sessionAuthHash: String): ProxyCreds {
        val data = call("GET", { t -> signedPath("ServerCredentials", t, true) }, null, bearer = sessionAuthHash)
        val obj = data as? JSONObject ?: throw WindscribeApiException("Empty credentials response")
        val u = obj.optString("username")
        val p = obj.optString("password")
        if (u.isBlank() || p.isBlank()) {
            throw WindscribeApiException("ServerCredentials response had no username/password.")
        }
        return ProxyCreds(
            username = String(Base64.decode(u, Base64.DEFAULT), Charsets.UTF_8),
            password = String(Base64.decode(p, Base64.DEFAULT), Charsets.UTF_8)
        )
    }

    suspend fun getServerList(session: Session): List<Location> {
        val locHash = session.locHash
            ?: throw WindscribeApiException("No loc_hash in session; sign in again.")
        val premiumFlag = if (session.isPremium) 1 else 0
        var path = "serverlist/chrome/$premiumFlag/$locHash"
        if (session.alc.isNotEmpty()) {
            path += "?alc=" + session.alc.joinToString(",") { URLEncoder.encode(it, "UTF-8") }
        }
        val data = call("GET", { path }, null, assets = true)
        return parseServerList(data as? JSONArray ?: JSONArray())
    }

    private suspend fun call(
        method: String,
        pathFactory: (Long) -> String,
        body: JSONObject?,
        bearer: String? = null,
        assets: Boolean = false
    ): Any = withContext(Dispatchers.IO) {
        val candidates = mutableListOf<String>()
        workingDomain?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
        STATIC_DOMAINS.filterNot { it in candidates }.forEach { candidates.add(it) }

        val errors = mutableListOf<String>()
        var lastError: Exception? = null
        var index = 0
        var dynamicChecked = false

        while (index < candidates.size) {
            val domain = candidates[index++]
            val host = (if (assets) "assets." else "api.") + domain
            try {
                return@withContext sendOnce(domain, method, pathFactory, body, bearer, assets)
            } catch (e: WindscribeApiException) {
                // The API answered (rate limit, bad credentials, …): other domains would say the same.
                recordDiagnostic("$host: ${e.message}")
                throw e
            } catch (e: Exception) {
                lastError = e
                val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                errors.add("$host: $detail")
                recordDiagnostic("$host: $detail")
            }

            if (index >= candidates.size && !dynamicChecked) {
                dynamicChecked = true
                val dyn = try {
                    NetFix.lookupTxt(DYNAMIC_HOST_RECORD)
                } catch (e: Exception) {
                    recordDiagnostic("Dynamic host TXT lookup failed: ${e.message ?: "error"}")
                    null
                }
                if (!dyn.isNullOrBlank() && dyn !in candidates) {
                    candidates.add(dyn)
                    recordDiagnostic("Trying dynamic API host: $dyn")
                }
            }
        }

        val summary = errors.joinToString("; ").ifBlank {
            lastError?.message?.takeIf { it.isNotBlank() } ?: "unknown error"
        }
        throw WindscribeApiException("Can't reach Windscribe API: $summary")
    }

    private fun sendOnce(
        domain: String,
        method: String,
        pathFactory: (Long) -> String,
        body: JSONObject?,
        bearer: String?,
        assets: Boolean
    ): Any {
        val host = (if (assets) "assets." else "api.") + domain
        val now = System.currentTimeMillis() / 1000L
        val url = URL("https://$host/${pathFactory(now)}")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15000
            readTimeout = 15000
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
            if (bearer != null) {
                setRequestProperty("Authorization", "Bearer $bearer")
            }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "text/plain;charset=UTF-8")
                outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
        }

        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()

        if (status == 429) {
            throw WindscribeApiException(RATE_LIMIT_MESSAGE, code = "429")
        }
        if (status >= 500) {
            throw RetryableApiException("HTTP $status from $host")
        }

        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            throw RetryableApiException("Empty response from $host (HTTP $status)")
        }
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            val kind = if (trimmed.startsWith("<")) "HTML" else "non-JSON"
            throw RetryableApiException("Unexpected $kind response from $host (HTTP $status)")
        }

        val parsed: Any = try {
            if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
        } catch (e: JSONException) {
            throw RetryableApiException("Invalid JSON from $host (HTTP $status): ${e.message ?: "parse error"}")
        }

        if (parsed is JSONObject && parsed.has("errorCode") && !parsed.isNull("errorCode")) {
            val code = parsed.optString("errorCode")
            val rawMessage = parsed.optString("errorMessage").ifBlank { "Unknown error" }
            val message = if (code == "429") RATE_LIMIT_MESSAGE else rawMessage
            throw WindscribeApiException(
                message = message,
                code = code,
                description = parsed.optString("errorDescription").ifBlank { null }
            )
        }

        workingDomain = domain
        if (parsed is JSONObject && parsed.has("data")) {
            return parsed.get("data")
        }
        if (status >= 400) {
            throw WindscribeApiException("HTTP $status from $host", code = status.toString())
        }
        return parsed
    }

    private fun parseSession(d: JSONObject, fallbackHash: String): Session {
        val alcArr = d.optJSONArray("alc")
        val alcList = buildList {
            if (alcArr != null) {
                for (i in 0 until alcArr.length()) {
                    val item = alcArr.optString(i)
                    if (item.isNotBlank()) add(item)
                }
            }
        }
        val hash = d.optString("session_auth_hash")
        return Session(
            sessionAuthHash = hash.ifBlank { fallbackHash },
            username = d.optString("username"),
            isPremium = d.optInt("is_premium", 0) != 0,
            locHash = d.optString("loc_hash").ifBlank { null },
            trafficUsed = d.optLong("traffic_used", 0L),
            trafficMax = if (d.has("traffic_max") && !d.isNull("traffic_max")) d.optLong("traffic_max", -1L) else -1L,
            alc = alcList
        )
    }

    private fun parseServerList(arr: JSONArray): List<Location> {
        val out = mutableListOf<Location>()
        for (i in 0 until arr.length()) {
            val loc = arr.optJSONObject(i) ?: continue
            val groups = loc.optJSONArray("groups") ?: continue
            val dcs = mutableListOf<DataCenter>()
            for (j in 0 until groups.length()) {
                val g = groups.optJSONObject(j) ?: continue
                val hostsArr = g.optJSONArray("hosts") ?: continue
                val hosts = mutableListOf<ProxyHost>()
                for (k in 0 until hostsArr.length()) {
                    val h = hostsArr.optJSONObject(k) ?: continue
                    val hn = h.optString("hostname").trim()
                    if (hn.isNotBlank()) {
                        hosts.add(ProxyHost(hn, h.optInt("weight", 1)))
                    }
                }
                if (hosts.isEmpty()) continue
                dcs.add(
                    DataCenter(
                        id = g.optInt("id", 0),
                        city = g.optString("city"),
                        nick = g.optString("nick"),
                        proOnly = g.optInt("pro", 0) != 0,
                        hosts = hosts
                    )
                )
            }
            if (dcs.isEmpty()) continue
            out.add(
                Location(
                    id = loc.optInt("id", 0),
                    name = loc.optString("name"),
                    countryCode = loc.optString("country_code"),
                    premiumOnly = loc.optInt("premium_only", 0) != 0,
                    datacenters = dcs
                )
            )
        }
        return out.sortedBy { it.name.lowercase() }
    }

    private fun signedPath(path: String, timeSec: Long, authenticated: Boolean): String {
        val base = "$path?platform=chrome&time=$timeSec"
        return if (authenticated) base else "$base&client_auth_hash=${md5(CLIENT_AUTH_SALT + timeSec)}"
    }

    private fun md5(input: String): String =
        MessageDigest.getInstance("MD5").digest(input.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun sha256(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray()).joinToString("") { "%02x".format(it) }
}

/** Turns low-level exceptions into a message a person can act on. */
fun userMessage(e: Throwable): String = when (e) {
    is WindscribeApiException -> e.message
    is java.net.UnknownHostException ->
        "DNS lookup failed (${e.message ?: "unknown host"}). Check your connection or try another network."
    is java.net.SocketTimeoutException ->
        "Connection timed out. Check your connection or try another network."
    is javax.net.ssl.SSLException ->
        "TLS handshake failed: ${e.message ?: "secure connection error"}"
    is IllegalArgumentException -> e.message ?: "Invalid input."
    is IllegalStateException -> e.message ?: "Unexpected state."
    else -> e.message?.takeIf { it.isNotBlank() } ?: "Unexpected error (${e.javaClass.simpleName})"
}
