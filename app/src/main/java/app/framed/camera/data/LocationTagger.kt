package app.framed.camera.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat

/** Keeps a recent position while the camera is open. Only used when location tags are turned on. */
object LocationTagger {
    private const val MAX_AGE_MS = 10 * 60 * 1000L

    @Volatile private var best: Location? = null
    private var listener: LocationListener? = null

    fun hasPermission(context: Context): Boolean =
        listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION).any {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    /** Latest fix, or null if there is none recent enough to be where the photo was taken. */
    fun current(): Location? = best?.takeIf { System.currentTimeMillis() - it.time < MAX_AGE_MS }

    @SuppressLint("MissingPermission")
    fun start(context: Context) {
        stop(context)
        if (!AppPreferences(context).locationTags || !hasPermission(context)) return
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val next = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val old = best
                if (old == null || location.time - old.time > 30_000 || location.accuracy <= old.accuracy) {
                    best = location
                }
            }
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        listener = next
        listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER).forEach { provider ->
            runCatching {
                manager.getLastKnownLocation(provider)?.let(next::onLocationChanged)
                manager.requestLocationUpdates(provider, 5000L, 10f, next, Looper.getMainLooper())
            }
        }
    }

    fun stop(context: Context) {
        val old = listener ?: return
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        runCatching { manager.removeUpdates(old) }
        listener = null
        if (!AppPreferences(context).locationTags) best = null
    }
}
