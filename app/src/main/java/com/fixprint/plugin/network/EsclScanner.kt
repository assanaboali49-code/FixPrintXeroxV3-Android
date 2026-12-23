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

        // Request image/jpeg internally for Feeder/Duplex/PDF jobs so we assemble a clean multi-page PDF locally.
        val effectiveFormat = if (settings.format == "application/pdf" && (settings.duplex || resolvedSource == "Feeder")) {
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
                wantsPdf && firstIsPdf && pageFiles.size > 1 -> mergeMultiplePdfs(context, pageF
