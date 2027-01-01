package app.framed.camera

import kotlinx.coroutines.flow.conflate
import app.framed.camera.data.Gallery
import kotlinx.coroutines.launch
import android.app.Application
import androidx.room.Room
import app.framed.camera.data.AppPreferences
import app.framed.camera.data.FramedDatabase
import app.framed.camera.data.PhotoRepository

class FramedApplication : Application() {

    lateinit var database: FramedDatabase
        private set

    lateinit var photoRepository: PhotoRepository
        private set

    lateinit var preferences: AppPreferences
        private set

    override fun onCreate() {
        super.onCreate()
        preferences = AppPreferences(this)
        database = Room.databaseBuilder(
            applicationContext,
            FramedDatabase::class.java,
            "framed_library.db",
        ).build()
        photoRepository = PhotoRepository(applicationContext, database.photoProjectDao())
        clearOldTempFiles()
        Gallery.load(this)
        val startedAt = System.currentTimeMillis()
        val prefs = getSharedPreferences("airpic_gallery", MODE_PRIVATE)
        if (!prefs.contains("moved_at")) prefs.edit().putLong("moved_at", startedAt).apply()
        val movedAt = prefs.getLong("moved_at", startedAt)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { photoRepository.removeAutoLooks() }
            runCatching { photoRepository.useFullSize() }
            runCatching { photoRepository.clearOldImports(movedAt, startedAt) }
            photoRepository.changes().conflate().collect {
                runCatching { photoRepository.publishToGallery(movedAt) }
            }
        }
    }

    /** Shared copies pile up in the cache. Keep recent ones: the receiving app may still be reading. */
    private fun clearOldTempFiles() {
        Thread {
            val now = System.currentTimeMillis()
            fun clear(folder: String, maxAgeMs: Long) {
                java.io.File(cacheDir, folder).listFiles()?.forEach {
                    if (now - it.lastModified() > maxAgeMs) it.delete()
                }
            }
            runCatching {
                clear("exports", 60 * 60 * 1000L)
                clear("videos", 24 * 60 * 60 * 1000L)
            }
        }.start()
    }
}
