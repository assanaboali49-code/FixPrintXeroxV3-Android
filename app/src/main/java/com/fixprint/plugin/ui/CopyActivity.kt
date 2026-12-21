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

    private val collectedGlassPages = mutableListOf<ByteArray>()
    private var activePrinter: PrinterConfig? = null
    private var activeDuplex: CopyDuplexOption = CopyDuplexOption.ONE_TO_ONE
    private var activePaper: PaperSizeOption = PaperSizeOption.A4
    private var activeColor: Boolean = true
    private var activeDpi: Int = 300
    private var activeScanSettings: ScanSettings? = null
    private lateinit var tvStatus: TextView
    private lateinit var btnStart: Button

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
        btnStart = findViewById(R.id.btnStartCopy)
        tvStatus = findViewById(R.id.tvCopyStatus)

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
        spSource.setSelection(0)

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
            collectedGlassPages.clear()
            activePrinter = printers[spPrinter.selectedItemPosition]
            activeDuplex = duplexOptions[spDuplex.selectedItemPosition]
            activePaper = paperSizes[spOutputSize.selectedItemPosition]
            activeColor = swColor.isChecked
            activeDpi = dpis[spDpi.selectedItemPosition]
            val chosenOrig = origSizes[spOrigSize.selectedItemPosition]
            val chosenSource = sources[spSource.selectedItemPosition]

            activeScanSettings = ScanSettings(
                sourceOption = chosenSource,
                dpi = activeDpi,
                colorMode = if (activeColor) "RGB24" else "Grayscale8",
                format = "image/jpeg",
                duplex = activeDuplex.scanDuplex,
                landscape = orientations[spOrientation.selectedItemPosition].first,
                widthUnits = chosenOrig.wUnits,
                heightUnits = chosenOrig.hUnits
            )

            scanNextCopyPage(appendFromGlass = false)
        }
    }

    private fun scanNextCopyPage(appendFromGlass: Boolean) {
        val printer = activePrinter ?: return
        val baseSettings = activeScanSettings ?: return
        val settings = if (appendFromGlass) {
            baseSettings.copy(sourceOption = ScanSourceOption.PLATEN, duplex = false, format = "image/jpeg")
        } else {
            baseSettings
        }

        isCopying = true
        btnStart.isEnabled = false
        tvStatus.text = if (appendFromGlass) {
            "جاري سحب الصفحة التالية (${collectedGlassPages.size + 1}) من الزجاج..."
        } else {
            "جاري سحب الأصل من ${printer.name}..."
        }

        scope.launch {
            val scanRes = withContext(Dispatchers.IO) {
                EsclScanner.scan(printer.ip, settings, this@CopyActivity) { msg ->
                    runOnUiThread { tvStatus.text = msg }
                }
            }

            isCopying = false
            btnStart.isEnabled = true

            val result = scanRes.getOrNull()
            if (result == null) {
                val err = scanRes.exceptionOrNull()?.message ?: "خطأ غير معروف"
                tvStatus.text = "فشل التصوير: $err"
                store.addJobLog("COPY", printer.name, err, false)
                AlertDialog.Builder(this@CopyActivity)
                    .setTitle("فشل التصوير (Copy)")
                    .setMessage(err)
                    .setPositiveButton("حسناً", null)
                    .show()
                return@launch
            }

            activeDpi = result.usedDpi
            collectedGlassPages.addAll(result.rawPages)

            // If scanned from Glass (Platen), ask user whether to add another page before printing!
            if (result.usedSource == "Platen") {
                tvStatus.text = "تم سحب ${collectedGlassPages.size} صفحة من الزجاج — اختر إضافة صفحة أو الطباعة."
                AlertDialog.Builder(this@CopyActivity)
                    .setTitle("تم سحب ${collectedGlassPages.size} صفحة من الزجاج")
                    .setMessage("هل تريد قلب الورقة أو وضع صفحة تانية على الزجاج وإضافتها لنفس الأمر؟")
                    .setPositiveButton("+ إضافة صفحة أخرى") { _, _ ->
                        scanNextCopyPage(appendFromGlass = true)
                    }
                    .setNeutralButton("إنهاء وطباعة ($quantity نسخة)") { _, _ ->
                        printCollectedPages()
                    }
                    .setNegativeButton("إلغاء") { _, _ ->
                        collectedGlassPages.clear()
                        tvStatus.text = "تم إلغاء التصوير."
                    }
                    .setCancelable(false)
                    .show()
            } else {
                printCollectedPages()
            }
        }
    }

    private fun printCollectedPages() {
        val printer = activePrinter ?: return
        if (collectedGlassPages.isEmpty()) return

        isCopying = true
        btnStart.isEnabled = false
        val totalPages = collectedGlassPages.size
        tvStatus.text = "جاري تجهيز $totalPages صفحة وإرسالها للطباعة ($quantity نسخة)..."

        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val printablePdf = EsclScanner.wrapJpegsToPdf(collectedGlassPages)
                    if (!PrintSender.isPrintableDocument(printablePdf)) {
                        throw IllegalStateException("المستند المسحوب غير صالح للطباعة — تم الإلغاء لتفادي ورقة خطأ.")
                    }
                    val jobOpts = JobOptions(
                        jobName = "FixPrint Copy",
                        copies = quantity,
                        color = activeColor,
                        duplexMode = activeDuplex.printDuplexMode,
                        paperSize = activePaper,
                        tray = printer.defaultTray,
                        userCode = printer.userCode,
                        dpi = activeDpi
                    )
                    PrintSender.sendPdf(printer, printablePdf, jobOpts).getOrThrow()
                }
            }

            isCopying = false
            btnStart.isEnabled = true

            if (res.isSuccess) {
                val msg = "تم التصوير بنجاح!\n$totalPages صفحة × $quantity نسخة • ${activeDuplex.label} • ${activeDpi} DPI"
                tvStatus.text = msg
                store.addJobLog("COPY", printer.name, "$totalPages ص × $quantity نسخة • ${activeDuplex.label}", true)
                AlertDialog.Builder(this@CopyActivity)
                    .setTitle("تم إرسال الكوبي ✓")
                    .setMessage(msg)
                    .setPositiveButton("حسناً", null)
                    .show()
            } else {
                val err = res.exceptionOrNull()?.message ?: "خطأ غير معروف"
                tvStatus.text = "فشل الطباعة: $err"
                store.addJobLog("COPY", printer.name, err, false)
                AlertDialog.Builder(this@CopyActivity)
                    .setTitle("فشل الطباعة (Copy)")
                    .setMessage(err)
                    .setPositiveButton("حسناً", null)
                    .show()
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
