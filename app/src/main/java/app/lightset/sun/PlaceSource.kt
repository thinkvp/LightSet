package app.lightset.sun

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.Instant
import java.util.Locale
import kotlin.coroutines.resume

/** A place to work out the sun for, with a [name] from the geocoder if it had one. */
data class Place(val lat: Double, val lon: Double, val name: String?, val time: Long) {
    val label: String
        get() = name ?: "%.3f°%s %.3f°%s".format(
            Locale.US, kotlin.math.abs(lat), if (lat >= 0) "N" else "S", kotlin.math.abs(lon), if (lon >= 0) "E" else "W",
        )

    fun distanceKm(lat2: Double, lon2: Double): Double {
        val out = FloatArray(1)
        Location.distanceBetween(lat, lon, lat2, lon2, out)
        return out[0] / 1000.0
    }
}

/**
 * The phone's approximate location, which is plenty for sun times and a forecast. The
 * last place and forecast are kept, so the tab still works with no signal on location.
 */
class PlaceSource(private val context: Context) {
    private val prefs = context.getSharedPreferences("sun", Context.MODE_PRIVATE)
    private val forecastFile = File(context.filesDir, "sun_forecast.json")
    private val lm = context.getSystemService(LocationManager::class.java)

    fun hasPermission(): Boolean = listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    /** Precise location allowed (on Android 12+ the user can grant only approximate, which is blurred to a few km). */
    fun hasPrecise(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun locationOn(): Boolean = lm != null && LocationManagerCompat.isLocationEnabled(lm)

    fun saved(): Place? {
        if (!prefs.contains(KEY_LAT)) return null
        return Place(
            lat = prefs.getFloat(KEY_LAT, 0f).toDouble(),
            lon = prefs.getFloat(KEY_LON, 0f).toDouble(),
            name = prefs.getString(KEY_NAME, null),
            time = prefs.getLong(KEY_TIME, 0),
        )
    }

    private fun save(p: Place) {
        prefs.edit().putFloat(KEY_LAT, p.lat.toFloat()).putFloat(KEY_LON, p.lon.toFloat())
            .putString(KEY_NAME, p.name).putLong(KEY_TIME, p.time).apply()
    }

    /**
     * Where the phone is now: a recent fix if there is one, or a fresh one. With [precise]
     * (and permission for it), a GPS fix unless there's a very recent accurate one. Keeps the
     * saved name when it hasn't moved far, so the geocoder is only asked when it has. Null if
     * there's no permission or no fix.
     */
    suspend fun locate(precise: Boolean = false): Place? {
        if (!hasPermission() || lm == null) return null
        val loc = (if (precise && hasPrecise()) preciseFix() else recent() ?: fresh(QUICK)) ?: return null
        val old = saved()
        val name = if (old?.name != null && old.distanceKm(loc.latitude, loc.longitude) < 1.0) old.name
        else placeName(loc.latitude, loc.longitude)
        return Place(loc.latitude, loc.longitude, name, System.currentTimeMillis()).also(::save)
    }

    /**
     * A fix good to a few metres: a last-known one from the past half minute if it's that
     * accurate, else a new one from GPS. Indoors GPS may not get one, so then the usual way.
     */
    private suspend fun preciseFix(): Location? =
        recent(maxAgeMs = 30_000, maxAccuracyM = 25f) ?: fresh(PRECISE, timeoutMs = 25_000) ?: recent() ?: fresh(QUICK)

    /** The newest last-known fix from any provider, if it's recent enough (and accurate enough, if asked). */
    private fun recent(maxAgeMs: Long = 10 * 60_000, maxAccuracyM: Float? = null): Location? = try {
        lm!!.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }
            .filter { maxAccuracyM == null || (it.hasAccuracy() && it.accuracy <= maxAccuracyM) }
            .maxByOrNull { it.time }
            ?.takeIf { System.currentTimeMillis() - it.time < maxAgeMs }
    } catch (e: SecurityException) {
        null
    }

    /** A new fix from the first of [providers] that's on. */
    private suspend fun fresh(providers: List<String>, timeoutMs: Long = 20_000): Location? {
        val enabled = try { lm!!.getProviders(true) } catch (e: SecurityException) { return null }
        val provider = providers.firstOrNull { it in enabled } ?: return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val cancel = CancellationSignal()
                cont.invokeOnCancellation { cancel.cancel() }
                try {
                    LocationManagerCompat.getCurrentLocation(lm!!, provider, cancel, ContextCompat.getMainExecutor(context)) {
                        if (cont.isActive) cont.resume(it)
                    }
                } catch (e: SecurityException) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    /** The town or suburb, from the platform geocoder (needs a connection). */
    suspend fun placeName(lat: Double, lon: Double): String? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context)
        val address: Address? = withTimeoutOrNull(10_000) {
            if (Build.VERSION.SDK_INT >= 33) {
                suspendCancellableCoroutine { cont ->
                    geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) {
                            if (cont.isActive) cont.resume(addresses.firstOrNull())
                        }

                        override fun onError(errorMessage: String?) {
                            if (cont.isActive) cont.resume(null)
                        }
                    })
                }
            } else {
                withContext(Dispatchers.IO) {
                    @Suppress("DEPRECATION")
                    runCatching { geocoder.getFromLocation(lat, lon, 1)?.firstOrNull() }.getOrNull()
                }
            }
        }
        return address?.let { it.subLocality ?: it.locality ?: it.subAdminArea ?: it.adminArea }
    }

    /** A place by name or address, from the platform geocoder (needs a connection). */
    suspend fun search(query: String): Place? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context)
        val address: Address? = withTimeoutOrNull(10_000) {
            if (Build.VERSION.SDK_INT >= 33) {
                suspendCancellableCoroutine { cont ->
                    geocoder.getFromLocationName(query, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) {
                            if (cont.isActive) cont.resume(addresses.firstOrNull())
                        }

                        override fun onError(errorMessage: String?) {
                            if (cont.isActive) cont.resume(null)
                        }
                    })
                }
            } else {
                withContext(Dispatchers.IO) {
                    @Suppress("DEPRECATION")
                    runCatching { geocoder.getFromLocationName(query, 1)?.firstOrNull() }.getOrNull()
                }
            }
        }
        val a = address ?: return null
        val name = a.featureName?.takeIf { it != a.subThoroughfare } ?: a.subLocality ?: a.locality ?: query
        return Place(a.latitude, a.longitude, name, System.currentTimeMillis())
    }

    fun savedForecast(): Forecast? = runCatching {
        val text = forecastFile.readText()
        val fetched = text.substringBefore('\n').toLong()
        OpenMeteo.parse(text.substringAfter('\n'), Instant.ofEpochMilli(fetched))
    }.getOrNull()

    fun saveForecast(f: Forecast) {
        runCatching { forecastFile.writeText("${f.fetchedAt.toEpochMilli()}\n${f.json}") }
    }

    private companion object {
        const val FUSED = "fused"
        /** Quick and good enough for sun times: Wi-Fi and cell towers first. */
        val QUICK = listOf(LocationManager.NETWORK_PROVIDER, FUSED, LocationManager.GPS_PROVIDER)
        /** For putting the phone on the map: satellites first. */
        val PRECISE = listOf(LocationManager.GPS_PROVIDER, FUSED)
        const val KEY_LAT = "lat"
        const val KEY_LON = "lon"
        const val KEY_NAME = "name"
        const val KEY_TIME = "time"
    }
}
