package dev.adeskhost

import java.io.DataOutputStream

internal const val CURSOR_ENCODING = -239

internal object DesktopCursor {
    private const val ARROW_WIDTH = 9
    private const val ARROW_HEIGHT = 18
    private const val TRANSPARENT = -1
    private val arrow = IntArray(ARROW_WIDTH * ARROW_HEIGHT) { index ->
        val row = index / ARROW_WIDTH
        val column = index % ARROW_WIDTH
        val right = if (row < 12) row * 3 / 4 else 3
        when {
            column > right -> TRANSPARENT
            column == 0 || column == right || row == ARROW_HEIGHT - 1 -> 0
            else -> 0xffffff
        }
    }

    fun paint(pixels: IntArray, resolution: DesktopResolution, x: Int, y: Int) {
        for (row in 0 until minOf(ARROW_HEIGHT, resolution.height - y)) {
            for (column in 0 until minOf(ARROW_WIDTH, resolution.width - x)) {
                val pixel = arrow[row * ARROW_WIDTH + column]
                if (pixel != TRANSPARENT) pixels[(y + row) * resolution.width + x + column] = pixel
            }
        }
    }

    fun write(output: DataOutputStream, format: PixelFormat): Int {
        val maskStride = (ARROW_WIDTH + 7) / 8
        val mask = ByteArray(maskStride * ARROW_HEIGHT)
        val pixels = ByteArray(arrow.size * format.bytes)
        for ((index, pixel) in arrow.withIndex()) {
            if (pixel == TRANSPARENT) continue
            format.encode(pixel, pixels, index * format.bytes)
            val row = index / ARROW_WIDTH
            val column = index % ARROW_WIDTH
            val byte = row * maskStride + column / 8
            mask[byte] = (mask[byte].toInt() or (0x80 ushr (column % 8))).toByte()
        }
        output.writeShort(0) // Hotspot at the tip of the arrow.
        output.writeShort(0)
        output.writeShort(ARROW_WIDTH)
        output.writeShort(ARROW_HEIGHT)
        output.writeInt(CURSOR_ENCODING)
        output.write(pixels)
        output.write(mask)
        return 12 + pixels.size + mask.size
    }
}
