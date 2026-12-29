package com.callsync.agent

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import java.util.concurrent.Executors

/**
 * Unified entry screen for CallSync Local Wi-Fi / Hotspot Edition (no external server).
 * Lets the user choose either Admin (receiver/viewer) or Agent (consented sender).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: ConsentPrefs
    private lateinit var discovery: NsdDiscoveryHelper
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var panelRolePicker: LinearLayout
    private lateinit var cardPickAdmin: MaterialCardView
    private lateinit var cardPickAgent: MaterialCardView

    private lateinit var cardPairing: MaterialCardView
    private lateinit var textDiscoveryStatus: TextView
    private lateinit var btnRescan: MaterialButton
    private lateinit var inputServerUrl: TextInputEditText
    private lateinit var inputPairingCode: TextInputEditText
    private lateinit var inputDeviceName: TextInputEditText
    private lateinit var checkboxConsent: CheckBox
    private lateinit var textPairingError: TextView
    private lateinit var btnPair: MaterialButton
    private lateinit var btnBackRoles: MaterialButton

    private lateinit var cardStatus: MaterialCardView
    private lateinit var textStatusBadge: TextView
    private lateinit var textDeviceName: TextView
    private lateinit var textServerInfo: TextView
    private lateinit var textSyncSummary: TextView
    private lateinit var btnSyncNow: MaterialButton
    private lateinit var btnTogglePause: MaterialButton
    private lateinit var btnUnlink: MaterialButton

    private var showingAgentSetup = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            renderState()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val hasPhoneState = results[Manifest.permission.READ_PHONE_STATE] == true ||
            isGranted(Manifest.permission.READ_PHONE_STATE)
        val hasCallLog = results[Manifest.permission.READ_CALL_LOG] == true ||
            isGranted(Manifest.permission.READ_CALL_LOG)

        if (hasPhoneState && hasCallLog) {
            performPairing()
        } else {
            showPairingError("يلزم منح صلاحيتي حالة الهاتف وسجل المكالمات للمتابعة.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = ConsentPrefs(this)
        discovery = NsdDiscoveryHelper(
            context = this,
            onHostFound = { host ->
                textDiscoveryStatus.text = "تم العثور على جهاز المشرف: ${host.serviceName} (${host.hostIp}:${host.port})"
                if (inputServerUrl.text.isNullOrBlank()) {
                    inputServerUrl.setText("${host.hostIp}:${host.port}")
                }
            },
            onStatus = { message ->
                textDiscoveryStatus.text = message
            }
        )

        bindViews()
        wireActions()

        // Route directly based on saved role so returning users skip setup.
        if (prefs.role == ConsentPrefs.ROLE_ADMIN && !prefs.isPaired) {
            openAdminScreen()
            return
        }
        if (prefs.isPaired) {
            CallSyncService.start(this)
        }
        renderState()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(CallSyncService.ACTION_STATUS_UPDATED)
        ContextCompat.registerReceiver(this, statusReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        renderState()
        if (showingAgentSetup && !prefs.isPaired) {
            discovery.start()
        }
    }

    override fun onStop() {
        discovery.stop()
        unregisterReceiver(statusReceiver)
        super.onStop()
    }

    override fun onDestroy() {
        discovery.stop()
        executor.shutdown()
        super.onDestroy()
    }

    private fun bindViews() {
        panelRolePicker = findViewById(R.id.panelRolePicker)
        cardPickAdmin = findViewById(R.id.cardPickAdmin)
        cardPickAgent = findViewById(R.id.cardPickAgent)

        cardPairing = findViewById(R.id.cardPairing)
        textDiscoveryStatus = findViewById(R.id.textDiscoveryStatus)
        btnRescan = findViewById(R.id.btnRescan)
        inputServerUrl = findViewById(R.id.inputServerUrl)
        inputPairingCode = findViewById(R.id.inputPairingCode)
        inputDeviceName = findViewById(R.id.inputDeviceName)
        checkboxConsent = findViewById(R.id.checkboxConsent)
        textPairingError = findViewById(R.id.textPairingError)
        btnPair = findViewById(R.id.btnPair)
        btnBackRoles = findViewById(R.id.btnBackRoles)

        cardStatus = findViewById(R.id.cardStatus)
        textStatusBadge = findViewById(R.id.textStatusBadge)
        textDeviceName = findViewById(R.id.textDeviceName)
        textServerInfo = findViewById(R.id.textServerInfo)
        textSyncSummary = findViewById(R.id.textSyncSummary)
        btnSyncNow = findViewById(R.id.btnSyncNow)
        btnTogglePause = findViewById(R.id.btnTogglePause)
        btnUnlink = findViewById(R.id.btnUnlink)

        inputDeviceName.setText("${Build.MANUFACTURER} ${Build.MODEL}")
        if (prefs.serverUrl.isNotBlank()) {
            inputServerUrl.setText(prefs.serverUrl.removePrefix("http://"))
        }
    }

    private fun wireActions() {
        cardPickAdmin.setOnClickListener {
            prefs.role = ConsentPrefs.ROLE_ADMIN
            openAdminScreen()
        }

        cardPickAgent.setOnClickListener {
            showingAgentSetup = true
            textPairingError.visibility = View.GONE
            renderState()
            discovery.start()
        }

        btnBackRoles.setOnClickListener {
            showingAgentSetup = false
            discovery.stop()
            renderState()
        }

        btnRescan.setOnClickListener {
            inputServerUrl.setText("")
            discovery.start()
        }

        btnPair.setOnClickListener {
            textPairingError.visibility = View.GONE
            if (!checkboxConsent.isChecked) {
                showPairingError("يرجى الموافقة الصريحة على الشروط أولاً.")
                return@setOnClickListener
            }
            val code = inputPairingCode.text?.toString()?.filter { it.isDigit() }.orEmpty()
            if (code.length != 6) {
                showPairingError("أدخل رمز الإقران المكوّن من 6 أرقام الظاهر في جهاز المشرف.")
                return@setOnClickListener
            }
            val hostRaw = inputServerUrl.text?.toString()?.trim().orEmpty()
            if (hostRaw.isBlank()) {
                showPairingError("انتظر العثور التلقائي على جهاز المشرف أو أدخل عنوانه الظاهر (مثال: 192.168.43.1:8765).")
                return@setOnClickListener
            }
            try {
                ApiClient.normalizeLanUrl(hostRaw)
            } catch (ex: Exception) {
                showPairingError(ex.message ?: "عنوان جهاز المشرف غير صالح.")
                return@setOnClickListener
            }
            requestRequiredPermissionsOrPair()
        }

        btnSyncNow.setOnClickListener {
            CallSyncService.start(this, CallSyncService.ACTION_SYNC_NOW)
            Toast.makeText(this, "جاري فحص ومزامنة المكالمات...", Toast.LENGTH_SHORT).show()
        }

        btnTogglePause.setOnClickListener {
            val action = if (prefs.syncPaused) CallSyncService.ACTION_RESUME else CallSyncService.ACTION_PAUSE
            CallSyncService.start(this, action)
        }

        btnUnlink.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("إلغاء ربط الجهاز")
                .setMessage("هل تريد إيقاف المزامنة وإلغاء ربط هذا الجهاز بجهاز المشرف؟")
                .setPositiveButton("نعم، إلغاء الربط") { _, _ -> performUnlink() }
                .setNegativeButton("تراجع", null)
                .show()
        }
    }

    private fun openAdminScreen() {
        startActivity(Intent(this, AdminActivity::class.java))
        finish()
    }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun requestRequiredPermissionsOrPair() {
        val needed = mutableListOf<String>()
        if (!isGranted(Manifest.permission.READ_PHONE_STATE)) {
            needed.add(Manifest.permission.READ_PHONE_STATE)
        }
        if (!isGranted(Manifest.permission.READ_CALL_LOG)) {
            needed.add(Manifest.permission.READ_CALL_LOG)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !isGranted(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isEmpty()) {
            performPairing()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun performPairing() {
        val hostRaw = inputServerUrl.text?.toString()?.trim().orEmpty()
        val code = inputPairingCode.text?.toString()?.filter { it.isDigit() }.orEmpty()
        val name = inputDeviceName.text?.toString()?.trim().orEmpty()
            .ifBlank { "${Build.MANUFACTURER} ${Build.MODEL}" }

        btnPair.isEnabled = false
        executor.execute {
            try {
                val hostUrl = ApiClient.normalizeLanUrl(hostRaw)
                val res = ApiClient.pairDevice(
                    hostUrl = hostUrl,
                    pairingCode = code,
                    deviceName = name,
                    deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
                    androidVersion = "Android ${Build.VERSION.RELEASE}"
                )
                prefs.savePairing(hostUrl, res.deviceId, res.deviceName, res.deviceToken)
                runOnUiThread {
                    btnPair.isEnabled = true
                    discovery.stop()
                    showingAgentSetup = false
                    CallSyncService.start(this)
                    renderState()
                    Toast.makeText(this, "تم ربط الجهاز بنجاح", Toast.LENGTH_SHORT).show()
                }
            } catch (ex: Exception) {
                runOnUiThread {
                    btnPair.isEnabled = true
                    showPairingError(ex.message ?: "تعذّر الوصول لجهاز المشرف. تأكد أن الجهازين على نفس الواي فاي.")
                }
            }
        }
    }

    private fun performUnlink() {
        val host = prefs.serverUrl
        val token = prefs.deviceToken
        executor.execute {
            runCatching { ApiClient.unpairDevice(host, token) }
            prefs.clearPairing()
            runOnUiThread {
                CallSyncService.stop(this)
                showingAgentSetup = false
                renderState()
                Toast.makeText(this, "تم إلغاء الربط", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showPairingError(message: String) {
        textPairingError.text = message
        textPairingError.visibility = View.VISIBLE
    }

    private fun renderState() {
        when {
            prefs.isPaired -> {
                panelRolePicker.visibility = View.GONE
                cardPairing.visibility = View.GONE
                cardStatus.visibility = View.VISIBLE

                if (prefs.syncPaused) {
                    textStatusBadge.text = "متوقفة مؤقتاً"
                    textStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.amber))
                    textStatusBadge.setBackgroundColor(0xFFFEF3E2.toInt())
                    btnTogglePause.setText(R.string.btn_resume)
                    btnSyncNow.isEnabled = false
                } else {
                    textStatusBadge.text = "مزامنة محلية نشطة"
                    textStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.primary))
                    textStatusBadge.setBackgroundColor(0xFFEBF7F2.toInt())
                    btnTogglePause.setText(R.string.btn_pause)
                    btnSyncNow.isEnabled = true
                }

                textDeviceName.text = prefs.deviceName
                textServerInfo.text = "متصل محلياً: ${prefs.serverUrl.removePrefix("http://")}"
                textSyncSummary.text =
                    "إجمالي المكالمات المرسلة: ${prefs.totalSyncedCount}\n${prefs.lastSyncLabel}"
            }

            showingAgentSetup -> {
                panelRolePicker.visibility = View.GONE
                cardPairing.visibility = View.VISIBLE
                cardStatus.visibility = View.GONE
            }

            else -> {
                panelRolePicker.visibility = View.VISIBLE
                cardPairing.visibility = View.GONE
                cardStatus.visibility = View.GONE
            }
        }
    }
}
