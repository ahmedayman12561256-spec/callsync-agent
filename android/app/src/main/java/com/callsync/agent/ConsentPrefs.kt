package com.callsync.agent

import android.content.Context

/**
 * Stores role choice, pairing state, consent status, and Keystore-encrypted device token.
 */
class ConsentPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("callsync_prefs", Context.MODE_PRIVATE)

    var role: String
        get() = prefs.getString(KEY_ROLE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_ROLE, value).apply()

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SERVER_URL, value.trim().trimEnd('/')).apply()

    var deviceId: Int
        get() = prefs.getInt(KEY_DEVICE_ID, -1)
        set(value) = prefs.edit().putInt(KEY_DEVICE_ID, value).apply()

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value).apply()

    var deviceToken: String
        get() = SecureStore.decrypt(prefs.getString(KEY_DEVICE_TOKEN_ENC, null))
        set(value) {
            val encoded = if (value.isBlank()) "" else runCatching { SecureStore.encrypt(value) }.getOrDefault("")
            prefs.edit().putString(KEY_DEVICE_TOKEN_ENC, encoded).apply()
        }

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
        hostUrl: String,
        deviceId: Int,
        deviceName: String,
        deviceToken: String
    ) {
        val encrypted = SecureStore.encrypt(deviceToken)
        prefs.edit()
            .putString(KEY_ROLE, ROLE_AGENT)
            .putString(KEY_SERVER_URL, hostUrl.trim().trimEnd('/'))
            .putInt(KEY_DEVICE_ID, deviceId)
            .putString(KEY_DEVICE_NAME, deviceName)
            .putString(KEY_DEVICE_TOKEN_ENC, encrypted)
            .putBoolean(KEY_CONSENT_ACCEPTED, true)
            .putBoolean(KEY_SYNC_PAUSED, false)
            .putLong(KEY_LAST_CALL_MS, System.currentTimeMillis() - 60_000L)
            .putInt(KEY_TOTAL_SYNCED, 0)
            .putString(KEY_LAST_SYNC_LABEL, "تم الربط بنجاح على الشبكة المحلية")
            .apply()
    }

    fun clearPairing() {
        prefs.edit()
            .remove(KEY_DEVICE_ID)
            .remove(KEY_DEVICE_NAME)
            .remove(KEY_DEVICE_TOKEN_ENC)
            .remove(KEY_CONSENT_ACCEPTED)
            .remove(KEY_SYNC_PAUSED)
            .remove(KEY_LAST_CALL_MS)
            .remove(KEY_LAST_SYNC_LABEL)
            .remove(KEY_TOTAL_SYNCED)
            .remove(KEY_SERVER_URL)
            .putString(KEY_ROLE, "")
            .apply()
    }

    companion object {
        const val ROLE_ADMIN = "admin"
        const val ROLE_AGENT = "agent"

        private const val KEY_ROLE = "app_role"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_DEVICE_TOKEN_ENC = "device_token_enc"
        private const val KEY_CONSENT_ACCEPTED = "consent_accepted"
        private const val KEY_SYNC_PAUSED = "sync_paused"
        private const val KEY_LAST_CALL_MS = "last_call_ms"
        private const val KEY_LAST_SYNC_LABEL = "last_sync_label"
        private const val KEY_TOTAL_SYNCED = "total_synced"
    }
}
