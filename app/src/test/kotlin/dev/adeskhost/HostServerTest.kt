package dev.adeskhost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class HostServerTest {
    @Test
    fun nextConnectionUsesTheNewResolutionWithBothListenersRunning(): Unit = Fixture().use { fixture ->
        fixture.startWeb().use { web ->
            fixture.connect("size", "").use { native ->
                val request = fixture.await { it.pending != null }.pending!!
                fixture.sessions.decide(request.id, Remember.HOUR)
                assertEquals(0, native.securityResult())
                native.initialize(DesktopResolution.HD)
                fixture.nextResolution = DesktopResolution.FULL_HD
                native.requestUpdate(2, false, left = 1279, top = 719)
                assertEquals(listOf(0x20, 0x10, 0, 0), native.frame(1, left = 1279, top = 719))
            }
            fixture.await { it.idle }
            fixture.connectWeb(web, "size", "").use { browser ->
                assertEquals(0, browser.securityResult())
                browser.initialize(DesktopResolution.FULL_HD)
                fixture.nextResolution = DesktopResolution.HD
                browser.requestUpdate(2, false, height = 2, left = 1919, top = 1079)
                assertEquals(listOf(0x20, 0x10, 0, 0), browser.frame(1, left = 1919, top = 1079))
                browser.requestUpdate(2, true, height = 2, left = 1919, top = 1079)
                browser.output.writeByte(5)
                browser.output.writeByte(1)
                browser.output.writeShort(1920)
                browser.output.writeShort(1080)
                browser.output.flush()
                assertEquals(listOf(0x40, 0x30, 0, 0), browser.frame(1, left = 1919, top = 1079))
            }
            fixture.await { it.idle }
            fixture.connect("size", "").use { native ->
                assertEquals(0, native.securityResult())
                native.initialize(DesktopResolution.HD)
            }
        }
    }

    @Test
    fun nativeViewerCanNegotiateLosslessUpdatesAndReturnToRaw(): Unit = Fixture().use { fixture ->
        fixture.connect("encoding", "").use { client ->
            val request = fixture.await { it.pending != null }.pending!!
            fixture.sessions.decide(request.id, Remember.NEVER)
            assertEquals(0, client.securityResult())
            client.initialize()
            client.setEncodings(CURSOR_ENCODING, ZRLE_ENCODING, 0)
            client.requestUpdate(DesktopResolution.HD.width, incremental = false, height = 64)
            val input = client.input
            assertEquals(0, input.readUnsignedShort())
            assertEquals(2, input.readUnsignedShort())
            client.readCursor(bytesPerPixel = 4)
            assertEquals(0, input.readInt())
            assertEquals(DesktopResolution.HD.width, input.readUnsignedShort())
            assertEquals(64, input.readUnsignedShort())
            assertEquals(ZRLE_ENCODING, input.readInt())
            val length = input.readInt()
            assertTrue(length in 1 until DesktopResolution.HD.width * 64 * 4)
            input.skipNBytes(length.toLong())
            client.setEncodings(0)
            client.requestUpdate(1, incremental = false)
            assertEquals(listOf(0x20, 0x10, 0, 0), client.frame(1))
            client.requestUpdate(1, incremental = true)
            client.output.writeByte(5)
            client.output.writeByte(1)
            client.output.writeShort(15)
            client.output.writeShort(25)
            client.output.flush()
            assertEquals(listOf(0x40, 0x30, 0, 0), client.frame(1))
        }
    }

    @Test
    fun nativeCursorUsesClientPixelFormatAndWebKeepsThePaintedArrow(): Unit =
        Fixture(paintCursor = true).use { fixture ->
            fixture.connect("cursor", "").use { client ->
                val request = fixture.await { it.pending != null }.pending!!
                fixture.sessions.decide(request.id, Remember.HOUR)
                assertEquals(0, client.securityResult())
                client.initialize()
                client.output.writeInt(0) // SetPixelFormat message and padding.
                val rgb565 = PixelFormat(16, 16, false, 31, 63, 31, 11, 5, 0)
                rgb565.write(client.output)
                client.setEncodings(CURSOR_ENCODING, 0)
                client.requestUpdate(1, false)
                assertEquals(0, client.input.readUnsignedShort())
                assertEquals(2, client.input.readUnsignedShort())
                client.readCursor(bytesPerPixel = 2)
                assertEquals(0, client.input.readInt())
                assertEquals(1, client.input.readUnsignedShort())
                assertEquals(1, client.input.readUnsignedShort())
                assertEquals(0, client.input.readInt())
                assertEquals(listOf(0x63, 0), List(2) { client.input.readUnsignedByte() })
            }
            fixture.await { it.idle }
            fixture.connect("cursor", "").use { client ->
                assertEquals(0, client.securityResult())
                client.initialize()
                client.requestUpdate(1, false)
                assertEquals(listOf(0, 0, 0, 0), client.frame(1))
            }
            fixture.await { it.idle }
            fixture.startWeb().use { web ->
                fixture.connectWeb(web, "cursor", "").use { client ->
                    assertEquals(0, client.securityResult())
                    client.initialize()
                    client.setEncodings(CURSOR_ENCODING, 0)
                    client.requestUpdate(1, false)
                    assertEquals(listOf(0, 0, 0, 0), client.frame(1))
                }
            }
        }

    @Test
    fun approvalGatesFrameAndInputAndRememberedReconnectSkipsApproval(): Unit = Fixture().use { fixture ->
        fixture.connect("sam", "any-password").use { client ->
            val request = fixture.await { it.pending != null }.pending!!
            assertEquals(Viewer("sam", "127.0.0.1"), request.viewer)
            assertEquals(0, fixture.desktopCount.get())
            assertThrows(SocketTimeoutException::class.java) { client.securityResult(150) }
            Socket("127.0.0.1", fixture.server.port).use { busy ->
                val (input, output) = greet(busy)
                assertEquals(0, input.readUnsignedByte())
                assertEquals("ADeskHost is busy with another viewer.", input.readString())
                output.flush()
            }
            fixture.sessions.decide(request.id, Remember.HOUR)
            assertEquals(0, client.securityResult())
            client.initialize()
            assertNotNull(fixture.await { it.active != null }.active)
            client.requestUpdate(2, false)
            assertEquals(listOf(0x20, 0x10, 0x00, 0x00, 0x20, 0x10, 0x00, 0x00), client.frame(2))
            client.requestUpdate(1, true)
            client.output.writeByte(5)
            client.output.writeByte(1)
            client.output.writeShort(15)
            client.output.writeShort(25)
            client.output.flush()
            assertEquals(listOf(0x40, 0x30, 0x00, 0x00), client.frame(1))
            client.requestUpdate(1, true)
            client.output.writeByte(4)
            client.output.writeBoolean(true)
            client.output.writeShort(0)
            client.output.writeInt('a'.code)
            client.output.flush()
            assertEquals(listOf(0x60, 0x50, 0x00, 0x00), client.frame(1))
            fixture.sessions.disconnect()
            assertEquals(-1, client.input.read())
        }
        fixture.await { it.idle }
        fixture.connect("sam", "different-password").use { client ->
            assertEquals(0, client.securityResult())
            client.initialize()
            assertNull(fixture.await { it.active != null }.pending)
        }
        fixture.await { it.idle }
        fixture.approvals.forget(Viewer("sam", "127.0.0.1"))
        fixture.connect("sam", "").use { client ->
            val pending = fixture.await { it.pending != null }.pending!!
            fixture.sessions.decide(pending.id, null)
            assertEquals(1, client.securityResult())
            assertEquals("Connection denied on Android.", client.input.readString())
        }
    }

    @Test
    fun timesOutAndReleasesSlotWhenViewerLeaves(): Unit = Fixture(approvalSeconds = 2).use { fixture ->
        fixture.connect("first", "ignored").use {
            fixture.await { state -> state.pending != null }
        }
        fixture.await { it.idle }
        fixture.connect("second", "ignored").use { client ->
            assertEquals("second", fixture.await { it.pending != null }.pending!!.viewer.username)
            assertEquals(1, client.securityResult())
            assertEquals("Approval timed out.", client.input.readString())
        }
        fixture.await { it.idle }
        assertEquals(0, fixture.desktopCount.get())
        fixture.server.close()
        assertThrows(IOException::class.java) { Socket("127.0.0.1", fixture.server.port).close() }
    }

    @Test
    fun viewerRejectsUnknownTrustAnchor(): Unit = Fixture().use { fixture ->
        assertThrows(SSLHandshakeException::class.java) {
            fixture.connect("sam", "ignored", SSLContext.getDefault()).close()
        }
        fixture.await { it.idle }
        assertFalse(fixture.approvals.allows(Viewer("sam", "127.0.0.1")))
        assertEquals(0, fixture.desktopCount.get())
    }

    @Test
    fun browserUsesSharedApprovalAndWorkspaceWithIndependentListeners(): Unit = Fixture().use { fixture ->
        fixture.startWeb().use { web ->
            fixture.server.close() // Only the browser listener is available for the first session.
            fixture.connectWeb(web, "web-user", "web-placeholder").use { client ->
                val request = fixture.await { it.pending != null }.pending!!
                assertEquals(Transport.WEB, request.transport)
                assertEquals(Viewer("web-user", "127.0.0.1"), request.viewer)
                assertThrows(SocketTimeoutException::class.java) { client.securityResult(150) }
                assertEquals(0, fixture.desktopCount.get())
                fixture.sessions.decide(request.id, Remember.HOUR)
                assertEquals(0, client.securityResult())
                client.initialize()
                fixture.await { it.active != null }
                client.requestUpdate(2, false)
                assertEquals(listOf(0x20, 0x10, 0, 0, 0x20, 0x10, 0, 0), client.frame(2))

                fixture.startNative().use { native ->
                    Socket("127.0.0.1", native.port).use { busy ->
                        val (input, _) = greet(busy)
                        assertEquals(0, input.readUnsignedByte())
                        assertEquals(ViewerSessions.BUSY, input.readString())
                    }
                    // Force an incremental frame to confirm both browser input and the
                    // independent viewer connection after stopping the native listener.
                    native.close()
                    client.requestUpdate(1, true)
                    client.output.writeByte(5)
                    client.output.writeByte(1)
                    client.output.writeShort(15)
                    client.output.writeShort(25)
                    assertEquals(listOf(0x40, 0x30, 0, 0), client.frame(1))
                    client.requestUpdate(1, true)
                    client.output.writeByte(4)
                    client.output.writeBoolean(true)
                    client.output.writeShort(0)
                    client.output.writeInt('a'.code)
                    assertEquals(listOf(0x60, 0x50, 0, 0), client.frame(1))
                }
            }
            fixture.await { it.idle }
            fixture.connectWeb(web, "web-user", "").use { client ->
                assertEquals(0, client.securityResult())
                client.initialize()
                assertEquals(Transport.WEB, fixture.await { it.active != null }.transport)
            }
            fixture.await { it.idle }
            // The approval pair and one-slot limit apply in both directions.
            fixture.startNative().use { native ->
                fixture.connect("web-user", "still-unused", port = native.port).use { client ->
                    assertEquals(0, client.securityResult())
                    client.initialize()
                    assertEquals(Transport.VNC, fixture.await { it.active != null }.transport)
                    fixture.webWire(web).use { busy ->
                        val (input, _) = greet(busy)
                        assertEquals(0, input.readUnsignedByte())
                        assertEquals(ViewerSessions.BUSY, input.readString())
                    }
                    web.close()
                    client.requestUpdate(1, false)
                    assertEquals(listOf(0x20, 0x10, 0, 0), client.frame(1))
                }
            }
            val logs = fixture.logs.snapshot()
            assertTrue(logs.any { it.event == HostEvent.PENDING && it.transport == Transport.WEB })
            assertTrue(logs.any { it.event == HostEvent.REMEMBERED && it.transport == Transport.VNC })
            assertTrue(logs.any { it.event == HostEvent.BUSY && it.transport == Transport.WEB })
            assertFalse(logs.toString().contains("web-user"))
            assertFalse(logs.toString().contains("127.0.0.1"))
            assertFalse(logs.toString().contains("web-placeholder"))
        }
    }

    @Test
    fun browserRefusesOtherOriginsAndRequiresApprovalForUnrememberedViewers(): Unit =
        Fixture(approvalSeconds = 2).use { fixture ->
            fixture.startWeb().use { web ->
                val page = fixture.get(web, "/vnc")
                assertEquals(200, page.statusCode())
                assertEquals("<p>Version ${BuildConfig.VERSION_NAME}</p>", page.body())
                assertEquals(404, fixture.get(web, "/vnc/assets/novnc/core/../LICENSE.txt").statusCode())
                val failure = assertThrows(ExecutionException::class.java) {
                    fixture.webWire(web, "https://example.invalid").close()
                }
                assertEquals(403, (failure.cause as WebSocketHandshakeException).response.statusCode())
                fixture.connectWeb(web, "deny", "").use { client ->
                    val request = fixture.await { it.pending != null }.pending!!
                    fixture.sessions.decide(request.id, null)
                    assertEquals(1, client.securityResult())
                    assertEquals("Connection denied on Android.", client.input.readString())
                }
                fixture.await { it.idle }
                fixture.connectWeb(web, "timeout", "").use { client ->
                    fixture.await { it.pending != null }
                    assertEquals(1, client.securityResult())
                    assertEquals("Approval timed out.", client.input.readString())
                }
                fixture.await { it.idle }
                assertEquals(0, fixture.desktopCount.get())
                web.close()
                assertThrows(IOException::class.java) { fixture.get(web, "/vnc") }
            }
        }

    @Test
    fun approvedViewerWaitsForDesktopAndReceivesStartupFailure(): Unit {
        val desktop = ControlledDesktop()
        Fixture(desktop = desktop).use { fixture ->
            fixture.connect("startup", "").use { client ->
                val request = fixture.await { it.pending != null }.pending!!
                fixture.sessions.decide(request.id, Remember.NEVER)
                fixture.await { it.preparingDesktop }
                desktop.created.get(5, TimeUnit.SECONDS)
                desktop.signalFrame()
                assertThrows(SocketTimeoutException::class.java) { client.securityResult(150) }
                assertEquals(0, desktop.frameReads.get())
                desktop.readiness.complete("Launcher did not draw.")
                assertEquals(1, client.securityResult())
                assertEquals("Launcher did not draw.", client.input.readString())
                fixture.await { it.idle }
                assertEquals(1, desktop.closeCount.get())
                assertEquals(0, desktop.frameReads.get())
                assertTrue(fixture.logs.snapshot().any { it.event == HostEvent.DESKTOP_START_FAILED })
            }
        }
    }

    @Test
    fun viewerLeavingDuringStartupReleasesDesktop(): Unit {
        val desktop = ControlledDesktop()
        Fixture(desktop = desktop).use { fixture ->
            fixture.startWeb().use { web ->
                fixture.connectWeb(web, "leaving", "").use {
                    val request = fixture.await { it.pending != null }.pending!!
                    fixture.sessions.decide(request.id, Remember.NEVER)
                    fixture.await { it.preparingDesktop }
                    desktop.created.get(5, TimeUnit.SECONDS)
                }
                fixture.await { it.idle }
                assertEquals(1, desktop.closeCount.get())
                assertEquals(0, desktop.frameReads.get())
            }
        }
    }

    @Test
    fun nativeModeLossClosesActiveViewerAndReleasesResources(): Unit {
        val desktop = ControlledDesktop()
        Fixture(desktop = desktop).use { fixture ->
            fixture.connect("active", "").use { client ->
                val request = fixture.await { it.pending != null }.pending!!
                fixture.sessions.decide(request.id, Remember.NEVER)
                fixture.await { it.preparingDesktop }
                desktop.readiness.complete(null)
                assertEquals(0, client.securityResult())
                client.initialize()
                fixture.await { it.active != null }
                client.requestUpdate(1, false)
                assertEquals(listOf(0x20, 0x10, 0, 0), client.frame(1))
                desktop.lost.complete("Android stopped hosting the separate desktop.")
                assertEquals(-1, client.input.read())
                assertEquals("Android stopped hosting the separate desktop.", fixture.await { it.idle }.message)
                assertEquals(1, desktop.closeCount.get())
                assertTrue(fixture.logs.snapshot().any { it.event == HostEvent.DESKTOP_LOST })
            }
        }
    }

    private class ControlledDesktop : Desktop {
        val created = CompletableFuture<Unit>()
        lateinit var signalFrame: () -> Unit
        override val readiness = CompletableFuture<String?>()
        val lost = CompletableFuture<String>()
        val closeCount = AtomicInteger()
        val frameReads = AtomicInteger()
        private val frame = IntArray(DesktopResolution.HD.width * DesktopResolution.HD.height) { 0x001020 }

        override val pixels: IntArray
            get() = frame.also { frameReads.incrementAndGet() }

        override fun pointer(x: Int, y: Int, buttons: Int) {}
        override fun key(keysym: Int, down: Boolean) {}
        override fun onLost(callback: (String) -> Unit) { lost.thenAccept(callback) }
        override fun close() { closeCount.incrementAndGet() }
    }

    private class Fixture(
        approvalSeconds: Long = 8, desktop: ControlledDesktop? = null, paintCursor: Boolean = false,
    ) : AutoCloseable {
        private val local = InetAddress.getByName("127.0.0.1") as Inet4Address
        private val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        private val ca = Certificates.authority(pair.public, pair.private)
        val approvals = Approvals(emptyList(), {})
        private val events = LinkedBlockingQueue<ServerStatus>()
        val desktopCount = AtomicInteger()
        val logs = HostLogs()
        val sessions = ViewerSessions(approvals, logs, events::add, approvalSeconds = approvalSeconds)
        private val serverTls = HostCertificate.serverContext(local, ca, pair.private)
        @Volatile var nextResolution = DesktopResolution.HD
        private val desktops = DesktopFactory { onFrame ->
                desktopCount.incrementAndGet()
                if (desktop != null) {
                    desktop.signalFrame = onFrame
                    desktop.created.complete(Unit)
                    return@DesktopFactory desktop
                }
                object : Desktop {
                    override val resolution = nextResolution
                    @Volatile private var image = IntArray(resolution.width * resolution.height) { 0x001020 }
                    private var localCursor = false
                    override val pixels: IntArray
                        get() = if (!paintCursor || localCursor) image else image.copyOf().also {
                            DesktopCursor.paint(it, resolution, 0, 0)
                        }
                    override fun useLocalCursor() { localCursor = true }
                    override fun pointer(x: Int, y: Int, buttons: Int) {
                        val expected = if (resolution == DesktopResolution.FULL_HD) {
                            resolution.width - 1 to resolution.height - 1
                        } else {
                            15 to 25
                        }
                        check(x == expected.first && y == expected.second && buttons == 1)
                        image = image.copyOf().apply {
                            this[0] = 0x003040
                            this[y * resolution.width + x] = 0x003040
                        }
                        onFrame()
                    }
                    override fun key(keysym: Int, down: Boolean) {
                        check(keysym == 'a'.code && down)
                        image = image.copyOf().apply { this[0] = 0x005060 }
                        onFrame()
                    }
                }
        }
        val server = startNative()

        fun startNative() = HostServer(local, 8, serverTls, sessions, desktops, logs,
            { error("Native listener stopped unexpectedly") }, port = 0).also { it.start() }

        fun startWeb() = WebServer(local, 8, serverTls, sessions, desktops, logs,
            WebAssets { if (it == "viewer.html") "<p>Version {{HOST_VERSION}}</p>".toByteArray() else null },
            { error("Web listener stopped unexpectedly") }, port = 0).also { it.start() }

        private val trust = KeyStore.getInstance("PKCS12").apply {
            load(null)
            setCertificateEntry("adeskhost", ca)
        }
        private val trusted = SSLContext.getInstance("TLS").apply {
            val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
            init(null, managers.trustManagers, null)
        }

        private val browser = HttpClient.newBuilder().sslContext(trusted)
            .connectTimeout(java.time.Duration.ofSeconds(4)).version(HttpClient.Version.HTTP_1_1).build()

        fun get(web: WebServer, path: String): HttpResponse<String> = browser.send(HttpRequest.newBuilder(
            URI("https://127.0.0.1:${web.port}$path")).timeout(java.time.Duration.ofSeconds(4)).GET().build(),
            HttpResponse.BodyHandlers.ofString())

        fun webWire(web: WebServer, origin: String = "https://127.0.0.1:${web.port}"): BrowserWire =
            BrowserWire(browser, web.port, origin)

        fun connectWeb(web: WebServer, username: String, password: String): Client {
            val wire = webWire(web)
            try {
                negotiate(wire, 256)
                return Client(wire).apply { credentials(username, password) }
            } catch (failure: Throwable) {
                wire.close()
                throw failure
            }
        }

        fun connect(username: String, password: String, clientTls: SSLContext = trusted, port: Int = server.port): Client {
            val plain = Socket("127.0.0.1", port)
            try {
                val (input, _) = negotiate(SocketWire(plain), 262)
                assertEquals(1, input.readUnsignedByte())
                val tls = clientTls.socketFactory.createSocket(plain, "127.0.0.1", port, true) as SSLSocket
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.startHandshake()
                return Client(SocketWire(tls)).apply { credentials(username, password) }
            } catch (failure: Throwable) {
                plain.close()
                throw failure
            }
        }

        private fun negotiate(wire: RfbWire, subtype: Int): Pair<DataInputStream, DataOutputStream> {
            val (input, output) = greet(wire)
            assertEquals(1, input.readUnsignedByte())
            assertEquals(19, input.readUnsignedByte())
            output.writeByte(19)
            assertEquals(2, input.readUnsignedShort())
            output.writeShort(2)
            assertEquals(0, input.readUnsignedByte())
            assertEquals(1, input.readUnsignedByte())
            assertEquals(subtype, input.readInt())
            output.writeInt(subtype)
            return input to output
        }

        fun await(predicate: (ServerStatus) -> Boolean): ServerStatus {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val value = events.poll(50, TimeUnit.MILLISECONDS)
                if (value != null && predicate(value)) return value
            }
            error("Expected server state did not occur")
        }

        override fun close() {
            server.close()
            sessions.close()
        }
    }

    private class Client(private val wire: RfbWire) : AutoCloseable {
        val input = DataInputStream(wire.input)
        val output = DataOutputStream(wire.output)

        fun credentials(username: String, password: String) {
            val name = username.toByteArray()
            val secret = password.toByteArray()
            output.writeInt(name.size)
            output.writeInt(secret.size)
            output.write(name)
            output.write(secret)
            output.flush()
        }

        fun securityResult(timeout: Int = 5_000): Int {
            wire.readTimeout = timeout
            return input.readInt()
        }

        fun initialize(resolution: DesktopResolution = DesktopResolution.HD) {
            output.writeByte(1)
            assertEquals(resolution.width, input.readUnsignedShort())
            assertEquals(resolution.height, input.readUnsignedShort())
            assertEquals(32, input.readUnsignedByte())
            input.skipNBytes(15)
            assertEquals("ADeskHost", input.readString())
        }

        fun setEncodings(vararg encodings: Int) {
            output.writeByte(2)
            output.writeByte(0)
            output.writeShort(encodings.size)
            encodings.forEach(output::writeInt)
            output.flush()
        }

        fun requestUpdate(width: Int, incremental: Boolean, height: Int = 1, left: Int = 0, top: Int = 0) {
            output.writeByte(3)
            output.writeBoolean(incremental)
            output.writeShort(left)
            output.writeShort(top)
            output.writeShort(width)
            output.writeShort(height)
            output.flush()
        }

        fun readCursor(bytesPerPixel: Int) {
            assertEquals(0, input.readInt())
            val width = input.readUnsignedShort()
            val height = input.readUnsignedShort()
            assertEquals(9, width)
            assertEquals(18, height)
            assertEquals(CURSOR_ENCODING, input.readInt())
            val pixels = List(width * height * bytesPerPixel) { input.readUnsignedByte() }
            val white = (3 * width + 1) * bytesPerPixel
            // In 32-bit format the unused high byte remains zero.
            val whitePixel = if (bytesPerPixel == 4) listOf(255, 255, 255, 0) else listOf(255, 255)
            assertEquals(whitePixel, pixels.subList(white, white + bytesPerPixel))
            val mask = List(2 * height) { input.readUnsignedByte() }
            assertEquals(listOf(0x80, 0), mask.take(2))
            assertEquals(listOf(0xff, 0x80), mask.subList(22, 24))
            assertEquals(listOf(0xf0, 0), mask.takeLast(2))
        }

        fun frame(width: Int, left: Int = 0, top: Int = 0): List<Int> {
            assertEquals(0, input.readUnsignedByte())
            input.readUnsignedByte()
            assertEquals(1, input.readUnsignedShort())
            assertEquals(left, input.readUnsignedShort())
            assertEquals(top, input.readUnsignedShort())
            assertEquals(width, input.readUnsignedShort())
            assertEquals(1, input.readUnsignedShort())
            assertEquals(0, input.readInt())
            return List(width * 4) { input.readUnsignedByte() }
        }

        override fun close() = wire.close()
    }

    private class BrowserWire(client: HttpClient, port: Int, origin: String) : RfbWire {
        private val inbox = LinkedBlockingQueue<ByteBuffer>()
        override val ip = "127.0.0.1"
        override var readTimeout = 5_000
        private val socket = client.newWebSocketBuilder()
            .header("Origin", origin)
            .buildAsync(URI("wss://127.0.0.1:$port/vnc/ws"), object : WebSocket.Listener {
                override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): java.util.concurrent.CompletionStage<*>? {
                    val bytes = ByteArray(data.remaining())
                    data.get(bytes)
                    if (bytes.isNotEmpty()) inbox.add(ByteBuffer.wrap(bytes))
                    webSocket.request(1)
                    return null
                }

                override fun onError(webSocket: WebSocket, error: Throwable) {
                    inbox.add(ByteBuffer.allocate(0))
                }

                override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): java.util.concurrent.CompletionStage<*>? {
                    inbox.add(ByteBuffer.allocate(0))
                    return null
                }
            }).get(5, TimeUnit.SECONDS)

        override val input = object : InputStream() {
            private var current = ByteBuffer.allocate(0)
            private var eof = false

            override fun read(): Int {
                if (eof) return -1
                if (!current.hasRemaining()) {
                    current = inbox.poll(readTimeout.toLong(), TimeUnit.MILLISECONDS) ?: throw SocketTimeoutException()
                }
                if (!current.hasRemaining()) {
                    eof = true
                    return -1
                }
                return current.get().toInt() and 0xff
            }
        }

        override val output = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))
            override fun write(bytes: ByteArray, start: Int, length: Int) {
                socket.sendBinary(ByteBuffer.wrap(bytes, start, length), true).get(5, TimeUnit.SECONDS)
            }
        }

        override fun close() {
            if (!socket.isOutputClosed) socket.sendClose(WebSocket.NORMAL_CLOSURE, "")
        }
    }

    companion object {
        private val ServerStatus.idle get() = pending == null && active == null && !negotiating && !preparingDesktop

        private fun greet(socket: Socket) = greet(SocketWire(socket))

        private fun greet(wire: RfbWire): Pair<DataInputStream, DataOutputStream> {
            wire.readTimeout = 5_000
            val input = DataInputStream(wire.input)
            val output = DataOutputStream(wire.output)
            val version = "RFB 003.008\n"
            val received = ByteArray(version.length)
            input.readFully(received)
            assertTrue(version.toByteArray().contentEquals(received))
            output.writeBytes(version)
            output.flush()
            return input to output
        }

        private fun DataInputStream.readString(): String {
            val size = readInt()
            assertTrue(size in 1..1024)
            return ByteArray(size).also(::readFully).toString(Charsets.UTF_8)
        }
    }
}
