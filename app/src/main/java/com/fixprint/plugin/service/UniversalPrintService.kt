package com.fixprint.plugin.service

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PrintAttributes
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import com.fixprint.plugin.R
import com.fixprint.plugin.data.PaperSizeOption
import com.fixprint.plugin.data.PaperTray
import com.fixprint.plugin.data.PrinterConfig
import com.fixprint.plugin.data.PrinterStore
import com.fixprint.plugin.network.JobOptions
import com.fixprint.plugin.network.PrintSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.FileInputStream

class UniversalPrintService : PrintService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var store: PrinterStore

    private val mediaSra3 = PrintAttributes.MediaSize("SRA3", "SRA3 (32×45 cm)", 12598, 17717)
    private val media32x48 = PrintAttributes.MediaSize("CM_32X48", "32×48 cm", 12598, 18898)

    override fun onCreate() {
        super.onCreate()
        store = PrinterStore(this)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        scope.cancel()
        super.onDestroy()
    }

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession = SavedPrinterDiscoverySession()

    override fun onRequestCancelPrintJob(printJob: PrintJob) {
        printJob.cancel()
    }

    override fun onPrintJobQueued(printJob: PrintJob) {
        val printerId = printJob.info.printerId
        val printer = store.getById(printerId?.localId ?: "") ?: store.getDefault()
        if (printer == null) {
            printJob.fail("لا توجد طابعة محفوظة")
            return
        }
        val docData: ParcelFileDescriptor = printJob.document.data ?: run {
            printJob.fail("تعذر قراءة بيانات الطباعة")
            return
        }
        printJob.start()

        val info = printJob.info
        val attrs = info.attributes
        val advTrayName = info.getAdvancedStringOption("tray")
        val advTray = runCatching {
            if (!advTrayName.isNullOrBlank()) PaperTray.valueOf(advTrayName) else printer.defaultTray
        }.getOrDefault(printer.defaultTray)
        val advUserCode = info.getAdvancedStringOption("user_code") ?: printer.userCode

        val paperSize = when (attrs?.mediaSize?.id) {
            PrintAttributes.MediaSize.ISO_A3.id -> PaperSizeOption.A3
            mediaSra3.id -> PaperSizeOption.SRA3
            media32x48.id -> PaperSizeOption.SUPER_32X48
            PrintAttributes.MediaSize.ISO_A5.id -> PaperSizeOption.A5
            PrintAttributes.MediaSize.NA_LETTER.id -> PaperSizeOption.LETTER
            PrintAttributes.MediaSize.NA_LEGAL.id -> PaperSizeOption.LEGAL
            else -> PaperSizeOption.A4
        }

        val duplexMode = when (attrs?.duplexMode) {
            PrintAttributes.DUPLEX_MODE_LONG_EDGE -> 1
            PrintAttributes.DUPLEX_MODE_SHORT_EDGE -> 2
            else -> 0
        }
        val color = attrs?.colorMode != PrintAttributes.COLOR_MODE_MONOCHROME

        val jobOptions = JobOptions(
            jobName = info.label ?: "FixPrint Job",
            copies = info.copies.coerceAtLeast(1),
            color = color,
            duplexMode = duplexMode,
            paperSize = paperSize,
            tray = advTray,
            userCode = advUserCode
        )

        scope.launch {
            val pdfBytes = runCatching {
                FileInputStream(docData.fileDescriptor).use { it.readBytes() }
            }.getOrElse { err ->
                runCatching { docData.close() }
                mainHandler.post { printJob.fail("فشل قراءة الـ PDF: ${err.message}") }
                return@launch
            }
            runCatching { docData.close() }
            val result = PrintSender.sendPdf(printer, pdfBytes, jobOptions)
            mainHandler.post {
                if (result.isSuccess) printJob.complete()
                else printJob.fail("فشل الإرسال لـ ${printer.ip}: ${result.exceptionOrNull()?.message}")
            }
        }
    }

    private inner class SavedPrinterDiscoverySession : PrinterDiscoverySession() {
        private var delayedPublish: Runnable? = null

        override fun onStartPrinterDiscovery(priorityList: MutableList<PrinterId>) {
            publishSavedPrinters()
            delayedPublish?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable { publishSavedPrinters() }
            delayedPublish = r
            mainHandler.postDelayed(r, 400L)
        }

        override fun onStopPrinterDiscovery() {
            delayedPublish?.let { mainHandler.removeCallbacks(it) }
            delayedPublish = null
        }

        override fun onValidatePrinters(printerIds: MutableList<PrinterId>) {
            val infos = printerIds.mapNotNull { pid -> store.getById(pid.localId)?.let { buildPrinterInfo(it) } }
            if (infos.isNotEmpty()) mainHandler.post { addPrinters(infos) }
        }

        override fun onStartPrinterStateTracking(printerId: PrinterId) {
            val config = store.getById(printerId.localId) ?: store.getDefault() ?: return
            mainHandler.post { addPrinters(listOf(buildPrinterInfo(config))) }
        }

        override fun onStopPrinterStateTracking(printerId: PrinterId) {}

        override fun onDestroy() {
            delayedPublish?.let { mainHandler.removeCallbacks(it) }
            delayedPublish = null
        }

        private fun publishSavedPrinters() {
            runCatching {
                val infos = store.list().map { buildPrinterInfo(it) }
                if (infos.isNotEmpty()) addPrinters(infos)
            }
        }

        private fun buildPrinterInfo(config: PrinterConfig): PrinterInfo {
            val id = generatePrinterId(config.id)
            val caps = PrinterCapabilitiesInfo.Builder(id)
                .addMediaSize(PrintAttributes.MediaSize.ISO_A4, true)
                .addMediaSize(PrintAttributes.MediaSize.ISO_A3, false)
                .addMediaSize(mediaSra3, false)
                .addMediaSize(media32x48, false)
                .addMediaSize(PrintAttributes.MediaSize.ISO_A5, false)
                .addMediaSize(PrintAttributes.MediaSize.NA_LETTER, false)
                .addMediaSize(PrintAttributes.MediaSize.NA_LEGAL, false)
                .addResolution(PrintAttributes.Resolution("300dpi", "300 DPI", 300, 300), true)
                .addResolution(PrintAttributes.Resolution("600dpi", "600 DPI", 600, 600), false)
                .setColorModes(
                    PrintAttributes.COLOR_MODE_COLOR or PrintAttributes.COLOR_MODE_MONOCHROME,
                    PrintAttributes.COLOR_MODE_COLOR
                )
                .setDuplexModes(
                    PrintAttributes.DUPLEX_MODE_NONE or
                        PrintAttributes.DUPLEX_MODE_LONG_EDGE or
                        PrintAttributes.DUPLEX_MODE_SHORT_EDGE,
                    PrintAttributes.DUPLEX_MODE_NONE
                )
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .build()

            val suffix = if (config.isDefault) " ★" else ""
            return PrinterInfo.Builder(id, "${config.name}$suffix", PrinterInfo.STATUS_IDLE)
                .setIconResourceId(R.drawable.ic_printer)
                .setDescription("${config.brand.label} • ${config.ip}:${config.port}")
                .setCapabilities(caps)
                .build()
        }
    }
}
