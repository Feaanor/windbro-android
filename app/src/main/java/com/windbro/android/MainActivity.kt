package com.windbro.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.VpnService
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.windbro.android.core.*
import com.windbro.android.ui.MainUiState
import com.windbro.android.ui.PendingCaptcha
import com.windbro.android.ui.WindBroViewModel
import com.windbro.android.ui.theme.WindBroTheme
import com.windbro.android.vpn.WindBroVpnService
import kotlin.math.roundToInt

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

private enum class NavTab(val label: String, val icon: ImageVector) {
    HOME("Home", Icons.Rounded.PowerSettingsNew),
    SERVERS("Servers", Icons.Rounded.Public),
    ACCOUNTS("Accounts", Icons.Rounded.Person),
    SETTINGS("Settings", Icons.Rounded.Tune)
}

@Composable
private fun WindBroApp(vm: WindBroViewModel) {
    val state by vm.uiState.collectAsState()
    val tunnel by vm.tunnelState.collectAsState()
    val tunnelError by WindBroVpnService.lastError.collectAsState()
    var tab by remember { mutableStateOf(NavTab.HOME) }
    val ctx = LocalContext.current

    var pendingVpnAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val vpnLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            pendingVpnAction?.invoke()
        }
        pendingVpnAction = null
    }

    val runWithVpnPermission: (() -> Unit) -> Unit = { action ->
        val prepareIntent = VpnService.prepare(ctx)
        if (prepareIntent != null) {
            pendingVpnAction = action
            vpnLauncher.launch(prepareIntent)
        } else {
            action()
        }
    }

    val onToggleTunnel = {
        if (tunnel == TunnelState.CONNECTED || tunnel == TunnelState.CONNECTING) {
            vm.stopTunnel()
        } else {
            runWithVpnPermission { vm.buildAndStartTunnel() }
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        ) {
            val err = state.errorMessage
            if (err != null && state.pendingCaptcha == null) {
                Spacer(Modifier.height(8.dp))
                ErrorBanner(message = err, onDismiss = vm::dismissError)
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                when (tab) {
                    NavTab.HOME -> HomeScreen(state, tunnel, tunnelError, onToggleTunnel) { tab = NavTab.SERVERS }
                    NavTab.SERVERS -> ServersScreen(state, vm::setSearch) { loc, dc ->
                        vm.selectServer(loc, dc)
                        tab = NavTab.HOME
                    }
                    NavTab.ACCOUNTS -> AccountsScreen(
                        state = state,
                        onSignIn = vm::signIn,
                        onSwitch = vm::switchAccount,
                        onDelete = vm::removeAccount,
                        onImportSession = vm::importSessionHash,
                        onConnectManual = { host, port, user, pass ->
                            runWithVpnPermission { vm.connectManualProxy(host, port, user, pass) }
                        }
                    )
                    NavTab.SETTINGS -> SettingsScreen(state, vm::setTlsMode, vm::runNetworkTest)
                }
            }
        }
    }

    state.pendingCaptcha?.let { pending ->
        CaptchaDialog(
            pending = pending,
            busy = state.isBusy,
            errorText = state.errorMessage,
            onSubmit = { solution, xs, ys -> vm.submitCaptcha(solution, xs, ys) },
            onCancel = vm::dismissCaptcha
        )
    }
}

