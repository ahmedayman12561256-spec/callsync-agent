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

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: ConsentPrefs
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var cardPairing: MaterialCardView
    private lateinit var cardStatus: MaterialCardView
    private lateinit var inputServerUrl: TextInputEditText
    private lateinit var inputPairingCode: TextInputEditText
    private lateinit var inputDeviceName: TextInputEditText
    private lateinit var checkboxConsent: CheckBox
    private lateinit var textPairingError: TextView
    private lateinit var btnPair: MaterialButton

    private lateinit var textStatusBadge: TextView
    private lateinit var textDeviceName: TextView
    private lateinit var textServerInfo: TextView
    private lateinit var textSyncSummary: TextView
    private lateinit var btnSyncNow: MaterialButton
    private lateinit var btnTogglePause: MaterialButton
    private lateinit var btnUnlink: MaterialButton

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
        bindViews()
        wireActions()
        renderState()
        if (prefs.isPaired) {
            CallSyncService.start(this)
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(CallSyncService.ACTION_STATUS_UPDATED)
        ContextCompat.registerReceiver(this, statusReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        renderState()
    }

    override fun onStop() {
        unregisterReceiver(statusReceiver)
        super.onStop()
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    private fun bindViews() {
        cardPairing = findViewById(R.id.cardPairing)
        cardStatus = findViewById(R.id.cardStatus)
        inputServerUrl = findViewById(R.id.inputServerUrl)
        inputPairingCode = findViewById(R.id.inputPairingCode)
        inputDeviceName = findViewById(R.id.inputDeviceName)
        checkboxConsent = findViewById(R.id.checkboxConsent)
        textPairingError = findViewById(R.id.textPairingError)
        btnPair = findViewById(R.id.btnPair)

        textStatusBadge = findViewById(R.id.textStatusBadge)
        textDeviceName = findViewById(R.id.textDeviceName)
        textServerInfo = findViewById(R.id.textServerInfo)
        textSyncSummary = findViewById(R.id.textSyncSummary)
        btnSyncNow = findViewById(R.id.btnSyncNow)
        btnTogglePause = findViewById(R.id.btnTogglePause)
        btnUnlink = findViewById(R.id.btnUnlink)

        inputServerUrl.setText(prefs.serverUrl)
        inputDeviceName.setText("${Build.MANUFACTURER} ${Build.MODEL}")
    }

    private fun wireActions() {
        btnPair.setOnClickListener {
            textPairingError.visibility = View.GONE
            if (!checkboxConsent.isChecked) {
                showPairingError("يرجى الموافقة الصريحة على الشروط أولاً.")
                return@setOnClickListener
            }
            val server = inputServerUrl.text?.toString()?.trim().orEmpty()
            val code = inputPairingCode.text?.toString()?.trim().orEmpty()
            if (server.isBlank() || (!server.startsWith("https://") && !server.startsWith("http://"))) {
                showPairingError("أدخل رابط خادم صالح يبدأ بـ https:// أو http://.")
                return@setOnClickListener
            }
            if (code.length < 4) {
                showPairingError("أدخل رمز الإقران المؤقت الظاهر في لوحة التحكم.")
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
                .setMessage("هل تريد إيقاف المزامنة وإلغاء ربط هذا الجهاز بالخادم نهائياً؟")
                .setPositiveButton("نعم، إلغاء الربط") { _, _ -> performUnlink() }
                .setNegativeButton("تراجع", null)
                .show()
        }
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
        val server = inputServerUrl.text?.toString()?.trim().orEmpty()
        val code = inputPairingCode.text?.toString()?.trim().orEmpty()
        val name = inputDeviceName.text?.toString()?.trim().orEmpty()
            .ifBlank { "${Build.MANUFACTURER} ${Build.MODEL}" }

        btnPair.isEnabled = false
        executor.execute {
            try {
                val res = ApiClient.pairDevice(
                    serverUrl = server,
                    pairingCode = code,
                    deviceName = name,
                    deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
                    androidVersion = "Android ${Build.VERSION.RELEASE}"
                )
                prefs.savePairing(server, res.deviceId, res.deviceName, res.deviceToken)
                runOnUiThread {
                    btnPair.isEnabled = true
                    CallSyncService.start(this)
                    renderState()
                    Toast.makeText(this, "تم ربط الجهاز بنجاح", Toast.LENGTH_SHORT).show()
                }
            } catch (ex: Exception) {
                runOnUiThread {
                    btnPair.isEnabled = true
                    showPairingError(ex.message ?: "تعذّر ربط الجهاز بالخادم.")
                }
            }
        }
    }

    private fun performUnlink() {
        val server = prefs.serverUrl
        val token = prefs.deviceToken
        executor.execute {
            runCatching { ApiClient.unpairDevice(server, token) }
            prefs.clearPairing()
            runOnUiThread {
                CallSyncService.stop(this)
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
        if (prefs.isPaired) {
            cardPairing.visibility = View.GONE
            cardStatus.visibility = View.VISIBLE

            if (prefs.syncPaused) {
                textStatusBadge.text = "متوقفة مؤقتاً"
                textStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.amber))
                textStatusBadge.setBackgroundColor(0xFFFEF3E2.toInt())
                btnTogglePause.setText(R.string.btn_resume)
                btnSyncNow.isEnabled = false
            } else {
                textStatusBadge.text = "مزامنة نشطة"
                textStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.primary))
                textStatusBadge.setBackgroundColor(0xFFEBF7F2.toInt())
                btnTogglePause.setText(R.string.btn_pause)
                btnSyncNow.isEnabled = true
            }

            textDeviceName.text = prefs.deviceName
            textServerInfo.text = prefs.serverUrl
            textSyncSummary.text =
                "إجمالي المكالمات المرسلة: ${prefs.totalSyncedCount}\n${prefs.lastSyncLabel}"
        } else {
            cardPairing.visibility = View.VISIBLE
            cardStatus.visibility = View.GONE
        }
    }
}
