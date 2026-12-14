package dev.adeskhost

internal enum class Transport(val label: String) { VNC("VNC"), WEB("Web") }

internal enum class HostEvent(val description: String) {
    STARTING("Starting listener"),
    STARTED("Listener started"),
    STOPPED("Listener stopped"),
    START_FAILED("Could not start listener"),
    LISTENER_FAILED("Listener failed"),
    WIFI_CHANGED("Wi-Fi changed or disconnected"),
    WIFI_UNAVAILABLE("No Wi-Fi IPv4 address available"),
    PERMISSION_DENIED("Local network permission unavailable"),
    ATTEMPT("Viewer connecting"),
    BUSY("Viewer refused because the desktop is busy"),
    PENDING("Waiting for approval on Android"),
    APPROVED("Connection approved"),
    DENIED("Connection denied"),
    TIMED_OUT("Approval timed out"),
    REMEMBERED("Remembered approval matched"),
    CONNECTED("Viewer connected"),
    DESKTOP_SETUP_NEEDED("Shizuku setup required"),
    DESKTOP_STARTING("Starting external desktop"),
    DESKTOP_READY("External desktop ready"),
    DESKTOP_START_FAILED("External desktop could not start"),
    DESKTOP_LOST("External desktop became unavailable"),
    DESKTOP_CLOSED("External desktop session ended"),
    DISCONNECTED("Viewer disconnected"),
    CLOSED_BEFORE_APPROVAL("Viewer left before approval"),
    HANDSHAKE_FAILED("Connection ended during negotiation"),
    TLS_FAILED("TLS handshake failed"),
    REQUEST_REJECTED("WebSocket upgrade rejected"),
}

internal data class LogEntry(val time: Long, val transport: Transport?, val event: HostEvent)

internal class HostLogs(private val clock: () -> Long = System::currentTimeMillis) {
    private val entries = ArrayDeque<LogEntry>()

    @Synchronized
    fun add(event: HostEvent, transport: Transport? = null) {
        if (entries.size == LIMIT) entries.removeFirst()
        entries.addLast(LogEntry(clock(), transport, event))
    }

    @Synchronized
    fun snapshot(): List<LogEntry> = entries.toList()

    @Synchronized
    fun clear() = entries.clear()

    companion object {
        internal const val LIMIT = 200
        val app = HostLogs()
    }
}
