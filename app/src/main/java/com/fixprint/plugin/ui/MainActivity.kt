package com.fixprint.plugin.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.fixprint.plugin.R
import com.fixprint.plugin.data.PaperTray
import com.fixprint.plugin.data.PrintProtocol
import com.fixprint.plugin.data.PrinterConfig
import com.fixprint.plugin.data.PrinterProfile
import com.fixprint.plugin.data.PrinterStore
import com.fixprint.plugin.network.JobOptions
import com.fixprint.plugin.network.NetworkDiscovery
import com.fixprint.plugin.network.PrintSender
import com.fixprint.plugin.network.SnmpClient
import com.fixprint.plugin.util.PdfComposer
import com.fixprint.plugin.util.TestPageGenerator
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var store: PrinterStore
    private lateinit var discovery: NetworkDiscovery
    private lateinit var adapter: PrinterAdapter
    private lateinit var tvEmpty: TextView
    private lateinit var tvDiscoveryStatus: TextView
    private lateinit var tvSelectedBanner: TextView
    private lateinit var tvJobEmpty: TextView
    private lateinit var containerJobLogs: LinearLayout
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var idCardFront: Uri? = null
    private var isSendingJob = false
    private var sendingDialog: AlertDialog? = null

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            uris.forEach { u ->
                runCatching {
                    contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            val clip = ClipData.newUri(contentResolver, "SelectedFiles", uris.first())
            for (i in 1 until uris.size) {
                clip.addItem(ClipData.Item(uris[i]))
            }
            val intent = Intent(this, PrintPreviewActivity::class.java).apply {
                putParcelableArrayListExtra("uris", ArrayList(uris))
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        }
    }

    private val pickIdFrontLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            idCardFront = uri
            Toast.makeText(this, "اختر صورة ضهر البطاقة الآن", Toast.LENGTH_SHORT).show()
            pickIdBackLauncher.launch(arrayOf("image/*"))
        }
    }

    private val pickIdBackLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { backUri: Uri? ->
        val frontUri = idCardFront ?: return@registerForActivityResult
        if (backUri != null) printIdCard(frontUri, backUri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val uiPrefs = getSharedPreferences("fixprint_ui", MODE_PRIVATE)
        val isDark = uiPrefs.getBoolean("dark_mode", false)
        AppCompatDelegate.setDefaultNightMode(
            if (isDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = PrinterStore(this)
        discovery = NetworkDiscovery(this)
        tvEmpty = findViewById(R.id.tvEmptyState)
        tvDiscoveryStatus = findViewById(R.id.tvDiscoveryStatus)
        tvSelectedBanner = findViewById(R.id.tvSelectedDeviceBanner)
        tvJobEmpty = findViewById(R.id.tvJobStatusEmpty)
        containerJobLogs = findViewById(R.id.containerJobLogs)

        val rv = findViewById<RecyclerView>(R.id.rvPrinters)
        rv.layoutManager = LinearLayoutManager(this)
        adapter = PrinterAdapter(
            items = emptyList(),
            onSetDefault = {
                store.setDefault(it.id)
                refreshList()
                Toast.makeText(this, "تم تعيين ${it.name} كطابعة افتراضية", Toast.LENGTH_SHORT).show()
            },
            onTest = { testPrinter(it) },
            onSnmp = { querySnmp(it) },
            onTestPage = { sendCmykTestPage(it) },
            onEws = {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://${it.ip}"))) }
                    .onFailure { Toast.makeText(this, "تعذر فتح صفحة الماكينة", Toast.LENGTH_SHORT).show() }
            },
            onEdit = { showPrinterDialog(it) },
            onDelete = { p ->
                AlertDialog.Builder(this)
                    .setTitle("حذف الطابعة")
                    .setMessage("هل تريد حذف الطابعة:\n${p.name} (${p.ip})؟")
                    .setPositiveButton("حذف") { _, _ ->
                        store.delete(p.id)
                        refreshList()
                        Toast.makeText(this, "تم حذف ${p.name}", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
            }
        )
        rv.adapter = adapter

        // Xerox Workplace Top 3 Action Cards
        findViewById<MaterialCardView>(R.id.cardPrint).setOnClickListener {
            pickFilesLauncher.launch(arrayOf("application/pdf", "image/*"))
        }
        findViewById<MaterialCardView>(R.id.cardScan).setOnClickListener {
            startActivity(Intent(this, ScanActivity::class.java))
        }
        findViewById<MaterialCardView>(R.id.cardCopy).setOnClickListener {
            startActivity(Intent(this, CopyActivity::class.java))
        }

        findViewById<Button>(R.id.btnIdCard).setOnClickListener {
            Toast.makeText(this, "اختر صورة وش البطاقة", Toast.LENGTH_SHORT).show()
            pickIdFrontLauncher.launch(arrayOf("image/*"))
        }
        findViewById<Button>(R.id.btnAddPrinter).setOnClickListener { showPrinterDialog(null) }
        findViewById<Button>(R.id.btnDiscover).setOnClickListener { startDiscovery() }
        findViewById<Button>(R.id.btnClearJobs).setOnClickListener {
            store.clearJobLogs()
            refreshJobLogs()
        }
        val btnDark = findViewById<Button>(R.id.btnToggleDark)
        btnDark.text = if (isDark) "☀️" else "🌙"
        btnDark.setOnClickListener {
            val next = !uiPrefs.getBoolean("dark_mode", false)
            uiPrefs.edit().putBoolean("dark_mode", next).apply()
            AppCompatDelegate.setDefaultNightMode(
                if (next) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
        }

        findViewById<Button>(R.id.btnOpenPrintSettings).setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_PRINT_SETTINGS)) }
                .onFailure { Toast.makeText(this, "افتح الإعدادات → الاتصال → الطباعة", Toast.LENGTH_LONG).show() }
        }

        refreshList()
        refreshJobLogs()
    }

    override fun onResume() {
        super.onResume()
        refreshList()
        refreshJobLogs()
    }

    override fun onDestroy() {
        discovery.stop()
        dismissSendingDialog()
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshList() {
        val list = store.list()
        adapter.update(list)
        tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        val def = store.getLastSelectedDevice()
        tvSelectedBanner.text = if (def != null) {
            "الافتراضية: ${def.name} (${def.ip})"
        } else {
            "لم يتم اختيار ماكينة بعد"
        }
    }

    private fun refreshJobLogs() {
        val jobs = store.listJobs().take(10)
        containerJobLogs.removeAllViews()
        if (jobs.isEmpty()) {
            tvJobEmpty.visibility = View.VISIBLE
            return
        }
        tvJobEmpty.visibility = View.GONE
        val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
        for (j in jobs) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(4, 10, 4, 10)
            }
            val icon = TextView(this).apply {
                text = if (j.success) "✅" else "❌"
                textSize = 15f
                setPadding(0, 0, 14, 0)
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this).apply {
                val typeAr = when (j.type) {
                    "SCAN" -> "سكان"
                    "COPY" -> "كوبي"
                    else -> "طباعة"
                }
                text = "$typeAr • ${j.deviceName} (${timeFmt.format(Date(j.timestampMs))})"
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            }
            val detail = TextView(this).apply {
                text = j.detail
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@MainActivity, if (j.success) R.color.text_secondary else R.color.danger))
            }
            info.addView(title)
            info.addView(detail)
            row.addView(icon)
            row.addView(info)
            containerJobLogs.addView(row)
        }
    }

    private fun showSendingDialog(title: String, message: String) {
        dismissSendingDialog()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(48, 36, 48, 36)
        }
        val bar = ProgressBar(this)
        val tv = TextView(this).apply {
            text = message
            textSize = 14f
            setPadding(32, 0, 0, 0)
        }
        row.addView(bar)
        row.addView(tv)
        sendingDialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(row)
            .setCancelable(false)
            .create()
        sendingDialog?.show()
    }

    private fun dismissSendingDialog() {
        runCatching { sendingDialog?.dismiss() }
        sendingDialog = null
    }

    private fun showResultDialog(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("حسناً", null)
            .show()
    }

    /**
     * Manual selection mDNS discovery: NEVER auto-adds printers.
     * Shows a selectable checklist dialog so the technician chooses which machine(s) to add.
     */
    private fun startDiscovery() {
        tvDiscoveryStatus.visibility = View.VISIBLE
        tvDiscoveryStatus.text = "جاري البحث عن ماكينات الطباعة على الشبكة المحلية (6 ثواني)..."
        val found = mutableListOf<PrinterConfig>()
        discovery.discover(
            durationMs = 6000L,
            onFound = { config ->
                if (found.none { it.ip == config.ip }) {
                    found.add(config)
                    tvDiscoveryStatus.text = "تم اكتشاف ${found.size} ماكينة على الشبكة — جاري استكمال البحث..."
                }
            },
            onFinished = {
                val all = discovery.getDiscovered()
                if (all.isEmpty()) {
                    tvDiscoveryStatus.text = "لم يتم العثور على طابعات تلقائياً — يمكنك الإضافة بالـ IP."
                    return@discover
                }
                tvDiscoveryStatus.text = "تم العثور على ${all.size} ماكينة. اختر ما تريد إضافته."
                showDiscoverySelectionDialog(all)
            }
        )
    }

    private fun showDiscoverySelectionDialog(candidates: List<PrinterConfig>) {
        val existingIps = store.list().map { it.ip }.toSet()
        val labels = candidates.map { c ->
            val tag = if (existingIps.contains(c.ip)) " [مضافة]" else ""
            "${c.name}\n${c.ip} • ${c.profile.label}$tag"
        }.toTypedArray()
        val checked = BooleanArray(candidates.size) { false }

        AlertDialog.Builder(this)
            .setTitle("اختر الماكينات التي تريد إضافتها")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("إضافة المحدد") { _, _ ->
                var addedCount = 0
                for (i in candidates.indices) {
                    if (checked[i]) {
                        val c = candidates[i]
                        store.save(c)
                        addedCount++
                    }
                }
                refreshList()
                if (addedCount > 0) {
                    Toast.makeText(this, "تمت إضافة $addedCount ماكينة. يمكنك الضغط على «تعديل» لتغيير البروتوكول.", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun testPrinter(printer: PrinterConfig) {
        Toast.makeText(this, "جاري اختبار ${printer.ip}:${printer.port}...", Toast.LENGTH_SHORT).show()
        scope.launch {
            val res = withContext(Dispatchers.IO) { PrintSender.testConnection(printer) }
            if (res.isSuccess) {
                showResultDialog("نجح الاتصال", "متصل بـ ${printer.name}\n${printer.ip}:${printer.port}\nزمن الاستجابة: ${res.getOrNull()} ms")
            } else {
                showResultDialog("فشل الاتصال", "تعذر الوصول إلى ${printer.ip}:${printer.port}\nتأكد من اتصال الواي فاي وتفعيل المنفذ.")
            }
        }
    }

    private fun querySnmp(printer: PrinterConfig) {
        Toast.makeText(this, "جاري قراءة الحبر والعداد من ${printer.ip}...", Toast.LENGTH_SHORT).show()
        scope.launch {
            val res = withContext(Dispatchers.IO) { SnmpClient.queryStatus(printer.ip) }
            val msg = res.getOrNull()?.let { report ->
                val sb = StringBuilder()
                sb.append("الموديل: ").append(report.description).append("\n")
                sb.append("العداد الكلي: ").append(report.totalPages?.toString() ?: "غير متاح").append("\n\n")
                if (report.supplies.isEmpty()) {
                    sb.append("لم ترد بيانات الأحبار (تأكد من تفعيل SNMP v1/v2c على الماكينة).")
                } else {
                    sb.append("الأحبار والمستهلكات:\n")
                    report.supplies.forEach { (name, pct) ->
                        sb.append("• ").append(name).append(": ").append(pct).append("\n")
                    }
                }
                sb.toString()
            } ?: ("تعذر قراءة SNMP: " + (res.exceptionOrNull()?.message ?: "تأكد من تفعيل SNMP v1/v2c على الماكينة"))

            AlertDialog.Builder(this@MainActivity)
                .setTitle("حالة الماكينة — ${printer.name}")
                .setMessage(msg)
                .setPositiveButton("حسناً", null)
                .show()
        }
    }

    private fun sendCmykTestPage(printer: PrinterConfig) {
        if (isSendingJob) return
        isSendingJob = true
        showSendingDialog("جاري الإرسال...", "جاري طباعة صفحة اختبار CMYK على ${printer.name}...")
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                val pdf = TestPageGenerator.generateCmykTestPdf(printer.name, printer.ip)
                PrintSender.sendPdf(printer, pdf, JobOptions(jobName = "FixPrint CMYK Test", copies = 1, color = true, dpi = 300))
            }
            isSendingJob = false
            dismissSendingDialog()
            if (res.isSuccess) {
                store.addJobLog("PRINT", printer.name, "صفحة اختبار CMYK", true)
                refreshJobLogs()
                showResultDialog("تم الإرسال بنجاح", "تم إرسال صفحة اختبار الألوان (CMYK) إلى ${printer.name}.")
            } else {
                val err = res.exceptionOrNull()?.message ?: "خطأ غير معروف"
                store.addJobLog("PRINT", printer.name, "فشل صفحة CMYK: $err", false)
                refreshJobLogs()
                showResultDialog("فشل الإرسال", err)
            }
        }
    }

    private fun printIdCard(front: Uri, back: Uri) {
        if (isSendingJob) return
        val printer = store.getLastSelectedDevice() ?: run {
            Toast.makeText(this, "أضف ماكينة أولاً", Toast.LENGTH_LONG).show()
            return
        }
        isSendingJob = true
        showSendingDialog("جاري الإرسال...", "جاري تجهيز البطاقة وإرسالها إلى ${printer.name}...")
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val pdf = PdfComposer.composeIdCardPdf(this@MainActivity, front, back)
                    PrintSender.sendPdf(printer, pdf, JobOptions(jobName = "ID Card A4", copies = 1, color = true, dpi = 300)).getOrThrow()
                }
            }
            isSendingJob = false
            dismissSendingDialog()
            if (res.isSuccess) {
                store.addJobLog("PRINT", printer.name, "بطاقة وش وضهر على A4", true)
                refreshJobLogs()
                showResultDialog("تم الإرسال بنجاح", "تم إرسال البطاقة (وش وضهر على A4) إلى ${printer.name}.")
            } else {
                val err = res.exceptionOrNull()?.message ?: "خطأ غير معروف"
                store.addJobLog("PRINT", printer.name, "فشل طباعة البطاقة: $err", false)
                refreshJobLogs()
                showResultDialog("فشل الطباعة", err)
            }
        }
    }

    private fun showPrinterDialog(existing: PrinterConfig?) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_printer, null)
        val etName = view.findViewById<EditText>(R.id.etName)
        val etIp = view.findViewById<EditText>(R.id.etIp)
        val etPort = view.findViewById<EditText>(R.id.etPort)
        val spProfile = view.findViewById<Spinner>(R.id.spProfile)
        val spProtocol = view.findViewById<Spinner>(R.id.spProtocol)
        val etIppPath = view.findViewById<EditText>(R.id.etIppPath)
        val spTray = view.findViewById<Spinner>(R.id.spTray)
        val etUserCode = view.findViewById<EditText>(R.id.etUserCode)
        val cbDefault = view.findViewById<CheckBox>(R.id.cbSetDefault)

        val profiles = PrinterProfile.values().toList()
        val protocols = PrintProtocol.values().toList()
        val trays = PaperTray.values().toList()

        spProfile.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, profiles.map { it.label })
        spProtocol.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, protocols.map { it.label })
        spTray.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, trays.map { it.label })

        var isInit = true
        spProtocol.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val selected = protocols[pos]
                if (!isInit) etPort.setText(selected.defaultPort.toString())
                etIppPath.visibility = if (selected == PrintProtocol.IPP_631) View.VISIBLE else View.GONE
            }
        }

        if (existing != null) {
            etName.setText(existing.name)
            etIp.setText(existing.ip)
            etPort.setText(existing.port.toString())
            spProfile.setSelection(profiles.indexOf(existing.profile).coerceAtLeast(0))
            spProtocol.setSelection(protocols.indexOf(existing.protocol).coerceAtLeast(0))
            etIppPath.setText(existing.ippPath)
            spTray.setSelection(trays.indexOf(existing.defaultTray).coerceAtLeast(0))
            etUserCode.setText(existing.userCode)
            cbDefault.isChecked = existing.isDefault
        } else {
            spProfile.setSelection(0) // Default Xerox AltaLink
            etPort.setText("9100")
            spProtocol.setSelection(0) // Default Raw 9100 (بدون PJL)
            etIppPath.setText("/ipp/print")
            cbDefault.isChecked = store.list().isEmpty()
        }
        etIppPath.visibility = if (protocols[spProtocol.selectedItemPosition] == PrintProtocol.IPP_631) View.VISIBLE else View.GONE
        isInit = false

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "إضافة ماكينة جديدة" else "تعديل الماكينة")
            .setView(view)
            .setPositiveButton("حفظ") { _, _ ->
                val ip = etIp.text.toString().trim()
                if (ip.isEmpty()) {
                    Toast.makeText(this, "اكتب عنوان الـ IP", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val profile = profiles[spProfile.selectedItemPosition]
                val protocol = protocols[spProtocol.selectedItemPosition]
                val port = etPort.text.toString().toIntOrNull() ?: protocol.defaultPort
                val config = PrinterConfig(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = etName.text.toString().trim().ifEmpty { "${profile.brand.label} $ip" },
                    ip = ip,
                    port = port,
                    protocol = protocol,
                    brand = profile.brand,
                    profile = profile,
                    ippPath = etIppPath.text.toString().trim().ifEmpty { "/ipp/print" },
                    defaultTray = trays[spTray.selectedItemPosition],
                    userCode = etUserCode.text.toString().trim(),
                    isDefault = cbDefault.isChecked
                )
                store.save(config)
                refreshList()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }
}
