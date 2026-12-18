package com.unioncnc.laserguide

import android.content.Context

data class SizePreset(val width: Int, val height: Int, val label: String)
data class SpeedPreset(val procW: Int, val procH: Int, val label: String)
data class RatePreset(val minIntervalMs: Long, val label: String)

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
    var imageSizeIndex: Int = 1,
    var speedIndex: Int = 1,
    var rateIndex: Int = 0
) {
    companion object {
        const val LOGICAL_W = 960
        const val LOGICAL_H = 720
        private const val PREFS = "laser_settings1"

        val IMAGE_PRESETS = listOf(
            SizePreset(320, 240, "320×240 (Fastest)"),
            SizePreset(480, 360, "480×360 (Fast - Default)"),
            SizePreset(640, 480, "640×480 (Balanced)"),
            SizePreset(800, 600, "800×600 (Sharp)"),
            SizePreset(960, 720, "960×720 (High)")
        )

        val SPEED_PRESETS = listOf(
            SpeedPreset(160, 120, "Ultra Fast (160×120)"),
            SpeedPreset(240, 180, "Fast (240×180 - Default)"),
            SpeedPreset(320, 240, "Balanced (320×240)"),
            SpeedPreset(400, 300, "High Accuracy (400×300)")
        )

        val RATE_PRESETS = listOf(
            RatePreset(0L, "Max Speed (No Limit)"),
            RatePreset(33L, "Smooth (~30 FPS)"),
            RatePreset(66L, "Balanced (~15 FPS)"),
            RatePreset(100L, "Eco (~10 FPS)"),
            RatePreset(200L, "Battery (~5 FPS)")
        )

        fun load(context: Context): AppSettings {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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
                imageSizeIndex = p.getInt("image_size_idx", 1).coerceIn(0, IMAGE_PRESETS.lastIndex),
                speedIndex = p.getInt("speed_idx", 1).coerceIn(0, SPEED_PRESETS.lastIndex),
                rateIndex = p.getInt("rate_idx", 0).coerceIn(0, RATE_PRESETS.lastIndex)
            )
        }
    }

    fun currentPreset(): SizePreset = IMAGE_PRESETS[imageSizeIndex.coerceIn(0, IMAGE_PRESETS.lastIndex)]
    fun currentSpeed(): SpeedPreset = SPEED_PRESETS[speedIndex.coerceIn(0, SPEED_PRESETS.lastIndex)]
    fun currentRate(): RatePreset = RATE_PRESETS[rateIndex.coerceIn(0, RATE_PRESETS.lastIndex)]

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
            .putInt("speed_idx", speedIndex)
            .putInt("rate_idx", rateIndex)
            .commit()
    }
}
