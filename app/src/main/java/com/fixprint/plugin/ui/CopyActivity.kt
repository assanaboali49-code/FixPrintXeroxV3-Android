package com.fixprint.plugin.ui

import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.fixprint.plugin.R
import com.fixprint.plugin.data.CopyDuplexOption
import com.fixprint.plugin.data.PaperSizeOption
import com.fixprint.plugin.data.PrinterConfig
import com.fixprint.plugin.data.PrinterStore
import com.fixprint.plugin.data.ScanSourceOption
import com.fixprint.plugin.network.EsclScanner
import com.fixprint.plugin.network.JobOptions
import com.fixprint.plugin.network.PrintSender
import com.fixprint.plugin.network.ScanSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CopyActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var store: PrinterStore
    private var printers: List<PrinterConfig> = emptyList()
    private var quantity = 1
    private var isCopying = false

    private data class OrigSize(val label: String, val wUnits: Int, val hUnits: Int)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_copy)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        store = PrinterStore(this)
        printers = store.list()
        if (printers.isEmpty()) {
            Toast.makeText(this, "أضف ماكينة أولاً من الشاشة الرئيسية", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val spPrinter = findViewById<Spinner>(R.id.spCopyPrinter)
        val tvQty = findViewById<TextView>(R.id.tvCopyQty)
        val btnMinus = findViewById<Button>(R.id.btnQtyMinus)
        val btnPlus = findViewById<Button>(R.id.btnQtyPlus)
        val spOutputSize = findViewById<Spinner>(R.id.spCopyOutputSize)
        val spDpi = findViewById<Spinner>(R.id.spCopyDpi)
        val swColor = findViewById<SwitchCompat>(R.id.swCopyColor)
        val spSource = findViewById<Spinner>(R.id.spCopySource)
        val spDuplex = findViewById<Spinner>(R.id.spCopyDuplex)
        val spOrientation = findViewById<Spinner>(R.id.spCopyOrientation)
        val spOrigSize = findViewById<Spinner>(R.id.spCopyOriginalSize)
        val btnStart = findViewById<Button>(R.id.btnStartCopy)
        val tvStatus = findViewById<TextView>(R.id.tvCopyStatus)

        spPrinter.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, printers.map { "${it.name} (${it.ip})" })
        val last = store.getLastSelectedDevice()
        spPrinter.setSelection(printers.indexOfFirst { it.id == last?.id }.coerceAtLeast(0))
        spPrinter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                store.setLastSelectedDevice(printers[pos].id)
            }
        }

        btnMinus.setOnClickListener {
            if (quantity > 1) {
                quantity--
                tvQty.text = quantity.toString()
            }
        }
        btnPlus.setOnClickListener {
            if (quantity < 99) {
                quantity++
                tvQty.text = quantity.toString()
            }
        }

        val paperSizes = listOf(
            PaperSizeOption.A4,
            PaperSizeOption.A3,
            PaperSizeOption.SRA3,
            PaperSizeOption.SUPER_32X48,
            PaperSizeOption.A5,
            PaperSizeOption.LETTER,
            PaperSizeOption.LEGAL
        )
        spOutputSize.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, paperSizes.map { it.label })

        val dpis = listOf(300, 600)
        spDpi.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, dpis.map { "$it DPI" })

        val sources = ScanSourceOption.values().toList()
        spSource.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, sources.map { it.label })
        spSource.setSelection(0) // Default AUTO

        val duplexOptions = CopyDuplexOption.values().toList()
        spDuplex.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, duplexOptions.map { it.label })

        val orientations = listOf(false to "رأسي (Portrait)", true to "أفقي (Landscape)")
        spOrientation.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, orientations.map { it.second })

        val origSizes = listOf(
            OrigSize("تلقائي / A4 (21×29.7 سم)", 2480, 3508),
            OrigSize("A3 (29.7×42 سم)", 3508, 4960),
            OrigSize("A5 (14.8×21 سم)", 1748, 2480),
            OrigSize("Letter (21.6×27.9 سم)", 2550, 3300)
        )
        spOrigSize.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, origSizes.map { it.label })

        btnStart.setOnClickListener {
            if (isCopying) return@setOnClickListener
            val printer = printers[spPrinter.selectedItemPosition]
            val duplexOpt = duplexOptions[spDuplex.selectedItemPosition]
            val chosenDpi = dpis[spDpi.selectedItemPosition]
            val chosenPaper = paperSizes[spOutputSize.selectedItemPosition]
            val chosenOrig = origSizes[spOrigSize.selectedItemPosition]
            val chosenSource = sources[spSource.selectedItemPosition]
            val isColor = swColor.isChecked

            val scanSettings = ScanSettings(
                sourceOption = chosenSource,
                dpi = chosenDpi,
                colorMode = if (isColor) "RGB24" else "Grayscale8",
                format = "application/pdf",
                duplex = duplexOpt.scanDuplex,
                landscape = orientations[spOrientation.selectedItemPosition].first,
                widthUnits = chosenOrig.wUnits,
                heightUnits = chosenOrig.hUnits
            )

            isCopying = true
            btnStart.isEnabled = false
            tvStatus.text = "جاري سحب الأصل من ${printer.name}..."

            scope.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        val scanResult = EsclScanner.scan(printer.ip, scanSettings) { msg ->
                            runOnUiThread { tvStatus.text = msg }
                        }.getOrThrow()

                        // Safety check: ensure we only print a real PDF/JPEG, never an error sheet!
                        val printableBytes = if (scanResult.mimeType == "application/pdf") {
                            scanResult.fileBytes
                        } else {
                            EsclScanner.wrapJpegsToPdf(listOf(scanResult.fileBytes))
                        }
                        if (!PrintSender.isPrintableDocument(printableBytes)) {
                            throw IllegalStateException("المستند المسحوب غير صالح للطباعة — تم إيقاف الإرسال لتفادي ورقة خطأ.")
                        }

                        runOnUiThread {
                            tvStatus.text = "تم السحب (${scanResult.pageCount} صفحة) — جاري إرسال أمر الطباعة ($quantity نسخة)..."
                        }

                        val jobOpts = JobOptions(
                            jobName = "FixPrint Copy",
                            copies = quantity,
                            color = isColor,
                            duplexMode = duplexOpt.printDuplexMode,
                            paperSize = chosenPaper,
                            tray = printer.defaultTray,
                            userCode = printer.userCode,
                            dpi = scanResult.usedDpi
                        )
                        PrintSender.sendPdf(printer, printableBytes, jobOpts).getOrThrow()
                        scanResult
                    }
                }

                isCopying = false
                btnStart.isEnabled = true

                val scanResult = res.getOrNull()
                if (scanResult != null) {
                    val srcArabic = if (scanResult.usedSource == "Feeder") "الفيدر" else "الزجاج"
                    val msg = "تم التصوير بنجاح!\n${scanResult.pageCount} صفحة × $quantity نسخة • $srcArabic • ${scanResult.usedDpi} DPI"
                    tvStatus.text = msg
                    store.addJobLog("COPY", printer.name, "${scanResult.pageCount} ص × $quantity نسخة • ${duplexOpt.label}", true)
                    AlertDialog.Builder(this@CopyActivity)
                        .setTitle("تم إرسال الكوبي")
                        .setMessage(msg)
                        .setPositiveButton("حسناً", null)
                        .show()
                } else {
                    val err = res.exceptionOrNull()?.message ?: "خطأ غير معروف"
                    tvStatus.text = "فشل التصوير: $err"
                    store.addJobLog("COPY", printer.name, err, false)
                    AlertDialog.Builder(this@CopyActivity)
                        .setTitle("فشل التصوير (Copy)")
                        .setMessage(err)
                        .setPositiveButton("حسناً", null)
                        .show()
                }
            }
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
}
