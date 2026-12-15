package dev.adeskhost

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater
import kotlin.concurrent.thread

class FramebufferUpdatesTest {
    @Test
    fun resolutionPreferenceDefaultsAndCursorFitsAtEitherCornerSize() {
        assertEquals(DesktopResolution.HD, DesktopResolution.fromPreference(null))
        assertEquals(DesktopResolution.HD, DesktopResolution.fromPreference(1440))
        assertEquals(DesktopResolution.FULL_HD, DesktopResolution.fromPreference(1080))
        assertFalse(DesktopResolution.isSupported(1280, 1080))
        for (size in DesktopResolution.entries) {
            assertTrue(DesktopResolution.isSupported(size.width, size.height))
            val pixels = IntArray(size.width * size.height) { 0x173859 }
            DesktopCursor.paint(pixels, size, size.width - 1, size.height - 1)
            assertEquals(0, pixels.last())
            assertEquals(0x173859, pixels[pixels.lastIndex - 1])
        }
    }

    @Test(timeout = 10_000)
    fun distantChangesSendOnlyTheirChangedPixelsInsideAnIncrementalRequest() = Writer().use { writer ->
        val request = Region(5, 7, 915, 15)
        writer.request(request)
        assertEquals(request, writer.readUpdate().single().region)
        writer.publish(writer.pixels.copyOf().apply {
            this[7 * DesktopResolution.HD.width + 5] = 0x7f4321
            this[14 * DesktopResolution.HD.width + 914] = 0x042650
            this[14 * DesktopResolution.HD.width + 915] = 0x123456
        })
        writer.request(request, incremental = true)
        val changes = writer.readUpdate()
        assertEquals(listOf(Region(5, 7, 6, 8), Region(914, 14, 915, 15)), changes.map { it.region })
        assertArrayEquals(byteArrayOf(0x21, 0x43, 0x7f, 0), changes[0].bytes)
        assertArrayEquals(byteArrayOf(0x50, 0x26, 0x04, 0), changes[1].bytes)
    }

    @Test(timeout = 10_000)
    fun preservesZrleStreamAcrossRawUpdatesAndPixelFormatChanges() {
        for (resolution in DesktopResolution.entries) verifyZrle(resolution)
    }

    private fun verifyZrle(resolution: DesktopResolution) = Writer(resolution).use { writer ->
        val width = resolution.width
        val height = resolution.height
        val large = Region(width - 260, height - 142, width, height)
        val small = Region(width - 1, height - 1, width, height)
        val rgb = PixelFormat.DEFAULT.copy(redShift = 0, blueShift = 16)
        val bigEndian = PixelFormat.DEFAULT.copy(bigEndian = true)
        val inflater = Inflater()
        try {
            writer.updates.setEncodings(zrle = true)
            writer.updates.setFormat(rgb)
            writer.publish(writer.pixels.copyOf().apply {
                this[large.top * width + large.left + 1] = 0x654321
            })
            writer.request(large)
            decodeZrle(writer.readUpdate().single(), inflater, writer.pixels, width, rgb)
            writer.request(small)
            val raw = writer.readUpdate().single()
            assertEquals(0, raw.encoding)
            assertArrayEquals(byteArrayOf(0x17, 0x38, 0x59, 0), raw.bytes)

            // A 16-bit pixel format uses Raw even when the client advertises ZRLE.
            val rgb565 = PixelFormat(16, 16, false, 31, 63, 31, 11, 5, 0)
            writer.updates.setFormat(rgb565)
            val wide = Region(0, 0, width, 64)
            writer.request(wide, incremental = true)
            val fallback = writer.readUpdate(bytesPerPixel = 2).single()
            assertEquals(0, fallback.encoding)
            assertEquals(wide, fallback.region)
            assertEquals(wide.area * 2, fallback.bytes.size)

            writer.updates.setFormat(bigEndian)
            writer.publish(IntArray(width * height) { address -> if (address % 4 == 0) 0x102045 else 0x705030 })
            writer.request(large)
            decodeZrle(writer.readUpdate().single(), inflater, writer.pixels, width, bigEndian)
            writer.updates.setEncodings(zrle = false)
            writer.request(large)
            assertEquals(0, writer.readUpdate().single().encoding)
        } finally {
            inflater.end()
        }
    }

