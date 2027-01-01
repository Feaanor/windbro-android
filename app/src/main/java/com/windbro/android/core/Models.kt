package com.windbro.android.core

data class Captcha(
    val top: Int,
    val backgroundBase64: String,
    val sliderBase64: String
)

data class ManualProxyConfig(
    val host: String,
    val port: Int = 443,
    val username: String = "",
    val password: String = ""
) {
    val label: String get() = "$host:$port"
}

data class AuthToken(
    val token: String?,
    val captcha: Captcha?
)

data class Session(
    val sessionAuthHash: String,
    val username: String,
    val isPremium: Boolean,
    val locHash: String?,
    val trafficUsed: Long,
    val trafficMax: Long, // -1 = unlimited
    val alc: List<String> = emptyList()
) {
    val isUnlimited: Boolean get() = trafficMax < 0

    val usageFraction: Float
        get() = if (trafficMax <= 0) 0f else (trafficUsed.toFloat() / trafficMax.toFloat()).coerceIn(0f, 1f)

    val remainingBytes: Long
        get() = if (trafficMax < 0) -1L else (trafficMax - trafficUsed).coerceAtLeast(0L)

    val isLowData: Boolean
        get() = trafficMax > 0 && remainingBytes < (trafficMax * 0.1)
}

data class ProxyCreds(
    val username: String,
    val password: String
)

data class ProxyHost(
    val hostname: String,
    val weight: Int = 1
)

data class DataCenter(
    val id: Int,
    val city: String,
    val nick: String,
    val proOnly: Boolean,
    val hosts: List<ProxyHost>
) {
    val displayName: String
        get() = if (nick.isNotBlank()) "$city – $nick" else city

    fun tunnelHostnames(maxHosts: Int = 4): List<String> =
        hosts.sortedByDescending { it.weight }.take(maxHosts).map { it.hostname }
}

data class Location(
    val id: Int,
    val name: String,
    val countryCode: String,
    val premiumOnly: Boolean,
    val datacenters: List<DataCenter>
)

data class ResolvedHost(
    val hostname: String,
    val address: String
)

data class SavedAccount(
    val id: String,
    val username: String,
    val sessionAuthHash: String,
    val isPremium: Boolean,
    val locHash: String?,
    val trafficUsed: Long,
    val trafficMax: Long,
    val alc: List<String> = emptyList()
) {
    fun toSession(): Session = Session(
        sessionAuthHash = sessionAuthHash,
        username = username,
        isPremium = isPremium,
        locHash = locHash,
        trafficUsed = trafficUsed,
        trafficMax = trafficMax,
        alc = alc
    )
}

enum class TlsMode(val id: String, val label: String, val description: String) {
    AUTO("auto", "Automatic", "Tries modes and remembers the one that works"),
    PLAIN("plain", "Off", "Plain TLS handshake"),
    RECORD("record", "Split TLS record", "Splits SNI across two TLS records"),
    TCP("tcp", "Split TCP packet", "Splits SNI across two TCP packets"),
    BOTH("both", "Split both", "Combines record and TCP fragmentation");

    companion object {
        fun fromId(id: String?): TlsMode = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

enum class TunnelState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

fun formatBytes(bytes: Long): String {
    if (bytes < 0) return "Unlimited"
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    if (gb >= 1.0) return String.format("%.2f GB", gb)
    val mb = bytes / (1024.0 * 1024.0)
    return String.format("%.0f MB", mb)
}
