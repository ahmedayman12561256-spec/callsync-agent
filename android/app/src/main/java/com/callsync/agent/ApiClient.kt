package com.callsync.agent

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

class ApiException(val statusCode: Int, message: String) : Exception(message)

object ApiClient {

    fun pairDevice(
        serverUrl: String,
        pairingCode: String,
        deviceName: String,
        deviceModel: String,
        androidVersion: String
    ): PairResult {
        val body = JSONObject().apply {
            put("pairing_code", pairingCode.trim())
            put("device_name", deviceName.trim())
            put("device_model", deviceModel)
            put("android_version", androidVersion)
            put("consent_accepted", true)
        }
        val response = request(
            method = "POST",
            url = "${serverUrl.trimEnd('/')}/api/devices/pair",
            body = body,
            token = null
        )
        return PairResult(
            deviceId = response.getInt("device_id"),
            deviceName = response.getString("device_name"),
            deviceToken = response.getString("device_token")
        )
    }

    fun uploadCalls(
        serverUrl: String,
        token: String,
        calls: List<CallRecord>
    ): UploadResult {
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
        val response = request(
            method = "POST",
            url = "${serverUrl.trimEnd('/')}/api/calls",
            body = JSONObject().put("calls", arr),
            token = token
        )
        return UploadResult(
            inserted = response.optInt("inserted", 0),
            duplicates = response.optInt("duplicates", 0)
        )
    }

    fun sendHeartbeat(serverUrl: String, token: String, paused: Boolean) {
        val body = JSONObject().put("sync_status", if (paused) "paused" else "active")
        request(
            method = "POST",
            url = "${serverUrl.trimEnd('/')}/api/devices/heartbeat",
            body = body,
            token = token
        )
    }

    fun unpairDevice(serverUrl: String, token: String) {
        request(
            method = "POST",
            url = "${serverUrl.trimEnd('/')}/api/devices/unpair",
            body = JSONObject(),
            token = token
        )
    }

    private fun request(
        method: String,
        url: String,
        body: JSONObject?,
        token: String?
    ): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 15_000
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

            val json = if (text.isNotBlank()) JSONObject(text) else JSONObject()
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
