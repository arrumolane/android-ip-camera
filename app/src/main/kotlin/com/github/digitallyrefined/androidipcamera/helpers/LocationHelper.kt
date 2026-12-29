package com.github.digitallyrefined.androidipcamera.helpers

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * The phone's own GPS position, read through the AOSP LocationManager so it works without
 * Google Play Services. The StreamingService starts it (that service declares the "location"
 * foreground type, so updates keep coming while the screen is off), and the web page reads
 * it at /location to draw the bike on a map. Anti-theft tracking, nothing is sent anywhere.
 */
internal object LocationHelper {
    private var manager: LocationManager? = null
    private var listener: LocationListener? = null

    @Volatile private var last: Location? = null
    @Volatile private var updatedMs: Long = 0L

    @Synchronized
    fun start(context: Context) {
        if (listener != null) return
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return
        val mgr = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val appCtx = context.applicationContext
        val l = LocationListener { loc ->
            last = loc
            updatedMs = System.currentTimeMillis()
            try { ParkGuard.onLocation(appCtx, loc, updatedMs) } catch (_: Exception) {}
        }
        manager = mgr
        listener = l
        try {
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            for (p in providers) {
                if (!mgr.isProviderEnabled(p)) continue
                mgr.getLastKnownLocation(p)?.let { seed ->
                    if (last == null || seed.time > (last?.time ?: 0L)) {
                        last = seed
                        if (updatedMs == 0L) updatedMs = System.currentTimeMillis()
                    }
                }
                mgr.requestLocationUpdates(p, 3000L, 0f, l, Looper.getMainLooper())
            }
        } catch (_: SecurityException) {
        }
    }

    @Synchronized
    fun stop() {
        try { listener?.let { manager?.removeUpdates(it) } } catch (_: Exception) {}
        listener = null
        manager = null
    }

    fun json(): String {
        val out = JSONObject()
        val loc = last
        if (loc != null) {
            out.put("fix", true)
            out.put("lat", loc.latitude)
            out.put("lon", loc.longitude)
            out.put("acc", loc.accuracy.toDouble())
            if (loc.hasSpeed()) out.put("speed", loc.speed.toDouble())
            out.put("age", (System.currentTimeMillis() - updatedMs) / 1000)
        } else {
            out.put("fix", false)
        }
        return out.toString()
    }
}
