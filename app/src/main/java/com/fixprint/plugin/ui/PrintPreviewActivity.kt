package com.fixprint.plugin.ui

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.fixprint.plugin.R
import com.fixprint.plugin.data.ColorModeOption
import com.fixprint.plugin.data.DuplexOption
import com.fixprint.plugin.data.OrientationOption
import com.fixprint.plugin.data.PageFilterOption
import com.fixprint.plugin.data.PageMarginOption
import com.fixprint.plugin.data.PaperSizeOption
import com.fixprint.plugin.data.PaperTray
import com.fixprint.plugin.data.PictureSizeOption
import com.fixprint.plugin.data.PrintPreset
import com.fixprint.plugin.data.PrinterConfig
import com.fixprint.plugin.data.PrinterStore
import com.fixprint.plugin.network.JobOptions
import com.fixprint.plugin.network.PrintSender
import com.fixprint.plugin.util.ComposeConfig
import com.fixprint.plugin.util.PdfComposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class PrintPreviewActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var store: PrinterStore
    private var uris: List<Uri> = emptyList()
    private var isSinglePdf = false
    private var totalPages = 1
    private val selectedPages = linkedSetOf<Int>()
    private val thumbnailCache = mutableMapOf<Int, Bitmap?>()

    private lateinit var rvPages: RecyclerView
    private lateinit var previewAdapter: PreviewPageAdapter
    private lateinit var tvSelectionCount: TextView
    private lateinit var tvSummaryPaper: TextView
    private lateinit var tvSummaryMeta: TextView
    private lateinit var tvSummaryPrinter: TextView
    private lateinit var btnPrintNow: Button
    private lateinit var btnOptions: Button

    private var printers: List<PrinterConfig> = emptyList()
    private var presets: List<PrintPreset> = emptyList()
    private val nUpChoices = listOf(1, 2, 4, 6, 8, 9, 10, 12, 16, 24)
    private val nUpLabels = listOf(
        "1 صورة في الورقة",
        "2 صور في الورقة (1×2)",
        "4 صور في الورقة (2×2)",
        "6 صور في الورقة (2×3)",
        "8 صور في الورقة (2×4)",
        "9 صور في الورقة (3×3)",
        "10 صور في الورقة (2×5)",
        "12 صورة في الورقة (3×4)",
        "16 صورة في الورقة (4×4)",
        "24 صورة في الورقة (4×6)"
    )

    // Current print state
    private var selectedPrinterIndex = 0
    private var copies = 1
    private var pageFilter = PageFilterOption.ALL
    private var pageRangeText = ""
    private var reverseOrder = false
    private var paperSize = PaperSizeOption.A4
    private var customWidthCm = 32f
    private var customHeightCm = 48f
    private var pictureSize = PictureSizeOption.FIT_PAGE
    private var nUp = 1
    private var orientation = OrientationOption.AUTO
    private var margin = PageMarginOption.NARROW
    private var colorMode = ColorModeOption.COLOR
    private var duplex = DuplexOption.NONE
    private var tray = PaperTray.AUTO
    private var userCode = ""

    // Safety lock to prevent duplicate print orders
    private var isPrinting = false
    private var sendingDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_print_preview)

        store = PrinterStore(this)
        printers = store.list()
        if (printers.isEmpty()) {
            Toast.makeText(this, "أضف طابعة أولاً من الشاشة الرئيسية", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val defIdx = printers.indexOfFirst { it.isDefault }.coerceAtLeast(0)
        selectedPrinterIndex = defIdx
        tray = printers[defIdx].defaultTray
        userCode = printers[defIdx].userCode

        uris = extractIncomingUris(intent)
        if (uris.isEmpty()) {
            Toast.makeText(this, "لا يوجد ملف أو صورة للمعاينة", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        isSinglePdf = uris.size == 1 && PdfComposer.isPdf(this, uris[0])

        bindViews()
        updateSummaryUi()
        loadInitialPreview()
    }

    @Suppress("DEPRECATION")
    private fun extractIncomingUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val result = linkedSetOf<Uri>()
        intent.getParcelableArrayListExtra<Uri>("uris")?.forEach { result.add(it) }
        intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.forEach { result.add(it) }
        intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { result.add(it) }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { result.add(it) }
            }
        }
        intent.data?.let { result.add(it) }
        return result.toList()
    }

    override fun onDestroy() {
        sendingDialog?.dismiss()
        sendingDialog = null
        scope.cancel()
        super.onDestroy()
    }

    private fun bindViews() {
        rvPages = findViewById(R.id.rvPreviewPages)
        tvSelectionCount = findViewById(R.id.tvSelectionCount)
        tvSummaryPaper = findViewById(R.id.tvSummaryPaper)
        tvSummaryMeta = findViewById(R.id.tvSummaryMeta)
        tvSummaryPrinter = findViewById(R.id.tvSummaryPrinter)
        btnOptions = findViewById(R.id.btnOptions)
        btnPrintNow = findViewById(R.id.btnPrintNow)

        rvPages.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        previewAdapter = PreviewPageAdapter(
            onTogglePage = { idx ->
                if (selectedPages.contains(idx)) {
                    if (selectedPages.size > 1) {
                        selectedPages.remove(idx)
                    } else {
                        Toast.makeText(this, "يجب تحديد صفحة واحدة على الأقل", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    selectedPages.add(idx)
                }
                previewAdapter.notifyItemChanged(idx)
                updateSelectionCount()
            },
            onLoadThumb = { idx, target ->
                loadThumbnail(idx, target)
            }
        )
        rvPages.adapter = previewAdapter

        findViewById<LinearLayout>(R.id.llPrinterSummary).setOnClickListener {
            showQuickPrinterPicker()
        }
        btnOptions.setOnClickListener { showOptionsDialog() }
        btnPrintNow.setOnClickListener { executePrint() }
    }

    private fun loadInitialPreview() {
        scope.launch {
            totalPages = withContext(Dispatchers.IO) {
                if (isSinglePdf) PdfComposer.countPdfPages(this@PrintPreviewActivity, uris[0]) else uris.size
            }
            selectedPages.clear()
            for (i in 0 until totalPages) selectedPages.add(i)
            previewAdapter.setTotal(totalPages)
            updateSelectionCount()
        }
    }

    private fun loadThumbnail(pageIndex: Int, imageView: ImageView) {
        if (thumbnailCache.containsKey(pageIndex)) {
            imageView.setImageBitmap(thumbnailCache[pageIndex])
            return
        }
        imageView.setImageDrawable(null)
        imageView.tag = pageIndex
        scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                if (isSinglePdf) PdfComposer.renderPdfPageThumbnail(this@PrintPreviewActivity, uris[0], pageIndex)
                else PdfComposer.decodeAndRotateBitmap(this@PrintPreviewActivity, uris[pageIndex])
            }
            thumbnailCache[pageIndex] = bmp
            if (imageView.tag == pageIndex && bmp != null) {
                imageView.setImageBitmap(bmp)
            }
        }
    }

    private fun updateSelectionCount() {
        tvSelectionCount.text = "محدد: ${selectedPages.size} / $totalPages"
    }

    private fun updateSummaryUi() {
        val printer = printers[selectedPrinterIndex.coerceIn(0, printers.lastIndex)]
        val paperLabel = if (paperSize == PaperSizeOption.CUSTOM) {
            "مخصص (${customWidthCm.toInt()}×${customHeightCm.toInt()} سم)"
        } else {
            paperSize.label
        }
        tvSummaryPaper.text = paperLabel
        val nUpPart = if (isSinglePdf) "" else " • $nUp صورة/ورقة"
        tvSummaryMeta.text = "$copies نسخة • ${tray.label}$nUpPart"
        tvSummaryPrinter.text = "الطابعة: ${printer.name} (${printer.ip})"
    }

    private fun showQuickPrinterPicker() {
        if (isPrinting) return
        val names = printers.map { "${it.name} (${it.ip})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("اختر الطابعة")
            .setSingleChoiceItems(names, selectedPrinterIndex) { dialog, which ->
                selectedPrinterIndex = which
                tray = printers[which].defaultTray
                userCode = printers[which].userCode
                updateSummaryUi()
                dialog.dismiss()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showOptionsDialog() {
        if (isPrinting) return
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_print_options, null)
        val spPreset = view.findViewById<Spinner>(R.id.spPreset)
        val btnSavePreset = view.findViewById<Button>(R.id.btnSavePreset)
        val spPrinter = view.findViewById<Spinner>(R.id.spPrinter)
        val btnCopiesMinus = view.findViewById<Button>(R.id.btnCopiesMinus)
        val btnCopiesPlus = view.findViewById<Button>(R.id.btnCopiesPlus)
        val tvCopies = view.findViewById<TextView>(R.id.tvCopies)
        val spPageFilter = view.findViewById<Spinner>(R.id.spPageFilter)
        val etPageRange = view.findViewById<EditText>(R.id.etPageRange)
        val cbReverse = view.findViewById<CheckBox>(R.id.cbReverse)
        val spPaperSize = view.findViewById<Spinner>(R.id.spPaperSize)
        val llCustomSize = view.findViewById<LinearLayout>(R.id.llCustomSize)
        val etCustomWidth = view.findViewById<EditText>(R.id.etCustomWidth)
        val etCustomHeight = view.findViewById<EditText>(R.id.etCustomHeight)
        val llImageOptions = view.findViewById<LinearLayout>(R.id.llImageOptions)
        val spPictureSize = view.findViewById<Spinner>(R.id.spPictureSize)
        val spNUp = view.findViewById<Spinner>(R.id.spNUp)
        val spOrientation = view.findViewById<Spinner>(R.id.spOrientation)
        val spMargin = view.findViewById<Spinner>(R.id.spMargin)
        val spColorMode = view.findViewById<Spinner>(R.id.spColorMode)
        val spDuplex = view.findViewById<Spinner>(R.id.spDuplex)
        val spTray = view.findViewById<Spinner>(R.id.spTray)
        val etUserCode = view.findViewById<EditText>(R.id.etUserCode)

        llImageOptions.visibility = if (isSinglePdf) View.GONE else View.VISIBLE

        spPrinter.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, printers.map { "${it.name} (${it.ip})" })
        spPageFilter.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, PageFilterOption.values().map { it.label })
        spPaperSize.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, PaperSizeOption.values().map { it.label })
        spPictureSize.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, PictureSizeOption.values().map { it.label })
        spNUp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, nUpLabels)
        spOrientation.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, OrientationOption.values().map { it.label })
        spMargin.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, PageMarginOption.values().map { it.label })
        spColorMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ColorModeOption.values().map { it.label })
        spDuplex.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, DuplexOption.values().map { it.label })
        spTray.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, PaperTray.values().map { it.label })

        var tmpCopies = copies
        tvCopies.text = tmpCopies.toString()
        btnCopiesMinus.setOnClickListener {
            tmpCopies = (tmpCopies - 1).coerceAtLeast(1)
            tvCopies.text = tmpCopies.toString()
        }
        btnCopiesPlus.setOnClickListener {
            tmpCopies = (tmpCopies + 1).coerceAtMost(999)
            tvCopies.text = tmpCopies.toString()
        }

        spPrinter.setSelection(selectedPrinterIndex)
        spPageFilter.setSelection(pageFilter.ordinal)
        etPageRange.setText(pageRangeText)
        etPageRange.visibility = if (pageFilter == PageFilterOption.RANGE) View.VISIBLE else View.GONE
        cbReverse.isChecked = reverseOrder
        spPaperSize.setSelection(paperSize.ordinal)
        etCustomWidth.setText(customWidthCm.toString())
        etCustomHeight.setText(customHeightCm.toString())
        llCustomSize.visibility = if (paperSize == PaperSizeOption.CUSTOM) View.VISIBLE else View.GONE
        spPictureSize.setSelection(pictureSize.ordinal)
        spNUp.setSelection(nUpChoices.indexOf(nUp).coerceAtLeast(0))
        spOrientation.setSelection(orientation.ordinal)
        spMargin.setSelection(margin.ordinal)
        spColorMode.setSelection(colorMode.ordinal)
        spDuplex.setSelection(duplex.ordinal)
        spTray.setSelection(tray.ordinal)
        etUserCode.setText(userCode)

        spPageFilter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                etPageRange.visibility = if (PageFilterOption.values()[pos] == PageFilterOption.RANGE) View.VISIBLE else View.GONE
            }
        }
        spPaperSize.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                llCustomSize.visibility = if (PaperSizeOption.values()[pos] == PaperSizeOption.CUSTOM) View.VISIBLE else View.GONE
            }
        }

        fun reloadPresets() {
            presets = store.listPresets()
            val labels = listOf("— اختر قالب جاهز —") + presets.map { it.name }
            spPreset.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
            spPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) {}
                override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (pos > 0) {
                        val p = presets[pos - 1]
                        spPaperSize.setSelection(p.paperSize.ordinal)
                        etCustomWidth.setText((p.customWidthMm / 10f).toString())
                        etCustomHeight.setText((p.customHeightMm / 10f).toString())
                        spPictureSize.setSelection(p.pictureSize.ordinal)
                        spNUp.setSelection(nUpChoices.indexOf(p.nUp).coerceAtLeast(0))
                        spMargin.setSelection(p.margin.ordinal)
                        spOrientation.setSelection(p.orientation.ordinal)
                        spColorMode.setSelection(p.colorMode.ordinal)
                        spDuplex.setSelection(p.duplex.ordinal)
                        spTray.setSelection(p.tray.ordinal)
                    }
                }
            }
        }
        reloadPresets()

        btnSavePreset.setOnClickListener {
            val input = EditText(this).apply { hint = "اسم القالب (مثال: ألوان 32×48)" }
            AlertDialog.Builder(this)
                .setTitle("حفظ قالب طباعة")
                .setView(input)
                .setPositiveButton("حفظ") { _, _ ->
                    val name = input.text.toString().trim()
                    if (name.isEmpty()) return@setPositiveButton
                    store.savePreset(
                        PrintPreset(
                            id = UUID.randomUUID().toString(),
                            name = name,
                            paperSize = PaperSizeOption.values()[spPaperSize.selectedItemPosition],
                            customWidthMm = (etCustomWidth.text.toString().toFloatOrNull() ?: 32f) * 10f,
                            customHeightMm = (etCustomHeight.text.toString().toFloatOrNull() ?: 48f) * 10f,
                            pictureSize = PictureSizeOption.values()[spPictureSize.selectedItemPosition],
                            nUp = nUpChoices[spNUp.selectedItemPosition],
                            margin = PageMarginOption.values()[spMargin.selectedItemPosition],
                            orientation = OrientationOption.values()[spOrientation.selectedItemPosition],
                            colorMode = ColorModeOption.values()[spColorMode.selectedItemPosition],
                            duplex = DuplexOption.values()[spDuplex.selectedItemPosition],
                            tray = PaperTray.values()[spTray.selectedItemPosition]
                        )
                    )
                    reloadPresets()
                    Toast.makeText(this, "تم حفظ القالب", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }

        AlertDialog.Builder(this)
            .setTitle("خيارات الطباعة")
            .setView(view)
            .setPositiveButton("تطبيق") { _, _ ->
                selectedPrinterIndex = spPrinter.selectedItemPosition
                copies = tmpCopies
                pageFilter = PageFilterOption.values()[spPageFilter.selectedItemPosition]
                pageRangeText = etPageRange.text.toString().trim()
                reverseOrder = cbReverse.isChecked
                paperSize = PaperSizeOption.values()[spPaperSize.selectedItemPosition]
                customWidthCm = (etCustomWidth.text.toString().toFloatOrNull() ?: 32f).coerceAtLeast(5f)
                customHeightCm = (etCustomHeight.text.toString().toFloatOrNull() ?: 48f).coerceAtLeast(5f)
                pictureSize = PictureSizeOption.values()[spPictureSize.selectedItemPosition]
                nUp = nUpChoices[spNUp.selectedItemPosition]
                orientation = OrientationOption.values()[spOrientation.selectedItemPosition]
                margin = PageMarginOption.values()[spMargin.selectedItemPosition]
                colorMode = ColorModeOption.values()[spColorMode.selectedItemPosition]
                duplex = DuplexOption.values()[spDuplex.selectedItemPosition]
                tray = PaperTray.values()[spTray.selectedItemPosition]
                userCode = etUserCode.text.toString().trim()
                updateSummaryUi()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun setPrintingLocked(locked: Boolean, printerName: String = "") {
        isPrinting = locked
        btnPrintNow.isEnabled = !locked
        btnOptions.isEnabled = !locked
        btnPrintNow.text = if (locked) "جاري الإرسال..." else "اطبع"

        if (locked) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(48, 36, 48, 36)
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(ProgressBar(this@PrintPreviewActivity))
                addView(TextView(this@PrintPreviewActivity).apply {
                    text = "جاري تجهيز وإرسال أمر الطباعة إلى $printerName...\nلا تغلق الشاشة حتى تظهر نتيجة الإرسال."
                    setPadding(32, 0, 0, 0)
                    textSize = 14f
                })
            }
            sendingDialog = AlertDialog.Builder(this)
                .setTitle("جاري الطباعة")
                .setView(row)
                .setCancelable(false)
                .show()
        } else {
            sendingDialog?.dismiss()
            sendingDialog = null
        }
    }

    private fun executePrint() {
        if (isPrinting) return
        val printer = printers[selectedPrinterIndex.coerceIn(0, printers.lastIndex)]
        val sortedSelected = selectedPages.sorted()
        if (sortedSelected.isEmpty()) {
            Toast.makeText(this, "حدد صفحة واحدة على الأقل", Toast.LENGTH_SHORT).show()
            return
        }

        val targetUris: List<Uri>
        val effectiveFilter: PageFilterOption
        val effectiveRange: String
        if (isSinglePdf) {
            targetUris = uris
            if (pageFilter == PageFilterOption.ALL && sortedSelected.size < totalPages) {
                effectiveFilter = PageFilterOption.RANGE
                effectiveRange = sortedSelected.joinToString(",") { (it + 1).toString() }
            } else {
                effectiveFilter = pageFilter
                effectiveRange = pageRangeText
            }
        } else {
            targetUris = sortedSelected.mapNotNull { uris.getOrNull(it) }
            effectiveFilter = pageFilter
            effectiveRange = pageRangeText
        }

        val customW = customWidthCm * 10f
        val customH = customHeightCm * 10f
        val composeCfg = ComposeConfig(
            paperSize = paperSize,
            customWidthMm = customW,
            customHeightMm = customH,
            pictureSize = pictureSize,
            nUp = nUp,
            margin = margin,
            orientation = orientation,
            pageFilter = effectiveFilter,
            pageRangeText = effectiveRange,
            reverse = reverseOrder
        )
        val jobOpts = JobOptions(
            jobName = "FixPrint Job",
            copies = copies,
            color = colorMode == ColorModeOption.COLOR,
            duplexMode = duplex.code,
            paperSize = paperSize,
            customWidthMm = customW,
            customHeightMm = customH,
            tray = tray,
            userCode = userCode
        )

        setPrintingLocked(true, printer.name)
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val pdfBytes = PdfComposer.composeUrisToPdf(this@PrintPreviewActivity, targetUris, composeCfg)
                    PrintSender.sendPdf(printer, pdfBytes, jobOpts).getOrThrow()
                }
            }
            setPrintingLocked(false)
            if (res.isSuccess) {
                AlertDialog.Builder(this@PrintPreviewActivity)
                    .setTitle("تم إرسال أمر الطباعة ✓")
                    .setMessage(
                        "تم إرسال الأمر بنجاح إلى:\n" +
                            "• الطابعة: ${printer.name} (${printer.ip})\n" +
                            "• الصفحات المحددة: ${sortedSelected.size}\n" +
                            "• عدد النسخ: $copies\n\n" +
                            "يمكنك الآن إغلاق الشاشة أو طباعة أمر جديد."
                    )
                    .setCancelable(false)
                    .setPositiveButton("حسناً") { _, _ -> finish() }
                    .setNegativeButton("البقاء هنا", null)
                    .show()
            } else {
                AlertDialog.Builder(this@PrintPreviewActivity)
                    .setTitle("فشل إرسال أمر الطباعة")
                    .setMessage("لم يتم إرسال الأمر إلى ${printer.name}.\n\nالسبب: ${res.exceptionOrNull()?.message ?: "خطأ غير معروف"}")
                    .setCancelable(false)
                    .setPositiveButton("حسناً", null)
                    .show()
            }
        }
    }

    private inner class PreviewPageAdapter(
        private val onTogglePage: (Int) -> Unit,
        private val onLoadThumb: (Int, ImageView) -> Unit
    ) : RecyclerView.Adapter<PreviewPageAdapter.VH>() {

        private var count = 0

        fun setTotal(total: Int) {
            count = total
            notifyDataSetChanged()
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val flCard: FrameLayout = view.findViewById(R.id.flPaperCard)
            val ivThumb: ImageView = view.findViewById(R.id.ivPageThumb)
            val tvBadge: TextView = view.findViewById(R.id.tvSelectedBadge)
            val tvLabel: TextView = view.findViewById(R.id.tvPageLabel)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_preview_page, parent, false))

        override fun getItemCount(): Int = count

        override fun onBindViewHolder(holder: VH, position: Int) {
            val isSelected = selectedPages.contains(position)
            holder.tvLabel.text = "${position + 1} / $count"
            holder.tvBadge.visibility = if (isSelected) View.VISIBLE else View.GONE
            holder.flCard.alpha = if (isSelected) 1.0f else 0.45f
            holder.flCard.setBackgroundColor(if (isSelected) Color.WHITE else Color.parseColor("#CFD8DC"))
            onLoadThumb(position, holder.ivThumb)
            holder.itemView.setOnClickListener { onTogglePage(position) }
        }
    }
}