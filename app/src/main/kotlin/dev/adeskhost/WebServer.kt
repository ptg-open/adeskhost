package dev.adeskhost

import io.netty.bootstrap.ServerBootstrap
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInitializer
import io.netty.channel.ChannelOption
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.group.DefaultChannelGroup
import io.netty.channel.nio.NioEventLoopGroup
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioServerSocketChannel
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.FullHttpRequest
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpMethod
import io.netty.handler.codec.http.HttpObjectAggregator
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpServerCodec
import io.netty.handler.codec.http.HttpVersion
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame
import io.netty.handler.codec.http.websocketx.WebSocketFrame
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler
import io.netty.handler.ssl.SslHandler
import io.netty.handler.ssl.SslHandshakeCompletionEvent
import io.netty.handler.timeout.ReadTimeoutHandler
import io.netty.util.concurrent.GlobalEventExecutor
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext

internal fun interface WebAssets {
    fun read(path: String): ByteArray?
}

internal class WebServer(
    address: Inet4Address,
    prefixLength: Int,
    tls: SSLContext,
    private val sessions: ViewerSessions,
    private val desktops: DesktopFactory,
    private val logs: HostLogs,
    private val assets: WebAssets,
    private val onFailure: () -> Unit,
    port: Int = PORT,
) : AutoCloseable {
    private val closing = AtomicBoolean()
    private val count = AtomicInteger()
    private val clients = DefaultChannelGroup(GlobalEventExecutor.INSTANCE, true)
    private val accept = NioEventLoopGroup(1)
    private val io = NioEventLoopGroup(2)
    private val workers = ThreadPoolExecutor(0, 4, 15, TimeUnit.SECONDS, SynchronousQueue())
    private val listener: Channel
    val port get() = (listener.localAddress() as InetSocketAddress).port

    init {
        try {
            listener = ServerBootstrap()
                .group(accept, io)
                .channel(NioServerSocketChannel::class.java)
                .option(ChannelOption.AUTO_READ, false)
                .childHandler(object : ChannelInitializer<SocketChannel>() {
                    override fun initChannel(channel: SocketChannel) {
                        val peer = channel.remoteAddress().address
                        if (!sameSubnet(address, peer, prefixLength) || closing.get()) {
                            channel.close()
                            return
                        }
                        if (count.incrementAndGet() > MAX_CONNECTIONS) {
                            count.decrementAndGet()
                            channel.close()
                            return
                        }
                        clients.add(channel)
                        channel.closeFuture().addListener { count.decrementAndGet() }
                        val ssl = tls.createSSLEngine().apply {
                            useClientMode = false
                            enabledProtocols = supportedProtocols.filter {
                                it == "TLSv1.3" || it == "TLSv1.2"
                            }.toTypedArray()
                        }
                        val authority = "${address.hostAddress}:${channel.localAddress().port}"
                        channel.pipeline()
                            .addLast("tls", SslHandler(ssl))
                            .addLast("requestTimeout", ReadTimeoutHandler(10))
                            .addLast("http", HttpServerCodec(2048, 8192, 8192))
                            .addLast("request", HttpObjectAggregator(4096))
                            .addLast("routes", Routes(authority))
                            .addLast("websocket", WebSocketServerProtocolHandler(
                                WebSocketServerProtocolConfig.newBuilder()
                                    .websocketPath(WS_PATH)
                                    .maxFramePayloadLength(MAX_FRAME)
                                    .handshakeTimeoutMillis(5_000)
                                    .build(),
                            ))
                            .addLast("binaryMessages", WebSocketFrameAggregator(MAX_FRAME))
                            .addLast("rfb", BrowserConnection())
                    }
                })
                .bind(InetSocketAddress(address, port)).syncUninterruptibly().channel()
            listener.closeFuture().addListener {
                if (!closing.get()) onFailure()
            }
        } catch (failure: Throwable) {
            closing.set(true)
            shutdown()
            throw failure
        }
    }

    fun start() {
        if (!closing.get()) listener.config().isAutoRead = true
    }

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        listener.close().syncUninterruptibly()
        shutdown()
    }

    private fun shutdown() {
        clients.close()
        workers.shutdownNow()
        accept.shutdownGracefully(0, 2, TimeUnit.SECONDS)
        io.shutdownGracefully(0, 2, TimeUnit.SECONDS)
    }

    private inner class Routes(private val authority: String) : SimpleChannelInboundHandler<FullHttpRequest>() {
        override fun channelRead0(context: ChannelHandlerContext, request: FullHttpRequest) {
            if (!request.decoderResult().isSuccess || request.headers().get(HttpHeaderNames.HOST) != authority) {
                respond(context, HttpResponseStatus.BAD_REQUEST)
                return
            }
            if (request.method() != HttpMethod.GET || request.content().isReadable) {
                respond(context, HttpResponseStatus.METHOD_NOT_ALLOWED)
                return
            }
            when (val uri = request.uri()) {
                WS_PATH -> {
                    val origin = request.headers().getAll(HttpHeaderNames.ORIGIN).singleOrNull()
                    val upgrading = request.headers().get(HttpHeaderNames.UPGRADE).equals("websocket", ignoreCase = true)
                    if (origin != "https://$authority" || !upgrading) {
                        logs.add(HostEvent.REQUEST_REJECTED, Transport.WEB)
                        respond(context, HttpResponseStatus.FORBIDDEN)
                    } else {
                        context.fireChannelRead(request.retain())
                    }
                }
                "/", "/vnc/" -> respond(context, HttpResponseStatus.FOUND, redirect = "/vnc")
                "/vnc" -> asset(context, "viewer.html", "text/html; charset=utf-8")
                "/vnc/assets/viewer.css" -> asset(context, "viewer.css", "text/css; charset=utf-8")
                "/vnc/assets/viewer.js" -> asset(context, "viewer.js", "text/javascript; charset=utf-8")
                else -> {
                    val path = uri.removePrefix(ASSET_PREFIX)
                    val module = path.startsWith("novnc/core/") || path.startsWith("novnc/vendor/")
                    if (path != uri && module && path.endsWith(".js") &&
                        path.split('/').all { MODULE_NAME.matches(it) && it != "." && it != ".." }) {
                        asset(context, path, "text/javascript; charset=utf-8")
                    } else {
                        respond(context, HttpResponseStatus.NOT_FOUND)
                    }
                }
            }
        }

        private fun asset(context: ChannelHandlerContext, path: String, mime: String) {
            val bytes = assets.read(path)?.let {
                if (path == "viewer.html") {
                    val version = BuildConfig.VERSION_NAME.replace("&", "&amp;")
                        .replace("<", "&lt;").replace(">", "&gt;")
                    it.toString(Charsets.UTF_8).replace("{{HOST_VERSION}}", version).toByteArray(Charsets.UTF_8)
                } else {
                    it
                }
            }
            if (bytes == null) {
                respond(context, HttpResponseStatus.NOT_FOUND)
            } else {
                respond(context, HttpResponseStatus.OK, bytes, mime)
            }
        }

        private fun respond(
            context: ChannelHandlerContext,
            status: HttpResponseStatus,
            data: ByteArray = status.reasonPhrase().toByteArray(Charsets.UTF_8),
            mime: String = "text/plain; charset=utf-8",
            redirect: String? = null,
        ) {
            val response = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(data))
            response.headers()
                .set(HttpHeaderNames.CONTENT_TYPE, mime)
                .setInt(HttpHeaderNames.CONTENT_LENGTH, data.size)
                .set(HttpHeaderNames.CONNECTION, "close")
                .set(HttpHeaderNames.CACHE_CONTROL, "no-store")
                .set("X-Content-Type-Options", "nosniff")
                .set("Referrer-Policy", "no-referrer")
                .set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
                    "connect-src wss://$authority; img-src 'self' data: blob:; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
            redirect?.let { response.headers().set(HttpHeaderNames.LOCATION, it) }
            context.writeAndFlush(response).addListener { context.close() }
        }
    }

    private inner class BrowserConnection : SimpleChannelInboundHandler<WebSocketFrame>() {
        private var wire: WebSocketWire? = null

        override fun userEventTriggered(context: ChannelHandlerContext, event: Any) {
            if (event is SslHandshakeCompletionEvent && !event.isSuccess) {
                logs.add(HostEvent.TLS_FAILED, Transport.WEB)
            }
            if (event is WebSocketServerProtocolHandler.HandshakeComplete) {
                context.pipeline().remove("requestTimeout")
                val peer = context.channel().remoteAddress() as InetSocketAddress
                val connection = WebSocketWire(context.channel(), peer.address.hostAddress.orEmpty())
                wire = connection
                val slot = sessions.reserve(Transport.WEB, connection::close)
                try {
                    workers.execute { handle(connection, slot) }
                } catch (_: RejectedExecutionException) {
                    connection.close()
                    slot?.let(sessions::release)
                }
            }
            context.fireUserEventTriggered(event)
        }

        override fun channelRead0(context: ChannelHandlerContext, message: WebSocketFrame) {
            val connection = wire
            if (connection == null || message !is BinaryWebSocketFrame) {
                context.close()
                return
            }
            val data = ByteArray(message.content().readableBytes())
            message.content().readBytes(data)
            connection.receive(data)
        }

        override fun channelInactive(context: ChannelHandlerContext) {
            wire?.close()
            context.fireChannelInactive()
        }

        override fun exceptionCaught(context: ChannelHandlerContext, cause: Throwable) {
            context.close()
        }

        private fun handle(connection: WebSocketWire, slot: ViewerSessions.Slot?) {
            try {
                if (slot == null) {
                    RfbSession.reject(connection, ViewerSessions.BUSY)
                } else {
                    RfbSession(desktops).runWeb(connection, sessions, slot)
                }
            } catch (_: IOException) {
                // A protocol error or closed browser only ends this connection.
            } finally {
                connection.close()
                slot?.let(sessions::release)
            }
        }
    }

    companion object {
        const val PORT = 8443
        private const val WS_PATH = "/vnc/ws"
        private const val ASSET_PREFIX = "/vnc/assets/"
        private const val MAX_CONNECTIONS = 16
        private const val MAX_FRAME = 65_536
        private val MODULE_NAME = Regex("[A-Za-z0-9_.-]+")
    }
}

