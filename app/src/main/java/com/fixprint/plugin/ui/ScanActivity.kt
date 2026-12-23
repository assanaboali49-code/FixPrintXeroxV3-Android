package com.fixprint.plugin.ui

import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.fixprint.plugin.R
import com.fixprint.plugin.data.PrinterConfig
import com.fixprint.plugin.data.PrinterStore
import com.fixprint.plugin.data.ScanSourceOption
import com.fixprint.plugin.network.EsclScanner
import com.fixprint.plugin.network.ScanSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ScanActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var store: PrinterStore
    private var printers: List<PrinterConfig> = emptyList()

    private var savedUri: Uri? = null
    private var savedMime: String = "application/pdf"
    private var savedFileName: String = "XeroxScan.pdf"
    private var lastScannedBytes: ByteArray? = null
    private var collectedRawPages = mutableListOf<ByteArray>()
    private var lastUsedSource: String = "Platen"
    private var lastUsedDpi: Int = 300
    private var lastScanSettings: ScanSettings? = null
    private var lastPrinter: PrinterConfig? = null
    private var lastBaseName: String = ""
    private var isScanning = false
    private var popupDialog: AlertDialog? = null

    private lateinit var tvStatus: TextView
    private lateinit var btnStart: Button

    private data class OrigSize(val label: String, val wUnits: Int, val hUnits: Int)

    private val saveAsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { destUri: Uri? ->
        val bytes = lastScannedBytes ?: return@registerForActivityResult
        if (destUri == null) return@registerForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(destUri)?.use { it.write(bytes) }
                        ?: throw IllegalStateException("تعذر الكتابة في المسار المحدد")
                }.isSuccess
            }
            if (ok) {
                savedUri = destUri
                Toast.makeText(this@ScanActivity, "تم الحفظ في الفولدر الذي اخترته بنجاح ✓", Toast.LENGTH_LONG).show()
                tvStatus.text = "تم الحفظ في المكان الذي اخترته: $savedFileName"
            } else {
                Toast.makeText(this@ScanActivity, "تعذر الحفظ في المسار المختار", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        store = PrinterStore(this)
        printers = store.list()
        if (printers.isEmpty()) {
            Toast.makeText(this, "أضف ماكينة أولاً من الشاشة الرئيسية", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val spPrinter = findViewById<Spinner>(R.id.spScanPrinter)
        val etFileName = findViewById<EditText>(R.id.etScanFileName)
        val spFormat = findViewById<Spinner>(R.id.spScanFormat)
        val spDpi = findViewById<Spinner>(R.id.spScanDpi)
        val spColor = findViewById<Spinner>(R.id.spScanColor)
        val spSource = findViewById<Spinner>(R.id.spScanSource)
        val swDuplex = findViewById<SwitchCompat>(R.id.swScanDuplex)
        val swLandscape = findViewById<SwitchCompat>(R.id.swScanLandscape)
        val spOrigSize = findViewById<Spinner>(R.id.spScanOriginalSize)
        btnStart = findViewById(R.id.btnStartScan)
        tvStatus = findViewById(R.id.tvScanStatus)

        // Default Original orientation: Landscape (matches AltaLink/VersaLink 5102x3507 bounds)
        swLandscape.isChecked = true

        spPrinter.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, printers.map { "${it.name} (${it.ip})" })
        val last = store.getLastSelectedDevice()
        spPrinter.setSelection(printers.indexOfFirst { it.id == last?.id }.coerceAtLeast(0))
        spPrinter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                store.setLastSelectedDevice(printers[pos].id)
            }
        }

        etFileName.setText(generateUniqueBaseName())

        val formats = listOf("application/pdf" to "PDF", "image/jpeg" to "JPG صورة")
        spFormat.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, formats.map { it.second })

        val dpis = listOf(150, 200, 300, 600)
        spDpi.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, dpis.map { "$it DPI" })
        spDpi.setSelection(2)

        val colors = listOf("RGB24" to "ألوان (Color)", "Grayscale8" to "رمادي (Grayscale)", "BlackAndWhite1" to "أبيض وأسود (B&W)")
        spColor.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, colors.map { it.second })

        val sources = ScanSourceOption.values().toList()
        spSource.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, sources.map { it.label })
        spSource.setSelection(0)

        val origSizes = listOf(
            OrigSize("تلقائي / A4 (21×29.7 سم)", 2480, 3507),
            OrigSize("A3 (29.7×42 سم)", 3507, 4960),
            OrigSize("A5 (14.8×21 سم)", 1748, 2480),
            OrigSize("Letter (21.6×27.9 سم)", 2550, 3300),
            OrigSize("Legal (21.6×35.6 سم)", 2550, 4200)
        )
        spOrigSize.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, origSizes.map { it.label })

        // Add compact File Size option (Original vs Compressed PDF) right above Start Scan (no XML change needed!)
        val uiPrefs = getSharedPreferences("fixprint_onetouch", MODE_PRIVATE)
        val swCompressPdf = SwitchCompat(this).apply {
            text = "حجم ملف PDF مضغوط (أصغر للمشاركة)"
            textSize = 13f
            isChecked = uiPrefs.getBoolean("compress_pdf", false)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * resources.displayMetrics.density).toInt()
            }
            setOnCheckedChangeListener { _, isChecked ->
                uiPrefs.edit().putBoolean("compress_pdf", isChecked).apply()
            }
        }
        (btnStart.parent as? ViewGroup)?.let { parent ->
            val btnIdx = parent.indexOfChild(btnStart)
            if (btnIdx >= 0) parent.addView(swCompressPdf, btnIdx)
        }

        // Add compact One-Touch Preset bar right above the Start Scan button (no XML change needed!)
        injectOneTouchBar(
            anchor = btnStart,
            spFormat = spFormat,
            spDpi = spDpi,
            spColor = spColor,
            spSource = spSource,
            swDuplex = swDuplex,
            swLandscape = swLandscape,
            spOrigSize = spOrigSize
        )

        btnStart.setOnClickListener {
            if (isScanning) return@setOnClickListener
            val printer = printers[spPrinter.selectedItemPosition]
            val fmt = formats[spFormat.selectedItemPosition].first
            val chosenSize = origSizes[spOrigSize.selectedItemPosition]
            val chosenSource = sources[spSource.selectedItemPosition]
            val chosenDpi = dpis[spDpi.selectedItemPosition]
            val baseName = etFileName.text.toString().trim().ifEmpty { generateUniqueBaseName() }
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")

            collectedRawPages.clear()
            lastPrinter = printer
            lastBaseName = baseName
            lastScanSettings = ScanSettings(
                sourceOption = chosenSource,
                dpi = chosenDpi,
                colorMode = colors[spColor.selectedItemPosition].first,
                format = fmt,
                duplex = swDuplex.isChecked,
                landscape = swLandscape.isChecked,
                widthUnits = chosenSize.wUnits,
                heightUnits = chosenSize.hUnits,
                compressPdf = swCompressPdf.isChecked
            )

            runScanStep(appendFromGlass = false) {
                etFileName.setText(generateUniqueBaseName())
            }
        }
    }

    private fun injectOneTouchBar(
        anchor: Button,
        spFormat: Spinner,
        spDpi: Spinner,
        spColor: Spinner,
        spSource: Spinner,
        swDuplex: SwitchCompat,
        swLandscape: SwitchCompat,
        spOrigSize: Spinner
    ) {
        val parent = anchor.parent as? ViewGroup ?: return
        val idx = parent.indexOfChild(anchor)
        if (idx < 0) return

        val prefs = getSharedPreferences("fixprint_onetouch", MODE_PRIVATE)
        val key = "scan_presets"

        fun loadPresets(): JSONArray {
            val raw = prefs.getString(key, "[]") ?: "[]"
            return runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        }

        fun savePresets(arr: JSONArray) {
            prefs.edit().putString(key, arr.toString()).apply()
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * resources.displayMetrics.density).toInt()
            }
        }

        val btnOneTouch = Button(this).apply {
            text = "⚡ لمسة واحدة"
            textSize = 12f
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * resources.displayMetrics.density).toInt()
            }
            setOnClickListener {
                val arr = loadPresets()
                if (arr.length() == 0) {
                    Toast.makeText(this@ScanActivity, "لا توجد قوالب محفوظة بعد — اضغط «حفظ كقالب»", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val names = Array(arr.length()) { i -> arr.getJSONObject(i).optString("name", "قالب ${i + 1}") }
                AlertDialog.Builder(this@ScanActivity)
                    .setTitle("قوالب السكان (لمسة واحدة)")
                    .setItems(names) { _, which ->
                        val obj = arr.getJSONObject(which)
                        spFormat.setSelection(obj.optInt("fmt", 0).coerceIn(0, spFormat.count - 1))
                        spDpi.setSelection(obj.optInt("dpi", 2).coerceIn(0, spDpi.count - 1))
                        spColor.setSelection(obj.optInt("color", 0).coerceIn(0, spColor.count - 1))
                        spSource.setSelection(obj.optInt("src", 0).coerceIn(0, spSource.count - 1))
                        spOrigSize.setSelection(obj.optInt("size", 0).coerceIn(0, spOrigSize.count - 1))
                        swDuplex.isChecked = obj.optBoolean("duplex", false)
                        swLandscape.isChecked = obj.optBoolean("landscape", true)
                        Toast.makeText(this@ScanActivity, "تم تطبيق قالب: ${names[which]}", Toast.LENGTH_SHORT).show()
                    }
                    .setNeutralButton("حذف قالب") { _, _ ->
                        AlertDialog.Builder(this@ScanActivity)
                            .setTitle("اختر القالب المراد حذفه")
                            .setItems(names) { _, delIdx ->
                                val next = JSONArray()
                                for (i in 0 until arr.length()) {
                                    if (i != delIdx) next.put(arr.getJSONObject(i))
                                }
                                savePresets(next)
                                Toast.makeText(this@ScanActivity, "تم حذف القالب", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton("إلغاء", null)
                            .show()
                    }
                    .setNegativeButton("إغلاق", null)
                    .show()
            }
        }

        val btnSavePreset = Button(this).apply {
            text = "💾 حفظ كقالب"
            textSize = 12f
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val input = EditText(this@ScanActivity).apply {
                    hint = "مثلاً: عقد وش وضهر"
                    setPadding(36, 28, 36, 28)
                }
                AlertDialog.Builder(this@ScanActivity)
                    .setTitle("تسمية قالب لمسة واحدة")
                    .setView(input)
                    .setPositiveButton("حفظ") { _, _ ->
                        val name = input.text.toString().trim().ifEmpty { "قالب سكان" }
                        val arr = loadPresets()
                        arr.put(JSONObject().apply {
                            put("name", name)
                            put("fmt", spFormat.selectedItemPosition)
                            put("dpi", spDpi.selectedItemPosition)
                            put("color", spColor.selectedItemPosition)
                            put("src", spSource.selectedItemPosition)
                            put("size", spOrigSize.selectedItemPosition)
                            put("duplex", swDuplex.isChecked)
                            put("landscape", swLandscape.isChecked)
                        })
                        savePresets(arr)
                        Toast.makeText(this@ScanActivity, "تم حفظ القالب: $name ✓", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
            }
        }

        row.addView(btnOneTouch)
        row.addView(btnSavePreset)
        parent.addView(row, idx)
    }

    private fun runScanStep(appendFromGlass: Boolean, onFirstSuccess: (() -> Unit)? = null) {
        val printer = lastPrinter ?: return
        val baseSettings = lastScanSettings ?: return
        val settings = if (appendFromGlass) {
            baseSettings.copy(sourceOption = ScanSourceOption.PLATEN, duplex = false, format = "image/jpeg")
        } else {
            baseSettings
        }

        isScanning = true
        btnStart.isEnabled = false
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        popupDialog?.dismiss()
        tvStatus.text = if (appendFromGlass) {
            "جاري سحب الصفحة التالية (${collectedRawPages.size + 1}) من الزجاج..."
        } else {
            "جاري تحضير السكان من ${printer.name}..."
        }

        scope.launch {
            var streamedJpgCount = 0
            var firstStreamedJpgUri: Uri? = null
            var firstStreamedJpgName: String? = null
            var totalStreamedJpgBytes = 0L

            val res = try {
                withContext(Dispatchers.IO) {
                runCatching {
                    val isJpgMultiMode = !appendFromGlass && settings.format != "application/pdf"
                    val cleanJpgBase = lastBaseName.removeSuffix(".pdf").removeSuffix(".jpg").removeSuffix(".jpeg")

                    val scanResult = EsclScanner.scan(
                        ip = printer.ip,
                        settings = settings,
                        context = this@ScanActivity,
                        onSaveJpgPage = if (isJpgMultiMode) { pageIdx, pageFile, usedSource ->
                            val fileName = if (usedSource == "Feeder") {
                                String.format(Locale.US, "%s_%03d.jpg", cleanJpgBase, pageIdx)
                            } else {
                                buildUniqueFileName(cleanJpgBase, "jpg")
                            }
                            val saved = saveFileToDownloads(fileName, "image/jpeg", pageFile)
                            if (saved != null) {
                                streamedJpgCount++
                                totalStreamedJpgBytes += pageFile.length()
                                if (firstStreamedJpgUri == null) {
                                    firstStreamedJpgUri = saved
                                    firstStreamedJpgName = fileName
                                }
                            }
                        } else null
                    ) { msg ->
                        runOnUiThread { tvStatus.text = msg }
                    }.getOrThrow()

                    if (appendFromGlass) {
                        val incoming = if (baseSettings.compressPdf) {
                            scanResult.rawPages.map { EsclScanner.compressJpegBytes(it) }
                        } else {
                            scanResult.rawPages
                        }
                        collectedRawPages.addAll(incoming)
                        val pdfPages = if (baseSettings.compressPdf) {
                            collectedRawPages.map { EsclScanner.compressJpegBytes(it) }
                        } else {
                            collectedRawPages
                        }
                        val pdfBytes = EsclScanner.wrapJpegsToPdf(pdfPages, this@ScanActivity)
                        val uniqueName = buildUniqueFileName(lastBaseName, "pdf")
                        val uri = saveToDownloads(uniqueName, "application/pdf", pdfBytes)
                        Triple(uri, uniqueName, pdfBytes to "application/pdf") to collectedRawPages.size
                    } else if (isJpgMultiMode && streamedJpgCount > 0) {
                        lastUsedSource = scanResult.usedSource
                        lastUsedDpi = scanResult.usedDpi
                        collectedRawPages.clear()
                        collectedRawPages.addAll(scanResult.rawPages)
                        val labelName = firstStreamedJpgName ?: buildUniqueFileName(cleanJpgBase, "jpg")
                        Triple(firstStreamedJpgUri, labelName, scanResult.fileBytes to "image/jpeg") to streamedJpgCount
                    } else {
                        lastUsedSource = scanResult.usedSource
                        lastUsedDpi = scanResult.usedDpi
                        collectedRawPages.clear()
                        collectedRawPages.addAll(scanResult.rawPages)
                        val ext = if (scanResult.mimeType == "application/pdf") "pdf" else "jpg"
                        val uniqueName = buildUniqueFileName(lastBaseName, ext)
                        val uri = saveToDownloads(uniqueName, scanResult.mimeType, scanResult.fileBytes)
                        Triple(uri, uniqueName, scanResult.fileBytes to scanResult.mimeType) to scanResult.pageCount
                    }
                }
                }
            } finally {
                isScanning = false
                btnStart.isEnabled = true
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            val pair = res.getOrNull()
            if (pair != null) {
                val (triple, totalPages) = pair
                val (uri, fileName, dataPair) = triple
                val (finalBytes, finalMime) = dataPair

                savedUri = uri
                savedMime = finalMime
                savedFileName = fileName
                lastScannedBytes = finalBytes

                val srcAr = if (lastUsedSource == "Feeder") "الفيدر" else "الزجاج"
                val displayBytes = if (streamedJpgCount > 0) totalStreamedJpgBytes else finalBytes.size.toLong()
                val sizeLabel = if (displayBytes >= 1024L * 1024L) {
                    String.format(Locale.US, "%.1f MB", displayBytes / (1024.0 * 1024.0))
                } else {
                    "${(displayBytes / 1024L).coerceAtLeast(1)} KB"
                }
                tvStatus.text = if (streamedJpgCount > 1) {
                    "تم حفظ $streamedJpgCount صورة JPG مرقمة ($sizeLabel • $srcAr • ${lastUsedDpi} DPI)"
                } else {
                    "تم السكان بنجاح ($totalPages صفحة • $sizeLabel • $srcAr • ${lastUsedDpi} DPI)"
                }
                if (!appendFromGlass) onFirstSuccess?.invoke()
                store.addJobLog("SCAN", printer.name, "$fileName ($totalPages ص • ${lastUsedDpi} DPI)", true)

                showScanPreviewPopup(fileName, finalBytes, finalMime, totalPages)
            } else {
                val msg = res.exceptionOrNull()?.message ?: "خطأ غير معروف"
                tvStatus.text = "فشل السكان: $msg"
                store.addJobLog("SCAN", printer.name, msg, false)
                AlertDialog.Builder(this@ScanActivity)
                    .setTitle("فشل السكان")
                    .setMessage(msg)
                    .setPositiveButton("حسناً", null)
                    .show()
            }
        }
    }

    private fun showScanPreviewPopup(fileName: String, bytes: ByteArray, mime: String, pageCount: Int) {
        popupDialog?.dismiss()
        var currentPage = 0
        var previewFile: File? = null
        var actualCount = pageCount

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 24, 36, 20)
        }

        val info = TextView(this).apply {
            text = "$fileName\n$pageCount صفحة • ${lastUsedDpi} DPI"
            textSize = 13f
            setPadding(0, 0, 0, 12)
        }
        root.addView(info)

        val iv = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (260 * resources.displayMetrics.density).toInt()
            )
            setBackgroundColor(Color.parseColor("#CBD5E1"))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        root.addView(iv)

        val pagerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = if (mime == "application/pdf" && pageCount > 1) View.VISIBLE else View.GONE
        }
        val tvPage = TextView(this).apply {
            text = "1 / $pageCount"
            textSize = 13f
            setPadding(24, 0, 24, 0)
        }

        fun loadPdfPage(idx: Int) {
            val f = previewFile ?: return
            tvPage.text = "${idx + 1} / $actualCount"
            scope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching {
                        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                            PdfRenderer(pfd).use { r ->
                                val safe = idx.coerceIn(0, (r.pageCount - 1).coerceAtLeast(0))
                                r.openPage(safe).use { p ->
                                    val s = 900f / maxOf(p.width, p.height).toFloat()
                                    val out = Bitmap.createBitmap((p.width * s).toInt().coerceAtLeast(1), (p.height * s).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                                    out.eraseColor(Color.WHITE)
                                    p.render(out, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    out
                                }
                            }
                        }
                    }.getOrNull()
                }
                if (bmp != null) iv.setImageBitmap(bmp)
            }
        }

        val btnPrev = Button(this).apply {
            text = "◀"
            setOnClickListener {
                if (currentPage > 0) {
                    currentPage--
                    loadPdfPage(currentPage)
                }
            }
        }
        val btnNext = Button(this).apply {
            text = "▶"
            setOnClickListener {
                if (currentPage < actualCount - 1) {
                    currentPage++
                    loadPdfPage(currentPage)
                }
            }
        }
        pagerRow.addView(btnPrev)
        pagerRow.addView(tvPage)
        pagerRow.addView(btnNext)
        root.addView(pagerRow)

        if (mime == "application/pdf") {
            scope.launch {
                val cnt = withContext(Dispatchers.IO) {
                    runCatching {
                        val tmp = File(cacheDir, "popup_scan_preview.pdf")
                        FileOutputStream(tmp).use { it.write(bytes) }
                        previewFile = tmp
                        ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                            PdfRenderer(pfd).use { it.pageCount }
                        }
                    }.getOrDefault(pageCount)
                }
                actualCount = cnt
                pagerRow.visibility = if (cnt > 1) View.VISIBLE else View.GONE
                loadPdfPage(0)
            }
        } else {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            iv.setImageBitmap(bmp)
        }

        val btnAddGlassPage = Button(this).apply {
            text = "+ إضافة صفحة أخرى من الزجاج"
            visibility = if (lastScanSettings?.format == "application/pdf" && (lastUsedSource == "Platen" || lastScanSettings?.sourceOption == ScanSourceOption.PLATEN)) View.VISIBLE else View.GONE
            setOnClickListener {
                popupDialog?.dismiss()
                runScanStep(appendFromGlass = true)
            }
        }
        val btnOpen = Button(this).apply {
            text = "فتح الملف مباشرة"
            setOnClickListener { openSavedFile() }
        }
        val btnSaveAs = Button(this).apply {
            text = "حفظ في فولدر من اختياري"
            setOnClickListener { saveAsLauncher.launch(savedFileName) }
        }
        val btnShare = Button(this).apply {
            text = "مشاركة (واتساب / غيره)"
            setOnClickListener { shareSavedFile() }
        }
        root.addView(btnAddGlassPage)
        root.addView(btnOpen)
        root.addView(btnSaveAs)
        root.addView(btnShare)

        popupDialog = AlertDialog.Builder(this)
            .setTitle("معاينة السكان")
            .setView(root)
            .setNegativeButton("إغلاق", null)
            .create()
        popupDialog?.show()
    }

    private fun openSavedFile() {
        val uri = savedUri
        if (uri == null) {
            Toast.makeText(this, "اضغط «حفظ في فولدر من اختياري» أولاً", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, savedMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(Intent.createChooser(viewIntent, "فتح الملف باستخدام"))
        }.onFailure {
            Toast.makeText(this, "لم يتم العثور على تطبيق مناسب لفتح الملف", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareSavedFile() {
        val uri = savedUri ?: return
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = savedMime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, "مشاركة ملف السكان"))
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
        popupDialog?.dismiss()
        scope.cancel()
        super.onDestroy()
    }

    private fun generateUniqueBaseName(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
        return "XeroxScan_${fmt.format(Date())}"
    }

    private fun buildUniqueFileName(base: String, ext: String): String {
        val cleanBase = base.removeSuffix(".pdf").removeSuffix(".jpg").removeSuffix(".jpeg")
        val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        return if (cleanBase.matches(Regex(".*\\d{2}-\\d{2}-\\d{2}$"))) {
            "$cleanBase.$ext"
        } else {
            "${cleanBase}_$stamp.$ext"
        }
    }

    private fun saveFileToDownloads(fileName: String, mime: String, srcFile: File): Uri? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FixPrint")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return null
            contentResolver.openOutputStream(uri)?.use { out ->
                srcFile.inputStream().use { input -> input.copyTo(out, 32768) }
            }
            uri
        } else {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "FixPrint")
            dir.mkdirs()
            val file = File(dir, fileName)
            srcFile.copyTo(file, overwrite = true)
            Uri.fromFile(file)
        }
    }.getOrNull()

    private fun saveToDownloads(fileName: String, mime: String, bytes: ByteArray): Uri? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FixPrint")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return null
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            uri
        } else {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "FixPrint")
            dir.mkdirs()
            val file = File(dir, fileName)
            FileOutputStream(file).use { it.write(bytes) }
            Uri.fromFile(file)
        }
    }.getOrNull()
}
