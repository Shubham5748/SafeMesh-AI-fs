package com.safemesh.ai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.safemesh.ai.MainActivity
import com.safemesh.ai.R
import com.safemesh.ai.SafeMeshApplication
import com.safemesh.ai.data.ble.BleRelayManager
import com.safemesh.ai.data.local.PreferencesManager
import com.safemesh.ai.data.location.LocationService
import com.safemesh.ai.data.model.LocationData
import com.safemesh.ai.data.repository.EmergencyRepository
import com.safemesh.ai.data.sensor.FallDetectionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * SafeMesh AI Foreground Service
 *
 * Keeps fall detection and BLE mesh scanning alive when:
 * - The app screen is off
 * - The user has navigated away from the Safety screen
 * - The app is in the background
 *
 * Shows a persistent notification so the user knows protection is active.
 * Does NOT require the app to be open to detect falls or receive BLE SOS.
 */
class SafeMeshForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "safemesh_protection"
        const val NOTIFICATION_ID = 1001
        const val TAG = "SafeMeshService"

        fun start(context: Context) {
            val intent = Intent(context, SafeMeshForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SafeMeshForegroundService::class.java))
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var fallDetectionManager: FallDetectionManager
    private lateinit var bleRelayManager: BleRelayManager
    private lateinit var repository: EmergencyRepository

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "SafeMesh Foreground Service created")
        createNotificationChannel()

        val preferencesManager = PreferencesManager(applicationContext)
        val locationService = LocationService(applicationContext)
        repository = EmergencyRepository(preferencesManager, locationService)

        // Fall detection in background — triggers dispatch if fall detected
        fallDetectionManager = FallDetectionManager(
            context = applicationContext,
            scope = serviceScope,
            onFallDetected = { reason ->
                Log.i(TAG, "Fall detected in background: $reason")
                handleEmergency(reason)
            }
        )

        // Shared BLE mesh scanning in background — relay SOS packets and dispatch if app is in background
        val app = application as SafeMeshApplication
        bleRelayManager = app.bleRelayManager
        serviceScope.launch {
            bleRelayManager.incomingSosPackets.collect { packet ->
                if (!app.isUiActive) {
                    Log.i(TAG, "BLE SOS received in background: hop=${packet.hopCount}")
                    handleEmergency("BLE Mesh SOS (Hop ${packet.hopCount})")
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        // Start fall detection
        try {
            fallDetectionManager.startMonitoring()
        } catch (e: Exception) {
            Log.w(TAG, "Fall detection could not start: ${e.message}")
        }

        // Start BLE scanning (will silently skip if permissions not granted)
        try {
            bleRelayManager.startScanning()
        } catch (e: Exception) {
            Log.w(TAG, "BLE scan could not start in background: ${e.message}")
        }

        Log.i(TAG, "SafeMesh protection active in background")
        return START_STICKY  // Restart automatically if killed by OS
    }

    override fun onDestroy() {
        super.onDestroy()
        fallDetectionManager.stopMonitoring()
        serviceScope.cancel()
        Log.i(TAG, "SafeMesh Foreground Service stopped")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun handleEmergency(reason: String) {
        serviceScope.launch {
            try {
                // Get location
                val locationResult = repository.getLocation()
                val location: LocationData? = locationResult.getOrNull()

                // Dispatch to backend
                val result = repository.dispatchEmergency(reason = reason, location = location)
                result.fold(
                    onSuccess = {
                        Log.i(TAG, "Background emergency dispatched: SMS=${it.smsSent}, Calls=${it.callsSent}")
                        updateNotification("SOS Dispatched! SMS=${it.smsSent} Sent")
                    },
                    onFailure = { error ->
                        Log.w(TAG, "Background dispatch failed: ${error.message}. Trying BLE relay.")
                        // Fallback: broadcast via BLE mesh
                        try {
                            val packet = com.safemesh.ai.data.ble.SosPacket.create(
                                hasGps = location != null,
                                latitude = location?.latitude,
                                longitude = location?.longitude
                            )
                            bleRelayManager.startSosAdvertise(packet)
                            updateNotification("No internet — SOS via BLE mesh")
                        } catch (e: Exception) {
                            Log.e(TAG, "BLE relay also failed: ${e.message}")
                        }
                    }
                )
            } catch (e: Exception) {
                Log.e(TAG, "Emergency handling failed: ${e.message}")
            }
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SafeMesh AI — Protected")
            .setContentText("Fall detection & BLE mesh active. Tap to open.")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SafeMesh AI — SOS Alert")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .build()
        nm.notify(NOTIFICATION_ID, notification)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SafeMesh Protection",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps fall detection and BLE mesh active in background"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }
}
