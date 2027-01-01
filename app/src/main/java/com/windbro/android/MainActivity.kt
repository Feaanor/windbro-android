package com.windbro.android

import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.windbro.android.core.*
import com.windbro.android.ui.MainUiState
import com.windbro.android.ui.WindBroViewModel
import com.windbro.android.ui.theme.WindBroTheme

class MainActivity : ComponentActivity() {
    private val viewModel: WindBroViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            WindBroTheme {
                WindBroApp(viewModel)
            }
        }
    }
}

private enum class NavTab(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    HOME("Home", Icons.Rounded.PowerSettingsNew),
    SERVERS("Servers", Icons.Rounded.Public),
    ACCOUNTS("Accounts", Icons.Rounded.Person),
    SETTINGS("Settings", Icons.Rounded.Tune)
}

@Composable
private fun WindBroApp(vm: WindBroViewModel) {
    val state by vm.uiState.collectAsState()
    val tunnel by vm.tunnelState.collectAsState()
    var tab by remember { mutableStateOf(NavTab.HOME) }
    val ctx = androidx.compose.ui.platform.LocalContext.current

    val vpnLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            vm.buildAndStartTunnel()
        }
    }

    val onToggleTunnel = {
        if (tunnel == TunnelState.CONNECTED || tunnel == TunnelState.CONNECTING) {
            vm.stopTunnel()
        } else {
            val prepareIntent = VpnService.prepare(ctx)
            if (prepareIntent != null) {
                vpnLauncher.launch(prepareIntent)
            } else {
                vm.buildAndStartTunnel()
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavTab.entries.forEach { item ->
                    NavigationBarItem(
                        selected = tab == item,
                        onClick = { tab = item },
                        icon = { Icon(item.icon, contentDescription = item.label) },
                        label = { Text(item.label, fontSize = 11.sp) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        ) {
            when (tab) {
                NavTab.HOME -> HomeScreen(state, tunnel, onToggleTunnel) { tab = NavTab.SERVERS }
                NavTab.SERVERS -> ServersScreen(state, vm::setSearch) { loc, dc ->
                    vm.selectServer(loc, dc)
                    tab = NavTab.HOME
                }
                NavTab.ACCOUNTS -> AccountsScreen(state, vm::signIn, vm::switchAccount, vm::removeAccount)
                NavTab.SETTINGS -> SettingsScreen(state, vm::setTlsMode, vm::runNetworkTest)
            }
        }
    }
}

@Composable
private fun HomeScreen(
    state: MainUiState,
    tunnel: TunnelState,
    onToggle: () -> Unit,
    onOpenServers: () -> Unit
) {
    val isConnected = tunnel == TunnelState.CONNECTED
    val isConnecting = tunnel == TunnelState.CONNECTING

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("WindBro", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text(
                    when (tunnel) {
                        TunnelState.CONNECTED -> "Connected · HTTPS 443"
                        TunnelState.CONNECTING -> "Connecting..."
                        TunnelState.ERROR -> "Connection error"
                        TunnelState.DISCONNECTED -> "Disconnected"
                    },
                    fontSize = 13.sp,
                    color = if (isConnected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            AssistChip(
                onClick = {},
                label = { Text(state.tlsMode.label, fontSize = 12.sp) }
            )
        }

        Box(
            modifier = Modifier
                .size(184.dp)
                .clip(CircleShape)
                .background(
                    if (isConnected) MaterialTheme.colorScheme.secondary
                    else MaterialTheme.colorScheme.surface
                )
                .clickable(onClick = onToggle),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Rounded.PowerSettingsNew,
                    contentDescription = "Connect",
                    modifier = Modifier.size(56.dp),
                    tint = if (isConnected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = when {
                        isConnected -> "DISCONNECT"
                        isConnecting -> "WAIT"
                        else -> "CONNECT"
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (isConnected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.primary
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            state.statusMessage?.let { msg ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(msg, fontSize = 13.sp, modifier = Modifier.padding(12.dp))
                }
            }

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenServers)
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text("Server", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            state.selectedDc?.let { "${state.selectedLocation?.name ?: ""} · ${it.displayName}" }
                                ?: "Choose a server",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Icon(Icons.Rounded.ChevronRight, contentDescription = null)
                }
            }

            val acct = state.activeAccount
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(acct?.username ?: "No account", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            acct?.let {
                                val s = it.toSession()
                                if (s.isUnlimited) "Unlimited" else "${formatBytes(s.remainingBytes)} left"
                            } ?: "Sign in",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (acct != null && acct.trafficMax > 0) {
                        LinearProgressIndicator(
                            progress = { acct.toSession().usageFraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(4.dp))
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ServersScreen(
    state: MainUiState,
    onSearch: (String) -> Unit,
    onSelect: (Location, DataCenter) -> Unit
) {
    val q = state.searchQuery.trim().lowercase()
    val filtered = state.locations.filter { loc ->
        q.isEmpty() || loc.name.lowercase().contains(q) || loc.datacenters.any { it.displayName.lowercase().contains(q) }
    }

    Column(modifier = Modifier.fillMaxSize().padding(top = 16.dp)) {
        Text("Servers", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = onSearch,
            placeholder = { Text("Search city or country") },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(filtered, key = { it.id }) { loc ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "${loc.name} (${loc.countryCode})",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        loc.datacenters.forEach { dc ->
                            val selected = state.selectedDc?.id == dc.id
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (selected) MaterialTheme.colorScheme.surfaceVariant
                                        else MaterialTheme.colorScheme.surface
                                    )
                                    .clickable { onSelect(loc, dc) }
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(dc.displayName, fontSize = 14.sp)
                                if (dc.proOnly) {
                                    Text("PRO", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AccountsScreen(
    state: MainUiState,
    onSignIn: (String, String, String) -> Unit,
    onSwitch: (String) -> Unit,
    onDelete: (String) -> Unit
) {
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var twoFa by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(top = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("Accounts", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        items(state.accounts, key = { it.id }) { acct ->
            val active = acct.id == state.activeAccount?.id
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSwitch(acct.id) }
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(acct.username, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        val s = acct.toSession()
                        Text(
                            if (s.isUnlimited) "Pro · Unlimited" else "${formatBytes(s.trafficUsed)} / ${formatBytes(s.trafficMax)}",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (active) {
                        Icon(Icons.Rounded.CheckCircle, contentDescription = "Active", tint = MaterialTheme.colorScheme.secondary)
                    }
                    IconButton(onClick = { onDelete(acct.id) }) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete")
                    }
                }
            }
        }
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Add Windscribe Account", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    OutlinedTextField(
                        value = user,
                        onValueChange = { user = it },
                        label = { Text("Username") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = { Text("Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = twoFa,
                        onValueChange = { twoFa = it },
                        label = { Text("2FA Code (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            onSignIn(user, pass, twoFa)
                            pass = ""
                            twoFa = ""
                        },
                        enabled = !state.isBusy,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (state.isBusy) "Signing in..." else "Sign in")
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen(
    state: MainUiState,
    onSelectMode: (TlsMode) -> Unit,
    onRunTest: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(top = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("Settings", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("TLS Fragmentation", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    TlsMode.entries.forEach { mode ->
                        val selected = state.tlsMode == mode
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (selected) MaterialTheme.colorScheme.surfaceVariant
                                    else MaterialTheme.colorScheme.surface
                                )
                                .clickable { onSelectMode(mode) }
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(mode.label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Text(mode.description, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (selected) Icon(Icons.Rounded.Check, contentDescription = null)
                        }
                    }
                }
            }
        }
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Network Test", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Button(onClick = onRunTest, enabled = !state.isBusy, modifier = Modifier.fillMaxWidth()) {
                        Text(if (state.isBusy) "Testing..." else "Run DoH & API Test")
                    }
                    state.networkTestResults.forEach { (label, ok) ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(label, fontSize = 13.sp)
                            Text(
                                if (ok) "OK" else "FAIL",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        }
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Connection Log", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    if (state.logs.isEmpty()) {
                        Text("No events yet.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        state.logs.take(15).forEach { line ->
                            Text(line, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        }
    }
}
