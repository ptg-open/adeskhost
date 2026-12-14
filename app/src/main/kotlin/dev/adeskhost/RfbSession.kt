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

internal const val WIDTH = 1280
internal const val HEIGHT = 720

internal data class Viewer(val username: String, val ip: String)

private val DESKTOP_READY = CompletableFuture.completedFuture<String?>(null)

internal interface Desktop : AutoCloseable {
    val readiness: CompletableFuture<String?> get() = DESKTOP_READY
    fun onLost(callback: (String) -> Unit) {}
    override fun close() {}
    // Published frames belong to the desktop and stay immutable.
    val pixels: IntArray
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
            runApprovedSession(SocketWire(secure), sessions, slot)
        }
    }

    // Only the HTTPS WebSocket listener calls this. WSS already protects the RFB stream.
    fun runWeb(wire: RfbWire, sessions: ViewerSessions, slot: ViewerSessions.Slot) {
        wire.readTimeout = HANDSHAKE_TIMEOUT
        negotiate(wire, PLAIN)
        runApprovedSession(wire, sessions, slot)
    }

    private fun runApprovedSession(wire: RfbWire, sessions: ViewerSessions, slot: ViewerSessions.Slot) {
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
        val updates = FrameUpdates()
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
            output.writeShort(WIDTH)
            output.writeShort(HEIGHT)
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
                    input.skipNBytes(count.toLong() * 4)
                }
                3 -> {
                    val incremental = input.readUnsignedByte() != 0
                    val left = input.readUnsignedShort().coerceAtMost(WIDTH)
                    val top = input.readUnsignedShort().coerceAtMost(HEIGHT)
                    val right = (left + input.readUnsignedShort()).coerceAtMost(WIDTH)
                    val bottom = (top + input.readUnsignedShort()).coerceAtMost(HEIGHT)
                    updates.request(Region(left, top, right, bottom), incremental)
                }
                4 -> {
                    val down = input.readUnsignedByte() != 0
                    input.skipNBytes(2)
                    desktop.key(input.readInt(), down)
                }
                5 -> {
                    val buttons = input.readUnsignedByte()
                    val x = input.readUnsignedShort().coerceAtMost(WIDTH - 1)
                    val y = input.readUnsignedShort().coerceAtMost(HEIGHT - 1)
                    desktop.pointer(x, y, buttons)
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

private data class Region(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val empty get() = left == right || top == bottom

    fun union(other: Region) = Region(
        minOf(left, other.left), minOf(top, other.top), maxOf(right, other.right), maxOf(bottom, other.bottom),
    )
}

private class FrameUpdates {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private var pending: Region? = null
    private var incremental = true
    private var format = PixelFormat.DEFAULT
    private var formatGeneration = 0
    private var sequence = 0L
    private var closed = false
    private val sent = IntArray(WIDTH * HEIGHT)

    fun setFormat(value: PixelFormat) = synchronized(lock) {
        format = value
        formatGeneration++
        sequence++
        lock.notifyAll()
    }

    fun frameChanged() = synchronized(lock) {
        sequence++
        lock.notifyAll()
    }

    fun request(region: Region, incremental: Boolean) = synchronized(lock) {
        pending = pending?.union(region) ?: region
        this.incremental = this.incremental && incremental
        sequence++
        lock.notifyAll()
    }

    fun close() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }

    fun sendFrames(output: DataOutputStream, desktop: Desktop) {
        var last = -1L
        var lastFormatGeneration = -1
        var lastFrameTime: Long? = null
        try {
            while (true) {
                val frame = synchronized(lock) {
                    while (!closed && (pending == null || sequence == last)) lock.wait()
                    lastFrameTime?.let { previous ->
                        var delay = FRAME_INTERVAL - (System.nanoTime() - previous)
                        while (!closed && delay > 0) {
                            TimeUnit.NANOSECONDS.timedWait(lock, delay)
                            delay = FRAME_INTERVAL - (System.nanoTime() - previous)
                        }
                    }
                    if (closed) return
                    last = sequence
                    val request = checkNotNull(pending)
                    if (lastFormatGeneration != formatGeneration) {
                        sent.fill(0)
                        lastFormatGeneration = formatGeneration
                    }
                    val pixels = desktop.pixels
                    val dirty = if (incremental && !request.empty) difference(pixels, request) else request
                    if (dirty == null) {
                        null
                    } else {
                        pending = null
                        incremental = true
                        Update(dirty, pixels, format)
                    }
                } ?: continue
                lastFrameTime = System.nanoTime()
                frame.write(output, sent)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun difference(pixels: IntArray, area: Region): Region? {
        var left = area.right
        var right = area.left
        var top = area.bottom
        var bottom = area.top
        for (y in area.top until area.bottom) {
            for (x in area.left until area.right) {
                val index = y * WIDTH + x
                if ((pixels[index] or OPAQUE) == sent[index]) continue
                left = minOf(left, x)
                right = maxOf(right, x + 1)
                top = minOf(top, y)
                bottom = maxOf(bottom, y + 1)
            }
        }
        return if (left < right) Region(left, top, right, bottom) else null
    }

    private data class Update(val region: Region, val pixels: IntArray, val format: PixelFormat) {
        fun write(output: DataOutputStream, sent: IntArray) {
            output.writeByte(0)
            output.writeByte(0)
            output.writeShort(if (region.empty) 0 else 1)
            if (!region.empty) {
                val width = region.right - region.left
                output.writeShort(region.left)
                output.writeShort(region.top)
                output.writeShort(width)
                output.writeShort(region.bottom - region.top)
                output.writeInt(0) // Raw encoding.
                val line = ByteArray(width * format.bytes)
                for (y in region.top until region.bottom) {
                    val start = y * WIDTH + region.left
                    for (x in 0 until width) {
                        val pixel = pixels[start + x]
                        format.encode(pixel, line, x * format.bytes)
                        sent[start + x] = pixel or OPAQUE
                    }
                    output.write(line)
                }
            }
            output.flush()
        }
    }

    companion object {
        private const val OPAQUE = -0x1000000
        private const val FRAME_INTERVAL = 33_333_333L
    }
}

private data class PixelFormat(
    val bits: Int,
    val depth: Int,
    val bigEndian: Boolean,
    val red: Int,
    val green: Int,
    val blue: Int,
    val redShift: Int,
    val greenShift: Int,
    val blueShift: Int,
) {
    val bytes get() = bits / 8

    fun encode(pixel: Int, target: ByteArray, offset: Int) {
        val r = (((pixel ushr 16) and 255) * red / 255) shl redShift
        val g = (((pixel ushr 8) and 255) * green / 255) shl greenShift
        val b = ((pixel and 255) * blue / 255) shl blueShift
        val packed = r or g or b
        for (index in 0 until bytes) {
            val shift = if (bigEndian) (bytes - 1 - index) * 8 else index * 8
            target[offset + index] = (packed ushr shift).toByte()
        }
    }

    fun write(out: DataOutputStream) {
        out.writeByte(bits)
        out.writeByte(depth)
        out.writeBoolean(bigEndian)
        out.writeBoolean(true)
        out.writeShort(red)
        out.writeShort(green)
        out.writeShort(blue)
        out.writeByte(redShift)
        out.writeByte(greenShift)
        out.writeByte(blueShift)
        out.write(byteArrayOf(0, 0, 0))
    }

    companion object {
        val DEFAULT = PixelFormat(32, 24, false, 255, 255, 255, 16, 8, 0)

        fun read(input: DataInputStream): PixelFormat {
            val bits = input.readUnsignedByte()
            val depth = input.readUnsignedByte()
            val bigEndian = input.readBoolean()
            val trueColor = input.readBoolean()
            val maxima = IntArray(3) { input.readUnsignedShort() }
            val shifts = IntArray(3) { input.readUnsignedByte() }
            input.skipNBytes(3)
            if (!trueColor || bits !in listOf(8, 16, 32) || depth !in 1..bits) {
                throw IOException("Unsupported pixel format")
            }
            var occupied = 0L
            for (index in maxima.indices) {
                val max = maxima[index]
                val shift = shifts[index]
                if (max == 0 || max and (max + 1) != 0 || shift >= bits) {
                    throw IOException("Invalid color channel")
                }
                val mask = max.toLong() shl shift
                if (mask shr bits != 0L || mask and occupied != 0L) throw IOException("Invalid color shift")
                occupied = occupied or mask
            }
            if (java.lang.Long.bitCount(occupied) > depth) throw IOException("Invalid pixel depth")
            return PixelFormat(bits, depth, bigEndian, maxima[0], maxima[1], maxima[2], shifts[0], shifts[1], shifts[2])
        }
    }
}
