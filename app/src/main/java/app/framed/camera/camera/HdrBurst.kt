package app.framed.camera.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import app.framed.camera.hdr.RawInfo
import app.framed.camera.model.PhotoExifMetadata

/** Everything needed to develop one HDR shot after the camera has moved on. */
class HdrBurst(
    val frames: List<ShortArray>,
    val info: RawInfo,
    val zoom: Float,
    val rotationDegrees: Int,
    val isFrontCamera: Boolean,
    val exif: PhotoExifMetadata,
)

/** Turns what the camera reports about a RAW frame into the numbers the processing needs. */
internal fun rawInfo(
    width: Int,
    height: Int,
    chars: CameraCharacteristics,
    result: TotalCaptureResult,
): RawInfo {
    val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
    require(cfa in 0..3) { "This sensor's colour layout isn't supported" }

    val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
    val black = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.copyOf()
        ?: FloatArray(4) { pattern?.getOffsetForIndex(it % 2, it / 2)?.toFloat() ?: 64f }
    val white = (result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
        ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()

    val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
    val wb = if (gains == null) floatArrayOf(2f, 1f, 1f, 1.7f)
    else floatArrayOf(gains.red, gains.greenEven, gains.greenOdd, gains.blue)

    val transform = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
    val matrix = FloatArray(9) { i ->
        transform?.getElement(i % 3, i / 3)?.toFloat() ?: if (i % 4 == 0) 1f else 0f
    }

    val applied = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
        chars.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED) == true
    val map = if (applied) null else result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
    val shading = map?.let { m ->
        FloatArray(m.columnCount * m.rowCount * 4) { i ->
            val cell = i / 4
            m.getGainFactor(i % 4, cell % m.columnCount, cell / m.columnCount)
        }
    }

    val noise = result.get(CaptureResult.SENSOR_NOISE_PROFILE)?.getOrNull(1)
    return RawInfo(
        width, height, cfa, black, white, wb, matrix,
        shading, map?.columnCount ?: 0, map?.rowCount ?: 0,
        noise?.first?.toFloat() ?: 4e-4f,
        noise?.second?.toFloat() ?: 4e-6f,
    )
}
