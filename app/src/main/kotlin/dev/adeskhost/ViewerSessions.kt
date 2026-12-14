package dev.adeskhost

import java.net.Inet4Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class PendingViewer(val id: UUID, val viewer: Viewer, val transport: Transport)

internal data class ServerStatus(
    val pending: PendingViewer? = null,
    val active: Viewer? = null,
    val negotiating: Boolean = false,
    val preparingDesktop: Boolean = false,
    val message: String? = null,
    val transport: Transport? = null,
)

internal class ViewerSessions(
    private val approvals: Approvals,
    private val logs: HostLogs,
    private val onStatus: (ServerStatus) -> Unit,
    private val approvalSeconds: Long = 60,
) : AutoCloseable {
    private val lock = Any()
    private val timer = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private var current: Slot? = null
    private var closed = false

    fun reserve(transport: Transport, end: () -> Unit): Slot? = synchronized(lock) {
        if (closed) return@synchronized null
        if (current != null) {
            logs.add(HostEvent.BUSY, transport)
            return@synchronized null
        }
        Slot(transport, end).also {
            current = it
            logs.add(HostEvent.ATTEMPT, transport)
            publish(it)
        }
    }

    fun authorize(slot: Slot, viewer: Viewer): CompletableFuture<String?> = synchronized(lock) {
        if (closed || current !== slot) return@synchronized CompletableFuture.completedFuture(STOPPED)
        if (approvals.allows(viewer)) {
            logs.add(HostEvent.REMEMBERED, slot.transport)
            return@synchronized CompletableFuture.completedFuture(null)
        }
        slot.pending = PendingViewer(UUID.randomUUID(), viewer, slot.transport)
        slot.deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(approvalSeconds)
        slot.expiration = timer.schedule({
            synchronized(lock) {
                if (current === slot && slot.pending != null) finishApproval(slot, TIMEOUT, HostEvent.TIMED_OUT)
            }
        }, approvalSeconds, TimeUnit.SECONDS)
        logs.add(HostEvent.PENDING, slot.transport)
        publish(slot)
        slot.decision
    }

    fun decide(id: UUID, remember: Remember?) = synchronized(lock) {
        val slot = current ?: return@synchronized
        val pending = slot.pending ?: return@synchronized
        if (pending.id != id) return@synchronized
        when {
            System.nanoTime() - slot.deadline >= 0L -> finishApproval(slot, TIMEOUT, HostEvent.TIMED_OUT)
            remember == null -> finishApproval(slot, "Connection denied on Android.", HostEvent.DENIED)
            else -> {
                approvals.remember(pending.viewer, remember)
                finishApproval(slot, null, HostEvent.APPROVED)
            }
        }
    }

    fun prepareDesktop(slot: Slot): Boolean = synchronized(lock) {
        if (closed || current !== slot) return@synchronized false
        slot.preparing = true
        logs.add(HostEvent.DESKTOP_STARTING, slot.transport)
        publish(slot)
        true
    }

    fun desktopIssue(slot: Slot, reason: String, lost: Boolean = false) = synchronized(lock) {
        if (closed || current !== slot) return@synchronized
        slot.message = reason
        slot.preparing = false
        logs.add(if (lost) HostEvent.DESKTOP_LOST else HostEvent.DESKTOP_START_FAILED, slot.transport)
        publish(slot)
    }

    fun connected(slot: Slot, viewer: Viewer): Boolean = synchronized(lock) {
        if (closed || current !== slot) return@synchronized false
        slot.active = viewer
        slot.preparing = false
        logs.add(HostEvent.DESKTOP_READY, slot.transport)
        logs.add(HostEvent.CONNECTED, slot.transport)
        publish(slot)
        true
    }

    fun release(slot: Slot) = synchronized(lock) {
        if (current !== slot) return@synchronized
        current = null
        slot.expiration?.cancel(false)
        val event = when {
            slot.active != null -> HostEvent.DISCONNECTED
            slot.pending != null -> HostEvent.CLOSED_BEFORE_APPROVAL
            slot.message == null -> HostEvent.HANDSHAKE_FAILED
            else -> null
        }
        event?.let { logs.add(it, slot.transport) }
        if (slot.active != null || slot.preparing) logs.add(HostEvent.DESKTOP_CLOSED, slot.transport)
        slot.decision.complete(STOPPED)
        if (!closed) onStatus(ServerStatus(message = slot.message, transport = slot.transport.takeIf { slot.message != null }))
    }

    fun disconnect(transport: Transport? = null) {
        val slot = synchronized(lock) { current?.takeIf { transport == null || it.transport == transport } }
        slot?.let {
            it.end()
            release(it)
        }
    }

    override fun close() {
        val slot = synchronized(lock) {
            if (closed) return
            closed = true
            current
        }
        slot?.let {
            release(it)
            it.end()
        }
        timer.shutdownNow()
    }

    private fun finishApproval(slot: Slot, denial: String?, event: HostEvent) {
        slot.pending = null
        slot.expiration?.cancel(false)
        slot.message = denial
        logs.add(event, slot.transport)
        slot.decision.complete(denial)
        publish(slot)
    }

    private fun publish(slot: Slot) {
        onStatus(ServerStatus(
            pending = slot.pending,
            active = slot.active,
            negotiating = slot.pending == null && slot.active == null && slot.message == null && !slot.preparing,
            preparingDesktop = slot.preparing,
            message = slot.message,
            transport = slot.transport,
        ))
    }

    internal class Slot(val transport: Transport, val end: () -> Unit) {
        val decision = CompletableFuture<String?>()
        var pending: PendingViewer? = null
        var active: Viewer? = null
        var message: String? = null
        var preparing = false
        var deadline = 0L
        var expiration: ScheduledFuture<*>? = null
    }

    companion object {
        const val BUSY = "ADeskHost is busy with another viewer."
        private const val STOPPED = "Hosting stopped."
        private const val TIMEOUT = "Approval timed out."
    }
}

internal fun sameSubnet(local: InetAddress, remote: InetAddress, prefixLength: Int): Boolean {
    if (local !is Inet4Address || remote !is Inet4Address || prefixLength !in 1..32) return false
    val first = local.address
    val second = remote.address
    for (index in first.indices) {
        val bits = (prefixLength - index * 8).coerceIn(0, 8)
        val mask = (0xff shl (8 - bits)) and 0xff
        if ((first[index].toInt() xor second[index].toInt()) and mask != 0) return false
    }
    return true
}
