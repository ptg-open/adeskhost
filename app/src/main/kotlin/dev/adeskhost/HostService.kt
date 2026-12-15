package dev.adeskhost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.net.Inet4Address
import java.util.EnumMap
import java.util.UUID
import java.util.concurrent.Executors

internal data class EndpointScreen(
    val starting: Boolean = false,
    val address: String? = null,
    val message: String? = null,
)

internal data class HostScreen(
    val vnc: EndpointScreen = EndpointScreen(),
    val web: EndpointScreen = EndpointScreen(),
    val viewer: ServerStatus = ServerStatus(),
    val message: String? = null,
)

internal object HostUi {
    private val observers = mutableSetOf<(HostScreen) -> Unit>()
    private var screen = HostScreen()

    fun observe(observer: (HostScreen) -> Unit) {
        observers.add(observer)
        observer(screen)
    }

    fun remove(observer: (HostScreen) -> Unit) {
        observers.remove(observer)
    }

    fun update(value: HostScreen) {
        screen = value
        observers.toList().forEach { it(value) }
    }
}

class HostService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val background = Executors.newSingleThreadExecutor()
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val resolutions by lazy { ResolutionStorage(this) }
    private val logs = HostLogs.app
    private val endpoints = EnumMap<Transport, Endpoint>(Transport::class.java)
    private val errors = EnumMap<Transport, String>(Transport::class.java)
    private val building = mutableSetOf<Transport>()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var activeNetwork: Network? = null
    private var activeLink: LinkAddress? = null
    private var generation = 0L
    private var sessions: ViewerSessions? = null
    private var viewer = ServerStatus()
    private val startDeadline = Runnable {
        logs.add(HostEvent.WIFI_UNAVAILABLE)
        stopAll("Connect to Wi-Fi with an IPv4 address, then start again.")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ViewerTiming.configure()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> startEndpoint(Transport.VNC)
            WEB_START -> startEndpoint(Transport.WEB)
            STOP -> stopEndpoint(Transport.VNC)
            WEB_STOP -> stopEndpoint(Transport.WEB)
            STOP_ALL -> stopAll()
            DISCONNECT -> sessions?.disconnect()
            DENY, APPROVE -> {
                val id = runCatching { UUID.fromString(intent.getStringExtra(REQUEST_ID)) }.getOrNull()
                val remember = Remember.entries.getOrNull(intent.getIntExtra(REMEMBER, -1))
                if (id != null && (intent.action == DENY || remember != null)) {
                    sessions?.decide(id, if (intent.action == DENY) null else remember)
                }
            }
        }
        if (endpoints.isEmpty()) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun startEndpoint(transport: Transport) {
        if (transport in endpoints) return
        ShizukuSetup.check()?.let {
            logs.add(HostEvent.DESKTOP_SETUP_NEEDED, transport)
            errors[transport] = it.message
            render()
            return
        }
        if (checkSelfPermission(LOCAL_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            logs.add(HostEvent.PERMISSION_DENIED, transport)
            errors[transport] = "Allow local network access before starting."
            render()
            return
        }
        logs.add(HostEvent.STARTING, transport)
        errors.remove(transport)
        endpoints[transport] = Endpoint()
        if (sessions == null) startHosting()
        if (transport in endpoints) {
            render()
            buildEndpoint(transport)
        }
    }

    private fun startHosting() {
        val id = ++generation
        sessions = ViewerSessions(ApprovalStorage.open(this), logs, onStatus = { status ->
            main.post {
                if (generation == id && endpoints.isNotEmpty()) {
                    viewer = status
                    render()
                }
            }
        })
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Desktop hosting", NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
            },
        )
        startForeground(NOTIFICATION, notification("Starting desktop hosting"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        val watcher = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (sessions == null || generation != id) return
                val current = activeNetwork
                if (current == null) {
                    val link = linkProperties.linkAddresses.firstOrNull {
                        it.address is Inet4Address && !it.address.isLinkLocalAddress && !it.address.isLoopbackAddress
                    } ?: return
                    activeNetwork = network
                    activeLink = link
                    main.removeCallbacks(startDeadline)
                    Transport.entries.forEach(::buildEndpoint)
                } else if (network == current && activeLink !in linkProperties.linkAddresses) {
                    wifiChanged()
                }
            }

            override fun onLost(network: Network) {
                if (generation == id && network == activeNetwork) wifiChanged()
            }
        }
        try {
            connectivity.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(),
                watcher, main,
            )
            callback = watcher
            main.postDelayed(startDeadline, 7_000)
        } catch (_: SecurityException) {
            logs.add(HostEvent.PERMISSION_DENIED)
            stopAll("Could not access the Wi-Fi network.")
        }
    }

    private fun wifiChanged() {
        logs.add(HostEvent.WIFI_CHANGED)
        stopAll("Wi-Fi changed. Start hosting again to use the current address.")
    }

    private fun buildEndpoint(transport: Transport) {
        val link = activeLink ?: return
        val owner = sessions ?: return
        val endpoint = endpoints[transport] ?: return
        if (endpoint.running != null || !building.add(transport)) return
        val address = link.address as Inet4Address
        val onFailure = {
            main.post {
                if (sessions === owner && endpoints[transport] === endpoint) {
                    logs.add(HostEvent.LISTENER_FAILED, transport)
                    stopEndpoint(transport, "The ${transport.label} listener stopped. Start it again.")
                }
            }
            Unit
        }
        background.execute {
            val result = runCatching {
                val tls = HostCertificate(this).forAddress(address)
                val desktops = DesktopFactory { onFrame -> ExternalDesktop(this, resolutions.selected, onFrame) }
                when (transport) {
                    Transport.VNC -> {
                        val server = HostServer(address, link.prefixLength, tls, owner, desktops, logs, onFailure)
                        Listener("${address.hostAddress}::${server.port}", server::start, server::close)
                    }
                    Transport.WEB -> {
                        val bundle = WebAssets { path ->
                            runCatching { assets.open("web/$path").use { it.readBytes() } }.getOrNull()
                        }
                        val server = WebServer(address, link.prefixLength, tls, owner, desktops, logs, bundle, onFailure)
                        Listener("https://${address.hostAddress}:${server.port}/vnc", server::start, server::close)
                    }
                }
            }
            main.post {
                building.remove(transport)
                val listener = result.getOrNull()
                if (sessions !== owner || endpoints[transport] !== endpoint) {
                    listener?.stop?.invoke()
                    buildEndpoint(transport)
                } else if (listener == null) {
                    logs.add(HostEvent.START_FAILED, transport)
                    stopEndpoint(transport, "Could not start the ${transport.label} listener. Check Wi-Fi and try again.")
                } else {
                    endpoint.running = listener
                    listener.start()
                    logs.add(HostEvent.STARTED, transport)
                    render()
                }
            }
        }
    }

    private fun render(message: String? = null) {
        fun forTransport(transport: Transport): EndpointScreen {
            val endpoint = endpoints[transport]
            val address = endpoint?.running?.address
            return EndpointScreen(endpoint != null && address == null, address, errors[transport])
        }
        val vnc = forTransport(Transport.VNC)
        val web = forTransport(Transport.WEB)
        HostUi.update(HostScreen(vnc, web, viewer, message))
        if (endpoints.isEmpty()) return
        val summary = when {
            viewer.pending != null -> "Connection awaiting approval"
            viewer.preparingDesktop -> "Starting external desktop"
            viewer.active != null -> "${viewer.transport?.label} viewer connected"
            vnc.address != null && web.address != null -> "VNC and web hosting"
            web.address != null -> "Web hosting"
            vnc.address != null -> "VNC hosting"
            else -> "Starting desktop hosting"
        }
        notifications.notify(NOTIFICATION, notification(summary))
    }

    private fun notification(summary: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, HostActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, HostService::class.java).setAction(STOP_ALL), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_host)
            .setContentTitle("ADeskHost")
            .setContentText(summary)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(null, "Stop all hosting", stop).build())
            .build()
    }

    private fun stopEndpoint(transport: Transport, message: String? = null) {
        val endpoint = endpoints.remove(transport)
        endpoint?.running?.stop?.invoke()
        sessions?.disconnect(transport)
        if (endpoint != null) logs.add(HostEvent.STOPPED, transport)
        if (message == null) errors.remove(transport) else errors[transport] = message
        if (endpoints.isEmpty()) finishHosting() else render()
    }

    private fun stopAll(message: String? = null) {
        val active = endpoints.toMap()
        endpoints.clear()
        for ((type, endpoint) in active) {
            endpoint.running?.stop?.invoke()
            logs.add(HostEvent.STOPPED, type)
        }
        finishHosting(message)
    }

    private fun finishHosting(message: String? = null) {
        generation++
        main.removeCallbacks(startDeadline)
        callback?.let(connectivity::unregisterNetworkCallback)
        callback = null
        activeLink = null
        activeNetwork = null
        sessions?.close()
        sessions = null
        viewer = ServerStatus()
        render(message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (sessions != null) stopAll()
        background.shutdownNow()
        super.onDestroy()
    }

    private class Endpoint(var running: Listener? = null)
    private data class Listener(val address: String, val start: () -> Unit, val stop: () -> Unit)

    companion object {
        const val START = "dev.adeskhost.START"
        const val STOP = "dev.adeskhost.STOP"
        const val WEB_START = "dev.adeskhost.WEB_START"
        const val WEB_STOP = "dev.adeskhost.WEB_STOP"
        private const val STOP_ALL = "dev.adeskhost.STOP_ALL"
        const val APPROVE = "dev.adeskhost.APPROVE"
        const val DENY = "dev.adeskhost.DENY"
        const val DISCONNECT = "dev.adeskhost.DISCONNECT"
        const val REQUEST_ID = "request"
        const val REMEMBER = "remember"
        const val LOCAL_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val CHANNEL = "hosting"
        private const val NOTIFICATION = 1
    }
}
