package com.windbro.android.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.OsConstants
import android.util.Log
import com.windbro.android.BuildConfig
import com.windbro.android.MainActivity
import com.windbro.android.core.TunnelState
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import io.nekohasekai.libbox.Notification as LibboxNotification
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface as JavaNetworkInterface
import java.util.Locale

/**
 * Real sing-box tunnel host (libbox 1.14.x).
 *
 * The service itself is the [PlatformInterface] handed to libbox and the
 * [CommandServerHandler] the core uses to report service state back to the app.
 * libbox owns the TUN file descriptor created in [openTun]; all core outbound
 * sockets are protected by [protect] through [autoDetectInterfaceControl].
 */
class WindBroVpnService : VpnService(), PlatformInterface, CommandServerHandler {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()

    @Volatile
    private var commandServer: CommandServer? = null

    @Volatile
    private var tunnelInterface: ParcelFileDescriptor? = null

    @Volatile
    private var lastConfigJson: String = ""

    @Volatile
    private var libboxInitialized = false

    @Volatile
    private var destroyed = false

    private var interfaceListener: InterfaceUpdateListener? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopTunnel()
            ACTION_START -> {
                val configJson = intent.getStringExtra(EXTRA_CONFIG_JSON) ?: ""
                val serverLabel = intent.getStringExtra(EXTRA_SERVER_LABEL) ?: "WindBro"
                if (configJson.isBlank()) {
                    _lastError.value = "Missing tunnel configuration"
                    _state.value = TunnelState.ERROR
                    stopSelf()
                } else {
                    ensureChannel()
                    startForeground(NOTIFICATION_ID, buildNotification("Connecting to $serverLabel..."))
                    startTunnel(configJson, serverLabel)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(configJson: String, serverLabel: String) {
        lastConfigJson = configJson
        _state.value = TunnelState.CONNECTING
        _lastError.value = null
        ioScope.launch {
            opMutex.withLock {
                if (destroyed) return@withLock
                try {
                    if (!libboxInitialized) {
                        setupLibbox()
                        libboxInitialized = true
                    }
                    val server = commandServer ?: CommandServer(this@WindBroVpnService, this@WindBroVpnService)
                        .also {
                            it.start()
                            commandServer = it
                        }
                    server.startOrReloadService(configJson, OverrideOptions())
                    if (destroyed) return@withLock
                    if (tunnelInterface == null) {
                        throw IllegalStateException("sing-box did not open the TUN interface")
                    }
                    _state.value = TunnelState.CONNECTED
                    mainHandler.post {
                        if (!destroyed) {
                            val nm = getSystemService(NotificationManager::class.java)
                            nm.notify(NOTIFICATION_ID, buildNotification("Connected · $serverLabel"))
                        }
                    }
                    Log.i(TAG, "Tunnel started ($serverLabel)")
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to start tunnel", t)
                    _lastError.value = t.message ?: t.javaClass.simpleName
                    closeTunnelInterfaceQuietly()
                    closeCommandServerQuietly()
                    _state.value = TunnelState.ERROR
                    mainHandler.post {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun setupLibbox() {
        val options = SetupOptions()
        options.setBasePath(filesDir.absolutePath)
        options.setWorkingPath(filesDir.absolutePath)
        options.setTempPath(cacheDir.absolutePath)
        options.setFixAndroidStack(true)
        options.setLogMaxLines(3000)
        options.setDebug(BuildConfig.DEBUG)
        options.setAppVersion(BuildConfig.VERSION_NAME)
        options.setAppMarketingVersion(BuildConfig.VERSION_NAME)
        options.setCrashReportSource("android")
        options.setOomKillerEnabled(false)
        options.setPowerReportEnabled(false)
        Libbox.setup(options)
        runCatching {
            Libbox.setLocale(Locale.getDefault().toLanguageTag().replace("-", "_"))
        }
    }

    private fun stopTunnel() {
        _state.value = TunnelState.DISCONNECTED
        ioScope.launch {
            opMutex.withLock {
                closeTunnelInterfaceQuietly()
                closeCommandServerQuietly()
                unregisterNetworkMonitor()
                mainHandler.post {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    override fun onRevoke() {
        Log.i(TAG, "VPN permission revoked by system")
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        destroyed = true
        closeTunnelInterfaceQuietly()
        closeCommandServerQuietly()
        unregisterNetworkMonitor()
        _state.value = TunnelState.DISCONNECTED
        ioScope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // PlatformInterface (libbox 1.14.13)
    // ---------------------------------------------------------------------

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        // Keep sing-box outbound sockets outside the VPN loop.
        protect(fd)
    }

    override fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) {
            throw IllegalStateException("android: missing VPN permission")
        }

        val builder = Builder()
            .setSession("WindBro")
            .setMtu(options.getMTU())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val inet4Address = options.getInet4Address()
        var hasInet4Address = false
        while (inet4Address.hasNext()) {
            val prefix = inet4Address.next() ?: continue
            builder.addAddress(prefix.address(), prefix.prefix())
            hasInet4Address = true
        }

        val inet6Address = options.getInet6Address()
        var hasInet6Address = false
        while (inet6Address.hasNext()) {
            val prefix = inet6Address.next() ?: continue
            builder.addAddress(prefix.address(), prefix.prefix())
            hasInet6Address = true
        }

        if (options.getAutoRoute()) {
            val dnsServers = options.getDNSServerAddress()
            while (dnsServers.hasNext()) {
                val dns = dnsServers.next() ?: continue
                builder.addDnsServer(dns)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                var addedV4Route = false
                val inet4RouteAddress = options.getInet4RouteAddress()
                while (inet4RouteAddress.hasNext()) {
                    val prefix = inet4RouteAddress.next() ?: continue
                    builder.addRoute(prefix.toIpPrefix())
                    addedV4Route = true
                }
                if (!addedV4Route && hasInet4Address) {
                    builder.addRoute("0.0.0.0", 0)
                }

                var addedV6Route = false
                val inet6RouteAddress = options.getInet6RouteAddress()
                while (inet6RouteAddress.hasNext()) {
                    val prefix = inet6RouteAddress.next() ?: continue
                    builder.addRoute(prefix.toIpPrefix())
                    addedV6Route = true
                }
                if (!addedV6Route && hasInet6Address) {
                    builder.addRoute("::", 0)
                }

                val inet4Exclude = options.getInet4RouteExcludeAddress()
                while (inet4Exclude.hasNext()) {
                    val prefix = inet4Exclude.next() ?: continue
                    builder.excludeRoute(prefix.toIpPrefix())
                }
                val inet6Exclude = options.getInet6RouteExcludeAddress()
                while (inet6Exclude.hasNext()) {
                    val prefix = inet6Exclude.next() ?: continue
                    builder.excludeRoute(prefix.toIpPrefix())
                }
            } else {
                val inet4RouteRange = options.getInet4RouteRange()
                while (inet4RouteRange.hasNext()) {
                    val prefix = inet4RouteRange.next() ?: continue
                    builder.addRoute(prefix.address(), prefix.prefix())
                }
                val inet6RouteRange = options.getInet6RouteRange()
                while (inet6RouteRange.hasNext()) {
                    val prefix = inet6RouteRange.next() ?: continue
                    builder.addRoute(prefix.address(), prefix.prefix())
                }
            }

            val includePackages = mutableListOf<String>()
            val includeIterator = options.getIncludePackage()
            while (includeIterator.hasNext()) {
                includeIterator.next()?.let { includePackages.add(it) }
            }

            val excludePackages = mutableListOf<String>()
            val excludeIterator = options.getExcludePackage()
            while (excludeIterator.hasNext()) {
                excludeIterator.next()?.let { excludePackages.add(it) }
            }

            if (includePackages.isNotEmpty()) {
                for (pkg in includePackages) {
                    try {
                        builder.addAllowedApplication(pkg)
                    } catch (e: PackageManager.NameNotFoundException) {
                        Log.w(TAG, "addAllowedApplication failed: $pkg", e)
                    }
                }
            } else {
                // Our own process (UI, Windscribe API and core outbound sockets) must never
                // be routed back into the tunnel.
                val disallowed = LinkedHashSet(excludePackages)
                disallowed.add(packageName)
                for (pkg in disallowed) {
                    try {
                        builder.addDisallowedApplication(pkg)
                    } catch (e: PackageManager.NameNotFoundException) {
                        Log.w(TAG, "addDisallowedApplication failed: $pkg", e)
                    }
                }
            }
        }

        if (options.isHTTPProxyEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val bypass = mutableListOf<String>()
            val bypassIterator = options.getHTTPProxyBypassDomain()
            while (bypassIterator.hasNext()) {
                bypassIterator.next()?.let { bypass.add(it) }
            }
            runCatching {
                builder.setHttpProxy(
                    ProxyInfo.buildDirectProxy(
                        options.getHTTPProxyServer(),
                        options.getHTTPProxyServerPort(),
                        bypass
                    )
                )
            }.onFailure { Log.w(TAG, "setHttpProxy failed", it) }
        }

        val pfd = builder.establish()
            ?: throw IllegalStateException("android: the application is not prepared or is revoked")
        val previous = tunnelInterface
        tunnelInterface = pfd
        runCatching { previous?.close() }
        return pfd.fd
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): ConnectionOwner {
        val uid: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cm = getSystemService(ConnectivityManager::class.java)
            val resolved = cm.getConnectionOwnerUid(
                ipProtocol,
                InetSocketAddress(sourceAddress, sourcePort),
                InetSocketAddress(destinationAddress, destinationPort)
            )
            if (resolved == Process.INVALID_UID) {
                throw IllegalStateException("android: connection owner not found")
            }
            uid = resolved
        } else {
            uid = Libbox.findConnectionOwner(
                ipProtocol,
                sourceAddress,
                sourcePort,
                destinationAddress,
                destinationPort
            ).getUserId()
        }
        val packages = packageManager.getPackagesForUid(uid)
        val owner = ConnectionOwner()
        owner.setUserId(uid)
        owner.setUserName(packages?.firstOrNull() ?: "")
        owner.setAndroidPackageNames(
            StringListIterator((packages?.toList() ?: emptyList()).iterator())
        )
        return owner
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        interfaceListener = listener
        val cm = getSystemService(ConnectivityManager::class.java)
        unregisterNetworkMonitor()
        interfaceListener = listener
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = notifyDefaultInterface(network)

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                notifyDefaultInterface(network)

            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) =
                notifyDefaultInterface(network)

            override fun onLost(network: Network) {
                val active = cm.activeNetwork
                if (active != null) {
                    notifyDefaultInterface(active)
                } else {
                    runCatching {
                        listener.updateDefaultInterface("", -1, false, false)
                    }
                }
            }
        }
        networkCallback = callback
        try {
            cm.registerDefaultNetworkCallback(callback)
        } catch (t: Throwable) {
            Log.w(TAG, "registerDefaultNetworkCallback failed", t)
        }
        cm.activeNetwork?.let { notifyDefaultInterface(it) }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        unregisterNetworkMonitor()
    }

    private fun notifyDefaultInterface(network: Network) {
        val listener = interfaceListener ?: return
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val linkProperties = cm.getLinkProperties(network) ?: return
            val name = linkProperties.interfaceName ?: return
            val index = try {
                JavaNetworkInterface.getByName(name)?.index ?: -1
            } catch (_: Exception) {
                -1
            }
            val caps = cm.getNetworkCapabilities(network)
            val expensive = caps != null &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val constrained = if (caps != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
            } else {
                false
            }
            listener.updateDefaultInterface(name, index, expensive, constrained)
        } catch (t: Throwable) {
            Log.w(TAG, "notifyDefaultInterface failed", t)
        }
    }

    private fun unregisterNetworkMonitor() {
        val callback = networkCallback
        networkCallback = null
        interfaceListener = null
        if (callback != null) {
            runCatching {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback)
            }
        }
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val cm = getSystemService(ConnectivityManager::class.java)
        val javaInterfaces = try {
            JavaNetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val result = mutableListOf<LibboxNetworkInterface>()
        for (network in cm.allNetworks) {
            val linkProperties = cm.getLinkProperties(network) ?: continue
            val capabilities = cm.getNetworkCapabilities(network) ?: continue
            val name = linkProperties.interfaceName ?: continue
            val javaInterface = javaInterfaces.firstOrNull { it.name == name } ?: continue

            val boxInterface = LibboxNetworkInterface()
            boxInterface.setName(name)
            boxInterface.setIndex(javaInterface.index)
            runCatching { boxInterface.setMTU(javaInterface.mtu) }
            boxInterface.setType(
                when {
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                }
            )
            boxInterface.setDNSServer(
                StringListIterator(linkProperties.dnsServers.mapNotNull { it.hostAddress }.iterator())
            )
            val gateways = linkProperties.routes
                .filter { it.destination.prefixLength == 0 }
                .mapNotNull { it.gateway }
                .filterNot { it.isAnyLocalAddress }
                .mapNotNull { it.hostAddress }
            boxInterface.setGateway(StringListIterator(gateways.iterator()))
            boxInterface.setAddresses(
                StringListIterator(
                    javaInterface.interfaceAddresses.mapNotNull { it.toPrefixString() }.iterator()
                )
            )
            var flags = 0
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (javaInterface.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (javaInterface.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (javaInterface.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
            boxInterface.setFlags(flags)
            boxInterface.setMetered(
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            )
            result.add(boxInterface)
        }
        return NetworkInterfaceListIterator(result.iterator())
    }

    override fun underNetworkExtension(): Boolean = false

    override fun underAppStore(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun clearDNSCache() {}

    override fun readWIFIState(): WIFIState? = null

    override fun localDNSTransport(): LocalDNSTransport? = null

    override fun registerMyInterface(name: String) {}

    override fun sendNotification(notification: LibboxNotification) {
        Log.d(TAG, "Core notification: ${notification.getTitle()} ${notification.getBody()}")
    }

    override fun cancelNotification(identifier: String, typeID: Int) {}

    override fun startNeighborMonitor(listener: NeighborUpdateListener) {}

    override fun closeNeighborMonitor(listener: NeighborUpdateListener) {}

    override fun usePlatformShell(): Boolean = false

    override fun checkPlatformShell() {}

    override fun openShellSession(
        user: PlatformUser,
        command: String,
        environ: StringIterator,
        term: String,
        rows: Int,
        cols: Int
    ): ShellSession {
        throw UnsupportedOperationException("android: platform shell is not supported")
    }

    override fun lookupUser(username: String): PlatformUser {
        throw UnsupportedOperationException("android: lookupUser is not supported")
    }

    override fun lookupSFTPServer(): String {
        throw UnsupportedOperationException("android: SFTP server is not supported")
    }

    override fun readSystemSSHHostKey(): String {
        throw UnsupportedOperationException("android: SSH host key is not supported")
    }

    override fun tailscaleHostname(): String = ""

    override fun usePlatformBridge(): Boolean = false

    override fun createBridge(options: BridgeOptions): BridgeSession {
        throw UnsupportedOperationException("android: bridge is not supported")
    }

    // ---------------------------------------------------------------------
    // CommandServerHandler
    // ---------------------------------------------------------------------

    override fun serviceStop() {
        Log.i(TAG, "Core requested service stop")
        _state.value = TunnelState.DISCONNECTED
        closeTunnelInterfaceQuietly()
        runCatching { commandServer?.closeService() }
        mainHandler.post {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun serviceReload() {
        val server = commandServer ?: return
        val config = lastConfigJson
        if (config.isBlank()) return
        try {
            server.startOrReloadService(config, OverrideOptions())
            Log.i(TAG, "Service reloaded")
        } catch (t: Throwable) {
            Log.e(TAG, "Service reload failed", t)
            _lastError.value = t.message ?: t.javaClass.simpleName
        }
    }

    override fun getSystemProxyStatus(): SystemProxyStatus {
        val status = SystemProxyStatus()
        status.setAvailable(false)
        status.setEnabled(false)
        return status
    }

    override fun setSystemProxyEnabled(isEnabled: Boolean) {}

    override fun triggerNativeCrash() {}

    override fun writeDebugMessage(message: String?) {
        if (message != null) Log.d("sing-box", message)
    }

    override fun connectSSHAgent(): Int = -1

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private fun closeTunnelInterfaceQuietly() {
        val pfd = tunnelInterface
        tunnelInterface = null
        runCatching { pfd?.close() }
    }

    private fun closeCommandServerQuietly() {
        val server = commandServer ?: return
        commandServer = null
        runCatching { server.closeService() }.onFailure { Log.w(TAG, "closeService failed", it) }
        runCatching { server.close() }.onFailure { Log.w(TAG, "command server close failed", it) }
    }

    private fun RoutePrefix.toIpPrefix(): IpPrefix =
        IpPrefix(InetAddress.getByName(address()), prefix())

    private fun java.net.InterfaceAddress.toPrefixString(): String? {
        val addr = address ?: return null
        val host = if (addr is Inet6Address) {
            Inet6Address.getByAddress(addr.address)?.hostAddress
        } else {
            addr.hostAddress
        } ?: return null
        return "$host/$networkPrefixLength"
    }

    private class StringListIterator(private val iterator: Iterator<String>) : StringIterator {
        override fun len(): Int = 0
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun next(): String = iterator.next()
    }

    private class NetworkInterfaceListIterator(
        private val iterator: Iterator<LibboxNetworkInterface>
    ) : NetworkInterfaceIterator {
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun next(): LibboxNetworkInterface = iterator.next()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "WindBro Tunnel",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, WindBroVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("WindBro")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Disconnect",
                    stopIntent
                ).build()
            )
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "WindBroVpn"
        const val ACTION_START = "com.windbro.android.START"
        const val ACTION_STOP = "com.windbro.android.STOP"
        const val EXTRA_CONFIG_JSON = "config_json"
        const val EXTRA_SERVER_LABEL = "server_label"
        private const val CHANNEL_ID = "windbro_vpn"
        private const val NOTIFICATION_ID = 1001

        private val _state = MutableStateFlow(TunnelState.DISCONNECTED)
        val state: StateFlow<TunnelState> = _state.asStateFlow()

        private val _lastConfig = MutableStateFlow("")
        val lastConfig: StateFlow<String> = _lastConfig.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError.asStateFlow()
    }
}
