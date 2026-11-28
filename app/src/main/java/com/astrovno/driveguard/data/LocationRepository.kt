package com.astrovno.driveguard.data
import com.astrovno.driveguard.core.L10n

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.*
import android.os.*
import androidx.core.content.ContextCompat
import com.astrovno.driveguard.domain.*
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton class LocationRepository @Inject constructor(@ApplicationContext private val context: Context) {
    private val manager = context.getSystemService(LocationManager::class.java)
    fun permitted() = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun enabled() = manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
    fun fixes() = callbackFlow {
        if(!permitted()) { close(SecurityException(L10n.text("Нет разрешения на точную геолокацию"))); return@callbackFlow }
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                trySend(Fix(location.latitude, location.longitude, if(location.hasSpeed() && (!location.hasSpeedAccuracy() || location.speedAccuracyMetersPerSecond <= 5f)) location.speed else null,
                    location.accuracy, if(location.hasBearing()) location.bearing else null, location.elapsedRealtimeNanos, location.time))
            }
            override fun onProviderDisabled(provider: String) { /* service timer publishes disabled state */ }
            override fun onProviderEnabled(provider: String) {}
            @Deprecated("Legacy Android callback") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        try { manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper()) }
        catch(e: SecurityException) { close(e) }
        awaitClose { manager.removeUpdates(listener) }
    }
}
