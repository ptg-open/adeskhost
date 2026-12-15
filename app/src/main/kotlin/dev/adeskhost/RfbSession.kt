package dev.adeskhost

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

internal data class Viewer(val username: String, val ip: String)

private val DESKTOP_READY = CompletableFuture.completedFuture<String?>(null)

internal interface Desktop : AutoCloseable {
    val resolution: DesktopResolution get() = DesktopResolution.HD
    val readiness: CompletableFuture<String?> get() = DESKTOP_READY
    fun onLost(callback: (String) -> Unit) {}
    override fun close() {}
    // Published frames belong to the desktop and stay immutable.
    val pixels: IntArray
    fun useLocalCursor() {}
    fun pointer(x: Int, y: Int, buttons: Int)
    fun key(keysym: Int, down: Boolean)
}

internal fun interface DesktopFactory {
    fun create(onFrame: () -> Unit): Desktop
}

internal interface RfbWire : AutoCloseable {
    val input: InputStream
    val output: OutputStream
    val ip: String
    var readTimeout: Int
}

internal class SocketWire(private val socket: Socket) : RfbWire {
    override val input get() = socket.inputStream
    override val output get() = socket.outputStream
    override val ip get() = socket.inetAddress.hostAddress.orEmpty()
    override var readTimeout: Int
        get() = socket.soTimeout
        set(value) { socket.soTimeout = value }

    override fun close() = socket.closeQuietly()
}

internal class RfbSession(private val desktops: DesktopFactory) {
    fun runNative(socket: Socket, tls: SSLContext, sessions: ViewerSessions, slot: ViewerSessions.Slot) {
        val wire = SocketWire(socket)
        wire.readTimeout = HANDSHAKE_TIMEOUT
        negotiate(wire, X509_PLAIN)
        val secure = tls.socketFactory.createSocket(socket, wire.ip, socket.port, true) as SSLSocket
        secure.use {
            secure.useClientMode = false
            secure.enabledProtocols = secure.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            secure.startHandshake()
            runApprovedSession(SocketWire(secure), sessions, slot, allowLocalCursor = true)
        }
    }

    // Only the HTTPS WebSocket listener calls this. WSS already protects the RFB stream.
    fun runWeb(wire: RfbWire, sessions: ViewerSessions, slot: ViewerSessions.Slot) {
        wire.readTimeout = HANDSHAKE_TIMEOUT
        negotiate(wire, PLAIN)
        runApprovedSession(wire, sessions, slot)
    }

    private fun runApprovedSession(
        wire: RfbWire, sessions: ViewerSessions, slot: ViewerSessions.Slot, allowLocalCursor: Boolean = false,
    ) {
        val input = DataInputStream(wire.input)
        val output = DataOutputStream(BufferedOutputStream(wire.output))
        val username = readUsername(input)
        if (username == null) {
            output.securityFailure("Enter a valid username.")
            return
        }
        val viewer = Viewer(username, wire.ip)
        val approval = sessions.authorize(slot, viewer)
        val denial = awaitResult(wire, input, approval)
        if (denial != null) {
            output.securityFailure(denial)
            return
        }

        if (!sessions.prepareDesktop(slot)) return
        val updates = FrameUpdates(allowLocalCursor)
        val desktop = try {
            desktops.create { updates.frameChanged() }
        } catch (_: RuntimeException) {
            val reason = "Could not start the external desktop."
            sessions.desktopIssue(slot, reason)
            output.securityFailure(reason)
            return
        }
        desktop.use {
            val failure = awaitResult(wire, input, desktop.readiness, DESKTOP_START_TIMEOUT)
            if (failure != null) {
                sessions.desktopIssue(slot, failure)
                output.securityFailure(failure)
                return
            }

            desktop.onLost { reason ->
                sessions.desktopIssue(slot, reason, lost = true)
                wire.close()
            }
            output.writeInt(0)
            output.flush()
            input.readUnsignedByte() // ClientInit shared flag. The host has reserved its only slot.
            if (!sessions.connected(slot, viewer)) return
            output.writeShort(desktop.resolution.width)
            output.writeShort(desktop.resolution.height)
            PixelFormat.DEFAULT.write(output)
            output.writeString("ADeskHost")
            output.flush()
            wire.readTimeout = 0
            exchangeFrames(wire, input, output, desktop, updates)
        }
    }

    private fun exchangeFrames(
        wire: RfbWire,
        input: DataInputStream,
        output: DataOutputStream,
        desktop: Desktop,
        updates: FrameUpdates,
    ) {
        val writer = Thread({
            try {
                updates.sendFrames(output, desktop)
            } catch (_: IOException) {
                wire.close()
            }
        }, "ADeskHost frame writer").apply { start() }
        try {
            readMessages(DataInputStream(BufferedInputStream(input)), desktop, updates)
        } finally {
            updates.close()
            wire.close()
            writer.interrupt()
        }
    }

