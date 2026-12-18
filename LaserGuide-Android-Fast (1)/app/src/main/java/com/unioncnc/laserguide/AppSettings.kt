package com.unioncnc.laserguide

import android.content.Context

data class ImageSizePreset(val width: Int, val height: Int, val label: String)

data class AppSettings(
    var lang: String = "en",
    var sMin: Int = 170,
    var vMin: Int = 80,
    var minArea: Int = 20,
    var aspectMin: Float = 0.45f,
    var filterShape: Boolean = true,
    var roiRadius: Int = 330,
    var centerTol: Int = 5,
    var centerX: Int = 480,
    var centerY: Int = 360,
    var useWhiteCore: Boolean = true,
    var whiteMin: Int = 200,
    var whiteSMax: Int = 60,
    var haloRMin: Int = 6,
    var haloRMax: Int = 40,
    var haloCoverage: Int = 70,
    var enlargeCircle: Boolean = false,
    // Index into IMAGE_PRESETS: default 1 = 480x360 (fast, zero lag, true 4:3)
    var imageSizeIndex: Int = 1
) {
    companion object {
        const val LOGICAL_W = 960
        const val LOGICAL_H = 720
        private const val PREFS = "laser_settings1"

        val IMAGE_PRESETS = listOf(
            ImageSizePreset(320, 240, "320×240 (Fastest)"),
            ImageSizePreset(480, 360, "480×360 (Fast - Default)"),
            ImageSizePreset(640, 480, "640×480 (Balanced)"),
            ImageSizePreset(800, 600, "800×600 (Sharp)"),
            ImageSizePreset(960, 720, "960×720 (High)")
        )

        fun load(context: Context): AppSettings {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val idx = p.getInt("image_size_idx", 1).coerceIn(0, IMAGE_PRESETS.lastIndex)
            return AppSettings(
                lang = p.getString("lang", "en")?.takeIf { it == "en" || it == "ar" } ?: "en",
                sMin = p.getInt("s_min", 170),
                vMin = p.getInt("v_min", 80),
                minArea = p.getInt("min_area", 20),
                aspectMin = p.getFloat("aspect_min", 0.45f),
                filterShape = p.getBoolean("filter_shape", true),
                roiRadius = p.getInt("roi_radius", 330),
                centerTol = p.getInt("center_tol", 5),
                centerX = p.getInt("center_x", LOGICAL_W / 2),
                centerY = p.getInt("center_y", LOGICAL_H / 2),
                useWhiteCore = p.getBoolean("use_white_core", true),
                whiteMin = p.getInt("white_min", 200),
                whiteSMax = p.getInt("white_s_max", 60),
                haloRMin = p.getInt("halo_r_min", 6),
                haloRMax = p.getInt("halo_r_max", 40),
                haloCoverage = p.getInt("halo_coverage", 70),
                enlargeCircle = p.getBoolean("enlarge_circle", false),
                imageSizeIndex = idx
            )
        }
    }

    fun currentPreset(): ImageSizePreset = IMAGE_PRESETS[imageSizeIndex.coerceIn(0, IMAGE_PRESETS.lastIndex)]

    fun save(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("lang", lang)
            .putInt("s_min", sMin)
            .putInt("v_min", vMin)
            .putInt("min_area", minArea)
            .putFloat("aspect_min", aspectMin)
            .putBoolean("filter_shape", filterShape)
            .putInt("roi_radius", roiRadius)
            .putInt("center_tol", centerTol)
            .putInt("center_x", centerX)
            .putInt("center_y", centerY)
            .putBoolean("use_white_core", useWhiteCore)
            .putInt("white_min", whiteMin)
            .putInt("white_s_max", whiteSMax)
            .putInt("halo_r_min", haloRMin)
            .putInt("halo_r_max", haloRMax)
            .putInt("halo_coverage", haloCoverage)
            .putBoolean("enlarge_circle", enlargeCircle)
            .putInt("image_size_idx", imageSizeIndex)
            .commit()
    }
}
