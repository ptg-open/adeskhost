package dev.adeskhost

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import rikka.shizuku.Shizuku
import java.lang.ref.WeakReference
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class ShizukuSetup(val message: String) {
    STOPPED("Start Shizuku using wireless debugging, then try again."),
    WRONG_MODE("Start Shizuku in wireless debugging mode for this desktop."),
    PERMISSION("Allow ADeskHost in Shizuku to open an external desktop.");

    companion object {
        fun check(): ShizukuSetup? = runCatching {
            when {
                !Shizuku.pingBinder() || Shizuku.getVersion() < 13 -> STOPPED
                Shizuku.getUid() != 2000 -> WRONG_MODE
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> PERMISSION
                else -> null
            }
        }.getOrDefault(STOPPED)
    }
}

internal class ExternalDesktop(
    context: Context,
    override val resolution: DesktopResolution,
    private val onFrame: () -> Unit,
) : Desktop {
    private val width = resolution.width
    private val height = resolution.height
    private val app = context.applicationContext
    private val displayManager = app.getSystemService(DisplayManager::class.java)
    private val closed = AtomicBoolean()
    private val binderOwner = Binder()
    private val gate = DesktopDisplayGate()
    private val helperReady = CompletableFuture<IDesktopAccess>()
    private val lost = CompletableFuture<String>()
    private val frame = AtomicReference<IntArray?>()
    private val cursor = AtomicReference(width / 2 to height / 2)
    private var renderedFrame: IntArray? = null
    private var renderedCursor: Pair<Int, Int>? = null
    private var renderedPixels: IntArray? = null
    @Volatile private var localCursor = false
    private val heldModifiers = mutableMapOf<Int, Int>()
    private var pointerMask = 0
    private var lastFrame = 0L
    private var captureQueued = false
    private var bound = false
    private var captureThread: HandlerThread? = null
    private var stagingReader: ImageReader? = null
    private var reader: ImageReader? = null
    private var displayListenerRegistered = false
    @Volatile private var helper: IDesktopAccess? = null
    @Volatile private var desktopId = 0

    private val args = Shizuku.UserServiceArgs(ComponentName(app, DesktopAccess::class.java))
        .daemon(false).processNameSuffix("external_desktop").version(BuildConfig.VERSION_CODE)

    override val readiness = CompletableFuture<String?>()

    override val pixels: IntArray
        get() {
            // Only the RFB frame writer reads this snapshot.
            val source = checkNotNull(frame.get())
            if (localCursor) return source
            val position = cursor.get()
            if (renderedFrame === source && renderedCursor == position) return checkNotNull(renderedPixels)
            return source.copyOf().also { pixels ->
                DesktopCursor.paint(pixels, resolution, position.first, position.second)
                renderedFrame = source
                renderedCursor = position
                renderedPixels = pixels
            }
        }

    override fun useLocalCursor() {
        localCursor = true
    }

    override fun onLost(callback: (String) -> Unit) {
        lost.thenAccept(callback)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (!closed.get()) helperReady.complete(IDesktopAccess.Stub.asInterface(service))
        }

        override fun onServiceDisconnected(name: ComponentName) {
            fail("The desktop service disconnected. Restart Shizuku and reconnect.")
        }

        override fun onBindingDied(name: ComponentName) {
            fail("The desktop service disconnected. Restart Shizuku and reconnect.")
        }
    }

    private val shizukuDeath = Shizuku.OnBinderDeadListener {
        fail("Shizuku stopped. Start it again before reconnecting.")
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (gate.accepts(displayId)) checkNativeMode(displayId)
        }
        override fun onDisplayRemoved(displayId: Int) {
            if (displayId != 0 && displayId == desktopId) fail("Android removed the external desktop.")
        }
    }

    init {
        lifecycle.execute {
            if (!closed.get()) {
                owner?.get()?.takeIf { it !== this }?.let { previous ->
                    previous.close()
                    previous.dispose()
                }
                owner = WeakReference(this)
                start()
            }
        }
    }

    private fun start() {
        val unavailable = ShizukuSetup.check()
        if (unavailable != null) {
            fail(unavailable.message)
            return
        }
        try {
            if (mirrorSelected()) {
                fail(startupFailure(IDesktopAccess.DESKTOP_UNAVAILABLE))
                return
            }
            Shizuku.addBinderDeadListener(shizukuDeath)
            bound = true
            Shizuku.bindUserService(args, connection)
            val access = helperReady.get(7, TimeUnit.SECONDS)
            if (closed.get()) return
            helper = access

            val thread = HandlerThread("ADeskHost display frames").apply { start() }
            captureThread = thread
            val handler = Handler(thread.looper)
            val staging = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            stagingReader = staging
            staging.setOnImageAvailableListener({ discardStartupFrames(it) }, handler)
            val capture = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            reader = capture
            displayManager.registerDisplayListener(displayListener, handler)
            displayListenerRegistered = true

            val id = access.open(staging.surface, binderOwner, width, height)
            if (closed.get()) return
            gate.select(id)
            desktopId = id
            val activeDisplay = access.startNativeDesktop(capture.surface)
            if (closed.get()) return
            if (!gate.activate(activeDisplay)) {
                fail(startupFailure(activeDisplay))
                return
            }

            handler.post {
                staging.setOnImageAvailableListener(null, null)
                staging.close()
            }
            stagingReader = null
            monitorFrames(capture, handler)
            watchNativeMode(id, handler)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            fail("External desktop startup was interrupted. Reconnect to try again.")
        } catch (_: Exception) {
            fail("Could not open the Android desktop. Check Shizuku and Android desktop windowing, then reconnect.")
        }
    }

    private fun discardStartupFrames(staging: ImageReader) {
        runCatching { staging.acquireLatestImage()?.close() }
    }

    private fun startupFailure(result: Int): String = when (result) {
        IDesktopAccess.DESKTOP_UNAVAILABLE ->
            "Android declined extended desktop mode. Check that desktop windowing is enabled and screen mirroring is off."
        IDesktopAccess.LAUNCHER_UNAVAILABLE ->
            "This Android build has no system launcher for a separate desktop."
        IDesktopAccess.LAUNCHER_TIMEOUT ->
            "Android timed out waiting for its desktop launcher. Unlock the phone and reconnect."
        else -> "Android's desktop launcher opened on the wrong display."
    }

    private fun monitorFrames(capture: ImageReader, handler: Handler) {
        var captureStarted = ViewerTiming.start()
        val drain = Runnable {
            captureQueued = false
            val id = desktopId
            if (closed.get() || !gate.accepts(id)) return@Runnable
            try {
                capture.acquireLatestImage()?.use { image ->
                    if (checkNativeMode(id)) {
                        frame.set(readPixels(image))
                        if (closed.get()) return@Runnable
                        lastFrame = SystemClock.uptimeMillis()
                        ViewerTiming.record("frame_capture", captureStarted)
                        readiness.complete(null)
                        onFrame()
                    }
                }
            } catch (_: Exception) {
                fail("Android stopped delivering frames for the external desktop.")
            }
        }
        capture.setOnImageAvailableListener({
            if (!closed.get() && !captureQueued) {
                captureQueued = true
                captureStarted = ViewerTiming.start()
                val delay = (33L - (SystemClock.uptimeMillis() - lastFrame)).coerceAtLeast(0)
                handler.postDelayed(drain, delay)
            }
        }, handler)
        // Attachment can produce a frame before the listener is registered.
        handler.post(drain)
    }

    private fun watchNativeMode(id: Int, handler: Handler) {
        handler.postDelayed({
            if (checkNativeMode(id)) watchNativeMode(id, handler)
        }, 500L)
    }

    private fun checkNativeMode(id: Int): Boolean {
        if (closed.get() || !gate.accepts(id)) return false
        val extended = runCatching { !mirrorSelected() && helper?.isNativeDesktop(id) == true }.getOrDefault(false)
        if (gate.confirmMode(id, extended)) return !closed.get()
        fail("Android stopped hosting the separate desktop. Check screen mirroring and reconnect.")
        return false
    }

    private fun mirrorSelected(): Boolean =
        Settings.Secure.getInt(app.contentResolver, "mirror_built_in_display", 0) != 0

    private fun readPixels(image: Image): IntArray {
        check(image.width == width && image.height == height && image.planes.size == 1)
        val plane = image.planes.single()
        check(plane.pixelStride >= 4)
        val data = plane.buffer
        val base = data.position()
        val result = IntArray(width * height)
        if (plane.pixelStride == 4 && plane.rowStride % 4 == 0) {
            val words = data.slice().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            for (y in 0 until height) {
                words.position(y * (plane.rowStride / 4))
                words.get(result, y * width, width)
            }
            for (index in result.indices) {
                val rgba = result[index]
                result[index] = ((rgba and 255) shl 16) or (rgba and 0xff00) or ((rgba ushr 16) and 255)
            }
            return result
        }
        for (y in 0 until height) {
            val stride = base + y * plane.rowStride
            for (x in 0 until width) {
                val at = stride + x * plane.pixelStride
                val red = data.get(at).toInt() and 255
                val green = data.get(at + 1).toInt() and 255
                val blue = data.get(at + 2).toInt() and 255
                result[y * width + x] = (red shl 16) or (green shl 8) or blue
            }
        }
        return result
    }

    override fun pointer(x: Int, y: Int, buttons: Int) {
        sendInput { access ->
            val state = desktopPointer(pointerMask, buttons)
            pointerMask = buttons
            access.pointer(x, y, state.buttons, state.scroll)
            if (!localCursor) {
                val position = x to y
                if (cursor.getAndSet(position) != position) onFrame()
            }
        }
    }

    override fun key(keysym: Int, down: Boolean) {
        val key = DesktopKeys.fromKeysym(keysym) ?: return
        sendInput { access ->
            if (key.modifier != 0) {
                if (down) heldModifiers[keysym] = key.modifier else heldModifiers.remove(keysym)
            }
            val modifiers = heldModifiers.values.fold(0) { mask, bit -> mask or bit }
            access.key(key.code, down, modifiers or (if (key.shift) android.view.KeyEvent.META_SHIFT_ON else 0))
        }
    }

    private fun sendInput(send: (IDesktopAccess) -> Unit) {
        if (closed.get() || !gate.accepts(desktopId)) return
        val access = helper ?: return
        try {
            send(access)
        } catch (_: Exception) {
            fail("Android could not deliver input to the external desktop.")
        }
    }

    private fun fail(reason: String) {
        if (closed.get()) return
        if (!readiness.complete(reason) && readiness.getNow(reason) == null) lost.complete(reason)
        close()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        gate.close()
        readiness.complete("External desktop closed.")
        helperReady.completeExceptionally(IllegalStateException("Desktop closed"))
        lifecycle.execute(::dispose)
    }

    private fun dispose() {
        if (owner?.get() === this) owner = null
        if (displayListenerRegistered) {
            displayManager.unregisterDisplayListener(displayListener)
            displayListenerRegistered = false
        }
        runCatching { helper?.closeDisplay() }
        helper = null
        if (bound) {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
            Shizuku.removeBinderDeadListener(shizukuDeath)
            bound = false
        }
        val thread = captureThread
        val staging = stagingReader
        val capture = reader
        captureThread = null
        stagingReader = null
        reader = null
        if (thread != null) {
            Handler(thread.looper).post {
                staging?.close()
                capture?.close()
                thread.quitSafely()
            }
        }
    }

    companion object {
        private val lifecycle = Executors.newSingleThreadExecutor { work ->
            Thread(work, "ADeskHost desktop lifecycle").apply { isDaemon = true }
        }
        @Volatile private var owner: WeakReference<ExternalDesktop>? = null
    }
}

internal class DesktopDisplayGate {
    private var displayId = 0
    private var live = false
    private var closed = false

    @Synchronized
    fun select(id: Int) {
        require(id > 0) { "A secondary display is required" }
        check(!closed)
        check(displayId == 0)
        displayId = id
    }

    @Synchronized
    fun activate(verifiedId: Int): Boolean {
        if (closed || verifiedId <= 0 || verifiedId != displayId) return false
        live = true
        return true
    }

    @Synchronized
    fun accepts(id: Int): Boolean = !closed && live && id == displayId

    @Synchronized
    fun confirmMode(id: Int, extended: Boolean): Boolean {
        if (!accepts(id)) return false
        if (!extended) closed = true
        return extended
    }

    @Synchronized
    fun close() {
        closed = true
    }
}
