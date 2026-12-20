package com.fixprint.plugin.ui

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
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
    private var isScanning = false

    private data class OrigSize(val label: String, val wUnits: Int, val hUnits: Int)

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
        val btnStart = findViewById<Button>(R.id.btnStartScan)
        val tvStatus = findViewById<TextView>(R.id.tvScanStatus)
        val btnShare = findViewById<Button>(R.id.btnShareScan)

        spPrinter.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, printers.map { "${it.name} (${it.ip})" })
        val last = store.getLastSelectedDevice()
        val lastIdx = printers.indexOfFirst { it.id == last?.id }.coerceAtLeast(0)
        spPrinter.setSelection(lastIdx)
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
        spDpi.setSelection(2) // Default 300 DPI

        val colors = listOf("RGB24" to "ألوان (Color)", "Grayscale8" to "رمادي (Grayscale)", "BlackAndWhite1" to "أبيض وأسود (B&W)")
        spColor.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, colors.map { it.second })

        val sources = ScanSourceOption.values().toList()
        spSource.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, sources.map { it.label })
        spSource.setSelection(0) // Default AUTO

        val origSizes = listOf(
            OrigSize("تلقائي / A4 (21×29.7 سم)", 2480, 3508),
            OrigSize("A3 (29.7×42 سم)", 3508, 4960),
            OrigSize("A5 (14.8×21 سم)", 1748, 2480),
            OrigSize("Letter (21.6×27.9 سم)", 2550, 3300),
            OrigSize("Legal (21.6×35.6 سم)", 2550, 4200)
        )
        spOrigSize.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, origSizes.map { it.label })

        btnStart.setOnClickListener {
            if (isScanning) return@setOnClickListener
            val printer = printers[spPrinter.selectedItemPosition]
            val fmt = formats[spFormat.selectedItemPosition].first
            val chosenSize = origSizes[spOrigSize.selectedItemPosition]
            val chosenSource = sources[spSource.selectedItemPosition]
            val chosenDpi = dpis[spDpi.selectedItemPosition]
            val baseName = etFileName.text.toString().trim().ifEmpty { generateUniqueBaseName() }
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")

            val settings = ScanSettings(
                sourceOption = chosenSource,
                dpi = chosenDpi,
                colorMode = colors[spColor.selectedItemPosition].first,
                format = fmt,
                duplex = swDuplex.isChecked,
                landscape = swLandscape.isChecked,
                widthUnits = chosenSize.wUnits,
                heightUnits = chosenSize.hUnits
            )

            isScanning = true
            btnStart.isEnabled = false
            btnShare.visibility = View.GONE
            tvStatus.text = "جاري تحضير السكان من ${printer.name}..."

            scope.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        val scanResult = EsclScanner.scan(printer.ip, settings) { progressMsg ->
                            runOnUiThread { tvStatus.text = progressMsg }
                        }.getOrThrow()

                        val ext = if (scanResult.mimeType == "application/pdf") "pdf" else "jpg"
                        val uniqueName = buildUniqueFileName(baseName, ext)
                        val uri = saveToDownloads(uniqueName, scanResult.mimeType, scanResult.fileBytes)
                            ?: throw IllegalStateException("تعذر حفظ الملف في Downloads/FixPrint")
                        Triple(uri, uniqueName, scanResult)
                    }
                }

                isScanning = false
                btnStart.isEnabled = true

                val triple = res.getOrNull()
                if (triple != null) {
                    val (uri, fileName, scanResult) = triple
                    savedUri = uri
                    savedMime = scanResult.mimeType
                    val srcArabic = if (scanResult.usedSource == "Feeder") "الفيدر" else "الزجاج"
                    val summary = "تم الحفظ بنجاح (${scanResult.pageCount} صفحة • $srcArabic • ${scanResult.usedDpi} DPI):\nDownloads/FixPrint/$fileName"
                    tvStatus.text = summary
                    btnShare.visibility = View.VISIBLE
                    // Rotate filename automatically for next scan so it never overwrites
                    etFileName.setText(generateUniqueBaseName())
                    store.addJobLog("SCAN", printer.name, "$fileName (${scanResult.pageCount} ص • ${scanResult.usedDpi} DPI)", true)
                } else {
                    val msg = res.exceptionOrNull()?.message ?: "خطأ غير معروف"
                    tvStatus.text = "فشل السكان: $msg"
                    store.addJobLog("SCAN", printer.name, msg, false)
                }
            }
        }

        btnShare.setOnClickListener {
            val uri = savedUri ?: return@setOnClickListener
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = savedMime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "مشاركة ملف السكان"))
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun generateUniqueBaseName(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
        return "XeroxScan_${fmt.format(Date())}"
    }

    private fun buildUniqueFileName(base: String, ext: String): String {
        val cleanBase = base.removeSuffix(".pdf").removeSuffix(".jpg").removeSuffix(".jpeg")
        // Always ensure timestamp suffix if user edited a static name
        val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        return if (cleanBase.matches(Regex(".*\\d{2}-\\d{2}-\\d{2}$"))) {
            "$cleanBase.$ext"
        } else {
            "${cleanBase}_$stamp.$ext"
        }
    }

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
