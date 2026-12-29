package app.framed.camera.data

import android.content.Context
import app.framed.camera.model.GridOverlayMode

class AppPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("framed_prefs", Context.MODE_PRIVATE)

    var geminiApiKey: String
        get() = prefs.getString("gemini_api_key", "").orEmpty()
        set(value) = prefs.edit().putString("gemini_api_key", value.trim()).apply()

    var eightK: Boolean
        get() = prefs.getBoolean("eight_k", false)
        set(value) = prefs.edit().putBoolean("eight_k", value).apply()

    var frameEnabled: Boolean
        get() = prefs.getBoolean("frame_enabled", true)
        set(value) = prefs.edit().putBoolean("frame_enabled", value).apply()

    var rawCaptureEnabled: Boolean
        get() = prefs.getBoolean("raw_capture_enabled", false)
        set(value) = prefs.edit().putBoolean("raw_capture_enabled", value).apply()

    var hapticsEnabled: Boolean
        get() = prefs.getBoolean("haptics_enabled", true)
        set(value) = prefs.edit().putBoolean("haptics_enabled", value).apply()

    var timerSeconds: Int
        get() = prefs.getInt("timer_seconds", 0)
        set(value) = prefs.edit().putInt("timer_seconds", value).apply()

    var burstCount: Int
        get() = prefs.getInt("burst_count", 1)
        set(value) = prefs.edit().putInt("burst_count", value).apply()

    var locationTags: Boolean
        get() = prefs.getBoolean("location_tags", false)
        set(value) = prefs.edit().putBoolean("location_tags", value).apply()

    var autoCatchBestShot: Boolean
        get() = prefs.getBoolean("auto_catch_best_shot", false)
        set(value) = prefs.edit().putBoolean("auto_catch_best_shot", value).apply()

    var gridOverlayMode: GridOverlayMode
        get() {
            val name = prefs.getString("grid_overlay", GridOverlayMode.RULE_OF_THIRDS.name)
            return runCatching { GridOverlayMode.valueOf(name ?: "") }
                .getOrDefault(GridOverlayMode.RULE_OF_THIRDS)
        }
        set(value) = prefs.edit().putString("grid_overlay", value.name).apply()

}
