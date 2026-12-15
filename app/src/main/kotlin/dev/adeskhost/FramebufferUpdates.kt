package dev.adeskhost

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.zip.Deflater

internal const val ZRLE_ENCODING = 16
private const val RAW_ENCODING = 0
private const val TILE_SIZE = 64
private const val RECT_HEADER_BYTES = 12
private const val MAX_DIRTY_RECTS = 64
private const val MIN_COMPRESSED_BYTES = 128 * 1024
private const val OPAQUE = -0x1000000

internal data class Region(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val area get() = width * height
    val empty get() = width == 0 || height == 0

    fun union(other: Region): Region = when {
        empty -> other
        other.empty -> this
        else -> Region(minOf(left, other.left), minOf(top, other.top), maxOf(right, other.right), maxOf(bottom, other.bottom))
    }
}

internal class FrameUpdates(private val allowLocalCursor: Boolean = false) {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private var pending: Request? = null
    private var format = PixelFormat.DEFAULT
    private var formatGeneration = 0
    private var zrle = false
    private var localCursor = false
    private var sequence = 0L
    private var closed = false

    fun setFormat(value: PixelFormat) = synchronized(lock) {
        format = value
        formatGeneration++
        changed()
    }

    fun setEncodings(zrle: Boolean, cursor: Boolean = false) = synchronized(lock) {
        val local = allowLocalCursor && cursor
        if (this.zrle != zrle || localCursor != local) {
            this.zrle = zrle
            localCursor = local
            changed()
        }
    }

    fun frameChanged() = synchronized(lock) { changed() }

    fun request(region: Region, incremental: Boolean) = synchronized(lock) {
        queue(Request(region, incremental))
        changed()
    }

    fun close() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }

    private fun changed() {
        sequence++
        lock.notifyAll()
    }

    private fun queue(request: Request) {
        val previous = pending
        pending = if (previous == null) request else Request(
            previous.region.union(request.region), previous.incremental && request.incremental,
        )
    }

    fun sendFrames(output: DataOutputStream, desktop: Desktop) {
        val width = desktop.resolution.width
        val sent = IntArray(width * desktop.resolution.height)
        var lastSequence = -1L
        var lastFormatGeneration = -1
        var firstUpdate = true
        var compressor: ZrleWriter? = null
        try {
            while (true) {
                val update = synchronized(lock) {
                    while (!closed && (pending == null || sequence == lastSequence)) lock.wait()
                    if (closed) return
                    val request = checkNotNull(pending)
                    pending = null
                    lastSequence = sequence
                    Settings(request, format, formatGeneration, zrle, firstUpdate && localCursor)
                }
                val start = ViewerTiming.start()
                if (update.generation != lastFormatGeneration) {
                    sent.fill(0)
                    lastFormatGeneration = update.generation
                }
                // The client has no pixels yet, so the first request can use the full requested area.
                val previousModePixels = if (firstUpdate) null else desktop.pixels
                val area = update.request.region
                val regions = when {
                    area.empty -> emptyList()
                    firstUpdate || !update.request.incremental -> listOf(area)
                    else -> dirtyRegions(checkNotNull(previousModePixels), sent, width, area, update.format.bytes)
                }
                val ready = synchronized(lock) {
                    if (closed) return
                    if (formatGeneration != update.generation || zrle != update.zrle ||
                        (firstUpdate && localCursor != update.sendCursor)
                    ) {
                        queue(update.request)
                        return@synchronized false
                    }
                    if (regions == null) {
                        // No pixels changed yet. Keep the request, but sleep until new work arrives.
                        queue(update.request)
                        return@synchronized false
                    }
                    true
                }
                if (!ready) continue

                // Pick the cursor mode once so pixels with and without a painted arrow cannot mix.
                if (update.sendCursor) desktop.useLocalCursor()
                val pixels = previousModePixels ?: desktop.pixels
                firstUpdate = false
                checkNotNull(regions)
                val rawPayload = regions.sumOf { it.area * update.format.bytes }
                val useZrle = update.zrle && update.format.compactRgb && rawPayload >= MIN_COMPRESSED_BYTES
                output.writeByte(0)
                output.writeByte(0)
                output.writeShort(regions.size + if (update.sendCursor) 1 else 0)
                var bytes = 4
                if (update.sendCursor) bytes += DesktopCursor.write(output, update.format)
                for (region in regions) {
                    output.writeShort(region.left)
                    output.writeShort(region.top)
                    output.writeShort(region.width)
                    output.writeShort(region.height)
                    output.writeInt(if (useZrle) ZRLE_ENCODING else RAW_ENCODING)
                    bytes += RECT_HEADER_BYTES
                    if (useZrle) {
                        val encoder = compressor ?: ZrleWriter(width).also { compressor = it }
                        bytes += encoder.write(output, pixels, region, update.format)
                    } else {
                        writeRaw(output, pixels, width, region, update.format)
                        bytes += region.area * update.format.bytes
                    }
                    for (y in region.top until region.bottom) {
                        for (x in region.left until region.right) {
                            val at = y * width + x
                            sent[at] = pixels[at] or OPAQUE
                        }
                    }
                }
                output.flush()
                ViewerTiming.record("frame_write", start, bytes)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            compressor?.close()
        }
    }

    private data class Request(val region: Region, val incremental: Boolean)
    private data class Settings(
        val request: Request, val format: PixelFormat, val generation: Int, val zrle: Boolean, val sendCursor: Boolean,
    )
}

