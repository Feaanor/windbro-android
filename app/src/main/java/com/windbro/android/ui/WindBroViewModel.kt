package com.windbro.android.ui

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.windbro.android.core.*
import com.windbro.android.vpn.WindBroVpnService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/** A slider captcha waiting for the user's answer, plus the credentials needed to finish signing in. */
data class PendingCaptcha(
    val captcha: Captcha,
    val username: String,
    val password: String,
    val token: String? = null,
    val twoFactor: String? = null
)

data class MainUiState(
    val accounts: List<SavedAccount> = emptyList(),
    val activeAccountId: String? = null,
    val locations: List<Location> = emptyList(),
    val selectedLocation: Location? = null,
    val selectedDc: DataCenter? = null,
    val searchQuery: String = "",
    val tlsMode: TlsMode = TlsMode.AUTO,
    val isBusy: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val pendingCaptcha: PendingCaptcha? = null,
    val manualProxy: ManualProxyConfig? = null,
    val activeApiDomain: String? = null,
    val networkTestResults: List<Pair<String, Boolean>> = emptyList(),
    val logs: List<String> = emptyList()
) {
    val activeAccount: SavedAccount?
        get() = accounts.firstOrNull { it.id == activeAccountId } ?: accounts.firstOrNull()
}

class WindBroViewModel(app: Application) : AndroidViewModel(app) {
    private val store = AccountStore(app)
    private val api = WindscribeApi(store.cachedDomain)

    private val _uiState = MutableStateFlow(
        MainUiState(
            accounts = store.loadAccounts(),
            activeAccountId = store.activeAccountId,
            tlsMode = store.tlsMode,
            manualProxy = store.manualProxy,
            activeApiDomain = store.cachedDomain
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()
    val tunnelState: StateFlow<TunnelState> = WindBroVpnService.state

    init {
        refreshActiveAccount()
    }

    private fun log(msg: String) {
        _uiState.update { it.copy(logs = (listOf(msg) + it.logs).take(80)) }
    }

    private fun logDiagnostics() {
        api.diagnostics.takeLast(4).forEach { log("API · $it") }
    }

    private fun fail(e: Throwable, prefix: String? = null) {
        val detail = userMessage(e)
        val msg = if (prefix != null) "$prefix: $detail" else detail
        logDiagnostics()
        _uiState.update {
            it.copy(
                isBusy = false,
                errorMessage = msg,
                statusMessage = null,
                activeApiDomain = api.workingDomain ?: it.activeApiDomain
            )
        }
        log("Error: $msg")
    }

    private fun persistDomain() {
        api.workingDomain?.let { store.cachedDomain = it }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun setSearch(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun setTlsMode(mode: TlsMode) {
        store.tlsMode = mode
        _uiState.update { it.copy(tlsMode = mode) }
        log("TLS mode set to ${mode.label}")
    }

    fun selectServer(location: Location, dc: DataCenter) {
        store.lastDcId = dc.id
        _uiState.update { it.copy(selectedLocation = location, selectedDc = dc) }
        log("Selected ${location.name} · ${dc.displayName}")
    }

    fun switchAccount(accountId: String) {
        if (_uiState.value.activeAccountId == accountId) return
        store.activeAccountId = accountId
        _uiState.update { it.copy(activeAccountId = accountId, statusMessage = null, errorMessage = null) }
        refreshActiveAccount()
    }

    fun removeAccount(accountId: String) {
        val current = _uiState.value.accounts
        val target = current.firstOrNull { it.id == accountId } ?: return
        val next = current.filterNot { it.id == accountId }
        store.saveAccounts(next)
        val newActive = if (_uiState.value.activeAccountId == accountId) next.firstOrNull()?.id else _uiState.value.activeAccountId
        store.activeAccountId = newActive
        _uiState.update { it.copy(accounts = next, activeAccountId = newActive) }
        viewModelScope.launch { api.deleteSession(target.sessionAuthHash) }
        log("Removed account ${target.username}")
    }

    // ------------------------------------------------------------------
    // Sign in (with slider captcha support)
    // ------------------------------------------------------------------

    fun signIn(username: String, password: String, twoFactor: String) {
        val user = username.trim()
        if (user.isBlank() || password.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Enter username and password.") }
            return
        }
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(isBusy = true, statusMessage = "Signing in...", errorMessage = null) }
        viewModelScope.launch {
            try {
                val auth = api.requestAuthToken(user, password)
                persistDomain()
                if (auth.captcha != null) {
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            pendingCaptcha = PendingCaptcha(
                                captcha = auth.captcha,
                                username = user,
                                password = password,
                                token = auth.token,
                                twoFactor = twoFactor.trim().ifBlank { null }
                            ),
                            statusMessage = "Windscribe asked for a slider captcha.",
                            activeApiDomain = api.workingDomain
                        )
                    }
                    log("Captcha required for $user (API: ${api.workingDomain ?: "unknown"})")
                    return@launch
                }
                val session = api.createSession(
                    username = user,
                    password = password,
                    secureToken = auth.token,
                    twoFactor = twoFactor.trim().ifBlank { null }
                )
                completeSignIn(session, user, "Signed in")
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    fun submitCaptcha(solutionX: Int, trailX: List<Int> = emptyList(), trailY: List<Int> = emptyList()) {
        val pending = _uiState.value.pendingCaptcha ?: return
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(isBusy = true, statusMessage = "Verifying captcha...", errorMessage = null) }
        viewModelScope.launch {
            try {
                val session = api.createSession(
                    username = pending.username,
                    password = pending.password,
                    secureToken = pending.token,
                    captchaSolution = solutionX,
                    captchaTrailX = trailX.takeIf { it.isNotEmpty() },
                    captchaTrailY = trailY.takeIf { it.isNotEmpty() },
                    twoFactor = pending.twoFactor
                )
                completeSignIn(session, pending.username, "Signed in")
            } catch (e: Exception) {
                val detail = userMessage(e)
                persistDomain()
                log("Captcha submit failed: $detail")
                logDiagnostics()
                // Ask for a fresh captcha so the user can retry without re-typing credentials.
                val fresh = try {
                    api.requestAuthToken(pending.username, pending.password)
                } catch (_: Exception) {
                    null
                }
                persistDomain()
                val freshCaptcha = fresh?.captcha
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        pendingCaptcha = if (freshCaptcha != null) {
                            pending.copy(captcha = freshCaptcha, token = fresh.token)
                        } else {
                            null
                        },
                        errorMessage = "Captcha not accepted: $detail",
                        statusMessage = if (freshCaptcha != null) "Slide the new piece into place." else null,
                        activeApiDomain = api.workingDomain ?: it.activeApiDomain
                    )
                }
            }
        }
    }

    fun dismissCaptcha() {
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(pendingCaptcha = null, statusMessage = null) }
        log("Captcha dismissed")
    }

