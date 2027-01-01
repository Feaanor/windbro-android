package com.windbro.android.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class AccountStore(context: Context) {
    private val prefs = context.getSharedPreferences("windbro_store", Context.MODE_PRIVATE)

    fun loadAccounts(): List<SavedAccount> {
        val raw = prefs.getString(KEY_ACCOUNTS, "[]") ?: "[]"
        val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val alcArr = o.optJSONArray("alc")
                val alc = buildList {
                    if (alcArr != null) {
                        for (j in 0 until alcArr.length()) {
                            alcArr.optString(j).takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                }
                add(
                    SavedAccount(
                        id = o.optString("id"),
                        username = o.optString("username"),
                        sessionAuthHash = o.optString("session_auth_hash"),
                        isPremium = o.optBoolean("is_premium", false),
                        locHash = o.optString("loc_hash").ifBlank { null },
                        trafficUsed = o.optLong("traffic_used", 0L),
                        trafficMax = o.optLong("traffic_max", -1L),
                        alc = alc
                    )
                )
            }
        }
    }

    fun saveAccounts(accounts: List<SavedAccount>) {
        val arr = JSONArray()
        accounts.forEach { a ->
            arr.put(JSONObject().apply {
                put("id", a.id)
                put("username", a.username)
                put("session_auth_hash", a.sessionAuthHash)
                put("is_premium", a.isPremium)
                put("loc_hash", a.locHash ?: "")
                put("traffic_used", a.trafficUsed)
                put("traffic_max", a.trafficMax)
                put("alc", JSONArray(a.alc))
            })
        }
        prefs.edit().putString(KEY_ACCOUNTS, arr.toString()).apply()
    }

    var activeAccountId: String?
        get() = prefs.getString(KEY_ACTIVE_ID, null)
        set(value) = prefs.edit().putString(KEY_ACTIVE_ID, value).apply()

    var tlsMode: TlsMode
        get() = TlsMode.fromId(prefs.getString(KEY_TLS_MODE, TlsMode.AUTO.id))
        set(value) = prefs.edit().putString(KEY_TLS_MODE, value.id).apply()

    var lastDcId: Int
        get() = prefs.getInt(KEY_LAST_DC, -1)
        set(value) = prefs.edit().putInt(KEY_LAST_DC, value).apply()

    var lastDomain: String?
        get() = cachedDomain
        set(value) {
            cachedDomain = value
        }

    /** Last API domain that answered successfully. */
    var cachedDomain: String?
        get() = prefs.getString(KEY_LAST_DOMAIN, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString(KEY_LAST_DOMAIN, value?.trim()?.ifBlank { null }).apply()

    /** Optional manual HTTPS proxy (works without any Windscribe API call). */
    var manualProxy: ManualProxyConfig?
        get() {
            val host = prefs.getString(KEY_MANUAL_HOST, null)?.trim().orEmpty()
            if (host.isBlank()) return null
            val port = prefs.getInt(KEY_MANUAL_PORT, 443).let { if (it in 1..65535) it else 443 }
            return ManualProxyConfig(
                host = host,
                port = port,
                username = prefs.getString(KEY_MANUAL_USER, "").orEmpty(),
                password = prefs.getString(KEY_MANUAL_PASS, "").orEmpty()
            )
        }
        set(value) {
            prefs.edit().apply {
                if (value == null || value.host.isBlank()) {
                    remove(KEY_MANUAL_HOST)
                    remove(KEY_MANUAL_PORT)
                    remove(KEY_MANUAL_USER)
                    remove(KEY_MANUAL_PASS)
                } else {
                    putString(KEY_MANUAL_HOST, value.host.trim())
                    putInt(KEY_MANUAL_PORT, value.port)
                    putString(KEY_MANUAL_USER, value.username)
                    putString(KEY_MANUAL_PASS, value.password)
                }
            }.apply()
        }

    companion object {
        private const val KEY_ACCOUNTS = "accounts"
        private const val KEY_ACTIVE_ID = "active_account_id"
        private const val KEY_TLS_MODE = "tls_mode"
        private const val KEY_LAST_DC = "last_dc_id"
        private const val KEY_LAST_DOMAIN = "last_domain"
        private const val KEY_MANUAL_HOST = "manual_proxy_host"
        private const val KEY_MANUAL_PORT = "manual_proxy_port"
        private const val KEY_MANUAL_USER = "manual_proxy_user"
        private const val KEY_MANUAL_PASS = "manual_proxy_pass"
    }
}