    @Test(timeout = 10_000)
    fun stalledWriterUsesLatestPixelsForTheNextPendingRequest() = Writer().use { writer ->
        val full = Region(0, 0, DesktopResolution.HD.width, DesktopResolution.HD.height)
        val pixel = Region(0, 0, 1, 1)
        writer.request(full)
        // The pipe cannot hold a full Raw update. The initial snapshot is already in flight.
        assertTrue(writer.readStarted.await(3, TimeUnit.SECONDS))
        writer.request(pixel, incremental = true)
        writer.publish(writer.pixels.copyOf().apply { this[0] = 0x123456 })
        writer.publish(writer.pixels.copyOf().apply { this[0] = 0x567812 })
        assertArrayEquals(byteArrayOf(0x59, 0x38, 0x17, 0), writer.readUpdate().single().bytes.copyOf(4))
        assertArrayEquals(byteArrayOf(0x12, 0x78, 0x56, 0), writer.readUpdate().single().bytes)
    }

    private fun decodeZrle(rectangle: Rectangle, inflater: Inflater, source: IntArray, stride: Int, format: PixelFormat) {
        assertEquals(ZRLE_ENCODING, rectangle.encoding)
        val region = rectangle.region
        val unpacked = ByteArray(region.area * 4)
        inflater.setInput(rectangle.bytes)
        val size = inflater.inflate(unpacked)
        assertTrue(inflater.needsInput())
        val tiles = ByteArrayInputStream(unpacked, 0, size)
        val expected = ByteArray(4)
        for (top in region.top until region.bottom step 64) {
            for (left in region.left until region.right step 64) {
                val kind = tiles.read()
                assertTrue(kind == 0 || kind == 1)
                val solid = if (kind == 1) tiles.readNBytes(3) else null
                for (y in top until minOf(top + 64, region.bottom)) {
                    for (x in left until minOf(left + 64, region.right)) {
                        format.encode(source[y * stride + x], expected, 0)
                        val rgb = solid ?: tiles.readNBytes(3)
                        assertArrayEquals(expected.copyOfRange(if (format.bigEndian) 1 else 0, if (format.bigEndian) 4 else 3), rgb)
                    }
                }
            }
        }
        assertEquals(-1, tiles.read())
    }

    private data class Rectangle(val region: Region, val encoding: Int, val bytes: ByteArray)

    private class Writer(private val size: DesktopResolution = DesktopResolution.HD) : AutoCloseable {
        val updates = FrameUpdates()
        val readStarted = CountDownLatch(1)
        @Volatile var pixels = IntArray(size.width * size.height) { 0x173859 }
            private set
        private val source = PipedInputStream(8192)
        private val input = DataInputStream(source)
        private val output = DataOutputStream(PipedOutputStream(source))
        private val worker = thread(isDaemon = true) {
            output.use { sink ->
                updates.sendFrames(sink, object : Desktop {
                    override val resolution = size
                    override val pixels: IntArray
                        get() = this@Writer.pixels.also { readStarted.countDown() }
                    override fun pointer(x: Int, y: Int, buttons: Int) {}
                    override fun key(keysym: Int, down: Boolean) {}
                })
            }
        }

        fun publish(frame: IntArray) {
            pixels = frame
            updates.frameChanged()
        }

        fun request(region: Region, incremental: Boolean = false) = updates.request(region, incremental)

        fun readUpdate(bytesPerPixel: Int = 4): List<Rectangle> {
            assertEquals(0, input.readUnsignedShort())
            return List(input.readUnsignedShort()) {
                val left = input.readUnsignedShort()
                val top = input.readUnsignedShort()
                val width = input.readUnsignedShort()
                val height = input.readUnsignedShort()
                val encoding = input.readInt()
                assertTrue(encoding == 0 || encoding == ZRLE_ENCODING)
                val length = if (encoding == 0) width * height * bytesPerPixel else input.readInt()
                val bytes = ByteArray(length).also(input::readFully)
                Rectangle(Region(left, top, left + width, top + height), encoding, bytes)
            }
        }

        override fun close() {
            updates.close()
            worker.join(2_000)
            input.close()
            assertFalse("Framebuffer writer did not stop", worker.isAlive)
        }
    }
}