private class WebSocketWire(private val channel: Channel, override val ip: String) : RfbWire {
    private val closed = AtomicBoolean()
    private val incoming = ArrayBlockingQueue<ByteArray>(32)

    @Volatile override var readTimeout = 0

    fun receive(data: ByteArray) {
        if (data.isNotEmpty() && !closed.get() && !incoming.offer(data)) close()
    }

    override val input = object : InputStream() {
        private var current = ByteArray(0)
        private var offset = 0

        override fun read(): Int {
            if (closed.get() || !fill()) return -1
            return current[offset++].toInt() and 0xff
        }

        override fun read(bytes: ByteArray, start: Int, length: Int): Int {
            if (length == 0) return 0
            if (closed.get() || !fill()) return -1
            val count = minOf(length, current.size - offset)
            current.copyInto(bytes, start, offset, offset + count)
            offset += count
            return count
        }

        private fun fill(): Boolean {
            if (offset < current.size) return true
            val data = try {
                if (readTimeout == 0) incoming.take() else incoming.poll(readTimeout.toLong(), TimeUnit.MILLISECONDS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("WebSocket input interrupted", failure)
            } ?: throw SocketTimeoutException("WebSocket input timed out")
            current = data
            offset = 0
            return !closed.get() && data.isNotEmpty()
        }
    }

    override val output = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

        override fun write(bytes: ByteArray, start: Int, length: Int) {
            var offset = start
            while (offset < start + length) {
                if (closed.get() || !channel.isActive) throw IOException("WebSocket closed")
                val end = minOf(offset + 16_384, start + length)
                val data = Unpooled.copiedBuffer(bytes, offset, end - offset)
                val result = channel.writeAndFlush(BinaryWebSocketFrame(data))
                try {
                    if (!result.await(5, TimeUnit.SECONDS) || !result.isSuccess) {
                        throw IOException("WebSocket send failed", result.cause())
                    }
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("WebSocket output interrupted", failure)
                }
                offset = end
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            incoming.clear()
            incoming.offer(ByteArray(0))
            channel.close()
        }
    }
}