    // ------------------------------------------------------------------
    // Direct session_auth_hash import (no AuthToken call, no login rate limit)
    // ------------------------------------------------------------------

    fun importSessionHash(hash: String) {
        val token = hash.trim()
        if (token.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Paste a session_auth_hash first.") }
            return
        }
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(isBusy = true, statusMessage = "Validating session hash...", errorMessage = null) }
        viewModelScope.launch {
            try {
                val session = api.getSession(token)
                if (session.username.isBlank() && session.locHash == null) {
                    throw WindscribeApiException(
                        "Windscribe did not accept that session hash. Generate a new one from a signed-in browser session."
                    )
                }
                completeSignIn(session, "session-${token.take(6)}", "Session imported")
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    private suspend fun completeSignIn(session: Session, fallbackUsername: String, source: String) {
        if (session.sessionAuthHash.isBlank()) {
            throw WindscribeApiException("Windscribe did not return a session hash. Check your credentials and try again.")
        }
        persistDomain()
        val username = session.username.ifBlank { fallbackUsername }.ifBlank { "session-${session.sessionAuthHash.take(6)}" }
        val account = SavedAccount(
            id = UUID.randomUUID().toString(),
            username = username,
            sessionAuthHash = session.sessionAuthHash,
            isPremium = session.isPremium,
            locHash = session.locHash,
            trafficUsed = session.trafficUsed,
            trafficMax = session.trafficMax,
            alc = session.alc
        )
        val updated = _uiState.value.accounts.filterNot {
            it.username.equals(account.username, ignoreCase = true) || it.sessionAuthHash == account.sessionAuthHash
        } + account
        store.saveAccounts(updated)
        store.activeAccountId = account.id
        _uiState.update {
            it.copy(
                accounts = updated,
                activeAccountId = account.id,
                isBusy = false,
                pendingCaptcha = null,
                errorMessage = null,
                statusMessage = "$source as ${account.username}",
                activeApiDomain = api.workingDomain ?: it.activeApiDomain
            )
        }
        log("$source: ${account.username} (API: ${api.workingDomain ?: "unknown"})")
        loadServers(session)
    }

    // ------------------------------------------------------------------
    // Session refresh / server list
    // ------------------------------------------------------------------

    private fun refreshActiveAccount() {
        val account = _uiState.value.activeAccount ?: return
        viewModelScope.launch {
            try {
                val fresh = api.getSession(account.sessionAuthHash)
                persistDomain()
                val updatedAccount = account.copy(
                    isPremium = fresh.isPremium,
                    locHash = fresh.locHash ?: account.locHash,
                    trafficUsed = fresh.trafficUsed,
                    trafficMax = fresh.trafficMax,
                    alc = fresh.alc
                )
                val updatedList = _uiState.value.accounts.map { if (it.id == account.id) updatedAccount else it }
                store.saveAccounts(updatedList)
                _uiState.update {
                    it.copy(
                        accounts = updatedList,
                        activeApiDomain = api.workingDomain ?: it.activeApiDomain
                    )
                }
                loadServers(updatedAccount.toSession())
            } catch (e: Exception) {
                log("Session refresh failed: ${userMessage(e)}")
                logDiagnostics()
            }
        }
    }

    private suspend fun loadServers(session: Session) {
        try {
            val list = api.getServerList(session)
            val savedId = store.lastDcId
            var selLoc: Location? = null
            var selDc: DataCenter? = null
            for (loc in list) {
                val found = loc.datacenters.firstOrNull { it.id == savedId }
                if (found != null) {
                    selLoc = loc
                    selDc = found
                    break
                }
            }
            if (selDc == null && list.isNotEmpty()) {
                selLoc = list.first()
                selDc = selLoc.datacenters.firstOrNull()
            }
            _uiState.update {
                it.copy(
                    locations = list,
                    selectedLocation = selLoc,
                    selectedDc = selDc,
                    activeApiDomain = api.workingDomain ?: it.activeApiDomain
                )
            }
            log("Loaded ${list.size} locations (API: ${api.workingDomain ?: "unknown"})")
        } catch (e: Exception) {
            log("Server list error: ${userMessage(e)}")
        }
    }

    // ------------------------------------------------------------------
    // Tunnels
    // ------------------------------------------------------------------

    fun buildAndStartTunnel() {
        val account = _uiState.value.activeAccount ?: run {
            _uiState.update { it.copy(errorMessage = "Add a Windscribe account first.") }
            return
        }
        val dc = _uiState.value.selectedDc ?: run {
            _uiState.update { it.copy(errorMessage = "Select a server first.") }
            return
        }
        if (_uiState.value.isBusy) return
        val loc = _uiState.value.selectedLocation
        _uiState.update { it.copy(isBusy = true, statusMessage = "Preparing tunnel...", errorMessage = null) }
        viewModelScope.launch {
            try {
                val creds = api.getServerCredentials(account.sessionAuthHash)
                val hostnames = dc.tunnelHostnames()
                val resolved = NetFix.resolveHosts(hostnames)
                if (resolved.isEmpty()) {
                    throw IllegalStateException("Could not resolve server hosts via DoH.")
                }
                val config = ConfigBuilder.build(
                    hosts = resolved,
                    username = creds.username,
                    password = creds.password,
                    packageName = getApplication<Application>().packageName,
                    mode = _uiState.value.tlsMode
                )
                persistDomain()
                launchTunnel(config, "${loc?.name ?: ""} · ${dc.city}".trim(' ', '·'))
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        statusMessage = null,
                        activeApiDomain = api.workingDomain ?: it.activeApiDomain
                    )
                }
                log("Started tunnel to ${dc.displayName} (${resolved.size} hosts, ${_uiState.value.tlsMode.label})")
            } catch (e: Exception) {
                fail(e, "Connect failed")
            }
        }
    }

