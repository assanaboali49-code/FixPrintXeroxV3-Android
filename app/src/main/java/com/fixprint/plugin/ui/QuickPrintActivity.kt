package com.fixprint.plugin.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.fixprint.plugin.data.PrinterStore
import com.fixprint.plugin.network.JobOptions
import com.fixprint.plugin.network.PrintSender
import com.fixprint.plugin.util.ComposeConfig
import com.fixprint.plugin.util.PdfComposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class QuickPrintActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appCtx = applicationContext
        val uris = extractUris(intent)
        if (uris.isEmpty()) {
            Toast.makeText(appCtx, "لا يوجد ملف أو صورة للطباعة", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val printer = PrinterStore(appCtx).getDefault()
        if (printer == null) {
            Toast.makeText(appCtx, "أضف طابعة افتراضية أولاً من FixPrint", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        Toast.makeText(appCtx, "جاري طباعة ${uris.size} ملف/صورة على ${printer.name}...", Toast.LENGTH_SHORT).show()
        scope.launch {
            val res = runCatching {
                val pdfBytes = PdfComposer.composeUrisToPdf(this@QuickPrintActivity, uris, ComposeConfig())
                PrintSender.sendPdf(
                    printer,
                    pdfBytes,
                    JobOptions(jobName = "FixPrint Quick", tray = printer.defaultTray, userCode = printer.userCode)
                ).getOrThrow()
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    appCtx,
                    if (res.isSuccess) "تم إرسال ${uris.size} ملف/صورة إلى ${printer.name} بنجاح" else "فشل الإرسال: ${res.exceptionOrNull()?.message}",
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val result = linkedSetOf<Uri>()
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
}