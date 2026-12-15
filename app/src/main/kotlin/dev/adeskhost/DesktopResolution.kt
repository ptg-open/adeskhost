package dev.adeskhost

import android.content.Context

internal enum class DesktopResolution(val width: Int, val height: Int) {
    HD(1280, 720),
    FULL_HD(1920, 1080);

    val label get() = "${height}p ($width × $height)"

    companion object {
        fun fromPreference(value: Any?): DesktopResolution = entries.find { it.height == value } ?: HD

        @JvmStatic
        fun isSupported(width: Int, height: Int): Boolean =
            entries.any { it.width == width && it.height == height }
    }
}

internal class ResolutionStorage(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("host_settings", Context.MODE_PRIVATE)

    var selected: DesktopResolution
        get() = DesktopResolution.fromPreference(preferences.all[KEY])
        set(value) = preferences.edit().putInt(KEY, value.height).apply()

    companion object {
        private const val KEY = "desktop_resolution"
    }
}