    fun connectManualProxy(host: String, port: Int, username: String, password: String) {
        if (_uiState.value.isBusy) return
        val cleanHost = host.trim()
        if (cleanHost.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Enter the proxy host (hostname or IP).") }
            return
        }
        if (port !in 1..65535) {
            _uiState.update { it.copy(errorMessage = "Port must be between 1 and 65535.") }
            return
        }
        _uiState.update { it.copy(isBusy = true, statusMessage = "Preparing manual proxy...", errorMessage = null) }
        viewModelScope.launch {
            try {
                val config = ConfigBuilder.buildManual(
                    host = cleanHost,
                    port = port,
                    username = username,
                    password = password,
                    packageName = getApplication<Application>().packageName,
                    mode = _uiState.value.tlsMode
                )
                val saved = ManualProxyConfig(
                    host = cleanHost,
                    port = port,
                    username = username.trim(),
                    password = password
                )
                store.manualProxy = saved
                _uiState.update { it.copy(manualProxy = saved) }
                launchTunnel(config, "Manual · ${saved.label}")
                _uiState.update { it.copy(isBusy = false, statusMessage = null) }
                log("Started manual HTTPS proxy ${saved.label}")
            } catch (e: Exception) {
                fail(e, "Manual proxy failed")
            }
        }
    }

    private fun launchTunnel(config: JSONObject, label: String) {
        val ctx = getApplication<Application>()
        val intent = Intent(ctx, WindBroVpnService::class.java).apply {
            action = WindBroVpnService.ACTION_START
            putExtra(WindBroVpnService.EXTRA_CONFIG_JSON, config.toString())
            putExtra(WindBroVpnService.EXTRA_SERVER_LABEL, label)
        }
        ctx.startForegroundService(intent)
    }

    fun stopTunnel() {
        val ctx = getApplication<Application>()
        ctx.startService(Intent(ctx, WindBroVpnService::class.java).setAction(WindBroVpnService.ACTION_STOP))
        log("Tunnel disconnected")
    }

    fun runNetworkTest() {
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(isBusy = true, networkTestResults = emptyList(), errorMessage = null) }
        viewModelScope.launch {
            try {
                val results = NetFix.runNetworkTest()
                _uiState.update { it.copy(isBusy = false, networkTestResults = results) }
                log("Network test finished")
            } catch (e: Exception) {
                fail(e)
            }
        }
    }
}