@Composable
private fun ErrorBanner(message: String, onDismiss: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                message,
                fontSize = 13.sp,
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 10.dp)
            )
            IconButton(onClick = onDismiss) {
                Icon(Icons.Rounded.Close, contentDescription = "Dismiss", modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun HomeScreen(
    state: MainUiState,
    tunnel: TunnelState,
    tunnelError: String?,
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
            Column(modifier = Modifier.weight(1f)) {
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
                state.activeApiDomain?.let { domain ->
                    Text(
                        "API · api.$domain",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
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
            if (tunnel == TunnelState.ERROR && !tunnelError.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "Tunnel: $tunnelError",
                        fontSize = 12.sp,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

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
    onDelete: (String) -> Unit,
    onImportSession: (String) -> Unit,
    onConnectManual: (String, Int, String, String) -> Unit
) {
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var twoFa by remember { mutableStateOf("") }
    var sessionHash by remember { mutableStateOf("") }
    var showImport by remember { mutableStateOf(false) }
    var showManual by remember { mutableStateOf(state.manualProxy == null) }

    val savedManual = state.manualProxy
    var manualHost by remember(savedManual) { mutableStateOf(savedManual?.host ?: "") }
    var manualPort by remember(savedManual) { mutableStateOf((savedManual?.port ?: 443).toString()) }
    var manualUser by remember(savedManual) { mutableStateOf(savedManual?.username ?: "") }
    var manualPass by remember(savedManual) { mutableStateOf(savedManual?.password ?: "") }

    val parsedPort = manualPort.trim().toIntOrNull()
    val portValid = manualPort.isBlank() || (parsedPort != null && parsedPort in 1..65535)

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
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = { Text("Password") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = twoFa,
                        onValueChange = { twoFa = it },
                        label = { Text("2FA Code (optional)") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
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
                        Text(if (state.isBusy) "Working..." else "Sign in")
                    }
                }
            }
        }
        item {
            SectionCard(
                title = "Import Session Hash",
                subtitle = "Paste session_auth_hash to skip login & rate limits",
                icon = Icons.Rounded.Key,
                expanded = showImport,
                onToggle = { showImport = !showImport }
            ) {
                OutlinedTextField(
                    value = sessionHash,
                    onValueChange = { sessionHash = it },
                    label = { Text("session_auth_hash") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = { onImportSession(sessionHash) },
                    enabled = !state.isBusy && sessionHash.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (state.isBusy) "Working..." else "Save & Load")
                }
            }
        }
        item {
            SectionCard(
                title = "Manual HTTPS Proxy",
                subtitle = savedManual?.let { "Saved · ${it.label}" } ?: "Connect directly without Windscribe API",
                icon = Icons.Rounded.Lock,
                expanded = showManual,
                onToggle = { showManual = !showManual }
            ) {
                OutlinedTextField(
                    value = manualHost,
                    onValueChange = { manualHost = it },
                    label = { Text("Host (hostname or IP)") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = manualPort,
                    onValueChange = { input -> manualPort = input.filter { it.isDigit() }.take(5) },
                    label = { Text("Port") },
                    singleLine = true,
                    isError = !portValid,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = manualUser,
                    onValueChange = { manualUser = it },
                    label = { Text("Username (optional)") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = manualPass,
                    onValueChange = { manualPass = it },
                    label = { Text("Password (optional)") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (!portValid) {
                    Text(
                        "Port must be between 1 and 65535.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Button(
                    onClick = {
                        onConnectManual(manualHost.trim(), parsedPort ?: 443, manualUser, manualPass)
                    },
                    enabled = !state.isBusy && manualHost.isNotBlank() && portValid,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (state.isBusy) "Working..." else "Connect Direct")
                }
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(
                    if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Collapse" else "Expand"
                )
            }
            if (expanded) {
                Column(
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = content
                )
            }
        }
    }
}

// ----------------------------------------------------------------------
// Slider captcha dialog
// ----------------------------------------------------------------------

private fun decodeCaptchaBitmap(base64: String): Bitmap? = try {
    val raw = base64.substringAfter("base64,", base64).trim()
    val bytes = Base64.decode(raw, Base64.DEFAULT)
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
} catch (_: Exception) {
    null
}

@Composable
private fun CaptchaDialog(
    pending: PendingCaptcha,
    busy: Boolean,
    errorText: String?,
    onSubmit: (Int, List<Int>, List<Int>) -> Unit,
    onCancel: () -> Unit
) {
    val captcha = pending.captcha
    val bgBitmap = remember(captcha.backgroundBase64) { decodeCaptchaBitmap(captcha.backgroundBase64) }
    val pieceBitmap = remember(captcha.sliderBase64) { decodeCaptchaBitmap(captcha.sliderBase64) }
    val ready = bgBitmap != null && pieceBitmap != null

    val boardWidthDp = 221f // same render width the Windscribe extension uses, so the trail units match
    val bgW = bgBitmap?.width ?: 1
    val bgH = bgBitmap?.height ?: 1
    val pcW = pieceBitmap?.width ?: 1
    val pcH = pieceBitmap?.height ?: 1
    val scale = boardWidthDp / bgW.toFloat()
    val boardH = bgH * scale
    val pieceW = pcW * scale
    val pieceH = pcH * scale
    val maxX = (boardWidthDp - pieceW).coerceAtLeast(0f)
    val pieceTop = captcha.top * scale

    val stateKey = captcha.backgroundBase64 + captcha.sliderBase64
    var pieceX by remember(stateKey) { mutableStateOf(0f) }
    val trailX = remember(stateKey) { mutableListOf<Int>() }
    val trailY = remember(stateKey) { mutableListOf<Int>() }

    val solution = (pieceX * bgW / boardWidthDp).roundToInt()

    AlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text("Slide the piece into place", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!ready) {
                    Text(
                        "Couldn't decode the captcha images.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    if (!errorText.isNullOrBlank()) {
                        Text(errorText, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                    CaptchaBoard(
                        background = bgBitmap!!,
                        piece = pieceBitmap!!,
                        boardWidthDp = boardWidthDp,
                        boardH = boardH,
                        pieceW = pieceW,
                        pieceH = pieceH,
                        pieceTop = pieceTop,
                        maxX = maxX,
                        pieceX = pieceX,
                        onPieceX = { pieceX = it },
                        trailX = trailX,
                        trailY = trailY,
                        enabled = !busy
                    )
                    Text(
                        "Drag the puzzle piece onto the gap, then press Submit.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (ready && !busy) onSubmit(solution, trailX.toList(), trailY.toList()) },
                enabled = ready && !busy
            ) {
                Text(if (busy) "Verifying..." else "Submit")
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel, enabled = !busy) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun CaptchaBoard(
    background: Bitmap,
    piece: Bitmap,
    boardWidthDp: Float,
    boardH: Float,
    pieceW: Float,
    pieceH: Float,
    pieceTop: Float,
    maxX: Float,
    pieceX: Float,
    onPieceX: (Float) -> Unit,
    trailX: MutableList<Int>,
    trailY: MutableList<Int>,
    enabled: Boolean
) {
    val currentPieceX by rememberUpdatedState(pieceX)
    val currentOnPieceX by rememberUpdatedState(onPieceX)
    val currentEnabled by rememberUpdatedState(enabled)

    Box(
        modifier = Modifier
            .width(boardWidthDp.dp)
            .height((boardH + 44f).dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .pointerInput(trailX, trailY, maxX) {
                detectDragGestures(
                    onDragStart = {
                        if (currentEnabled) {
                            trailX.clear()
                            trailY.clear()
                        }
                    },
                    onDrag = { change, dragAmount ->
                        if (currentEnabled) {
                            val nextX = (currentPieceX + dragAmount.x / density).coerceIn(0f, maxX)
                            currentOnPieceX(nextX)
                            trailX.add(nextX.roundToInt().coerceIn(0, boardWidthDp.roundToInt()))
                            trailY.add((change.position.y / density).roundToInt().coerceAtLeast(0))
                            while (trailX.size > 50) trailX.removeAt(0)
                            while (trailY.size > 50) trailY.removeAt(0)
                        }
                    }
                )
            }
    ) {
        Image(
            bitmap = background.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.size(boardWidthDp.dp, boardH.dp),
            contentScale = ContentScale.FillBounds
        )
        // slider track
        Box(
            modifier = Modifier
                .offset(y = (boardH + 10f).dp)
                .width(boardWidthDp.dp)
                .height(26.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(MaterialTheme.colorScheme.surface)
        )
        // puzzle piece that follows the slider
        Image(
            bitmap = piece.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier
                .offset(x = pieceX.dp, y = pieceTop.dp)
                .size(pieceW.dp, pieceH.dp),
            contentScale = ContentScale.FillBounds
        )
        // knob
        Box(
            modifier = Modifier
                .offset(x = pieceX.coerceIn(0f, (boardWidthDp - 32f).coerceAtLeast(0f)).dp, y = (boardH + 7f).dp)
                .size(32.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
        )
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
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Active API domain", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            state.activeApiDomain?.let { "api.$it" } ?: "—",
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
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