private fun dirtyRegions(
    pixels: IntArray, sent: IntArray, stride: Int, area: Region, bytesPerPixel: Int,
): List<Region>? {
    val rectangles = ArrayList<Region>()
    var bounds: Region? = null
    var splitCost = 0
    for (tileTop in area.top until area.bottom step TILE_SIZE) {
        val tileBottom = minOf(area.bottom, tileTop + TILE_SIZE)
        for (tileLeft in area.left until area.right step TILE_SIZE) {
            val tileRight = minOf(area.right, tileLeft + TILE_SIZE)
            var left = tileRight
            var top = tileBottom
            var right = tileLeft
            var bottom = tileTop
            for (y in tileTop until tileBottom) {
                for (x in tileLeft until tileRight) {
                    val index = y * stride + x
                    if ((pixels[index] or OPAQUE) == sent[index]) continue
                    left = minOf(left, x)
                    top = minOf(top, y)
                    right = maxOf(right, x + 1)
                    bottom = y + 1
                }
            }
            if (left >= right) continue
            val region = Region(left, top, right, bottom)
            bounds = bounds?.union(region) ?: region
            // Keep one extra entry to distinguish the cap from exactly that many rectangles.
            if (rectangles.size <= MAX_DIRTY_RECTS) {
                rectangles.add(region)
                splitCost += RECT_HEADER_BYTES + region.area * bytesPerPixel
            }
        }
    }
    val combined = bounds ?: return null
    return if (rectangles.size <= MAX_DIRTY_RECTS && splitCost < RECT_HEADER_BYTES + combined.area * bytesPerPixel) {
        rectangles
    } else {
        listOf(combined)
    }
}

private fun writeRaw(output: DataOutputStream, pixels: IntArray, stride: Int, region: Region, format: PixelFormat) {
    val line = ByteArray(region.width * format.bytes)
    for (y in region.top until region.bottom) {
        val start = y * stride + region.left
        for (x in 0 until region.width) format.encode(pixels[start + x], line, x * format.bytes)
        output.write(line)
    }
}

private class ZrleWriter(private val stride: Int) : AutoCloseable {
    private val stream = Deflater(Deflater.BEST_SPEED)
    private val tile = ByteArray(1 + TILE_SIZE * TILE_SIZE * 3)
    private val buffer = ByteArray(8192)
    private val compressed = ByteArrayOutputStream()

    fun write(output: DataOutputStream, pixels: IntArray, region: Region, format: PixelFormat): Int {
        compressed.reset()
        for (top in region.top until region.bottom step TILE_SIZE) {
            for (left in region.left until region.right step TILE_SIZE) {
                val first = pixels[top * stride + left] and 0xffffff
                var solid = true
                var length = 1
                for (y in top until minOf(top + TILE_SIZE, region.bottom)) {
                    for (x in left until minOf(left + TILE_SIZE, region.right)) {
                        val pixel = pixels[y * stride + x] and 0xffffff
                        solid = solid && pixel == first
                        format.encodeCompact(pixel, tile, length)
                        length += 3
                    }
                }
                tile[0] = if (solid) 1 else 0
                stream.setInput(tile, 0, if (solid) 4 else length)
                while (!stream.needsInput()) {
                    val count = stream.deflate(buffer, 0, buffer.size, Deflater.NO_FLUSH)
                    compressed.write(buffer, 0, count)
                }
            }
        }
        // ZRLE flushes each rectangle, while its dictionary belongs to the entire connection.
        do {
            val count = stream.deflate(buffer, 0, buffer.size, Deflater.SYNC_FLUSH)
            compressed.write(buffer, 0, count)
        } while (count == buffer.size)
        output.writeInt(compressed.size())
        compressed.writeTo(output)
        return 4 + compressed.size()
    }

    override fun close() = stream.end()
}

internal data class PixelFormat(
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
    val compactRgb = bits == 32 && depth == 24 && red == 255 && green == 255 && blue == 255 &&
        maxOf(redShift, greenShift, blueShift) <= 16 &&
        redShift % 8 == 0 && greenShift % 8 == 0 && blueShift % 8 == 0

    private fun packRgb(pixel: Int): Int =
        (((pixel ushr 16) and 255) shl redShift) or
            (((pixel ushr 8) and 255) shl greenShift) or ((pixel and 255) shl blueShift)

    fun encodeCompact(pixel: Int, target: ByteArray, offset: Int) {
        val packed = packRgb(pixel)
        target[offset] = (if (bigEndian) packed ushr 16 else packed).toByte()
        target[offset + 1] = (packed ushr 8).toByte()
        target[offset + 2] = (if (bigEndian) packed else packed ushr 16).toByte()
    }

    fun encode(pixel: Int, target: ByteArray, offset: Int) {
        val packed = if (compactRgb) {
            packRgb(pixel)
        } else {
            val r = (((pixel ushr 16) and 255) * red / 255) shl redShift
            val g = (((pixel ushr 8) and 255) * green / 255) shl greenShift
            val b = ((pixel and 255) * blue / 255) shl blueShift
            r or g or b
        }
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