    private fun readMessages(input: DataInputStream, desktop: Desktop, updates: FrameUpdates) {
        val width = desktop.resolution.width
        val height = desktop.resolution.height
        while (true) {
            when (input.readUnsignedByte()) {
                0 -> {
                    input.skipNBytes(3)
                    updates.setFormat(PixelFormat.read(input))
                }
                2 -> {
                    input.skipNBytes(1)
                    val count = input.readUnsignedShort()
                    if (count > 256) throw IOException("Too many encodings")
                    var zrle = false
                    var cursor = false
                    repeat(count) {
                        when (input.readInt()) {
                            ZRLE_ENCODING -> zrle = true
                            CURSOR_ENCODING -> cursor = true
                        }
                    }
                    updates.setEncodings(zrle, cursor)
                }
                3 -> {
                    val incremental = input.readUnsignedByte() != 0
                    val left = input.readUnsignedShort().coerceAtMost(width)
                    val top = input.readUnsignedShort().coerceAtMost(height)
                    val right = (left + input.readUnsignedShort()).coerceAtMost(width)
                    val bottom = (top + input.readUnsignedShort()).coerceAtMost(height)
                    updates.request(Region(left, top, right, bottom), incremental)
                }
                4 -> {
                    val down = input.readUnsignedByte() != 0
                    input.skipNBytes(2)
                    val keysym = input.readInt()
                    val start = ViewerTiming.start()
                    desktop.key(keysym, down)
                    ViewerTiming.record("key_input", start)
                }
                5 -> {
                    val buttons = input.readUnsignedByte()
                    val x = input.readUnsignedShort().coerceAtMost(width - 1)
                    val y = input.readUnsignedShort().coerceAtMost(height - 1)
                    val start = ViewerTiming.start()
                    desktop.pointer(x, y, buttons)
                    ViewerTiming.record("pointer_input", start)
                }
                6 -> {
                    input.skipNBytes(3)
                    val length = input.readInt()
                    if (length !in 0..1_048_576) throw IOException("Invalid clipboard length")
                    input.skipNBytes(length.toLong())
                }
                else -> throw IOException("Unsupported client message")
            }
        }
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT = 8_000
        private const val DESKTOP_START_TIMEOUT = 22_000L
        private const val VERSION = "RFB 003.008\n"
        private const val VENCRYPT = 19
        private const val PLAIN = 256
        private const val X509_PLAIN = 262

        fun reject(wire: RfbWire, reason: String) {
            wire.readTimeout = 3_000
            val (input, output) = exchangeVersion(wire)
            checkVersion(input)
            output.writeByte(0)
            output.writeString(reason)
            output.flush()
        }

        private fun negotiate(wire: RfbWire, subtype: Int) {
            val (input, output) = exchangeVersion(wire)
            checkVersion(input)
            output.writeByte(1)
            output.writeByte(VENCRYPT)
            output.flush()
            if (input.readUnsignedByte() != VENCRYPT) throw IOException("VeNCrypt is required")

            output.writeByte(0)
            output.writeByte(2)
            output.flush()
            val version = input.readUnsignedShort()
            output.writeByte(if (version == 2) 0 else 1)
            output.flush()
            if (version != 2) throw IOException("VeNCrypt 0.2 is required")
            output.writeByte(1)
            output.writeInt(subtype)
            output.flush()

            val accepted = input.readInt() == subtype
            if (subtype == X509_PLAIN) {
                output.writeByte(if (accepted) 1 else 0)
                output.flush()
            }
            if (!accepted) throw IOException("Viewer rejected the configured VeNCrypt subtype")
        }

        private fun exchangeVersion(wire: RfbWire): Pair<DataInputStream, DataOutputStream> {
            // Keep the streams unbuffered so the native TLS upgrade owns the next byte.
            val input = DataInputStream(wire.input)
            val output = DataOutputStream(wire.output)
            output.writeBytes(VERSION)
            output.flush()
            return input to output
        }

        private fun checkVersion(input: DataInputStream) {
            val bytes = ByteArray(VERSION.length)
            input.readFully(bytes)
            if (bytes.toString(Charsets.US_ASCII) != VERSION) throw IOException("RFB 3.8 is required")
        }

        private fun readUsername(input: DataInputStream): String? {
            val length = input.readInt()
            val passwordLength = input.readInt()
            if (length !in 1..128 || passwordLength !in 0..4096) return null
            val usernameBytes = ByteArray(length).also(input::readFully)
            input.skipNBytes(passwordLength.toLong())
            return try {
                val name = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(usernameBytes)).toString()
                name.takeIf { it.isNotBlank() && it.none { char ->
                    char.isISOControl() || Character.getType(char) == Character.FORMAT.toInt()
                } }
            } catch (_: CharacterCodingException) {
                null
            }
        }

        private fun awaitResult(
            wire: RfbWire,
            input: DataInputStream,
            result: CompletableFuture<String?>,
            timeoutMs: Long? = null,
        ): String? {
            // Viewers wait for SecurityResult. Polling the wire releases startup resources
            // promptly if a viewer disconnects during approval or display creation.
            wire.readTimeout = 200
            val deadline = timeoutMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
            try {
                while (!result.isDone) {
                    if (deadline != null && System.nanoTime() - deadline >= 0) {
                        return "The Android desktop did not produce its first frame. Check Shizuku and reconnect."
                    }
                    try {
                        if (input.read() != -1) throw IOException("Traffic before the desktop is ready")
                        throw IOException("Viewer disconnected")
                    } catch (_: SocketTimeoutException) {
                        // The viewer is still waiting.
                    }
                }
                return result.join()
            } finally {
                runCatching { wire.readTimeout = HANDSHAKE_TIMEOUT }
            }
        }

    }
}

internal fun Socket.closeQuietly() {
    try { close() } catch (_: IOException) { }
}

private fun DataOutputStream.writeString(value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    writeInt(bytes.size)
    write(bytes)
}

private fun DataOutputStream.securityFailure(reason: String) {
    writeInt(1)
    writeString(reason)
    flush()
}
