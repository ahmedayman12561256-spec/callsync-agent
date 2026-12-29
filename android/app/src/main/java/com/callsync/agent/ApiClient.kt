package com.callsync.agent

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class PairResult(
    val deviceId: Int,
    val deviceName: String,
    val deviceToken: String
)

data class UploadResult(
    val inserted: Int,
    val duplicates: Int
)

data class PairingCodeResult(
    val id: Int,
    val code: String,
    val label: String,
    val expiresAt: String
)

data class AdminStats(
    val totalCalls: Int,
    val incomingCalls: Int,
    val outgoingCalls: Int,
    val missedAndRejected: Int,
    val activeDevices: Int,
    val totalDurationSeconds: Int
)

data class DeviceInfo(
    val id: Int,
    val name: String,
    val model: String,
    val syncStatus: String,
    val callCount: Int,
    val consentAt: String,
    val lastSeenAt: String,
    val revokedAt: String?
)

data class CallLogEntry(
    val id: Int,
    val deviceName: String,
    val phoneNumber: String,
    val contactName: String?,
    val direction: String,
    val durationSeconds: Int,
    val startedAt: String
)

class ApiException(val statusCode: Int, message: String) : Exception(message)

/**
 * Peer-to-peer REST client talking directly to the Admin phone on the same
 * Wi-Fi / Hotspot network. Strictly blocks cleartext HTTP to public internet hosts.
 */
object ApiClient {

    fun normalizeLanUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            val withPort = if (trimmed.contains(":")) trimmed else "$trimmed:${LocalServerService.DEFAULT_PORT}"
            "http://$withPort"
        }
        val uri = runCatching { Uri.parse(withScheme) }.getOrNull()
            ?: throw ApiException(0, "العنوان غير صالح.")
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        if (host.isBlank() || (scheme != "http" && scheme != "https")) {
            throw ApiException(0, "أدخل عنوان جهاز المشرف (مثال: 192.168.43.1:8765).")
        }
        if (scheme == "http" && !NetworkUtils.isPrivateLanIp(host)) {
            throw ApiException(0, "يُسمح فقط بالاتصال بأجهزة نفس شبكة الواي فاي أو نقطة الاتصال.")
        }
        return withScheme
    }

    fun pairDevice(
        hostUrl: String,
        pairingCode: String,
        deviceName: String,
        deviceModel: String,
        androidVersion: String
    ): PairResult {
        val base = normalizeLanUrl(hostUrl)
        val body = JSONObject().apply {
            put("pairing_code", pairingCode.filter { it.isDigit() })
            put("device_name", deviceName.trim())
            put("device_model", deviceModel)
            put("android_version", androidVersion)
            put("consent_accepted", true)
        }
        val response = request("POST", "$base/api/devices/pair", body, null)
        return PairResult(
            deviceId = response.getInt("device_id"),
            deviceName = response.getString("device_name"),
            deviceToken = response.getString("device_token")
        )
    }

    fun uploadCalls(
        hostUrl: String,
        token: String,
        calls: List<CallRecord>
    ): UploadResult {
        val base = normalizeLanUrl(hostUrl)
        val arr = JSONArray()
        for (c in calls) {
            arr.put(
                JSONObject().apply {
                    put("external_id", c.externalId)
                    put("phone_number", c.phoneNumber)
                    if (!c.contactName.isNullOrBlank()) {
                        put("contact_name", c.contactName)
                    }
                    put("direction", c.direction)
                    put("duration_seconds", c.durationSeconds)
                    put("started_at", c.startedAtIso)
                }
            )
        }
        val response = request("POST", "$base/api/calls", JSONObject().put("calls", arr), token)
        return UploadResult(
            inserted = response.optInt("inserted", 0),
            duplicates = response.optInt("duplicates", 0)
        )
    }

    fun sendHeartbeat(hostUrl: String, token: String, paused: Boolean) {
        val base = normalizeLanUrl(hostUrl)
        val body = JSONObject().put("sync_status", if (paused) "paused" else "active")
        request("POST", "$base/api/devices/heartbeat", body, token)
    }

    fun unpairDevice(hostUrl: String, token: String) {
        val base = normalizeLanUrl(hostUrl)
        request("POST", "$base/api/devices/unpair", JSONObject(), token)
    }

    private fun request(
        method: String,
        url: String,
        body: JSONObject?,
        token: String?
    ): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 7_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (!token.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (body != null) {
                doOutput = true
            }
        }

        try {
            if (body != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(body.toString())
                    writer.flush()
                }
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader ->
                    reader.readText()
                }
            }.orEmpty()

            val json = if (text.isNotBlank()) runCatching { JSONObject(text) }.getOrDefault(JSONObject()) else JSONObject()
            if (code !in 200..299) {
                val detail = json.optString("detail", "فشل الطلب (رمز $code)")
                throw ApiException(code, detail)
            }
            return json
        } finally {
            conn.disconnect()
        }
    }
}
