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
import java.util.UUID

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
    val networkTestResults: List<Pair<String, Boolean>> = emptyList(),
    val logs: List<String> = emptyList()
) {
    val activeAccount: SavedAccount?
        get() = accounts.firstOrNull { it.id == activeAccountId } ?: accounts.firstOrNull()
}

class WindBroViewModel(app: Application) : AndroidViewModel(app) {
    private val store = AccountStore(app)
    private val api = WindscribeApi(store.lastDomain)

    private val _uiState = MutableStateFlow(
        MainUiState(
            accounts = store.loadAccounts(),
            activeAccountId = store.activeAccountId,
            tlsMode = store.tlsMode
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()
    val tunnelState: StateFlow<TunnelState> = WindBroVpnService.state

    init {
        refreshActiveAccount()
    }

    private fun log(msg: String) {
        _uiState.update { it.copy(logs = (listOf(msg) + it.logs).take(60)) }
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
        store.activeAccountId = accountId
        _uiState.update { it.copy(activeAccountId = accountId, statusMessage = null) }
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

    fun signIn(username: String, password: String, twoFactor: String) {
        if (username.isBlank() || password.isBlank()) {
            _uiState.update { it.copy(statusMessage = "Enter username and password") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, statusMessage = "Signing in...") }
            try {
                val auth = api.requestAuthToken(username.trim(), password)
                if (auth.captcha != null) {
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            statusMessage = "Windscribe requested a slider captcha for this IP. Try again later or on another network."
                        )
                    }
                    log("Captcha required for $username")
                    return@launch
                }
                val session = api.createSession(
                    username = username.trim(),
                    password = password,
                    secureToken = auth.token,
                    twoFactor = twoFactor.trim().ifBlank { null }
                )
                store.lastDomain = api.workingDomain
                val account = SavedAccount(
                    id = UUID.randomUUID().toString(),
                    username = session.username.ifBlank { username.trim() },
                    sessionAuthHash = session.sessionAuthHash,
                    isPremium = session.isPremium,
                    locHash = session.locHash,
                    trafficUsed = session.trafficUsed,
                    trafficMax = session.trafficMax,
                    alc = session.alc
                )
                val updated = _uiState.value.accounts.filterNot { it.username == account.username } + account
                store.saveAccounts(updated)
                store.activeAccountId = account.id
                _uiState.update {
                    it.copy(
                        accounts = updated,
                        activeAccountId = account.id,
                        isBusy = false,
                        statusMessage = "Signed in as ${account.username}"
                    )
                }
                log("Signed in: ${account.username}")
                loadServers(session)
            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusMessage = e.message ?: "Sign-in failed") }
                log("Sign-in error: ${e.message}")
            }
        }
    }

    fun refreshActiveAccount() {
        val account = _uiState.value.activeAccount ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            try {
                val fresh = api.getSession(account.sessionAuthHash)
                store.lastDomain = api.workingDomain
                val updatedAccount = account.copy(
                    isPremium = fresh.isPremium,
                    locHash = fresh.locHash ?: account.locHash,
                    trafficUsed = fresh.trafficUsed,
                    trafficMax = fresh.trafficMax,
                    alc = fresh.alc
                )
                val updatedList = _uiState.value.accounts.map { if (it.id == account.id) updatedAccount else it }
                store.saveAccounts(updatedList)
                _uiState.update { it.copy(accounts = updatedList, isBusy = false) }
                loadServers(updatedAccount.toSession())
            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusMessage = e.message) }
                log("Refresh failed: ${e.message}")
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
            _uiState.update { it.copy(locations = list, selectedLocation = selLoc, selectedDc = selDc) }
            log("Loaded ${list.size} locations")
        } catch (e: Exception) {
            log("Server list error: ${e.message}")
        }
    }

    fun buildAndStartTunnel() {
        val account = _uiState.value.activeAccount ?: run {
            _uiState.update { it.copy(statusMessage = "Add a Windscribe account first") }
            return
        }
        val dc = _uiState.value.selectedDc ?: run {
            _uiState.update { it.copy(statusMessage = "Select a server first") }
            return
        }
        val loc = _uiState.value.selectedLocation
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, statusMessage = "Preparing tunnel...") }
            try {
                val creds = api.getServerCredentials(account.sessionAuthHash)
                val hostnames = dc.tunnelHostnames()
                val resolved = NetFix.resolveHosts(hostnames)
                if (resolved.isEmpty()) {
                    throw IllegalStateException("Could not resolve server hosts via DoH")
                }
                val config = ConfigBuilder.build(
                    hosts = resolved,
                    username = creds.username,
                    password = creds.password,
                    packageName = getApplication<Application>().packageName,
                    mode = _uiState.value.tlsMode
                )
                val ctx = getApplication<Application>()
                val intent = Intent(ctx, WindBroVpnService::class.java).apply {
                    action = WindBroVpnService.ACTION_START
                    putExtra(WindBroVpnService.EXTRA_CONFIG_JSON, config.toString())
                    putExtra(WindBroVpnService.EXTRA_SERVER_LABEL, "${loc?.name ?: ""} · ${dc.city}")
                }
                ctx.startForegroundService(intent)
                _uiState.update { it.copy(isBusy = false, statusMessage = null) }
                log("Started tunnel to ${dc.displayName} (${resolved.size} hosts, ${_uiState.value.tlsMode.label})")
            } catch (e: Exception) {
                _uiState.update { it.copy(isBusy = false, statusMessage = e.message) }
                log("Connect failed: ${e.message}")
            }
        }
    }

    fun stopTunnel() {
        val ctx = getApplication<Application>()
        ctx.startService(Intent(ctx, WindBroVpnService::class.java).setAction(WindBroVpnService.ACTION_STOP))
        log("Tunnel disconnected")
    }

    fun runNetworkTest() {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, networkTestResults = emptyList()) }
            val results = NetFix.runNetworkTest()
            _uiState.update { it.copy(isBusy = false, networkTestResults = results) }
            log("Network test finished")
        }
    }
}
