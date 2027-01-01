package app.framed.camera.data

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import app.framed.camera.finishing.PrintBorderComposer
import app.framed.camera.gl.OffscreenFilmRenderer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** AirPic keeps no library of its own: everything it shoots goes to the phone's gallery. */
object Gallery {
    private const val PHOTOS_APP = "com.google.android.apps.photos"
    private val latestFlow = MutableStateFlow<Uri?>(null)

    /** The newest item AirPic added, shown on the camera's gallery button. */
    val latest: StateFlow<Uri?> = latestFlow

    private fun prefs(context: Context) = context.getSharedPreferences("airpic_gallery", Context.MODE_PRIVATE)

    fun load(context: Context) {
        latestFlow.value = prefs(context).getString("latest", null)?.let(Uri::parse)
    }

    fun remember(context: Context, uri: Uri) {
        prefs(context).edit().putString("latest", uri.toString()).apply()
        latestFlow.value = uri
    }

    fun open(context: Context) {
        val uri = latestFlow.value?.takeIf { exists(context, it) }
        val intents = buildList {
            if (uri != null) {
                val view = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, context.contentResolver.getType(uri) ?: "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                add(Intent(view).setPackage(PHOTOS_APP))
                add(view)
            }
            context.packageManager.getLaunchIntentForPackage(PHOTOS_APP)?.let { add(it) }
            add(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY))
        }
        for (intent in intents) {
            if (runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
        }
    }

    private fun exists(context: Context, uri: Uri) = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")!!.close()
    }.isSuccess

    /**
     * Adds a shot to Pictures/AirPic. The camera's own file is copied byte for byte unless a crop,
     * frame, edit or selfie mirroring means the picture has to be drawn again.
     */
    suspend fun publishPhoto(context: Context, project: PhotoProject) {
        val original = File(project.originalPath)
        val source = PhotoSource(original, project.exif.mirrorHorizontal)
        val crop = OffscreenFilmRenderer.cropBounds(source.width, source.height, project.recipe.finish)
        val untouched = !project.recipe.hasEdits() && !project.exif.mirrorHorizontal &&
            abs(crop.w - source.width) < 2f && abs(crop.h - source.height) < 2f
        val uri = if (untouched) {
            copy(context, original, "image/jpeg", "jpg", project.createdAtEpochMs).also { uri ->
                // Only tags are written; the picture data is not compressed again.
                runCatching {
                    context.contentResolver.openFileDescriptor(uri, "rw")?.use { fd ->
                        val tags = ExifInterface(fd.fileDescriptor)
                        var changed = false
                        if (tags.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) == null) {
                            tags.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, exifDate(project.createdAtEpochMs))
                            changed = true
                        }
                        val lat = project.exif.latitude
                        val lon = project.exif.longitude
                        if (lat != null && lon != null) {
                            tags.setLatLong(lat, lon)
                            changed = true
                        }
                        if (changed) tags.saveAttributes()
                    }
                }
            }
        } else {
            val finished = OffscreenFilmRenderer.renderPrint(project, project.recipe)
            try {
                PrintBorderComposer.saveToGallery(context, finished, project.exif).getOrThrow()
            } finally {
                finished.recycle()
            }
        }
        remember(context, uri)
    }

    fun publishRaw(context: Context, project: PhotoProject) {
        val dng = project.rawDngPath?.let(::File)?.takeIf { it.length() > 0 } ?: return
        copy(context, dng, "image/x-adobe-dng", "dng", project.createdAtEpochMs)
    }

    fun exifDate(epochMs: Long): String = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(epochMs))

    private fun copy(context: Context, file: File, mime: String, extension: String, takenAt: Long): Uri {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(takenAt))
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "AIRPIC_$stamp.$extension")
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AirPic")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Failed to create gallery entry")
        try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: error("Failed to write photo")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            }
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }
}
