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
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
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
    val landscape: Boolean = true,
    val widthUnits: Int = 2480,
    val heightUnits: Int = 3508,
    val compressPdf: Boolean = false
)

data class ScanResult(
    val fileBytes: ByteArray,
    val mimeType: String,
    val pageCount: Int,
    val usedSource: String, // "Feeder" or "Platen"
    val usedDpi: Int,
    val rawPages: List<ByteArray> = emptyList()
)

private data class ScannerCaps(
    val version: String = "2.63",
    val maxWidth: Int = 5102,
    val maxHeight: Int = 3507
)

object EsclScanner {

    private val capsCache = ConcurrentHashMap<String, ScannerCaps>()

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

    private fun fetchScannerCaps(baseUrl: String): ScannerCaps {
        capsCache[baseUrl]?.let { return it }
        val xml = runCatching {
            val conn = openConnection("$baseUrl/ScannerCapabilities", "GET", 5000)
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                conn.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

        if (xml.isNullOrBlank()) return ScannerCaps()

        val ver = Regex("""<pwg:Version>\s*([0-9.]+)\s*</pwg:Version>""")
            .find(xml)?.groupValues?.get(1)?.trim().takeUnless { it.isNullOrEmpty() } ?: "2.63"
        val maxW = Regex("""<scan:Max(?:Physical)?Width>\s*(\d+)\s*</scan:Max(?:Physical)?Width>""")
            .findAll(xml).mapNotNull { it.groupValues[1].toIntOrNull() }.minOrNull() ?: 5102
        val maxH = Regex("""<scan:Max(?:Physical)?Height>\s*(\d+)\s*</scan:Max(?:Physical)?Height>""")
            .findAll(xml).mapNotNull { it.groupValues[1].toIntOrNull() }.minOrNull() ?: 3507

        val caps = ScannerCaps(
            version = ver,
            maxWidth = maxW.coerceAtLeast(1000),
            maxHeight = maxH.coerceAtLeast(1000)
        )
        capsCache[baseUrl] = caps
        return caps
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
     * Waits for Xerox eSCL firmware to return to Idle before submitting a new job
     * (prevents HTTP 409 Conflict / 503 Busy when adding page 2+ from the glass).
     */
    private fun waitUntilScannerIdle(baseUrl: String, onProgress: (String) -> Unit) {
        val maxChecks = 12
        for (i in 1..maxChecks) {
            val xml = fetchScannerStatusXml(baseUrl) ?: return
            val isIdle = xml.contains("<pwg:State>Idle</pwg:State>", ignoreCase = true) ||
                xml.contains(":State>Idle</", ignoreCase = true)
            if (isIdle) return
            if (i == 1) onProgress("في انتظار تجهيز السكانر للمهمة الجديدة...")
            Thread.sleep(600L)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        BufferedInputStream(FileInputStream(file), 8192).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun scan(
        ip: String,
        settings: ScanSettings,
        context: Context? = null,
        onSaveJpgPage: ((pageIndex: Int, pageFile: File, usedSource: String) -> Unit)? = null,
        onProgress: (String) -> Unit = {}
    ): Result<ScanResult> = runCatching {
        val cleanIp = ip.trim()
        val baseUrl = resolveBaseUrl(cleanIp)
        val caps = fetchScannerCaps(baseUrl)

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

        // Always request image/jpeg internally when output is PDF (both Platen and Feeder)
        // so Xerox never returns a blank/broken native PDF and "+ Add page from glass" stays pure JPEG.
        val effectiveFormat = if (settings.format == "application/pdf") {
            "image/jpeg"
        } else {
            settings.format
        }

        // Track whether the Feeder actually delivered at least one page so we never overwrite a partial/active Feeder job with Platen
        var feederDeliveredAnyPage = false

        // First attempt: exact ScannerCapabilities version (e.g. 2.63) + standard <pwg:InputSource>
        val firstTry = runScanJob(
            baseUrl = baseUrl,
            cleanIp = cleanIp,
            caps = caps,
            settings = settings,
            source = resolvedSource,
            dpi = settings.dpi,
            requestFormat = effectiveFormat,
            useLegacyScanNamespace = false,
            context = context,
            onSaveJpgPage = onSaveJpgPage,
            onProgress = onProgress,
            onPageReceived = { if (resolvedSource == "Feeder") feederDeliveredAnyPage = true }
        )
        if (firstTry.isSuccess) return@runCatching firstTry.getOrThrow()

        val firstErr = firstTry.exceptionOrNull()?.message.orEmpty()

        // Fallback for BlackAndWhite1 + JPEG returning HTTP 500/400/422 on many Xerox firmwares
        if (settings.colorMode == "BlackAndWhite1" &&
            !feederDeliveredAnyPage &&
            (firstErr.contains("500") || firstErr.contains("400") || firstErr.contains("422"))
        ) {
            onProgress("الموديل رفض وضع أبيض وأسود — جاري التحويل التلقائي إلى رمادي (Grayscale)...")
            val grayTry = runScanJob(
                baseUrl = baseUrl,
                cleanIp = cleanIp,
                caps = caps,
                settings = settings.copy(colorMode = "Grayscale8"),
                source = resolvedSource,
                dpi = settings.dpi,
                requestFormat = effectiveFormat,
                useLegacyScanNamespace = false,
                context = context,
                onSaveJpgPage = onSaveJpgPage,
                onProgress = onProgress,
                onPageReceived = { if (resolvedSource == "Feeder") feederDeliveredAnyPage = true }
            )
            if (grayTry.isSuccess) return@runCatching grayTry.getOrThrow()
        }

        // Fallback if an older firmware rejects <pwg:InputSource> / <scan:DocumentFormatExt> / version 2.63
        if (!feederDeliveredAnyPage &&
            (firstErr.contains("400") || firstErr.contains("422") || firstErr.contains("500"))
        ) {
            onProgress("جاري إعادة المحاولة بصيغة eSCL البديلة...")
            val legacyTry = runScanJob(
                baseUrl = baseUrl,
                cleanIp = cleanIp,
                caps = caps.copy(version = "2.0"),
                settings = settings,
                source = resolvedSource,
                dpi = settings.dpi,
                requestFormat = effectiveFormat,
                useLegacyScanNamespace = true,
                context = context,
                onSaveJpgPage = onSaveJpgPage,
                onProgress = onProgress,
                onPageReceived = { if (resolvedSource == "Feeder") feederDeliveredAnyPage = true }
            )
            if (legacyTry.isSuccess) return@runCatching legacyTry.getOrThrow()
        }

        // If AUTO tried Feeder and it failed BEFORE pulling any page (empty or conflicted), fall back to Platen automatically
        if (settings.sourceOption == ScanSourceOption.AUTO && resolvedSource == "Feeder" &&
            !feederDeliveredAnyPage &&
            !firstErr.contains("انقطع الاتصال") &&
            (firstErr.contains("409") || firstErr.contains("404") || firstErr.contains("فارغ") || firstErr.contains("No pages"))
        ) {
            onProgress("الفيدر فاضي — تم التحويل تلقائياً إلى الزجاج...")
            waitUntilScannerIdle(baseUrl, onProgress)
            val platenFmt = if (settings.format == "application/pdf") "image/jpeg" else settings.format
            val platenTry = runScanJob(
                baseUrl = baseUrl,
                cleanIp = cleanIp,
                caps = caps,
                settings = settings,
                source = "Platen",
                dpi = settings.dpi,
                requestFormat = platenFmt,
                useLegacyScanNamespace = false,
                context = context,
                onSaveJpgPage = onSaveJpgPage,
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
                caps = caps,
                settings = settings,
                source = resolvedSource,
                dpi = 300,
                requestFormat = effectiveFormat,
                useLegacyScanNamespace = false,
                context = context,
                onSaveJpgPage = onSaveJpgPage,
                onProgress = onProgress
            ).getOrThrow()
        }

        throw firstTry.exceptionOrNull() ?: IllegalStateException("فشل السكان")
    }

    private fun runScanJob(
        baseUrl: String,
        cleanIp: String,
        caps: ScannerCaps,
        settings: ScanSettings,
        source: String,
        dpi: Int,
        requestFormat: String,
        useLegacyScanNamespace: Boolean,
        context: Context?,
        onSaveJpgPage: ((pageIndex: Int, pageFile: File, usedSource: String) -> Unit)? = null,
        onProgress: (String) -> Unit,
        onPageReceived: (() -> Unit)? = null
    ): Result<ScanResult> = runCatching {
        val scheme = if (baseUrl.startsWith("https")) "https" else "http"
        val xml = buildScanSettingsXml(settings, caps, source, dpi, requestFormat, useLegacyScanNamespace)

        val jobUrl = createScanJobWithRetry(baseUrl, scheme, cleanIp, xml, onProgress)

        val baseCache = context?.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        val tempDir = File(baseCache, "escl_pages_${System.currentTimeMillis()}").apply { mkdirs() }
        val pageFiles = mutableListOf<File>()
        var prevHash: String? = null
        var jobCompletedNaturally = false
        try {
            try {
                val maxPages = if (source == "Feeder") 120 else 1
                for (pageIndex in 1..maxPages) {
                    onProgress(
                        if (source == "Feeder" && settings.duplex) {
                            "جاري استلام الصفحة $pageIndex (وش وضهر • ${dpi} DPI)..."
                        } else {
                            "جاري استلام الصفحة $pageIndex (${dpi} DPI)..."
                        }
                    )
                    // Light pacing so Xerox DADF clears the previous buffer without stalling large stacks
                    if (pageIndex > 1) Thread.sleep(250L)

                    var pageFile = File(tempDir, String.format(java.util.Locale.US, "page_%04d.bin", pageIndex))
                    val gotPage = try {
                        fetchNextDocumentToFileWithRetry("$jobUrl/NextDocument", pageFile, onProgress)
                    } catch (e: Exception) {
                        val savedCount = pageFiles.size
                        throw IllegalStateException(
                            "انقطع الاتصال عند الصفحة $pageIndex (تم استلام $savedCount صفحة قبل التوقف): ${e.message}",
                            e
                        )
                    }
                    if (!gotPage || !pageFile.exists() || pageFile.length() == 0L) {
                        runCatching { pageFile.delete() }
                        jobCompletedNaturally = true
                        break
                    }

                    // Guard against duplicate buffer frames returned by Single-Pass DADF timing glitches
                    var curHash = sha256Hex(pageFile)
                    if (pageIndex > 1 && curHash == prevHash) {
                        onProgress("جاري انتظار تحديث الصفحة التالية من الفيدر...")
                        Thread.sleep(900L)
                        val retryFile = File(tempDir, String.format(java.util.Locale.US, "page_%04d_r.bin", pageIndex))
                        val gotRetry = fetchNextDocumentToFileWithRetry("$jobUrl/NextDocument", retryFile, onProgress)
                        if (!gotRetry || !retryFile.exists() || retryFile.length() == 0L) {
                            runCatching { pageFile.delete() }
                            runCatching { retryFile.delete() }
                            jobCompletedNaturally = true
                            break
                        }
                        val retryHash = sha256Hex(retryFile)
                        if (retryHash == prevHash) {
                            runCatching { pageFile.delete() }
                            runCatching { retryFile.delete() }
                            break
                        }
                        runCatching { pageFile.delete() }
                        pageFile = retryFile
                        curHash = retryHash
                    }

                    pageFiles.add(pageFile)
                    onPageReceived?.invoke()
                    // Stream each JPG directly to storage when output is image/jpeg (prevents losing pages 2..N and saves RAM)
                    if (settings.format != "application/pdf" && onSaveJpgPage != null && !isPdfFile(pageFile)) {
                        runCatching { onSaveJpgPage(pageFiles.size, pageFile, source) }
                    }
                    prevHash = curHash
                    if (source != "Feeder") {
                        // Drain NextDocument once more on Platen (expecting 404/204/410) so Xerox marks the job Completed
                        // instead of aborting and printing "Scan To Confirmation Report: Images Filed 0 / Bytes Filed 0".
                        runCatching {
                            Thread.sleep(300L)
                            val drainConn = openConnection("$jobUrl/NextDocument", "GET", 8000).apply {
                                setRequestProperty("Connection", "close")
                            }
                            try {
                                val drainCode = drainConn.responseCode
                                if (drainCode == 204 || drainCode == 404 || drainCode == 410) {
                                    jobCompletedNaturally = true
                                }
                            } finally {
                                drainConn.disconnect()
                            }
                        }
                        break
                    }
                }
            } finally {
                // Only send DELETE if the job did NOT already finish naturally with 404/204/410.
                // Sending DELETE after Platen transfer causes Xerox to log cancellation / Confirmation Report!
                if (!jobCompletedNaturally) {
                    runCatching { Thread.sleep(400L) }
                    runCatching {
                        val delConn = openConnection(jobUrl, "DELETE", 6000)
                        try {
                            delConn.responseCode
                        } finally {
                            delConn.disconnect()
                        }
                    }
                }
                runCatching { Thread.sleep(400L) }
            }

            if (pageFiles.isEmpty()) {
                throw IllegalStateException("No pages — السكان فارغ أو لم ترسل الماكينة أي صفحة")
            }

            val wantsPdf = settings.format == "application/pdf"
            val firstIsPdf = isPdfFile(pageFiles.first())

            val finalBytes = when {
                wantsPdf && firstIsPdf && pageFiles.size == 1 -> pageFiles.first().readBytes()
                wantsPdf && firstIsPdf && pageFiles.size > 1 -> mergeMultiplePdfs(context, pageFiles.map { it.readBytes() })
                wantsPdf && !firstIsPdf && settings.compressPdf -> {
                    onProgress("جاري ضغط الصفحات لتقليل حجم ملف PDF...")
                    val compressedFiles = compressJpegFilesForPdf(pageFiles, tempDir)
                    wrapJpegsToPdfFiles(compressedFiles, context)
                }
                wantsPdf && !firstIsPdf -> wrapJpegsToPdfFiles(pageFiles, context)
                else -> pageFiles.first().readBytes()
            }
            val finalMime = if (wantsPdf && isPdfBytes(finalBytes)) "application/pdf" else "image/jpeg"
            // Keep rawPages only for Platen / small Feeder jobs (<= 15 pages) so large 40-100+ page scans don't double RAM
            val rawPagesForUi = if (source != "Feeder" || pageFiles.size <= 15) {
                pageFiles.map { it.readBytes() }
            } else {
                emptyList()
            }

            ScanResult(
                fileBytes = finalBytes,
                mimeType = finalMime,
                pageCount = countOutputPages(context, finalBytes, finalMime, pageFiles.size),
                usedSource = source,
                usedDpi = dpi,
                rawPages = rawPagesForUi
            )
        } finally {
            runCatching { tempDir.deleteRecursively() }
        }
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

    private fun fetchNextDocumentToFileWithRetry(
        docUrl: String,
        targetFile: File,
        onProgress: (String) -> Unit
    ): Boolean {
        val maxBusyAttempts = 100
        val maxIoRetries = 5
        var busyAttempt = 0
        var ioRetries = 0
        var forceCloseNext = false

        while (true) {
            val getConn = openConnection(docUrl, "GET", 90000).apply {
                setRequestProperty("Connection", if (forceCloseNext) "close" else "keep-alive")
            }
            try {
                val code = getConn.responseCode
                when {
                    code == 204 || code == 404 || code == 410 -> return false
                    code in 200..299 -> {
                        getConn.inputStream.use { input ->
                            BufferedOutputStream(FileOutputStream(targetFile), 32768).use { out ->
                                val buf = ByteArray(32768)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                }
                                out.flush()
                            }
                        }
                        return true
                    }
                    code == 503 || code == 202 || code == 409 -> {
                        busyAttempt++
                        if (busyAttempt < maxBusyAttempts) {
                            onProgress("الماكينة تجهّز الصورة... إعادة المحاولة ($busyAttempt/$maxBusyAttempts)")
                            Thread.sleep(1500L)
                            continue
                        } else {
                            throw IllegalStateException("فشل استلام ملف السكان (HTTP $code) بعد $maxBusyAttempts محاولات — الماكينة مشغولة")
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
            } catch (e: IOException) {
                runCatching { targetFile.delete() }
                ioRetries++
                forceCloseNext = true
                if (ioRetries <= maxIoRetries) {
                    val waitMs = (1200L * ioRetries).coerceAtMost(5000L)
                    onProgress("انقطاع مؤقت في الاتصال — إعادة محاولة استلام الصفحة ($ioRetries/$maxIoRetries)...")
                    Thread.sleep(waitMs)
                    continue
                } else {
                    throw IllegalStateException("تعذر استلام الصفحة بعد $maxIoRetries محاولات اتصال (${e.javaClass.simpleName}: ${e.message})", e)
                }
            } finally {
                getConn.disconnect()
            }
        }
    }

    private fun isPdfFile(file: File): Boolean {
        if (file.length() < 5) return false
        return runCatching {
            val header = ByteArray(5)
            FileInputStream(file).use { it.read(header) }
            isPdfBytes(header)
        }.getOrDefault(false)
    }

    fun isPdfBytes(bytes: ByteArray): Boolean {
        return bytes.size > 5 &&
            bytes[0] == '%'.code.toByte() &&
            bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'D'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
    }

    private fun computeSampleSize(srcW: Int, srcH: Int, maxDim: Int): Int {
        var sample = 1
        while (maxOf(srcW / sample, srcH / sample) > maxDim * 2) {
            sample *= 2
        }
        return sample
    }

    /**
     * Memory-safe JPEG compression for smaller shareable PDFs (targets ~1654px long edge, quality 65).
     * Processes one page at a time to disk so 60-100+ page Feeder scans stay light on RAM.
     */
    private fun compressJpegFilesForPdf(
        sourceFiles: List<File>,
        tempDir: File,
        maxDim: Int = 1654,
        jpegQuality: Int = 65
    ): List<File> {
        val outFiles = mutableListOf<File>()
        for ((idx, src) in sourceFiles.withIndex()) {
            if (!src.exists() || src.length() == 0L) continue
            val compressed = runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(src.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching src

                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val decoded = BitmapFactory.decodeFile(src.absolutePath, decodeOpts) ?: return@runCatching src
                val longEdge = maxOf(decoded.width, decoded.height)
                val finalBmp = if (longEdge > maxDim) {
                    val scale = maxDim.toFloat() / longEdge.toFloat()
                    val tw = (decoded.width * scale).toInt().coerceAtLeast(1)
                    val th = (decoded.height * scale).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(decoded, tw, th, true).also {
                        if (it !== decoded) decoded.recycle()
                    }
                } else {
                    decoded
                }
                val dst = File(tempDir, String.format(java.util.Locale.US, "cmp_%04d.jpg", idx + 1))
                try {
                    BufferedOutputStream(FileOutputStream(dst), 16384).use { out ->
                        finalBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                        out.flush()
                    }
                } finally {
                    finalBmp.recycle()
                }
                if (dst.exists() && dst.length() in 1L until src.length()) dst else src
            }.getOrDefault(src)
            outFiles.add(compressed)
        }
        return if (outFiles.isNotEmpty()) outFiles else sourceFiles
    }

    fun compressJpegBytes(
        jpegBytes: ByteArray,
        maxDim: Int = 1654,
        jpegQuality: Int = 65
    ): ByteArray {
        if (isPdfBytes(jpegBytes) || jpegBytes.size < 16) return jpegBytes
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return jpegBytes

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts) ?: return jpegBytes
            val longEdge = maxOf(decoded.width, decoded.height)
            val finalBmp = if (longEdge > maxDim) {
                val scale = maxDim.toFloat() / longEdge.toFloat()
                val tw = (decoded.width * scale).toInt().coerceAtLeast(1)
                val th = (decoded.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, tw, th, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }
            val baos = ByteArrayOutputStream()
            try {
                finalBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
            } finally {
                finalBmp.recycle()
            }
            val result = baos.toByteArray()
            if (result.isNotEmpty() && result.size < jpegBytes.size) result else jpegBytes
        }.getOrDefault(jpegBytes)
    }

    /**
     * Lossless direct JPEG-to-PDF (/DCTDecode) wrapper.
     * Embeds the EXACT raw JPEG bytes from the Xerox scanner with ZERO decoding,
     * ZERO downscaling, and ZERO re-compression (fixes blurry/shaky 595x842 rasterization).
     */
    fun wrapJpegsToPdfFiles(pageFiles: List<File>, context: Context? = null): ByteArray {
        val validFiles = pageFiles.filter { it.exists() && it.length() > 0L }
        if (validFiles.isEmpty()) throw IllegalStateException("لا توجد صور صالحة لتجميع PDF")

        val tmpPdfFile = if (context != null) {
            File(context.cacheDir, "escl_out_${System.currentTimeMillis()}.pdf")
        } else {
            null
        }
        val rawOut: java.io.OutputStream = if (tmpPdfFile != null) {
            BufferedOutputStream(FileOutputStream(tmpPdfFile), 32768)
        } else {
            ByteArrayOutputStream()
        }

        val offsets = mutableListOf<Long>()
        var written = 0L

        fun writeAscii(text: String) {
            val b = text.toByteArray(StandardCharsets.US_ASCII)
            rawOut.write(b)
            written += b.size
        }

        fun beginObj(id: Int) {
            while (offsets.size <= id) offsets.add(0L)
            offsets[id] = written
            writeAscii("$id 0 obj\n")
        }

        writeAscii("%PDF-1.4\n")
        val binHdr = byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte())
        rawOut.write(binHdr)
        written += binHdr.size
        beginObj(1)
        writeAscii("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

        var nextId = 3
        val pageSpecs = mutableListOf<Triple<File, IntArray, IntArray>>()
        val pageObjIds = mutableListOf<Int>()

        for (file in validFiles) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val imgW = if (bounds.outWidth > 0) bounds.outWidth else 2480
            val imgH = if (bounds.outHeight > 0) bounds.outHeight else 3507
            val imgId = nextId++
            val contentId = nextId++
            val pageId = nextId++
            pageObjIds.add(pageId)
            pageSpecs.add(Triple(file, intArrayOf(imgW, imgH), intArrayOf(imgId, contentId, pageId)))
        }

        val kids = pageObjIds.joinToString(" ") { "$it 0 R" }
        beginObj(2)
        writeAscii("<< /Type /Pages /Count ${pageObjIds.size} /Kids [ $kids ] >>\nendobj\n")

        val copyBuf = ByteArray(32768)
        for ((file, dims, ids) in pageSpecs) {
            val imgW = dims[0]
            val imgH = dims[1]
            val imgId = ids[0]
            val contentId = ids[1]
            val pageId = ids[2]

            val colorSpace = if (detectJpegComponentsFromFile(file) == 1) "/DeviceGray" else "/DeviceRGB"
            val isLandscape = imgW > imgH
            val pageW = if (isLandscape) 842.0 else 595.0
            val pageH = if (isLandscape) 595.0 else 842.0
            val scale = minOf(pageW / imgW.toDouble(), pageH / imgH.toDouble())
            val drawW = imgW * scale
            val drawH = imgH * scale
            val offX = (pageW - drawW) / 2.0
            val offY = (pageH - drawH) / 2.0

            beginObj(imgId)
            writeAscii(
                "<< /Type /XObject /Subtype /Image /Width $imgW /Height $imgH " +
                    "/ColorSpace $colorSpace /BitsPerComponent 8 /Filter /DCTDecode /Length ${file.length()} >>\nstream\n"
            )
            BufferedInputStream(FileInputStream(file), 32768).use { input ->
                while (true) {
                    val n = input.read(copyBuf)
                    if (n < 0) break
                    rawOut.write(copyBuf, 0, n)
                    written += n
                }
            }
            writeAscii("\nendstream\nendobj\n")

            val contentStream = String.format(
                java.util.Locale.US,
                "q %.2f 0 0 %.2f %.2f %.2f cm /Im0 Do Q\n",
                drawW, drawH, offX, offY
            ).toByteArray(StandardCharsets.US_ASCII)

            beginObj(contentId)
            writeAscii("<< /Length ${contentStream.size} >>\nstream\n")
            rawOut.write(contentStream)
            written += contentStream.size
            writeAscii("endstream\nendobj\n")

            beginObj(pageId)
            writeAscii(
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${pageW.toInt()} ${pageH.toInt()}] " +
                    "/Resources << /XObject << /Im0 $imgId 0 R >> >> /Contents $contentId 0 R >>\nendobj\n"
            )
        }

        val xrefOffset = written
        writeAscii("xref\n0 ${offsets.size}\n")
        writeAscii("0000000000 65535 f \n")
        for (i in 1 until offsets.size) {
            writeAscii(String.format(java.util.Locale.US, "%010d 00000 n \n", offsets[i]))
        }
        writeAscii(
            "trailer\n<< /Size ${offsets.size} /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n"
        )
        rawOut.flush()
        rawOut.close()
        return if (tmpPdfFile != null) {
            try {
                tmpPdfFile.readBytes()
            } finally {
                runCatching { tmpPdfFile.delete() }
            }
        } else {
            (rawOut as ByteArrayOutputStream).toByteArray()
        }
    }

    private fun detectJpegComponentsFromFile(file: File): Int {
        return runCatching {
            val head = ByteArray(minOf(file.length(), 65536L).toInt())
            FileInputStream(file).use { it.read(head) }
            detectJpegComponents(head)
        }.getOrDefault(3)
    }

    fun wrapJpegsToPdf(jpegs: List<ByteArray>, context: Context? = null): ByteArray {
        val validImages = mutableListOf<Triple<ByteArray, Int, Int>>()
        for (imgBytes in jpegs) {
            if (isPdfBytes(imgBytes) || imgBytes.size < 16) continue
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.size, opts)
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                validImages.add(Triple(imgBytes, opts.outWidth, opts.outHeight))
            }
        }
        if (validImages.isEmpty()) return ByteArray(0)

        val tmpPdfFile = context?.let { File(it.cacheDir, "escl_build_${System.currentTimeMillis()}.pdf") }
        var written = 0L
        val rawOut: java.io.OutputStream = if (tmpPdfFile != null) {
            java.io.BufferedOutputStream(FileOutputStream(tmpPdfFile), 32768)
        } else {
            ByteArrayOutputStream()
        }
        val out = object : java.io.OutputStream() {
            override fun write(b: Int) { rawOut.write(b); written++ }
            override fun write(b: ByteArray, off: Int, len: Int) { rawOut.write(b, off, len); written += len }
            override fun flush() { rawOut.flush() }
            override fun close() { rawOut.close() }
        }
        val offsets = mutableListOf<Long>()
        offsets.add(0L) // object 0 (free)

        fun writeAscii(s: String) {
            out.write(s.toByteArray(StandardCharsets.US_ASCII))
        }

        fun beginObj(id: Int) {
            offsets.add(written)
            writeAscii("$id 0 obj\n")
        }

        writeAscii("%PDF-1.4\n")
        out.write(byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))

        // Object 1: Catalog, Object 2: Pages
        val pageObjIds = mutableListOf<Int>()
        var nextObjId = 3
        val pageSpecs = validImages.map { (bytes, w, h) ->
            val imgId = nextObjId++
            val contentId = nextObjId++
            val pageId = nextObjId++
            pageObjIds.add(pageId)
            arrayOf(bytes, w, h, imgId, contentId, pageId)
        }

        beginObj(1)
        writeAscii("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

        beginObj(2)
        val kids = pageObjIds.joinToString(" ") { "$it 0 R" }
        writeAscii("<< /Type /Pages /Count ${pageObjIds.size} /Kids [ $kids ] >>\nendobj\n")

        for (spec in pageSpecs) {
            val imgBytes = spec[0] as ByteArray
            val imgW = spec[1] as Int
            val imgH = spec[2] as Int
            val imgId = spec[3] as Int
            val contentId = spec[4] as Int
            val pageId = spec[5] as Int

            val colorSpace = if (detectJpegComponents(imgBytes) == 1) "/DeviceGray" else "/DeviceRGB"
            val isLandscape = imgW > imgH
            val pageW = if (isLandscape) 842.0 else 595.0
            val pageH = if (isLandscape) 595.0 else 842.0
            val scale = minOf(pageW / imgW.toDouble(), pageH / imgH.toDouble())
            val drawW = imgW * scale
            val drawH = imgH * scale
            val offX = (pageW - drawW) / 2.0
            val offY = (pageH - drawH) / 2.0

            // Image XObject (raw JPEG stream, 100% lossless)
            beginObj(imgId)
            writeAscii(
                "<< /Type /XObject /Subtype /Image /Width $imgW /Height $imgH " +
                    "/ColorSpace $colorSpace /BitsPerComponent 8 /Filter /DCTDecode /Length ${imgBytes.size} >>\nstream\n"
            )
            out.write(imgBytes)
            writeAscii("\nendstream\nendobj\n")

            // Page content stream placing the full-resolution JPEG cleanly inside the page
            val contentStream = String.format(
                java.util.Locale.US,
                "q %.2f 0 0 %.2f %.2f %.2f cm /Im0 Do Q\n",
                drawW, drawH, offX, offY
            ).toByteArray(StandardCharsets.US_ASCII)

            beginObj(contentId)
            writeAscii("<< /Length ${contentStream.size} >>\nstream\n")
            out.write(contentStream)
            writeAscii("endstream\nendobj\n")

            // Page object
            beginObj(pageId)
            writeAscii(
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${pageW.toInt()} ${pageH.toInt()}] " +
                    "/Resources << /XObject << /Im0 $imgId 0 R >> >> /Contents $contentId 0 R >>\nendobj\n"
            )
        }

        val xrefOffset = written
        writeAscii("xref\n0 ${offsets.size}\n")
        writeAscii("0000000000 65535 f \n")
        for (i in 1 until offsets.size) {
            writeAscii(String.format(java.util.Locale.US, "%010d 00000 n \n", offsets[i]))
        }
        writeAscii(
            "trailer\n<< /Size ${offsets.size} /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n"
        )
        out.flush()
        out.close()
        return if (tmpPdfFile != null) {
            try {
                tmpPdfFile.readBytes()
            } finally {
                runCatching { tmpPdfFile.delete() }
            }
        } else {
            (rawOut as ByteArrayOutputStream).toByteArray()
        }
    }

    private fun detectJpegComponents(bytes: ByteArray): Int {
        var i = 2
        while (i + 9 < bytes.size) {
            if ((bytes[i].toInt() and 0xFF) != 0xFF) {
                i++
                continue
            }
            val marker = bytes[i + 1].toInt() and 0xFF
            if (marker == 0xC0 || marker == 0xC1 || marker == 0xC2) {
                return bytes[i + 9].toInt() and 0xFF
            }
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || marker in 0xD0..0xD7) {
                i += 2
                continue
            }
            if (i + 3 >= bytes.size) break
            val segLen = ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
            if (segLen < 2) break
            i += 2 + segLen
        }
        return 3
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
        caps: ScannerCaps,
        source: String,
        dpi: Int,
        requestFormat: String,
        useLegacyScanNamespace: Boolean
    ): String {
        val rawW = if (s.landscape) maxOf(s.widthUnits, s.heightUnits) else minOf(s.widthUnits, s.heightUnits)
        val rawH = if (s.landscape) minOf(s.widthUnits, s.heightUnits) else maxOf(s.widthUnits, s.heightUnits)
        // Clamp strictly within ScannerCapabilities physical bounds (fixes 3508 > 3507 and A3/Legal Portrait overflow!)
        val w = rawW.coerceIn(300, caps.maxWidth)
        val h = rawH.coerceIn(300, caps.maxHeight)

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
  <pwg:Version>${caps.version}</pwg:Version>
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
