package com.callsync.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs an embedded HTTP server directly inside the Admin phone on Wi-Fi / Hotspot.
 * Advertises itself via Android NSD (_callsync._tcp.) so the second phone discovers
 * it automatically without typing an IP address or setting up any external server.
 */
class LocalServerService : Service() {

    private lateinit var db: LocalDbHelper
    private var serverSocket: ServerSocket? = null
    private val acceptExecutor = Executors.newSingleThreadExecutor()
    private val workerPool = Executors.newFixedThreadPool(4)
    private val running = AtomicBoolean(false)

    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var activePort: Int = DEFAULT_PORT

    override fun onCreate() {
        super.onCreate()
        db = LocalDbHelper(this)
        nsdManager = getSystemService(Context.NSD_SERVICE) as? NsdManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServerAndService()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildNotification())
        if (running.compareAndSet(false, true)) {
            startHttpServer()
        } else {
            broadcastStatus()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        unregisterNsd()
        runCatching { serverSocket?.close() }
        serverSocket = null
        isServerRunning = false
        currentPort = 0
        currentUrl = ""
        broadcastStatus()
        acceptExecutor.shutdownNow()
        workerPool.shutdownNow()
        db.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startHttpServer() {
        acceptExecutor.execute {
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                try {
                    socket.bind(InetSocketAddress("0.0.0.0", DEFAULT_PORT))
                    activePort = DEFAULT_PORT
                } catch (_: Exception) {
                    socket.bind(InetSocketAddress("0.0.0.0", 0))
                    activePort = socket.localPort
                }
                serverSocket = socket
                isServerRunning = true
                currentPort = activePort
                val ip = NetworkUtils.getLocalIpAddress()
                currentUrl = if (ip != null) "http://$ip:$activePort" else "http://0.0.0.0:$activePort"

                registerNsd(activePort)
                updateNotification()
                broadcastStatus()

                while (running.get() && !socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    workerPool.execute { handleClient(client) }
                }
            } catch (_: Exception) {
                running.set(false)
                isServerRunning = false
                broadcastStatus()
            }
        }
    }

    private fun stopServerAndService() {
        running.set(false)
        unregisterNsd()
        runCatching { serverSocket?.close() }
        serverSocket = null
        isServerRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun registerNsd(port: Int) {
        val manager = nsdManager ?: return
        unregisterNsd()
        val info = NsdServiceInfo().apply {
            serviceName = "CallSync-${Build.MODEL.take(12).replace(" ", "")}"
            serviceType = NSD_SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        runCatching {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun unregisterNsd() {
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching { nsdManager?.unregisterService(listener) }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 10_000
            val input = BufferedInputStream(s.getInputStream())
            val req = readHttpRequest(input) ?: return
            val response = routeRequest(req)
            val bytes = response.body.toByteArray(Charsets.UTF_8)
            val header = buildString {
                append("HTTP/1.1 ${response.status} ${statusText(response.status)}\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.UTF_8)
            s.getOutputStream().apply {
                write(header)
                write(bytes)
                flush()
            }
        }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String
    )

    private data class HttpResponse(val status: Int, val body: String)

    private fun readHttpRequest(input: BufferedInputStream): HttpRequest? {
        val headerBuf = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            headerBuf.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
            if (headerBuf.size() > 16_384) return null
        }

        val lines = headerBuf.toString("ISO-8859-1").split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val startParts = lines[0].split(" ")
        if (startParts.size < 2) return null
        val method = startParts[0].uppercase()
        val path = startParts[1].substringBefore("?")

        val headers = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                headers[lines[i].substring(0, colon).trim().lowercase()] =
                    lines[i].substring(colon + 1).trim()
            }
        }

        val contentLength = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, MAX_BODY_BYTES)
        val bodyBytes = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
            val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
            if (n <= 0) break
            readTotal += n
        }
        return HttpRequest(method, path, headers, String(bodyBytes, 0, readTotal, Charsets.UTF_8))
    }

    private fun extractBearer(headers: Map<String, String>): String {
        val auth = headers["authorization"].orEmpty()
        return if (auth.startsWith("Bearer ", ignoreCase = true)) {
            auth.substring(7).trim()
        } else {
            ""
        }
    }

