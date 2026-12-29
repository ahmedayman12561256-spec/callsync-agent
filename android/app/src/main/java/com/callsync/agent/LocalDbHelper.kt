package com.callsync.agent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Private on-device SQLite database used by the Admin phone in Local Wi-Fi / Hotspot mode.
 * No external server is required; all call logs live strictly on the Admin phone.
 */
class LocalDbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    private val random = SecureRandom()

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pairing_codes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                code TEXT UNIQUE NOT NULL,
                label TEXT NOT NULL,
                created_at TEXT NOT NULL,
                expires_at_ms INTEGER NOT NULL,
                used_at TEXT,
                used_by_device_id INTEGER
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS devices (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                model TEXT,
                android_version TEXT,
                token_hash TEXT UNIQUE NOT NULL,
                consent_accepted INTEGER NOT NULL DEFAULT 1,
                consent_at TEXT NOT NULL,
                sync_status TEXT NOT NULL DEFAULT 'active',
                paired_at TEXT NOT NULL,
                last_seen_at TEXT,
                revoked_at TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS call_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                device_id INTEGER NOT NULL,
                external_id TEXT NOT NULL,
                phone_number TEXT NOT NULL,
                contact_name TEXT,
                direction TEXT NOT NULL,
                duration_seconds INTEGER NOT NULL DEFAULT 0,
                started_at TEXT NOT NULL,
                synced_at TEXT NOT NULL,
                UNIQUE(device_id, external_id),
                FOREIGN KEY(device_id) REFERENCES devices(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_calls_started ON call_logs(started_at DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_calls_device ON call_logs(device_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Initial local schema v1.
    }

    // ---- Pairing Codes ----

    @Synchronized
    fun createPairingCode(label: String, expiresMinutes: Int = 15): PairingCodeResult {
        val db = writableDatabase
        val nowMs = System.currentTimeMillis()
        val expiresMs = nowMs + expiresMinutes * 60_000L
        var code = generateSixDigitCode()
        while (codeExists(db, code)) {
            code = generateSixDigitCode()
        }
        val values = ContentValues().apply {
            put("code", code)
            put("label", label.trim().ifBlank { "جهاز Android" })
            put("created_at", nowIso())
            put("expires_at_ms", expiresMs)
        }
        val id = db.insertOrThrow("pairing_codes", null, values).toInt()
        return PairingCodeResult(
            id = id,
            code = code,
            label = values.getAsString("label"),
            expiresAt = formatTimeFromMs(expiresMs)
        )
    }

    @Synchronized
    fun listActivePairingCodes(): List<PairingCodeResult> {
        val nowMs = System.currentTimeMillis()
        val list = mutableListOf<PairingCodeResult>()
        readableDatabase.rawQuery(
            """
            SELECT id, code, label, expires_at_ms
            FROM pairing_codes
            WHERE used_at IS NULL AND expires_at_ms > ?
            ORDER BY id DESC
            """.trimIndent(),
            arrayOf(nowMs.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    PairingCodeResult(
                        id = c.getInt(0),
                        code = c.getString(1),
                        label = c.getString(2),
                        expiresAt = formatTimeFromMs(c.getLong(3))
                    )
                )
            }
        }
        return list
    }

    sealed class PairOutcome {
        data class Success(val result: PairResult) : PairOutcome()
        data class Error(val httpCode: Int, val message: String) : PairOutcome()
    }

    @Synchronized
    fun pairDevice(
        rawCode: String,
        deviceName: String,
        model: String?,
        androidVersion: String?,
        consentAccepted: Boolean
    ): PairOutcome {
        if (!consentAccepted) {
            return PairOutcome.Error(400, "لا يمكن الربط بدون الموافقة الصريحة من صاحب الجهاز.")
        }
        val normalized = rawCode.filter { it.isDigit() }
        if (normalized.length != 6) {
            return PairOutcome.Error(400, "أدخل رمز الإقران المكوّن من 6 أرقام.")
        }

        val db = writableDatabase
        val nowMs = System.currentTimeMillis()
        val nowStr = nowIso()

        var pairingId = -1
        var label = ""
        var usedAt: String? = null
        var expiresMs = 0L

        db.rawQuery(
            "SELECT id, label, used_at, expires_at_ms FROM pairing_codes WHERE code = ?",
            arrayOf(normalized)
        ).use { c ->
            if (!c.moveToFirst()) {
                return PairOutcome.Error(404, "رمز الإقران غير صحيح.")
            }
            pairingId = c.getInt(0)
            label = c.getString(1)
            usedAt = if (c.isNull(2)) null else c.getString(2)
            expiresMs = c.getLong(3)
        }

        if (usedAt != null) {
            return PairOutcome.Error(409, "تم استخدام رمز الإقران هذا مسبقاً.")
        }
        if (expiresMs <= nowMs) {
            return PairOutcome.Error(410, "انتهت صلاحية الرمز، أنشئ رمزاً جديداً من جهاز المشرف.")
        }

        val rawToken = generateToken()
        val tokenHash = sha256Hex(rawToken)
        val finalName = deviceName.trim().ifBlank { label }

        val deviceValues = ContentValues().apply {
            put("name", finalName)
            put("model", model ?: "Android")
            put("android_version", androidVersion ?: "")
            put("token_hash", tokenHash)
            put("consent_accepted", 1)
            put("consent_at", nowStr)
            put("sync_status", "active")
            put("paired_at", nowStr)
            put("last_seen_at", nowStr)
        }
        val deviceId = db.insertOrThrow("devices", null, deviceValues).toInt()

        val updateCode = ContentValues().apply {
            put("used_at", nowStr)
            put("used_by_device_id", deviceId)
        }
        db.update("pairing_codes", updateCode, "id = ?", arrayOf(pairingId.toString()))

        return PairOutcome.Success(PairResult(deviceId, finalName, rawToken))
    }

    // ---- Device Authentication & Status ----

    @Synchronized
    fun findActiveDeviceIdByToken(rawToken: String): Int? {
        if (rawToken.isBlank()) return null
        val hash = sha256Hex(rawToken)
        readableDatabase.rawQuery(
            "SELECT id FROM devices WHERE token_hash = ? AND revoked_at IS NULL",
            arrayOf(hash)
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else null
        }
    }

    @Synchronized
    fun updateHeartbeat(deviceId: Int, status: String) {
        val safeStatus = if (status == "paused") "paused" else "active"
        val values = ContentValues().apply {
            put("sync_status", safeStatus)
            put("last_seen_at", nowIso())
        }
        writableDatabase.update("devices", values, "id = ?", arrayOf(deviceId.toString()))
    }

    @Synchronized
    fun revokeDevice(deviceId: Int, deleteCalls: Boolean = false) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("revoked_at", nowIso())
            put("sync_status", "paused")
        }
        db.update("devices", values, "id = ?", arrayOf(deviceId.toString()))
        if (deleteCalls) {
            db.delete("call_logs", "device_id = ?", arrayOf(deviceId.toString()))
        }
    }

    // ---- Call Logs ----

    @Synchronized
    fun insertCalls(deviceId: Int, records: List<IncomingCallItem>): UploadResult {
        val db = writableDatabase
        val syncedAt = nowIso()
        var inserted = 0
        var duplicates = 0

        db.beginTransaction()
        try {
            for (r in records) {
                val safeDir = when (r.direction) {
                    "incoming", "outgoing", "missed", "rejected" -> r.direction
                    else -> "incoming"
                }
                val values = ContentValues().apply {
                    put("device_id", deviceId)
                    put("external_id", r.externalId.take(120))
                    put("phone_number", r.phoneNumber.take(40))
                    put("contact_name", r.contactName?.take(120))
                    put("direction", safeDir)
                    put("duration_seconds", r.durationSeconds.coerceAtLeast(0))
                    put("started_at", r.startedAt.take(40))
                    put("synced_at", syncedAt)
                }
                val rowId = db.insertWithOnConflict("call_logs", null, values, SQLiteDatabase.CONFLICT_IGNORE)
                if (rowId != -1L) inserted++ else duplicates++
            }

            val heartbeat = ContentValues().apply {
                put("last_seen_at", syncedAt)
                put("sync_status", "active")
            }
            db.update("devices", heartbeat, "id = ?", arrayOf(deviceId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return UploadResult(inserted, duplicates)
    }

    @Synchronized
    fun getStats(): AdminStats {
        var total = 0
        var incoming = 0
        var outgoing = 0
        var missed = 0
        var duration = 0
        readableDatabase.rawQuery(
            """
            SELECT
                COUNT(*),
                COALESCE(SUM(CASE WHEN direction='incoming' THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN direction='outgoing' THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN direction IN ('missed','rejected') THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(duration_seconds), 0)
            FROM call_logs
            """.trimIndent(),
            null
        ).use { c ->
            if (c.moveToFirst()) {
                total = c.getInt(0)
                incoming = c.getInt(1)
                outgoing = c.getInt(2)
                missed = c.getInt(3)
                duration = c.getInt(4)
            }
        }

        var activeDevices = 0
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM devices WHERE revoked_at IS NULL AND sync_status = 'active'",
            null
        ).use { c ->
            if (c.moveToFirst()) activeDevices = c.getInt(0)
        }

        return AdminStats(
            totalCalls = total,
            incomingCalls = incoming,
            outgoingCalls = outgoing,
            missedAndRejected = missed,
            activeDevices = activeDevices,
            totalDurationSeconds = duration
        )
    }

    @Synchronized
    fun listDevices(): List<DeviceInfo> {
        val list = mutableListOf<DeviceInfo>()
        readableDatabase.rawQuery(
            """
            SELECT
                d.id, d.name, d.model, d.sync_status, COUNT(c.id) AS cnt,
                d.consent_at, d.last_seen_at, d.revoked_at
            FROM devices d
            LEFT JOIN call_logs c ON c.device_id = d.id
            GROUP BY d.id
            ORDER BY (d.revoked_at IS NOT NULL) ASC, d.id DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    DeviceInfo(
                        id = c.getInt(0),
                        name = c.getString(1),
                        model = c.getString(2) ?: "Android",
                        syncStatus = c.getString(3),
                        callCount = c.getInt(4),
                        consentAt = c.getString(5),
                        lastSeenAt = c.getString(6) ?: "",
                        revokedAt = if (c.isNull(7)) null else c.getString(7)
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun listCalls(direction: String? = null, query: String? = null, limit: Int = 100): List<CallLogEntry> {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (!direction.isNullOrBlank()) {
            where.add("c.direction = ?")
            args.add(direction)
        }
        if (!query.isNullOrBlank()) {
            val like = "%${query.trim()}%"
            where.add("(c.phone_number LIKE ? OR COALESCE(c.contact_name, '') LIKE ? OR d.name LIKE ?)")
            args.add(like)
            args.add(like)
            args.add(like)
        }
        val whereSql = if (where.isEmpty()) "" else "WHERE ${where.joinToString(" AND ")}"
        args.add(limit.coerceIn(1, 300).toString())

        val list = mutableListOf<CallLogEntry>()
        readableDatabase.rawQuery(
            """
            SELECT c.id, d.name, c.phone_number, c.contact_name, c.direction, c.duration_seconds, c.started_at
            FROM call_logs c
            JOIN devices d ON d.id = c.device_id
            $whereSql
            ORDER BY c.started_at DESC, c.id DESC
            LIMIT ?
            """.trimIndent(),
            args.toTypedArray()
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    CallLogEntry(
                        id = c.getInt(0),
                        deviceName = c.getString(1),
                        phoneNumber = c.getString(2),
                        contactName = if (c.isNull(3)) null else c.getString(3),
                        direction = c.getString(4),
                        durationSeconds = c.getInt(5),
                        startedAt = c.getString(6)
                    )
                )
            }
        }
        return list
    }

    data class IncomingCallItem(
        val externalId: String,
        val phoneNumber: String,
        val contactName: String?,
        val direction: String,
        val durationSeconds: Int,
        val startedAt: String
    )

    private fun codeExists(db: SQLiteDatabase, code: String): Boolean {
        db.rawQuery("SELECT 1 FROM pairing_codes WHERE code = ?", arrayOf(code)).use { c ->
            return c.moveToFirst()
        }
    }

    private fun generateSixDigitCode(): String {
        val value = 100000 + random.nextInt(900000)
        return value.toString()
    }

    private fun generateToken(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun nowIso(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun formatTimeFromMs(ms: Long): String {
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))
    }

    companion object {
        private const val DB_NAME = "callsync_local.db"
        private const val DB_VERSION = 1
    }
}
