package com.fixprint.plugin.ui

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
import android.view.View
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
import com.google.android.material.card.MaterialCardView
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
    private var savedFileName: String = "XeroxScan.pdf"
    private var lastScannedBytes: ByteArray? = null
    private var previewPdfFile: File? = null
    private var previewPageCount: Int = 1
    private var currentPreviewPage: Int = 0
    private var isScanning = false

    private lateinit var cardPreview: MaterialCardView
    private lateinit var tvPreviewTitle: TextView
    private lateinit var ivPreview: ImageView
    private lateinit var rowPager: LinearLayout
    private lateinit var tvPageIndicator: TextView
    private lateinit var tvStatus: TextView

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
                Toast.makeText(this@ScanActivity, "تم حفظ الملف في المكان المختار بنجاح", Toast.LENGTH_LONG).show()
                tvStatus.text = "تم الحفظ بنجاح في الفولدر الذي اخترته: $savedFileName"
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
        val btnStart = findViewById<Button>(R.id.btnStartScan)
        tvStatus = findViewById(R.id.tvScanStatus)

        cardPreview = findViewById(R.id.cardScanPreview)
        tvPreviewTitle = findViewById(R.id.tvPreviewTitle)
        ivPreview = findViewById(R.id.ivScanPreview)
        rowPager = findViewById(R.id.rowPreviewPager)
        tvPageIndicator = findViewById(R.id.tvPageIndicator)
        val btnPrev = findViewById<Button>(R.id.btnPrevPage)
        val btnNext = findViewById<Button>(R.id.btnNextPage)
        val btnOpen = findViewById<Button>(R.id.btnOpenScan)
        val btnSaveAs = findViewById<Button>(R.id.btnSaveAsScan)
        val btnShare = findViewById<Button>(R.id.btnShareScan)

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

        btnPrev.setOnClickListener {
            if (currentPreviewPage > 0) {
                currentPreviewPage--
                showPdfPreviewPage(currentPreviewPage)
            }
        }
        btnNext.setOnClickListener {
            if (currentPreviewPage < previewPageCount - 1) {
                currentPreviewPage++
                showPdfPreviewPage(currentPreviewPage)
            }
        }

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
            cardPreview.visibility = View.GONE
            tvStatus.text = "جاري تحضير السكان من ${printer.name}..."

            scope.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        val scanResult = EsclScanner.scan(printer.ip, settings) { progressMsg ->
                            runOnUiThread { tvStatus.text = progressMsg }
                        }.getOrThrow()

                        val ext = if (scanResult.mimeType == "application/pdf") "pdf" else "jpg"
                        val uniqueName = buildUniqueFileName(baseName, ext)
                        // Auto-save backup copy to Downloads/FixPrint so the file is never lost
                        val uri = saveToDownloads(uniqueName, scanResult.mimeType, scanResult.fileBytes)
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
                    savedFileName = fileName
                    lastScannedBytes = scanResult.fileBytes

                    val srcArabic = if (scanResult.usedSource == "Feeder") "الفيدر" else "الزجاج"
                    tvStatus.text = "تم السكان بنجاح (${scanResult.pageCount} صفحة • $srcArabic • ${scanResult.usedDpi} DPI) — نسخة احتياطية في Downloads/FixPrint/$fileName"
                    tvPreviewTitle.text = "$fileName (${scanResult.pageCount} صفحة • ${scanResult.usedDpi} DPI)"
                    renderPreview(scanResult.fileBytes, scanResult.mimeType)
                    cardPreview.visibility = View.VISIBLE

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

        btnOpen.setOnClickListener {
            val uri = savedUri
            if (uri == null) {
                Toast.makeText(this, "اضغط «حفظ في مكان آخر» أولاً لفتح الملف", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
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

        btnSaveAs.setOnClickListener {
            if (lastScannedBytes == null) return@setOnClickListener
            saveAsLauncher.launch(savedFileName)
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

    private fun renderPreview(bytes: ByteArray, mime: String) {
        currentPreviewPage = 0
        if (mime == "application/pdf") {
            scope.launch {
                val count = withContext(Dispatchers.IO) {
                    runCatching {
                        val tmp = File(cacheDir, "scan_preview_last.pdf")
                        FileOutputStream(tmp).use { it.write(bytes) }
                        previewPdfFile = tmp
                        ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                            PdfRenderer(pfd).use { it.pageCount }
                        }
                    }.getOrDefault(0)
                }
                if (count > 0) {
                    previewPageCount = count
                    rowPager.visibility = if (count > 1) View.VISIBLE else View.GONE
                    showPdfPreviewPage(0)
                } else {
                    rowPager.visibility = View.GONE
                    ivPreview.setImageBitmap(null)
                }
            }
        } else {
            previewPdfFile = null
            previewPageCount = 1
            rowPager.visibility = View.GONE
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ivPreview.setImageBitmap(bmp)
        }
    }

    private fun showPdfPreviewPage(pageIndex: Int) {
        val file = previewPdfFile ?: return
        tvPageIndicator.text = "${pageIndex + 1} / $previewPageCount"
        scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching {
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        PdfRenderer(pfd).use { renderer ->
                            val idx = pageIndex.coerceIn(0, (renderer.pageCount - 1).coerceAtLeast(0))
                            renderer.openPage(idx).use { page ->
                                val scale = 900f / maxOf(page.width, page.height).toFloat()
                                val w = (page.width * scale).toInt().coerceAtLeast(1)
                                val h = (page.height * scale).toInt().coerceAtLeast(1)
                                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                out.eraseColor(Color.WHITE)
                                page.render(out, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                out
                            }
                        }
                    }
                }.getOrNull()
            }
            if (bmp != null) ivPreview.setImageBitmap(bmp)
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
