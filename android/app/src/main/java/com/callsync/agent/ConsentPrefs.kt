package com.callsync.agent

import android.content.Context

/**
 * Stores pairing credentials, explicit consent state, and last sync watermark.
 *
 * Production hardening note: encrypt token storage using Android Keystore /
 * EncryptedSharedPreferences before distributing to end users.
 */
class ConsentPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("callsync_prefs", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, "http://10.0.2.2:8000").orEmpty()
        set(value) = prefs.edit().putString(KEY_SERVER_URL, value.trimEnd('/')).apply()

    var deviceId: Int
        get() = prefs.getInt(KEY_DEVICE_ID, -1)
        set(value) = prefs.edit().putInt(KEY_DEVICE_ID, value).apply()

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value).apply()

    var deviceToken: String
        get() = prefs.getString(KEY_DEVICE_TOKEN, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_DEVICE_TOKEN, value).apply()

    var consentAccepted: Boolean
        get() = prefs.getBoolean(KEY_CONSENT_ACCEPTED, false)
        set(value) = prefs.edit().putBoolean(KEY_CONSENT_ACCEPTED, value).apply()

    var syncPaused: Boolean
        get() = prefs.getBoolean(KEY_SYNC_PAUSED, false)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_PAUSED, value).apply()

    var lastCallEpochMs: Long
        get() = prefs.getLong(KEY_LAST_CALL_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_CALL_MS, value).apply()

    var lastSyncLabel: String
        get() = prefs.getString(KEY_LAST_SYNC_LABEL, "لم تتم مزامنة بعد").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_SYNC_LABEL, value).apply()

    var totalSyncedCount: Int
        get() = prefs.getInt(KEY_TOTAL_SYNCED, 0)
        set(value) = prefs.edit().putInt(KEY_TOTAL_SYNCED, value).apply()

    val isPaired: Boolean
        get() = consentAccepted && deviceToken.isNotBlank() && serverUrl.isNotBlank()

    fun savePairing(
        serverUrl: String,
        deviceId: Int,
        deviceName: String,
        deviceToken: String
    ) {
        prefs.edit()
            .putString(KEY_SERVER_URL, serverUrl.trimEnd('/'))
            .putInt(KEY_DEVICE_ID, deviceId)
            .putString(KEY_DEVICE_NAME, deviceName)
            .putString(KEY_DEVICE_TOKEN, deviceToken)
            .putBoolean(KEY_CONSENT_ACCEPTED, true)
            .putBoolean(KEY_SYNC_PAUSED, false)
            // Start syncing calls from the time consent was granted (avoid grabbing old history unexpectedly).
            .putLong(KEY_LAST_CALL_MS, System.currentTimeMillis() - 60_000L)
            .putInt(KEY_TOTAL_SYNCED, 0)
            .putString(KEY_LAST_SYNC_LABEL, "تم الربط الآن")
            .apply()
    }

    fun clearPairing() {
        val preservedUrl = serverUrl
        prefs.edit().clear().putString(KEY_SERVER_URL, preservedUrl).apply()
    }

    private companion object {
        const val KEY_SERVER_URL = "server_url"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_DEVICE_TOKEN = "device_token"
        const val KEY_CONSENT_ACCEPTED = "consent_accepted"
        const val KEY_SYNC_PAUSED = "sync_paused"
        const val KEY_LAST_CALL_MS = "last_call_ms"
        const val KEY_LAST_SYNC_LABEL = "last_sync_label"
        const val KEY_TOTAL_SYNCED = "total_synced"
    }
}