    private fun routeRequest(req: HttpRequest): HttpResponse {
        return try {
            when {
                req.method == "GET" && req.path == "/api/health" -> {
                    json(200, JSONObject().apply {
                        put("status", "ok")
                        put("mode", "local")
                        put("service", "callsync")
                        put("name", Build.MODEL)
                    })
                }

                req.method == "POST" && req.path == "/api/devices/pair" -> {
                    val o = if (req.body.isNotBlank()) JSONObject(req.body) else JSONObject()
                    val outcome = db.pairDevice(
                        rawCode = o.optString("pairing_code", ""),
                        deviceName = o.optString("device_name", "جهاز Android"),
                        model = o.optString("device_model", "Android"),
                        androidVersion = o.optString("android_version", ""),
                        consentAccepted = o.optBoolean("consent_accepted", false)
                    )
                    when (outcome) {
                        is LocalDbHelper.PairOutcome.Error -> error(outcome.httpCode, outcome.message)
                        is LocalDbHelper.PairOutcome.Success -> {
                            broadcastStatus()
                            json(201, JSONObject().apply {
                                put("device_id", outcome.result.deviceId)
                                put("device_name", outcome.result.deviceName)
                                put("device_token", outcome.result.deviceToken)
                                put("sync_status", "active")
                            })
                        }
                    }
                }

                req.method == "POST" && req.path == "/api/calls" -> {
                    val deviceId = db.findActiveDeviceIdByToken(extractBearer(req.headers))
                        ?: return error(401, "تم إلغاء ربط هذا الجهاز أو رمز الدخول غير صالح.")
                    val o = JSONObject(req.body)
                    val arr = o.optJSONArray("calls") ?: JSONArray()
                    val items = buildList {
                        for (i in 0 until arr.length().coerceAtMost(200)) {
                            val c = arr.getJSONObject(i)
                            add(
                                LocalDbHelper.IncomingCallItem(
                                    externalId = c.optString("external_id", ""),
                                    phoneNumber = c.optString("phone_number", "غير معروف"),
                                    contactName = c.optString("contact_name", "").takeIf { it.isNotBlank() && it != "null" },
                                    direction = c.optString("direction", "incoming"),
                                    durationSeconds = c.optInt("duration_seconds", 0),
                                    startedAt = c.optString("started_at", "")
                                )
                            )
                        }
                    }
                    val res = db.insertCalls(deviceId, items)
                    broadcastStatus()
                    json(201, JSONObject().apply {
                        put("inserted", res.inserted)
                        put("duplicates", res.duplicates)
                        put("received", items.size)
                    })
                }

                req.method == "POST" && req.path == "/api/devices/heartbeat" -> {
                    val deviceId = db.findActiveDeviceIdByToken(extractBearer(req.headers))
                        ?: return error(401, "تم إلغاء ربط هذا الجهاز.")
                    val o = if (req.body.isNotBlank()) JSONObject(req.body) else JSONObject()
                    val status = o.optString("sync_status", "active")
                    db.updateHeartbeat(deviceId, status)
                    broadcastStatus()
                    json(200, JSONObject().put("sync_status", status))
                }

                req.method == "POST" && req.path == "/api/devices/unpair" -> {
                    val deviceId = db.findActiveDeviceIdByToken(extractBearer(req.headers))
                        ?: return error(401, "الجهاز غير مرتبط بالفعل.")
                    db.revokeDevice(deviceId, deleteCalls = false)
                    broadcastStatus()
                    json(200, JSONObject().put("unpaired", true))
                }

                else -> error(404, "المسار غير موجود.")
            }
        } catch (_: Exception) {
            error(400, "الطلب غير صالح.")
        }
    }

    private fun json(status: Int, obj: JSONObject): HttpResponse = HttpResponse(status, obj.toString())

    private fun error(status: Int, detail: String): HttpResponse =
        HttpResponse(status, JSONObject().put("detail", detail).toString())

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        201 -> "Created"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        409 -> "Conflict"
        410 -> "Gone"
        else -> "Error"
    }

    private fun broadcastStatus() {
        sendBroadcast(Intent(ACTION_DATA_UPDATED).setPackage(packageName))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.admin_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, AdminActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, LocalServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val ipText = NetworkUtils.getLocalIpAddress()?.let { "$it:$activePort" } ?: "بانتظار Wi-Fi / هوت سبوت"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_phone_sync)
            .setContentTitle(getString(R.string.admin_notif_title))
            .setContentText("العنوان المحلي: $ipText")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.btn_stop_hosting), stopIntent)
            .build()
    }

    companion object {
        const val NSD_SERVICE_TYPE = "_callsync._tcp."
        const val DEFAULT_PORT = 8765
        const val CHANNEL_ID = "callsync_local_host"
        const val NOTIFICATION_ID = 2001
        const val ACTION_STOP = "com.callsync.agent.LOCAL_SERVER_STOP"
        const val ACTION_DATA_UPDATED = "com.callsync.agent.LOCAL_DATA_UPDATED"
        private const val MAX_BODY_BYTES = 512 * 1024

        @Volatile
        var isServerRunning: Boolean = false
            private set

        @Volatile
        var currentPort: Int = 0
            private set

        @Volatile
        var currentUrl: String = ""
            private set

        fun start(context: Context) {
            val intent = Intent(context, LocalServerService::class.java)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LocalServerService::class.java))
        }
    }
}
