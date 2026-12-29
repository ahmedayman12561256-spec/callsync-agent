package com.callsync.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Visible Foreground Service that syncs call metadata ONLY after explicit user consent.
 * Always displays a persistent Arabic notification with Pause/Resume and Sync Now actions.
 */
class CallSyncService : Service() {

    private lateinit var prefs: ConsentPrefs
    private lateinit var telephonyManager: TelephonyManager
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var telephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null
    private var wasInCall = false

    override fun onCreate() {
        super.onCreate()
        prefs = ConsentPrefs(this)
        telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!prefs.isPaired) {
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_PAUSE -> {
                prefs.syncPaused = true
                startForeground(NOTIFICATION_ID, buildNotification())
                registerCallListener()
                notifyHeartbeatAsync(paused = true)
            }
            ACTION_RESUME -> {
                prefs.syncPaused = false
                startForeground(NOTIFICATION_ID, buildNotification())
                registerCallListener()
                notifyHeartbeatAsync(paused = false)
                syncNowAsync()
            }
            ACTION_SYNC_NOW -> {
                startForeground(NOTIFICATION_ID, buildNotification())
                registerCallListener()
                syncNowAsync()
            }
            ACTION_STOP -> {
                unregisterCallListener()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForeground(NOTIFICATION_ID, buildNotification())
                registerCallListener()
                if (!prefs.syncPaused) {
                    syncNowAsync()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterCallListener()
        executor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun hasPhoneStatePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasCallLogPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) ==
            PackageManager.PERMISSION_GRANTED

    private fun registerCallListener() {
        if (!hasPhoneStatePermission()) return
        if (telephonyCallback != null || legacyListener != null) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    handleCallState(state)
                }
            }
            telephonyCallback = cb
            telephonyManager.registerTelephonyCallback(mainExecutor, cb)
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    handleCallState(state)
                }
            }
            legacyListener = listener
            @Suppress("DEPRECATION")
            telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        }
    }

    private fun unregisterCallListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (telephonyCallback as? TelephonyCallback)?.let {
                telephonyManager.unregisterTelephonyCallback(it)
            }
            telephonyCallback = null
        } else {
            @Suppress("DEPRECATION")
            legacyListener?.let {
                telephonyManager.listen(it, PhoneStateListener.LISTEN_NONE)
            }
            legacyListener = null
        }
    }

    private fun handleCallState(state: Int) {
        if (state == TelephonyManager.CALL_STATE_RINGING || state == TelephonyManager.CALL_STATE_OFFHOOK) {
            wasInCall = true
        } else if (state == TelephonyManager.CALL_STATE_IDLE && wasInCall) {
            wasInCall = false
            if (!prefs.syncPaused && prefs.isPaired) {
                // Delay briefly so Android commits the finished call row to CallLog.
                mainHandler.postDelayed({ syncNowAsync() }, 2500L)
            }
        }
    }

    private fun notifyHeartbeatAsync(paused: Boolean) {
        executor.execute {
            runCatching {
                ApiClient.sendHeartbeat(prefs.serverUrl, prefs.deviceToken, paused)
            }
            broadcastStatusUpdate()
        }
    }

    private fun syncNowAsync() {
        if (prefs.syncPaused || !prefs.isPaired || !hasCallLogPermission()) return

        executor.execute {
            try {
                val calls = CallLogReader.readSince(this, prefs.lastCallEpochMs)
                if (calls.isEmpty()) {
                    ApiClient.sendHeartbeat(prefs.serverUrl, prefs.deviceToken, paused = false)
                    prefs.lastSyncLabel = "آخر فحص: ${nowLabel()} (لا توجد مكالمات جديدة)"
                    broadcastStatusUpdate()
                    return@execute
                }

                val result = ApiClient.uploadCalls(prefs.serverUrl, prefs.deviceToken, calls)
                val maxTimestamp = calls.maxOf { it.startedAtMs }
                prefs.lastCallEpochMs = maxTimestamp
                prefs.totalSyncedCount = prefs.totalSyncedCount + result.inserted
                prefs.lastSyncLabel = "آخر مزامنة: ${nowLabel()} (+${result.inserted})"
                updateNotification()
            } catch (ex: ApiException) {
                if (ex.statusCode == 401) {
                    // Device was revoked from the admin dashboard: clear local pairing immediately.
                    prefs.clearPairing()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    prefs.lastSyncLabel = "تعذرت المزامنة: ${ex.message}"
                }
            } catch (_: Exception) {
                prefs.lastSyncLabel = "تعذّر الاتصال بالخادم — سيعاد المحاولة عند المكالمة القادمة"
            } finally {
                broadcastStatusUpdate()
            }
        }
    }

    private fun nowLabel(): String {
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
    }

    private fun broadcastStatusUpdate() {
        sendBroadcast(Intent(ACTION_STATUS_UPDATED).setPackage(packageName))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_text_active)
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val toggleAction = if (prefs.syncPaused) ACTION_RESUME else ACTION_PAUSE
        val toggleLabel = if (prefs.syncPaused) getString(R.string.btn_resume) else getString(R.string.btn_pause)
        val toggleIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CallSyncService::class.java).setAction(toggleAction),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val syncIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, CallSyncService::class.java).setAction(ACTION_SYNC_NOW),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = if (prefs.syncPaused) {
            getString(R.string.notif_title_paused)
        } else {
            getString(R.string.notif_title_active)
        }
        val text = if (prefs.syncPaused) {
            getString(R.string.notif_text_paused)
        } else {
            getString(R.string.notif_text_active)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_phone_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, toggleLabel, toggleIntent)
            .addAction(0, getString(R.string.btn_sync_now), syncIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "callsync_status"
        const val NOTIFICATION_ID = 1001
        const val ACTION_SYNC_NOW = "com.callsync.agent.ACTION_SYNC_NOW"
        const val ACTION_PAUSE = "com.callsync.agent.ACTION_PAUSE"
        const val ACTION_RESUME = "com.callsync.agent.ACTION_RESUME"
        const val ACTION_STOP = "com.callsync.agent.ACTION_STOP"
        const val ACTION_STATUS_UPDATED = "com.callsync.agent.STATUS_UPDATED"

        fun start(context: Context, action: String? = null) {
            val intent = Intent(context, CallSyncService::class.java).apply {
                this.action = action
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CallSyncService::class.java))
        }
    }
}
