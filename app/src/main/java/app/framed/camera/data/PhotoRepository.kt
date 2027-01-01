package app.framed.camera.data

import kotlinx.coroutines.flow.first
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import app.framed.camera.model.AspectRatio
import app.framed.camera.model.BorderStyle
import app.framed.camera.model.EditRecipe
import app.framed.camera.model.FinishParams
import app.framed.camera.model.PhotoExifMetadata
import app.framed.camera.model.PhotoSize
import app.framed.camera.editing.AiProGradeEngine
import app.framed.camera.presets.FilmLookCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID

data class PhotoProject(
    val id: String,
    val createdAtEpochMs: Long,
    val originalPath: String,
    val rawDngPath: String?,
    val thumbnailPath: String,
    val exif: PhotoExifMetadata,
    val recipe: EditRecipe,
    val isEdited: Boolean,
    val isImported: Boolean,
)

class PhotoRepository(
    private val context: Context,
    private val dao: PhotoProjectDao,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val originalsDir: File by lazy {
        File(context.filesDir, "originals").apply { mkdirs() }
    }

    private val thumbsDir: File by lazy {
        File(context.filesDir, "thumbs").apply { mkdirs() }
    }

    fun observeProjects(): Flow<List<PhotoProject>> =
        dao.observeAll().map { list -> list.mapNotNull { runCatching { it.toDomain() }.getOrNull() } }

    suspend fun getProject(id: String): PhotoProject? = withContext(Dispatchers.IO) {
        dao.getById(id)?.toDomain()
    }

    /**
     * Persists a newly captured photo (immutable original JPEG + optional DNG) into Room.
     */
    suspend fun saveCapturedPhoto(
        jpegBytes: ByteArray,
        dngFile: File?,
        exif: PhotoExifMetadata,
        aspectRatio: AspectRatio,
        isFrontCamera: Boolean = false,
        initialLookId: String = "raw",
        frameEnabled: Boolean = AppPreferences(context).frameEnabled,
        hiddenShot: Boolean = false,
        outputSize: PhotoSize,
        captureZoom: Float = 1f,
        autoCropNormBox: app.framed.camera.coaching.NormalizedBox? = null,
    ): PhotoProject = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val originalFile = File(originalsDir, "$id.jpg")

        originalFile.writeBytes(jpegBytes)
        val source = PhotoSource(originalFile, isFrontCamera)
        val oriented = source.preview(if (hiddenShot) 2048 else 1080)
        val options = if (hiddenShot) {
            app.framed.camera.coaching.CompositionSearch.hiddenShots(
                oriented, aspectRatio, maxOf(source.width, source.height), captureZoom, outputSize,
            )
        } else emptyList()
        val hiddenCrop = options.firstOrNull()
        val stock = FilmLookCatalog.byId(initialLookId).toRecipe(
            FinishParams(
                borderStyle = if (frameEnabled) BorderStyle.SPECS else BorderStyle.PLAIN,
                aspectRatio = aspectRatio,
                hiddenCrop = hiddenCrop,
                hiddenOptions = options,
                proCrop = autoCropNormBox,
                outputSize = outputSize,
            ),
        )
        // New photos are left as the camera took them; looks are only added in the editor.
        val initialRecipe = stock
        val thumbFile = File(thumbsDir, "$id.jpg")
        val thumbSource = if (hiddenCrop == null && autoCropNormBox == null) oriented else {
            app.framed.camera.gl.OffscreenFilmRenderer.cropForFinish(oriented, initialRecipe.finish)
        }
        saveThumbnail(thumbSource, thumbFile)
        if (thumbSource !== oriented) thumbSource.recycle()

        val place = if (AppPreferences(context).locationTags) LocationTagger.current() else null
        val finalExif = exif.copy(
            latitude = place?.latitude,
            longitude = place?.longitude,
            width = source.width,
            height = source.height,
            mirrorHorizontal = isFrontCamera,
            isRawAvailable = dngFile != null && dngFile.exists(),
        )
        oriented.recycle()

        val entity = PhotoProjectEntity(
            id = id,
            createdAtEpochMs = finalExif.dateTakenEpochMs,
            originalPath = originalFile.absolutePath,
            rawDngPath = dngFile?.absolutePath,
            thumbnailPath = thumbFile.absolutePath,
            exifJson = json.encodeToString(finalExif),
            recipeJson = json.encodeToString(initialRecipe),
            isEdited = true,
            isImported = false,
        )
        dao.insert(entity)
        entity.toDomain()
    }

    /**
     * Copies an imported gallery image into immutable originals/ storage and parses its EXIF tags.
     */
    suspend fun importFromUri(uri: Uri): PhotoProject? = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val originalFile = File(originalsDir, "$id.jpg")
        context.contentResolver.openInputStream(uri)?.use { input ->
            originalFile.outputStream().use { out -> input.copyTo(out) }
        } ?: return@withContext null
        val parsedExif = parseExifFromFile(originalFile)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(originalFile.path, bounds)
        if (bounds.outMimeType !in setOf("image/jpeg", "image/png", "image/webp")) {
            // Keep the existing JPEG normalization for non-JPEG picker formats.
            val converted = decodeAndOrientBitmap(originalFile.readBytes(), mirrorHorizontal = false)
            originalFile.outputStream().use { converted.compress(Bitmap.CompressFormat.JPEG, 96, it) }
            converted.recycle()
        }
        val source = PhotoSource(originalFile, false)
        val oriented = source.preview(1080)
        val thumbFile = File(thumbsDir, "$id.jpg")
        saveThumbnail(oriented, thumbFile)
        val finalExif = parsedExif.copy(width = source.width, height = source.height)
        oriented.recycle()

        val initialRecipe = EditRecipe(
            finish = FinishParams(aspectRatio = AspectRatio.ORIGINAL, outputSize = AppPreferences(context).photoSize),
        )
        val entity = PhotoProjectEntity(
            id = id,
            createdAtEpochMs = System.currentTimeMillis(),
            originalPath = originalFile.absolutePath,
            rawDngPath = null,
            thumbnailPath = thumbFile.absolutePath,
            exifJson = json.encodeToString(finalExif),
            recipeJson = json.encodeToString(initialRecipe),
            isEdited = false,
            isImported = true,
        )
        dao.insert(entity)
        entity.toDomain()
    }

    suspend fun updateRecipe(projectId: String, recipe: EditRecipe, renderedThumb: Bitmap? = null) =
        withContext(Dispatchers.IO) {
            val existing = dao.getById(projectId) ?: return@withContext
            if (renderedThumb != null) {
                saveThumbnail(renderedThumb, File(existing.thumbnailPath))
            }
            val updated = existing.copy(
                recipeJson = json.encodeToString(recipe),
                isEdited = recipe.hasEdits(),
            )
            dao.update(updated)
        }

    /**
     * Earlier versions added a look to every camera shot. Reset the ones still exactly as added,
     * keeping the crop and frame. Anything adjusted by hand is left alone.
     */
    suspend fun removeAutoLooks() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("airpic_migrations", Context.MODE_PRIVATE)
        if (prefs.getBoolean("auto_looks_removed", false)) return@withContext
        dao.observeAll().first().forEach { entity ->
            val project = runCatching { entity.toDomain() }.getOrNull() ?: return@forEach
            val recipe = project.recipe
            if (project.isImported || recipe.filmLookId !in setOf("clean", "dusk")) return@forEach
            val added = FilmLookCatalog.byId(recipe.filmLookId)
            // Zoomed shots also had detail settings changed, so those fields are not compared.
            val light = recipe.light.copy(
                sharpen = added.defaultLight.sharpen, texture = added.defaultLight.texture,
                colorNoise = added.defaultLight.colorNoise, denoise = added.defaultLight.denoise,
            )
            val effects = recipe.effects.copy(grainAmount = added.defaultEffects.grainAmount)
            if (recipe.lookIntensity == 1f && recipe.color == added.defaultColor &&
                light == added.defaultLight && effects == added.defaultEffects
            ) {
                updateRecipe(project.id, EditRecipe(finish = recipe.finish))
            }
        }
        prefs.edit().putBoolean("auto_looks_removed", true).apply()
    }

    /** Photos taken while 4K was the default would still be shrunk on save; switch them to Full. */
    suspend fun useFullSize() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("airpic_migrations", Context.MODE_PRIVATE)
        if (prefs.getBoolean("full_size_default", false)) return@withContext
        dao.observeAll().first().forEach { entity ->
            val project = runCatching { entity.toDomain() }.getOrNull() ?: return@forEach
            val finish = project.recipe.finish
            if (finish.outputSize == PhotoSize.FOUR_K) {
                updateRecipe(project.id, project.recipe.copy(finish = finish.copy(outputSize = PhotoSize.FULL)))
            }
        }
        prefs.edit().putBoolean("full_size_default", true).apply()
    }

    /**
     * Moves waiting shots into the phone's gallery. Shots are written to the database first, so one
     * that fails, or is interrupted by the app closing, is tried again later.
     *
     * Photos from before the library was removed (older than [movedAt]) are copied, and their
     * private originals are kept. Newer ones are deleted here once the gallery has them.
     */
    suspend fun publishToGallery(movedAt: Long) = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("airpic_gallery", Context.MODE_PRIVATE)
        dao.observeAll().first().sortedBy { it.createdAtEpochMs }.forEach { entity ->
            val project = runCatching { entity.toDomain() }.getOrNull() ?: return@forEach
            val old = project.createdAtEpochMs < movedAt
            val copiedKey = "copied_" + project.id
            if (old && prefs.getBoolean(copiedKey, false)) return@forEach
            // An imported photo is already in the gallery unless it was edited here.
            if (project.isImported && !(old && project.recipe.hasEdits())) return@forEach
            try {
                Gallery.publishPhoto(context, project)
                val rawDone = runCatching { Gallery.publishRaw(context, project) }.isSuccess
                if (old) {
                    prefs.edit().putBoolean(copiedKey, true).apply()
                } else {
                    File(project.originalPath).delete()
                    File(project.thumbnailPath).delete()
                    if (rawDone) project.rawDngPath?.let { File(it).delete() }
                    dao.deleteById(project.id)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.w("AirPic", "Could not add a photo to the gallery", e)
            }
        }
    }

    /** Working copies left over from earlier editing sessions. */
    suspend fun clearOldImports(movedAt: Long, startedAt: Long) = withContext(Dispatchers.IO) {
        dao.observeAll().first()
            .filter { it.isImported && it.createdAtEpochMs >= movedAt && it.createdAtEpochMs < startedAt }
            .forEach { deleteProject(it.id) }
    }

    /** Emits whenever a photo is added or removed. */
    fun changes(): Flow<Int> = dao.observeAll().map { it.size }

    suspend fun deleteProject(projectId: String) = withContext(Dispatchers.IO) {
        val existing = dao.getById(projectId) ?: return@withContext
        File(existing.originalPath).delete()
        existing.rawDngPath?.let { File(it).delete() }
        File(existing.thumbnailPath).delete()
        dao.deleteById(projectId)
    }

    fun allocateRawDngFile(): File {
        return File(originalsDir, "${UUID.randomUUID()}.dng")
    }

    private fun PhotoProjectEntity.toDomain(): PhotoProject = PhotoProject(
        id = id,
        createdAtEpochMs = createdAtEpochMs,
        originalPath = originalPath,
        rawDngPath = rawDngPath,
        thumbnailPath = thumbnailPath,
        exif = runCatching { json.decodeFromString<PhotoExifMetadata>(exifJson) }
            .getOrDefault(PhotoExifMetadata(dateTakenEpochMs = createdAtEpochMs)),
        recipe = runCatching { json.decodeFromString<EditRecipe>(recipeJson) }
            .getOrDefault(EditRecipe()),
        isEdited = isEdited,
        isImported = isImported,
    )

    private fun saveThumbnail(source: Bitmap, dest: File) {
        val maxDim = 540
        val scale = (maxDim.toFloat() / maxOf(source.width, source.height)).coerceAtMost(1f)
        val w = (source.width * scale).toInt().coerceAtLeast(1)
        val h = (source.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, w, h, true)
        FileOutputStream(dest).use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 86, out)
        }
        if (scaled != source) scaled.recycle()
    }

    private fun decodeAndOrientBitmap(bytes: ByteArray, mirrorHorizontal: Boolean): Bitmap {
        val orientation = runCatching {
            ExifInterface(bytes.inputStream()).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        // Cap extreme >24MP imports smoothly while keeping crisp full-res 12MP masters
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxEdge = 4096
        var sampleSize = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sampleSize > maxEdge) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: error("Unable to decode image bytes")

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
        }
        if (mirrorHorizontal) {
            matrix.postScale(-1f, 1f)
        }
        if (matrix.isIdentity) return raw
        val transformed = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (transformed != raw) raw.recycle()
        return transformed
    }

    private fun parseExifDate(value: String): Long? = runCatching {
        SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(value)?.time
    }.getOrNull()

    private fun parseExifFromFile(file: File): PhotoExifMetadata {
        return runCatching {
            val exif = ExifInterface(file.absolutePath)
            val focal = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1.0)
                .takeIf { it > 0 }?.toFloat()
            val focal35 = exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, -1)
                .takeIf { it > 0 }
            val aperture = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, -1.0)
                .takeIf { it > 0 }?.toFloat()
            val exposureSec = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1.0)
                .takeIf { it > 0 }
            val iso = exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, -1)
                .takeIf { it > 0 }
            val latLong = exif.latLong
            val model = exif.getAttribute(ExifInterface.TAG_MODEL).orEmpty()
                .ifBlank { Build.MODEL }
            val dtStr = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
            val epochMs = dtStr?.let(::parseExifDate) ?: file.lastModified().takeIf { it > 0L }
                ?: System.currentTimeMillis()
            PhotoExifMetadata(
                focalLengthMm = focal,
                focalLength35mm = focal35,
                aperture = aperture,
                exposureTimeNs = exposureSec?.let { (it * 1_000_000_000.0).toLong() },
                iso = iso,
                cameraModel = model,
                dateTakenEpochMs = epochMs,
                latitude = latLong?.getOrNull(0),
                longitude = latLong?.getOrNull(1),
            )
        }.getOrDefault(PhotoExifMetadata(cameraModel = Build.MODEL))
    }
}
