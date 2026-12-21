package com.fixprint.plugin.network

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.fixprint.plugin.data.ScanSourceOption
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class ScanSettings(
    val sourceOption: ScanSourceOption = ScanSourceOption.AUTO,
    val dpi: Int = 300,
    val colorMode: String = "RGB24",
    val format: String = "application/pdf",
    val duplex: Boolean = false,
    val landscape: Boolean = false,
    val widthUnits: Int = 2480,
    val heightUnits: Int = 3508
)

data class ScanResult(
    val fileBytes: ByteArray,
    val mimeType: String,
    val pageCount: Int,
    val usedSource: String, // "Feeder" or "Platen"
    val usedDpi: Int,
    val rawPages: List<ByteArray> = emptyList()
)

object EsclScanner {

    private val trustAllSslContext: SSLContext by lazy {
        val tm = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        SSLContext.getInstance("TLS").apply { init(null, tm, SecureRandom()) }
    }

    private fun openConnection(urlStr: String, method: String, readTimeoutMs: Int = 25000): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        if (conn is HttpsURLConnection) {
            conn.sslSocketFactory = trustAllSslContext.socketFactory
            conn.setHostnameVerifier { _, _ -> true }
        }
        conn.requestMethod = method
        conn.connectTimeout = 7000
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = true
        return conn
    }

    private fun resolveBaseUrl(ip: String): String {
        val cleanIp = ip.trim()
        val candidates = listOf("http://$cleanIp/eSCL", "https://$cleanIp/eSCL")
        for (base in candidates) {
            val ok = runCatching {
                val conn = openConnection("$base/ScannerStatus", "GET", 5000)
                try {
                    conn.responseCode in 200..299
                } finally {
                    conn.disconnect()
                }
            }.getOrDefault(false)
            if (ok) return base
        }
        return "http://$cleanIp/eSCL"
    }

    private fun fetchScannerStatusXml(baseUrl: String): String? {
        return runCatching {
            val conn = openConnection("$baseUrl/ScannerStatus", "GET", 5000)
            try {
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun queryAdfLoaded(baseUrl: String): Boolean? {
        val xml = fetchScannerStatusXml(baseUrl) ?: return null
        return when {
            xml.contains("ScannerAdfLoaded", ignoreCase = true) -> true
            xml.contains("ScannerAdfEmpty", ignoreCase = true) -> false
            else -> null
        }
    }

    /**
     * Waits briefly for Xerox eSCL firmware to release the previous scan lock
     * before starting a new job (prevents HTTP 409 Conflict / 503 Busy on Glass page 2+).
     */
    private fun waitUntilScannerIdle(baseUrl: String, onProgress: (String) -> Unit) {
        val maxChecks = 10
        for (i in 1..maxChecks) {
            val xml = fetchScannerStatusXml(baseUrl) ?: return
            val isIdle = xml.contains("<pwg:State>Idle</pwg:State>", ignoreCase = true) ||
                xml.contains(":State>Idle</", ignoreCase = true)
            if (isIdle) return
            if (i == 1) onProgress("في انتظار تجهيز السكانر للمهمة الجديدة...")
            Thread.sleep(600L)
        }
    }

    fun scan(
        ip: String,
        settings: ScanSettings,
        context: Context? = null,
        onProgress: (String) -> Unit = {}
    ): Result<ScanResult> = runCatching {
        val cleanIp = ip.trim()
        val baseUrl = resolveBaseUrl(cleanIp)

        val resolvedSource = when (settings.sourceOption) {
            ScanSourceOption.ADF -> {
                onProgress("جاري السحب من الفيدر (ADF)...")
                "Feeder"
            }
            ScanSourceOption.PLATEN -> {
                onProgress("جاري السحب من الزجاج (Platen)...")
                "Platen"
            }
            ScanSourceOption.AUTO -> {
                onProgress("جاري فحص حالة الفيدر والزجاج...")
                when (queryAdfLoaded(baseUrl)) {
                    true -> {
                        onProgress("تم اكتشاف ورق في الفيدر — جاري السحب من الفيدر...")
                        "Feeder"
                    }
                    false -> {
                        onProgress("الفيدر فاضي — جاري السحب من الزجاج...")
                        "Platen"
                    }
                    null -> {
                        onProgress("جاري تجربة الفيدر أولاً ثم الزجاج تلقائياً...")
                        "Feeder"
                    }
                }
            }
        }

        // Wait for scanner to be Idle (crucial for page 2+ on Platen / Glass)
        waitUntilScannerIdle(baseUrl, onProgress)

        // Request image/jpeg internally for Feeder/Duplex/PDF jobs so we assemble a clean multi-page PDF locally.
        val effectiveFormat = if (settings.format == "application/pdf" && (settings.duplex || resolvedSource == "Feeder")) {
            "image/jpeg"
        } else {
            settings.format
        }

        // First attempt: strict PWG standard <pwg:InputSource> (required by VersaLink C405/B405 & AltaLink)
        val firstTry = runScanJob(
            baseUrl = baseUrl,
            cleanIp = cleanIp,
            settings = settings,
            source = resolvedSource,
            dpi = settings.dpi,
            requestFormat = effectiveFormat,
            useLegacyScanNamespace = false,
            context = context,
            onProgress = onProgress
        )
        if (firstTry.isSuccess) return@runCatching firstTry.getOrThrow()

        val firstErr = firstTry.exceptionOrNull()?.message.orEmpty()

        // Fallback if an older firmware strictly rejects <pwg:InputSource> or <scan:DocumentFormatExt>
        if (firstErr.contains("400") || firstErr.contains("422") || firstErr.contains("500")) {
            onProgress("جاري إعادة المحاولة بصيغة eSCL البديلة...")
            val legacyTry = runScanJob(
                baseUrl = baseUrl,
                cleanIp = cleanIp,
                settings = settings,
                source = resolvedSource,
                dpi = settings.dpi,
                requestFormat = effectiveFormat,
                useLegacyScanNamespace = true,
                context = context,
                onProgress = onProgress
            )
            if (legacyTry.isSuccess) return@runCatching legacyTry.getOrThrow()
        }

        // If AUTO tried Feeder and it failed because feeder is empty or conflicted, fall back to Platen automatically
        if (settings.sourceOption == ScanSourceOption.AUTO && resolvedSource == "Feeder" &&
            (firstErr.contains("409") || firstErr.contains("404") || firstErr.contains("فارغ") || firstErr.contains("No pages"))
        ) {
            onProgress("الفيدر فاضي — تم التحويل تلقائياً إلى الزجاج...")
            waitUntilScannerIdle(baseUrl, onProgress)
            val platenFmt = if (settings.format == "application/pdf") "image/jpeg" else settings.format
            val platenTry = runScanJob(
                baseUrl = baseUrl,
                cleanIp = cleanIp,
                settings = settings,
                source = "Platen",
                dpi = settings.dpi,
                requestFormat = platenFmt,
                useLegacyScanNamespace = false,
                context = context,
                onProgress = onProgress
            )
            if (platenTry.isSuccess) return@runCatching platenTry.getOrThrow()
        }

        // If 600 DPI was rejected by model firmware, gracefully retry at 300 DPI
        if (settings.dpi > 300 && (firstErr.contains("400") || firstErr.contains("422") || firstErr.contains("500"))) {
            onProgress("الموديل رفض دقة ${settings.dpi} DPI — جاري إعادة المحاولة على 300 DPI...")
            return@runCatching runScanJob(
                baseUrl = baseUrl,
                cleanIp = cleanIp,
                settings = settings,
                source = resolvedSource,
                dpi = 300,
                requestFormat = effectiveFormat,
                useLegacyScanNamespace = false,
                context = context,
                onProgress = onProgress
            ).getOrThrow()
        }

        throw firstTry.exceptionOrNull() ?: IllegalStateException("فشل السكان")
    }

    private fun runScanJob(
        baseUrl: String,
        cleanIp: String,
        settings: ScanSettings,
        source: String,
        dpi: Int,
        requestFormat: String,
        useLegacyScanNamespace: Boolean,
        context: Context?,
        onProgress: (String) -> Unit
    ): Result<ScanResult> = runCatching {
        val scheme = if (baseUrl.startsWith("https")) "https" else "http"
        val xml = buildScanSettingsXml(settings, source, dpi, requestFormat, useLegacyScanNamespace)

        val jobUrl = createScanJobWithRetry(baseUrl, scheme, cleanIp, xml, onProgress)

        val pages = mutableListOf<ByteArray>()
        try {
            val maxPages = if (source == "Feeder") 80 else 1
            for (pageIndex in 1..maxPages) {
                onProgress(
                    if (source == "Feeder" && settings.duplex) {
                        "جاري استلام الصفحة $pageIndex (وش وضهر • ${dpi} DPI)..."
                    } else {
                        "جاري استلام الصفحة $pageIndex (${dpi} DPI)..."
                    }
                )
                val docBytes = fetchNextDocumentWithRetry("$jobUrl/NextDocument", onProgress)
                if (docBytes == null || docBytes.isEmpty()) break
                pages.add(docBytes)
                if (source != "Feeder") break
            }
        } finally {
            runCatching {
                val delConn = openConnection(jobUrl, "DELETE", 5000)
                try {
                    delConn.responseCode
                } finally {
                    delConn.disconnect()
                }
            }
            // Brief cooldown so Xerox releases the eSCL session cleanly before the next Platen page
            runCatching { Thread.sleep(400L) }
        }

        if (pages.isEmpty()) {
            throw IllegalStateException("No pages — السكان فارغ أو لم ترسل الماكينة أي صفحة")
        }

        val wantsPdf = settings.format == "application/pdf"
        val firstIsPdf = isPdfBytes(pages.first())

        val finalBytes = when {
            wantsPdf && firstIsPdf && pages.size == 1 -> pages.first()
            wantsPdf && firstIsPdf && pages.size > 1 -> mergeMultiplePdfs(context, pages)
            wantsPdf && !firstIsPdf -> wrapJpegsToPdf(pages)
            else -> pages.first()
        }
        val finalMime = if (wantsPdf && isPdfBytes(finalBytes)) "application/pdf" else "image/jpeg"

        ScanResult(
            fileBytes = finalBytes,
            mimeType = finalMime,
            pageCount = countOutputPages(context, finalBytes, finalMime, pages.size),
            usedSource = source,
            usedDpi = dpi,
            rawPages = pages
        )
    }

    private fun createScanJobWithRetry(
        baseUrl: String,
        scheme: String,
        cleanIp: String,
        xml: String,
        onProgress: (String) -> Unit
    ): String {
        val maxAttempts = 4
        for (attempt in 1..maxAttempts) {
            val postConn = openConnection("$baseUrl/ScanJobs", "POST", 20000).apply {
                doOutput = true
                setRequestProperty("Content-Type", "text/xml; charset=utf-8")
            }
            try {
                postConn.outputStream.use { it.write(xml.toByteArray(StandardCharsets.UTF_8)) }
                val code = postConn.responseCode
                if (code in 200..201 || code == 204) {
                    val location = postConn.getHeaderField("Location")
                        ?: throw IllegalStateException("لم ترسل الماكينة رابط المهمة (Location header)")
                    return when {
                        location.startsWith("http") -> location
                        location.startsWith("/") -> "$scheme://$cleanIp$location"
                        else -> "$baseUrl/ScanJobs/$location"
                    }
                }
                if ((code == 409 || code == 503) && attempt < maxAttempts) {
                    onProgress("السكانر مشغول حالياً (HTTP $code) — إعادة المحاولة ($attempt/$maxAttempts)...")
                    Thread.sleep(1200L)
                    continue
                }
                val errBody = runCatching {
                    postConn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.readText()?.take(180)?.trim()
                }.getOrNull().orEmpty()
                val detail = if (errBody.isNotEmpty()) "\n$errBody" else ""
                throw IllegalStateException("الماكينة رفضت السكان (HTTP $code)$detail")
            } finally {
                postConn.disconnect()
            }
        }
        throw IllegalStateException("السكانر مشغول ولم يقبل المهمة الجديدة — انتظر لحظة وحاول مجدداً")
    }

    private fun countOutputPages(context: Context?, bytes: ByteArray, mime: String, fallback: Int): Int {
        if (mime != "application/pdf" || context == null) return fallback
        return runCatching {
            val tmp = File(context.cacheDir, "escl_count_tmp.pdf")
            FileOutputStream(tmp).use { it.write(bytes) }
            ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { it.pageCount }
            }
        }.getOrDefault(fallback)
    }

    /**
     * Merges multiple PDF payloads returned by eSCL (e.g. Xerox ADF Duplex) into one clean PDF.
     */
    private fun mergeMultiplePdfs(context: Context?, pdfList: List<ByteArray>): ByteArray {
        if (context == null) return pdfList.first()
        val outPdf = PdfDocument()
        var outNo = 1
        try {
            for ((idx, pdfBytes) in pdfList.withIndex()) {
                val tmp = File(context.cacheDir, "escl_merge_$idx.pdf")
                FileOutputStream(tmp).use { it.write(pdfBytes) }
                runCatching {
                    ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        PdfRenderer(pfd).use { renderer ->
                            for (p in 0 until renderer.pageCount) {
                                renderer.openPage(p).use { src ->
                                    val w = src.width.coerceAtLeast(1)
                                    val h = src.height.coerceAtLeast(1)
                                    val bmp = Bitmap.createBitmap(w * 2, h * 2, Bitmap.Config.ARGB_8888)
                                    bmp.eraseColor(Color.WHITE)
                                    try {
                                        src.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                        val info = PdfDocument.PageInfo.Builder(w, h, outNo++).create()
                                        val dstPage = outPdf.startPage(info)
                                        dstPage.canvas.drawColor(Color.WHITE)
                                        dstPage.canvas.drawBitmap(bmp, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), null)
                                        outPdf.finishPage(dstPage)
                                    } finally {
                                        bmp.recycle()
                                    }
                                }
                            }
                        }
                    }
                }
                tmp.delete()
            }
            if (outNo == 1) return pdfList.first()
            val out = ByteArrayOutputStream()
            outPdf.writeTo(out)
            return out.toByteArray()
        } finally {
            outPdf.close()
        }
    }

    private fun fetchNextDocumentWithRetry(docUrl: String, onProgress: (String) -> Unit): ByteArray? {
        val maxAttempts = 12
        for (attempt in 1..maxAttempts) {
            val getConn = openConnection(docUrl, "GET", 60000)
            try {
                val code = getConn.responseCode
                when {
                    code == 204 || code == 404 || code == 410 -> return null
                    code in 200..299 -> return getConn.inputStream.use { it.readBytes() }
                    code == 503 || code == 202 || code == 409 -> {
                        if (attempt < maxAttempts) {
                            onProgress("الماكينة تجهّز الصورة... إعادة المحاولة ($attempt/$maxAttempts)")
                            Thread.sleep(1200L)
                            continue
                        } else {
                            throw IllegalStateException("فشل استلام ملف السكان (HTTP $code) بعد $maxAttempts محاولات — الماكينة مشغولة")
                        }
                    }
                    else -> {
                        val errBody = runCatching {
                            getConn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.readText()?.take(180)?.trim()
                        }.getOrNull().orEmpty()
                        val detail = if (errBody.isNotEmpty()) "\n$errBody" else ""
                        throw IllegalStateException("فشل استلام ملف السكان (HTTP $code)$detail")
                    }
                }
            } finally {
                getConn.disconnect()
            }
        }
        return null
    }

    fun isPdfBytes(bytes: ByteArray): Boolean {
        return bytes.size > 5 &&
            bytes[0] == '%'.code.toByte() &&
            bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'D'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
    }

    fun wrapJpegsToPdf(jpegs: List<ByteArray>): ByteArray {
        val pdf = PdfDocument()
        try {
            var pageNo = 1
            for (imgBytes in jpegs) {
                if (isPdfBytes(imgBytes)) continue
                val bmp = BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.size) ?: continue
                try {
                    val isLandscape = bmp.width > bmp.height
                    val pageW = if (isLandscape) 842 else 595
                    val pageH = if (isLandscape) 595 else 842
                    val info = PdfDocument.PageInfo.Builder(pageW, pageH, pageNo++).create()
                    val page = pdf.startPage(info)
                    page.canvas.drawColor(Color.WHITE)
                    val dst = fitRect(bmp.width, bmp.height, pageW.toFloat(), pageH.toFloat())
                    page.canvas.drawBitmap(bmp, null, dst, null)
                    pdf.finishPage(page)
                } finally {
                    bmp.recycle()
                }
            }
            val out = ByteArrayOutputStream()
            pdf.writeTo(out)
            return out.toByteArray()
        } finally {
            pdf.close()
        }
    }

    private fun fitRect(srcW: Int, srcH: Int, dstW: Float, dstH: Float): RectF {
        val scale = minOf(dstW / srcW.toFloat(), dstH / srcH.toFloat())
        val w = srcW * scale
        val h = srcH * scale
        val left = (dstW - w) / 2f
        val top = (dstH - h) / 2f
        return RectF(left, top, left + w, top + h)
    }

    private fun buildScanSettingsXml(
        s: ScanSettings,
        source: String,
        dpi: Int,
        requestFormat: String,
        useLegacyScanNamespace: Boolean
    ): String {
        val w = if (s.landscape) maxOf(s.widthUnits, s.heightUnits) else minOf(s.widthUnits, s.heightUnits)
        val h = if (s.landscape) minOf(s.widthUnits, s.heightUnits) else maxOf(s.widthUnits, s.heightUnits)
        val inputSourceTag = if (useLegacyScanNamespace) {
            "  <scan:InputSource>$source</scan:InputSource>\n"
        } else {
            "  <pwg:InputSource>$source</pwg:InputSource>\n"
        }
        val docFormatExtTag = if (useLegacyScanNamespace) {
            ""
        } else {
            "  <scan:DocumentFormatExt>$requestFormat</scan:DocumentFormatExt>\n"
        }
        val duplexTag = if (source == "Feeder" && s.duplex) "  <scan:Duplex>true</scan:Duplex>\n" else ""
        return """<?xml version="1.0" encoding="UTF-8"?>
<scan:ScanSettings xmlns:pwg="http://www.pwg.org/schemas/2010/12/sm" xmlns:scan="http://schemas.hp.com/imaging/escl/2011/05/03">
  <pwg:Version>2.0</pwg:Version>
  <pwg:ScanRegions>
    <pwg:ScanRegion>
      <pwg:ContentRegionUnits>escl:ThreeHundredthsOfInches</pwg:ContentRegionUnits>
      <pwg:XOffset>0</pwg:XOffset>
      <pwg:YOffset>0</pwg:YOffset>
      <pwg:Width>$w</pwg:Width>
      <pwg:Height>$h</pwg:Height>
    </pwg:ScanRegion>
  </pwg:ScanRegions>
  <pwg:DocumentFormat>$requestFormat</pwg:DocumentFormat>
$docFormatExtTag$inputSourceTag$duplexTag  <scan:ColorMode>${s.colorMode}</scan:ColorMode>
  <scan:XResolution>$dpi</scan:XResolution>
  <scan:YResolution>$dpi</scan:YResolution>
</scan:ScanSettings>"""
    }
}
