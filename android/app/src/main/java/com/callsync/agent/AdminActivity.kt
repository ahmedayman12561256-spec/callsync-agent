package com.callsync.agent

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Native Admin dashboard running entirely on the Admin phone with an embedded LAN HTTP server.
 * Zero external server required; everything lives in private on-device SQLite.
 */
class AdminActivity : AppCompatActivity() {

    private lateinit var prefs: ConsentPrefs
    private lateinit var db: LocalDbHelper

    private lateinit var textHostAddress: TextView
    private lateinit var btnAdminBack: MaterialButton
    private lateinit var btnAddDevice: MaterialButton
    private lateinit var btnAdminRefresh: MaterialButton

    private lateinit var statTotal: TextView
    private lateinit var statIncoming: TextView
    private lateinit var statOutgoing: TextView
    private lateinit var statMissed: TextView
    private lateinit var statDevices: TextView

    private lateinit var btnTabCalls: MaterialButton
    private lateinit var btnTabDevices: MaterialButton
    private lateinit var inputAdminSearch: EditText
    private lateinit var listContainer: LinearLayout

    private var activeTab = TAB_CALLS

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        LocalServerService.start(this)
    }

    private val dataReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            renderAll()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_admin)
        prefs = ConsentPrefs(this)
        db = LocalDbHelper(this)

        bindViews()
        wireActions()
        startLocalServerWithPermission()
        renderAll()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(LocalServerService.ACTION_DATA_UPDATED)
        ContextCompat.registerReceiver(this, dataReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        renderAll()
    }

    override fun onStop() {
        unregisterReceiver(dataReceiver)
        super.onStop()
    }

    override fun onDestroy() {
        db.close()
        super.onDestroy()
    }

    private fun bindViews() {
        textHostAddress = findViewById(R.id.textHostAddress)
        btnAdminBack = findViewById(R.id.btnAdminBack)
        btnAddDevice = findViewById(R.id.btnAddDevice)
        btnAdminRefresh = findViewById(R.id.btnAdminRefresh)

        statTotal = findViewById(R.id.statTotal)
        statIncoming = findViewById(R.id.statIncoming)
        statOutgoing = findViewById(R.id.statOutgoing)
        statMissed = findViewById(R.id.statMissed)
        statDevices = findViewById(R.id.statDevices)

        btnTabCalls = findViewById(R.id.btnTabCalls)
        btnTabDevices = findViewById(R.id.btnTabDevices)
        inputAdminSearch = findViewById(R.id.inputAdminSearch)
        listContainer = findViewById(R.id.listContainer)
    }

    private fun wireActions() {
        btnAdminBack.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("تغيير دور الجهاز")
                .setMessage("هل تريد إيقاف استقبال المكالمات المحلي والعودة لشاشة اختيار الدور؟")
                .setPositiveButton("نعم") { _, _ ->
                    LocalServerService.stop(this)
                    prefs.role = ""
                    startActivity(Intent(this, MainActivity::class.java))
                    finish()
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }

        btnAddDevice.setOnClickListener { showCreatePairingCodeDialog() }
        btnAdminRefresh.setOnClickListener {
            if (!LocalServerService.isServerRunning) {
                LocalServerService.start(this)
            }
            renderAll()
        }

        btnTabCalls.setOnClickListener {
            activeTab = TAB_CALLS
            updateTabButtons()
            renderList()
        }
        btnTabDevices.setOnClickListener {
            activeTab = TAB_DEVICES
            updateTabButtons()
            renderList()
        }

        inputAdminSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (activeTab == TAB_CALLS) renderList()
            }
        })
    }

    private fun startLocalServerWithPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            LocalServerService.start(this)
        }
    }

    private fun showCreatePairingCodeDialog() {
        val input = EditText(this).apply {
            hint = "مثال: هاتف أحمد"
            setPadding(40, 28, 40, 28)
        }
        AlertDialog.Builder(this)
            .setTitle("ربط جهاز جديد على نفس الشبكة")
            .setMessage("اكتب اسماً للجهاز الثاني ثم اضغط إنشاء رمز:")
            .setView(input)
            .setPositiveButton("إنشاء رمز 6 أرقام") { _, _ ->
                val label = input.text?.toString()?.trim().orEmpty().ifBlank { "جهاز Android" }
                val res = db.createPairingCode(label, 15)
                showGeneratedCodeDialog(res)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showGeneratedCodeDialog(result: PairingCodeResult) {
        val ip = NetworkUtils.getLocalIpAddress()
        val port = if (LocalServerService.currentPort > 0) LocalServerService.currentPort else LocalServerService.DEFAULT_PORT
        val hostLine = if (ip != null) "$ip:$port" else "تأكد من الاتصال بواي فاي أو نقطة اتصال"

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 32, 56, 16)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val codeText = TextView(this).apply {
            text = "${result.code.substring(0, 3)} ${result.code.substring(3)}"
            textSize = 32f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.primary))
            gravity = Gravity.CENTER
        }
        val infoText = TextView(this).apply {
            text = "افتح التطبيق على الجهاز الثاني واختر «مشاركة مكالمات هذا الجهاز» ثم أدخل الرمز.\n\nصالح حتى: ${result.expiresAt}\nالعنوان المحلي (عند الحاجة): $hostLine"
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            setPadding(0, 24, 0, 0)
            gravity = Gravity.CENTER
        }
        layout.addView(codeText)
        layout.addView(infoText)

        AlertDialog.Builder(this)
            .setTitle("رمز الإقران: ${result.label}")
            .setView(layout)
            .setPositiveButton("نسخ الرمز") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("pairing_code", result.code))
                Toast.makeText(this, "تم نسخ الرمز", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun updateTabButtons() {
        val primary = ContextCompat.getColor(this, R.color.primary)
        val white = 0xFFFFFFFF.toInt()
        if (activeTab == TAB_CALLS) {
            btnTabCalls.setBackgroundColor(primary)
            btnTabCalls.setTextColor(white)
            btnTabDevices.setBackgroundColor(0x00000000)
            btnTabDevices.setTextColor(primary)
            inputAdminSearch.visibility = android.view.View.VISIBLE
        } else {
            btnTabDevices.setBackgroundColor(primary)
            btnTabDevices.setTextColor(white)
            btnTabCalls.setBackgroundColor(0x00000000)
            btnTabCalls.setTextColor(primary)
            inputAdminSearch.visibility = android.view.View.GONE
        }
    }

    private fun renderAll() {
        val ip = NetworkUtils.getLocalIpAddress()
        val port = if (LocalServerService.currentPort > 0) LocalServerService.currentPort else LocalServerService.DEFAULT_PORT
        textHostAddress.text = when {
            LocalServerService.isServerRunning && ip != null -> "متصل محلياً · $ip:$port"
            LocalServerService.isServerRunning -> "شغّل الواي فاي أو نقطة الاتصال"
            else -> "الاستقبال متوقف — اضغط تحديث"
        }

        val stats = db.getStats()
        statTotal.text = stats.totalCalls.toString()
        statIncoming.text = stats.incomingCalls.toString()
        statOutgoing.text = stats.outgoingCalls.toString()
        statMissed.text = stats.missedAndRejected.toString()
        statDevices.text = stats.activeDevices.toString()

        updateTabButtons()
        renderList()
    }

    private fun renderList() {
        listContainer.removeAllViews()
        if (activeTab == TAB_CALLS) {
            val q = inputAdminSearch.text?.toString()?.trim()
            val calls = db.listCalls(query = q, limit = 100)
            if (calls.isEmpty()) {
                addEmptyMessage("لا توجد مكالمات مستقبلة بعد.\nاضغط «+ ربط جهاز جديد» واربط الهاتف الثاني على نفس الواي فاي.")
                return
            }
            calls.forEach { addCallCard(it) }
        } else {
            val devices = db.listDevices()
            if (devices.isEmpty()) {
                addEmptyMessage("لا توجد أجهزة مربوطة حالياً.\nاضغط «+ ربط جهاز جديد» لإنشاء رمز من 6 أرقام.")
                return
            }
            devices.forEach { addDeviceCard(it) }
        }
    }

    private fun addEmptyMessage(text: String) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            gravity = Gravity.CENTER
            setPadding(24, 64, 24, 64)
        }
        listContainer.addView(tv)
    }

    private fun addCallCard(call: CallLogEntry) {
        val card = makeCard()
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 28, 36, 28)
        }

        val (dirLabel, dirColor) = when (call.direction) {
            "incoming" -> "واردة" to ContextCompat.getColor(this, R.color.primary)
            "outgoing" -> "صادرة" to 0xFF1D4ED8.toInt()
            "missed" -> "فائتة" to ContextCompat.getColor(this, R.color.amber)
            else -> "مرفوضة" to ContextCompat.getColor(this, R.color.danger)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val phoneTv = TextView(this).apply {
            text = call.phoneNumber
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val badgeTv = TextView(this).apply {
            text = dirLabel
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(dirColor)
        }
        topRow.addView(phoneTv)
        topRow.addView(badgeTv)

        val metaTv = TextView(this).apply {
            val contactPart = if (!call.contactName.isNullOrBlank()) "${call.contactName} · " else ""
            text = "${contactPart}${call.deviceName}\nالمدة: ${formatDuration(call.durationSeconds)} · ${formatIso(call.startedAt)}"
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            setPadding(0, 8, 0, 0)
        }

        inner.addView(topRow)
        inner.addView(metaTv)
        card.addView(inner)
        listContainer.addView(card)
    }

    private fun addDeviceCard(device: DeviceInfo) {
        val card = makeCard()
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 28, 36, 28)
        }

        val statusLabel = when {
            device.revokedAt != null -> "تم إلغاء الربط"
            device.syncStatus == "paused" -> "متوقفة مؤقتاً"
            else -> "مزامنة نشطة"
        }

        val titleTv = TextView(this).apply {
            text = "${device.name} — $statusLabel"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        }
        val metaTv = TextView(this).apply {
            text = "${device.model} · عدد المكالمات: ${device.callCount}\nآخر تواصل: ${formatIso(device.lastSeenAt)}"
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            setPadding(0, 8, 0, 0)
        }
        inner.addView(titleTv)
        inner.addView(metaTv)

        if (device.revokedAt == null) {
            val revokeBtn = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                text = "إلغاء الربط"
                setTextColor(ContextCompat.getColor(context, R.color.danger))
                setOnClickListener {
                    AlertDialog.Builder(this@AdminActivity)
                        .setTitle("إلغاء ربط ${device.name}")
                        .setMessage("هل تريد إيقاف استقبال مكالمات هذا الجهاز فوراً؟")
                        .setPositiveButton("إلغاء الربط") { _, _ ->
                            db.revokeDevice(device.id, deleteCalls = false)
                            renderAll()
                        }
                        .setNeutralButton("إلغاء + حذف سجله") { _, _ ->
                            db.revokeDevice(device.id, deleteCalls = true)
                            renderAll()
                        }
                        .setNegativeButton("تراجع", null)
                        .show()
                }
            }
            inner.addView(revokeBtn)
        }

        card.addView(inner)
        listContainer.addView(card)
    }

    private fun makeCard(): MaterialCardView {
        return MaterialCardView(this).apply {
            radius = 28f
            cardElevation = 2f
            setCardBackgroundColor(ContextCompat.getColor(context, R.color.surface))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 16
            }
        }
    }

    private fun formatDuration(seconds: Int): String {
        if (seconds <= 0) return "—"
        val m = seconds / 60
        val s = seconds % 60
        return if (m > 0) "${m}د ${s}ث" else "${s}ث"
    }

    private fun formatIso(iso: String): String {
        if (iso.isBlank()) return "—"
        return runCatching {
            val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val d = parser.parse(iso) ?: return iso
            SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(d)
        }.getOrDefault(iso)
    }

    companion object {
        private const val TAB_CALLS = "calls"
        private const val TAB_DEVICES = "devices"
    }
}
