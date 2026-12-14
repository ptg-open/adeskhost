package dev.adeskhost

import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException

internal class HostServer(
    address: Inet4Address,
    private val prefixLength: Int,
    private val tls: SSLContext,
    private val sessions: ViewerSessions,
    private val desktops: DesktopFactory,
    private val logs: HostLogs,
    private val onFailure: () -> Unit,
    port: Int = PORT,
) : AutoCloseable {
    private val listener = ServerSocket().apply {
        try {
            reuseAddress = true
            bind(InetSocketAddress(address, port), 8)
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }
    val port get() = listener.localPort
    private val lock = Any()
    private val workers = ThreadPoolExecutor(0, 4, 15, TimeUnit.SECONDS, SynchronousQueue())
    private val sockets = mutableSetOf<Socket>()
    private var closed = false

    fun start() {
        Thread(::accept, "ADeskHost listener").start()
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { listener.close() }
            sockets.forEach(Socket::closeQuietly)
        }
        workers.shutdownNow()
    }

    private fun accept() {
        try {
            while (true) {
                val socket = listener.accept()
                if (!sameSubnet(listener.inetAddress, socket.inetAddress, prefixLength)) {
                    socket.closeQuietly()
                    continue
                }
                dispatch(socket)
            }
        } catch (_: IOException) {
            if (synchronized(lock) { !closed }) onFailure()
        }
    }

    private fun dispatch(socket: Socket) = synchronized(lock) {
        if (closed) {
            socket.closeQuietly()
            return@synchronized
        }
        val slot = sessions.reserve(Transport.VNC, socket::closeQuietly)
        sockets.add(socket)
        try {
            workers.execute { handle(socket, slot) }
        } catch (_: RejectedExecutionException) {
            socket.closeQuietly()
            sockets.remove(socket)
            slot?.let(sessions::release)
        }
    }

    private fun handle(socket: Socket, slot: ViewerSessions.Slot?) {
        socket.use {
            try {
                socket.tcpNoDelay = true
                if (slot == null) {
                    RfbSession.reject(SocketWire(socket), ViewerSessions.BUSY)
                } else {
                    RfbSession(desktops).runNative(socket, tls, sessions, slot)
                }
            } catch (_: SSLHandshakeException) {
                logs.add(HostEvent.TLS_FAILED, Transport.VNC)
            } catch (_: IOException) {
                // The affected socket is released below.
            } finally {
                synchronized(lock) { sockets.remove(socket) }
                slot?.let(sessions::release)
            }
        }
    }

    companion object {
        const val PORT = 5900
    }
}
