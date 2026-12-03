package com.agendagps.app

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices

object GeofenceManager {
    private const val TAG = "AgendaGeofence"
    private const val RADIUS_METERS = 150f

    fun hasLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    private fun hasPreciseLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    fun hasBackgroundPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            941,
            Intent(context, GeofenceReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun sync(context: Context, events: List<EventEntity>) {
        if (!hasPreciseLocationPermission(context) || !hasBackgroundPermission(context)) return

        val geofences = events.asSequence()
            .filter { it.latitude != null && it.longitude != null }
            .take(100)
            .map { event ->
                Geofence.Builder()
                    .setRequestId(event.id.toString())
                    .setCircularRegion(event.latitude!!, event.longitude!!, RADIUS_METERS)
                    .setExpirationDuration(Geofence.NEVER_EXPIRE)
                    .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
                    .setLoiteringDelay(0)
                    .build()
            }
            .toList()

        val client = LocationServices.getGeofencingClient(context)
        if (geofences.isEmpty()) {
            client.removeGeofences(pendingIntent(context))
            return
        }

        val request = GeofencingRequest.Builder()
            .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
            .addGeofences(geofences)
            .build()
        try {
            client.removeGeofences(pendingIntent(context))
                .addOnSuccessListener {
                    client.addGeofences(request, pendingIntent(context))
                        .addOnFailureListener { error ->
                            Log.e(TAG, "No se pudieron registrar las geocercas", error)
                        }
                }
                .addOnFailureListener { error ->
                    Log.e(TAG, "No se pudieron actualizar las geocercas", error)
                }
        } catch (error: SecurityException) {
            Log.e(TAG, "Permisos insuficientes para geocercas", error)
        }
    }
}
