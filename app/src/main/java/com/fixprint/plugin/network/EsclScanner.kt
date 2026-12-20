package com.fixprint.plugin.network

import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import com.fixprint.plugin.data.ScanSourceOption
import java.io.ByteArrayOutputStream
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
    val widthUnits: Int = 2480,  // ThreeHundredthsOfInches (A4 width default)
    val heightUnits: Int = 3508  // ThreeHundredthsOfInches (A4 height default)
)

data class ScanResult(
    val fileBytes: ByteArray,
    val mimeType: String,
    val pageCount: Int,
    val usedSource: String, // "Feeder" or "Platen"
    val usedDpi: Int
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
                    val code = conn.responseCode
                    code in 200..299
                } finally {
                    conn.disconnect()
                }
            }.getOrDefault(false)
            if (ok) return base
        }
        return "http://$cleanIp/eSCL"
    }

    /**
     * Checks eSCL /ScannerStatus to detect whether paper is currently loaded in the ADF.
     * Returns true = ADF loaded, false = ADF empty, null = unknown.
     */
    private fun queryAdfLoaded(baseUrl: String): Boolean? {
        return runCatching {
            val conn = openConnection("$baseUrl/ScannerStatus", "GET", 6000)
            try {
                if (conn.responseCode !in 200..299) return null
                val xml = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
                when {
                    xml.contains("ScannerAdfLoaded", ignoreCase = true) -> true
                    xml.contains("ScannerAdfEmpty", ignoreCase = true) -> false
                    else -> null
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    fun scan(
        ip: String,
        settings: ScanSettings,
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

        val firstTry = runScanJob(baseUrl, cleanIp, settings, resolvedSource, settings.dpi, onProgress)
        if (firstTry.isSuccess) return@runCatching firstTry.getOrThrow()

        val firstErr = firstTry.exceptionOrNull()?.message.orEmpty()

        // If AUTO tried Feeder and it failed because feeder is empty or conflicted, fall back to Platen automatically
        if (settings.sourceOption == ScanSourceOption.AUTO && resolvedSource == "Feeder" &&
            (firstErr.contains("409") || firstErr.contains("404") || firstErr.contains("فارغ") || firstErr.contains("No pages"))
        ) {
            onProgress("الفيدر فاضي — تم التحويل تلقائياً إلى الزجاج...")
            val platenTry = runScanJob(baseUrl, cleanIp, settings, "Platen", settings.dpi, onProgress)
            if (platenTry.isSuccess) return@runCatching platenTry.getOrThrow()
        }

        // If 600 DPI was rejected by model firmware, gracefully retry at 300 DPI
        if (settings.dpi > 300 && (firstErr.contains("400") || firstErr.contains("422") || firstErr.contains("500"))) {
            onProgress("الموديل رفض دقة ${settings.dpi} DPI — جاري إعادة المحاولة على 300 DPI...")
            return@runCatching runScanJob(baseUrl, cleanIp, settings, resolvedSource, 300, onProgress).getOrThrow()
        }

        throw firstTry.exceptionOrNull() ?: IllegalStateException("فشل السكان")
    }

    private fun runScanJob(
        baseUrl: String,
        cleanIp: String,
        settings: ScanSettings,
        source: String,
        dpi: Int,
        onProgress: (String) -> Unit
    ): Result<ScanResult> = runCatching {
        val scheme = if (baseUrl.startsWith("https")) "https" else "http"
        val xml = buildScanSettingsXml(settings, source, dpi)

        val postConn = openConnection("$baseUrl/ScanJobs", "POST", 20000).apply {
            doOutput = true
            setRequestProperty("Content-Type", "text/xml; charset=utf-8")
        }
        val jobUrl = try {
            postConn.outputStream.use { it.write(xml.toByteArray(StandardCharsets.UTF_8)) }
            val code = postConn.responseCode
            if (code !in 200..201 && code != 204) {
                throw IllegalStateException("الماكينة رفضت السكان (HTTP $code)")
            }
            val location = postConn.getHeaderField("Location")
                ?: throw IllegalStateException("لم ترسل الماكينة رابط المهمة (Location header)")
            when {
                location.startsWith("http") -> location
                location.startsWith("/") -> "$scheme://$cleanIp$location"
                else -> "$baseUrl/ScanJobs/$location"
            }
        } finally {
            postConn.disconnect()
        }

        val pages = mutableListOf<ByteArray>()
        try {
            val maxPages = if (source == "Feeder") 50 else 1
            for (pageIndex in 1..maxPages) {
                onProgress("جاري استلام الصفحة $pageIndex (${dpi} DPI)...")
                val docBytes = fetchNextDocumentWithRetry("$jobUrl/NextDocument", onProgress)
                if (docBytes == null || docBytes.isEmpty()) {
                    break
                }
                pages.add(docBytes)
                if (source != "Feeder") break
            }
        } finally {
            // Crucial for Xerox AltaLink/VersaLink: ALWAYS delete the scan job so the scanner never stays busy (503)
            runCatching {
                val delConn = openConnection(jobUrl, "DELETE", 5000)
                try {
                    delConn.responseCode
                } finally {
                    delConn.disconnect()
                }
            }
        }

        if (pages.isEmpty()) {
            throw IllegalStateException("No pages — السكان فارغ أو لم ترسل الماكينة أي صفحة")
        }

        val wantsPdf = settings.format == "application/pdf"
        val firstIsPdf = isPdfBytes(pages.first())
        val finalBytes = when {
            wantsPdf && firstIsPdf && pages.size == 1 -> pages.first()
            wantsPdf && !firstIsPdf -> wrapJpegsToPdf(pages)
            else -> pages.first()
        }
        val finalMime = if (wantsPdf && isPdfBytes(finalBytes)) "application/pdf" else "image/jpeg"

        ScanResult(
            fileBytes = finalBytes,
            mimeType = finalMime,
            pageCount = pages.size,
            usedSource = source,
            usedDpi = dpi
        )
    }

    /**
     * Retries GET /NextDocument on HTTP 503 (Service Unavailable) or 202 (Accepted),
     * fixing the verified Xerox AltaLink C8070 503 bug.
     * Returns null when the machine reports 404/410 (no more pages in ADF).
     */
    private fun fetchNextDocumentWithRetry(docUrl: String, onProgress: (String) -> Unit): ByteArray? {
        val maxAttempts = 12
        for (attempt in 1..maxAttempts) {
            val getConn = openConnection(docUrl, "GET", 60000)
            try {
                val code = getConn.responseCode
                when {
                    code in 200..299 -> {
                        return getConn.inputStream.use { it.readBytes() }
                    }
                    code == 404 || code == 410 -> {
                        return null // No more pages
                    }
                    code == 503 || code == 202 -> {
                        if (attempt < maxAttempts) {
                            onProgress("الماكينة تجهّز الصورة... إعادة المحاولة ($attempt/$maxAttempts)")
                            Thread.sleep(1500L)
                            continue
                        } else {
                            throw IllegalStateException("فشل استلام ملف السكان (HTTP $code) بعد $maxAttempts محاولات — الماكينة مشغولة")
                        }
                    }
                    else -> {
                        throw IllegalStateException("فشل استلام ملف السكان (HTTP $code)")
                    }
                }
            } finally {
                getConn.disconnect()
            }
        }
        return null
    }

    private fun isPdfBytes(bytes: ByteArray): Boolean {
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

    private fun buildScanSettingsXml(s: ScanSettings, source: String, dpi: Int): String {
        val w = if (s.landscape) maxOf(s.widthUnits, s.heightUnits) else minOf(s.widthUnits, s.heightUnits)
        val h = if (s.landscape) minOf(s.widthUnits, s.heightUnits) else maxOf(s.widthUnits, s.heightUnits)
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
  <pwg:DocumentFormat>${s.format}</pwg:DocumentFormat>
  <scan:InputSource>$source</scan:InputSource>
$duplexTag  <scan:ColorMode>${s.colorMode}</scan:ColorMode>
  <scan:XResolution>$dpi</scan:XResolution>
  <scan:YResolution>$dpi</scan:YResolution>
</scan:ScanSettings>"""
    }
}
