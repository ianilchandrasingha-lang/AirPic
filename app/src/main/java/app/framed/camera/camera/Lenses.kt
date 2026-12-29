package app.framed.camera.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Range
import kotlin.math.hypot
import kotlin.math.roundToInt

/** A separate ultra-wide camera and its zoom factor relative to the main one, e.g. 0.6. */
data class WideLens(val cameraId: String, val factor: Float)

/** Which rear camera is "1x", and where the wider view comes from. */
object Lenses {
    /** Android lists the main camera first. Megapixels are no guide: any lens can have the most. */
    fun mainId(manager: CameraManager): String? =
        manager.cameraIdList.firstOrNull { facesBack(manager, it) }

    fun zoomRange(chars: CameraCharacteristics): Range<Float> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { return it }
        }
        val digital = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f
        return Range(1f, digital.coerceAtLeast(1f))
    }

    /**
     * Null when the main camera already zooms out by itself, or no wider camera is exposed.
     * Some phones leave the ultra-wide out of the camera list, so low IDs are probed too.
     */
    fun findWide(manager: CameraManager): WideLens? = runCatching {
        val main = mainId(manager) ?: return null
        val mainChars = manager.getCameraCharacteristics(main)
        if (zoomRange(mainChars).lower < 0.95f) return null
        val mainFocal = equivalentFocal(mainChars) ?: return null
        (manager.cameraIdList.toList() + (0..9).map { it.toString() }).distinct()
            .filter { it != main && facesBack(manager, it) }
            .mapNotNull { id ->
                val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return@mapNotNull null
                val usable = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) == true
                val ratio = (equivalentFocal(chars) ?: return@mapNotNull null) / mainFocal
                if (!usable || ratio !in 0.35f..0.85f) null
                else WideLens(id, ((ratio * 10).roundToInt() / 10f).coerceIn(0.4f, 0.8f))
            }
            .minByOrNull { it.factor }
    }.getOrNull()

    /** For the Settings screen, so a lens that doesn't show up can be diagnosed. */
    fun describe(manager: CameraManager): String = runCatching {
        val listed = manager.cameraIdList.toList()
        val lines = (listed + (0..9).map { it.toString() }).distinct()
            .filter { facesBack(manager, it) }
            .map { id ->
                val chars = manager.getCameraCharacteristics(id)
                val range = zoomRange(chars)
                val focal = equivalentFocal(chars)?.roundToInt()
                "Camera $id: ${focal ?: "?"} mm, zoom %.1f–%.1f×".format(range.lower, range.upper) +
                    if (id in listed) "" else " (hidden)"
            }
        val wide = findWide(manager)
        (lines + if (wide != null) "Wide view: camera ${wide.cameraId} at ${wide.factor}×" else "")
            .filter { it.isNotEmpty() }.joinToString("\n")
    }.getOrDefault("Couldn't read the cameras")

    private fun facesBack(manager: CameraManager, id: String): Boolean = runCatching {
        manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_BACK
    }.getOrDefault(false)

    private fun equivalentFocal(chars: CameraCharacteristics): Float? {
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val size = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val diagonal = hypot(size.width, size.height)
        return if (diagonal > 0f) focal * 43.2666f / diagonal else null
    }
}
