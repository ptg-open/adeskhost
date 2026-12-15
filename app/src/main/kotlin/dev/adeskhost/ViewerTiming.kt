package dev.adeskhost

import android.util.Log

internal object ViewerTiming {
    private const val TAG = "ADeskHostTiming"
    @Volatile private var enabled = false

    fun configure() {
        enabled = BuildConfig.DEBUG && Log.isLoggable(TAG, Log.DEBUG)
    }

    fun start() = if (enabled) System.nanoTime() else 0L

    fun record(stage: String, start: Long, rfbBytes: Int? = null) {
        if (start == 0L) return
        val elapsedUs = (System.nanoTime() - start) / 1_000
        val bytes = if (rfbBytes != null) " rfb_bytes=$rfbBytes" else ""
        Log.d(TAG, "$stage elapsed_us=$elapsedUs$bytes")
    }
}
