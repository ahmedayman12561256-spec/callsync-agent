package com.callsync.agent

import android.content.Context
import android.provider.CallLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class CallRecord(
    val externalId: String,
    val phoneNumber: String,
    val contactName: String?,
    val direction: String,
    val durationSeconds: Int,
    val startedAtIso: String,
    val startedAtMs: Long
)

object CallLogReader {

    private fun toUtcIso(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(epochMs))
    }

    private fun mapDirection(callType: Int): String {
        return when (callType) {
            CallLog.Calls.INCOMING_TYPE -> "incoming"
            CallLog.Calls.OUTGOING_TYPE -> "outgoing"
            CallLog.Calls.MISSED_TYPE -> "missed"
            CallLog.Calls.REJECTED_TYPE, CallLog.Calls.BLOCKED_TYPE -> "rejected"
            else -> "incoming"
        }
    }

    fun readSince(context: Context, sinceEpochMs: Long, limit: Int = 100): List<CallRecord> {
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DURATION,
            CallLog.Calls.DATE
        )
        val selection = "${CallLog.Calls.DATE} > ?"
        val selectionArgs = arrayOf(sinceEpochMs.toString())
        val sortOrder = "${CallLog.Calls.DATE} ASC"

        val results = mutableListOf<CallRecord>()
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            sortOrder
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(CallLog.Calls._ID)
            val numIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
            val nameIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME)
            val typeIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.TYPE)
            val durIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.DURATION)
            val dateIdx = cursor.getColumnIndexOrThrow(CallLog.Calls.DATE)

            while (cursor.moveToNext() && results.size < limit) {
                val id = cursor.getLong(idIdx)
                val number = cursor.getString(numIdx)?.takeIf { it.isNotBlank() } ?: "غير معروف"
                val name = cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }
                val type = cursor.getInt(typeIdx)
                val duration = cursor.getInt(durIdx).coerceAtLeast(0)
                val dateMs = cursor.getLong(dateIdx)

                results.add(
                    CallRecord(
                        externalId = "call-$id-$dateMs",
                        phoneNumber = number,
                        contactName = name,
                        direction = mapDirection(type),
                        durationSeconds = duration,
                        startedAtIso = toUtcIso(dateMs),
                        startedAtMs = dateMs
                    )
                )
            }
        }
        return results
    }
}
