package app.framed.camera.ui.library

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import app.framed.camera.data.PhotoProject
import app.framed.camera.data.PhotoRepository
import app.framed.camera.data.PhotoSource
import app.framed.camera.finishing.PrintBorderComposer
import app.framed.camera.gl.OffscreenFilmRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

enum class LibraryFilter(val label: String) {
    ALL("All"), FAVOURITES("Favourites"), IMPORTED("Imported"), RAW("RAW"),
}

/** Android share sheets become unreliable with very large selections. */
const val MAX_SHARE = 20

/** One GPU render at a time: the renderer shares a single EGL display. */
private val renderLock = Mutex()

/** Screen-sized preview with the photo's look and crop applied. */
suspend fun renderViewerImage(project: PhotoProject, maxEdge: Int = 2048): Bitmap = renderLock.withLock {
    val source = withContext(Dispatchers.IO) {
        PhotoSource(File(project.originalPath), project.exif.mirrorHorizontal).preview(maxEdge)
    }
    OffscreenFilmRenderer.renderToBitmap(source, project.recipe, maxEdge)
        .also { if (it !== source) source.recycle() }
}

/** Lives in the ViewModel, so it survives a trip to the editor and back. */
class LibraryState(
    private val context: Context,
    private val repo: PhotoRepository,
    private val scope: CoroutineScope,
) {
    private val prefs = context.getSharedPreferences("framed_library", Context.MODE_PRIVATE)

    val grid = LazyGridState()
    var filter by mutableStateOf(LibraryFilter.ALL)
    var viewerId by mutableStateOf<String?>(null)
    var openBurst by mutableStateOf<String?>(null)
    var selected by mutableStateOf(emptySet<String>())
    var columns by mutableIntStateOf(prefs.getInt("columns", 3))
        private set
    var favourites by mutableStateOf(prefs.getStringSet("favourites", emptySet()).orEmpty().toSet())
        private set
    var progress by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    var shareIntent by mutableStateOf<Intent?>(null)
    private var job: Job? = null

    fun toggleColumns() {
        columns = if (columns == 3) 5 else 3
        prefs.edit().putInt("columns", columns).apply()
    }

    fun toggleSelected(id: String) {
        selected = if (id in selected) selected - id else selected + id
    }

    fun setFavourite(ids: Set<String>, favourite: Boolean) {
        favourites = if (favourite) favourites + ids else favourites - ids
        prefs.edit().putStringSet("favourites", favourites).apply()
    }

    fun delete(ids: Set<String>) {
        scope.launch {
            ids.forEach { repo.deleteProject(it) }
            setFavourite(ids, false)
            selected = emptySet()
        }
    }

    fun cancel() {
        job?.cancel()
    }

    fun saveToGallery(projects: List<PhotoProject>) = export(projects, "Saving") { project, bitmap, _ ->
        PrintBorderComposer.saveToGallery(context, bitmap, project.exif).getOrThrow()
    }

    fun share(projects: List<PhotoProject>) {
        if (projects.size > MAX_SHARE) {
            message = "Share up to $MAX_SHARE photos at a time"
            return
        }
        val uris = ArrayList<android.net.Uri>()
        export(projects, "Preparing", onDone = {
            val send = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/jpeg"
                if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0])
                else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                clipData = ClipData.newRawUri(null, uris[0]).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            shareIntent = Intent.createChooser(send, "Share photos")
        }) { project, bitmap, index ->
            withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "exports").apply { mkdirs() }
                val file = File(dir, "AIRPIC_${System.currentTimeMillis()}_$index.jpg")
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 96, it)) }
                uris.add(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file))
            }
        }
    }

    private fun export(
        projects: List<PhotoProject>,
        verb: String,
        onDone: (() -> Unit)? = null,
        write: suspend (PhotoProject, Bitmap, Int) -> Unit,
    ) {
        if (projects.isEmpty() || job?.isActive == true) return
        message = null
        job = scope.launch {
            var done = 0
            var failed = 0
            try {
                projects.forEachIndexed { index, project ->
                    progress = "$verb ${index + 1} of ${projects.size}"
                    try {
                        val bitmap = renderLock.withLock { OffscreenFilmRenderer.renderPrint(project, project.recipe) }
                        try {
                            write(project, bitmap, index)
                        } finally {
                            bitmap.recycle()
                        }
                        done++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) { // Includes running out of memory on very large photos.
                        failed++
                    }
                }
                if (onDone != null && done > 0) onDone() else if (onDone == null) {
                    message = "Saved $done to Pictures/AirPic" + if (failed > 0) " · $failed failed" else ""
                    selected = emptySet()
                }
                if (onDone != null && done == 0) message = "Couldn't prepare the photos"
            } finally {
                progress = null
            }
        }
    }
}
