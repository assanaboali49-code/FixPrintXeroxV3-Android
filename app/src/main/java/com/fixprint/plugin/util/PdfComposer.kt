package com.fixprint.plugin.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import com.fixprint.plugin.data.OrientationOption
import com.fixprint.plugin.data.PageFilterOption
import com.fixprint.plugin.data.PageMarginOption
import com.fixprint.plugin.data.PaperSizeOption
import com.fixprint.plugin.data.PictureSizeOption
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer

data class ComposeConfig(
    val paperSize: PaperSizeOption = PaperSizeOption.A4,
    val customWidthMm: Float = 320f,
    val customHeightMm: Float = 480f,
    val pictureSize: PictureSizeOption = PictureSizeOption.FIT_PAGE,
    val nUp: Int = 1,
    val margin: PageMarginOption = PageMarginOption.NARROW,
    val orientation: OrientationOption = OrientationOption.AUTO,
    val pageFilter: PageFilterOption = PageFilterOption.ALL,
    val pageRangeText: String = "",
    val reverse: Boolean = false
)

object PdfComposer {
    private const val MM_TO_PT = 72f / 25.4f
    private const val MAX_DIM = 3200

    @Volatile
    var lastDecodeError: String? = null

    fun isPdf(context: Context, uri: Uri): Boolean {
        val mime = context.contentResolver.getType(uri) ?: ""
        return mime.equals("application/pdf", ignoreCase = true) || uri.toString().lowercase().endsWith(".pdf")
    }

    fun countPdfPages(context: Context, uri: Uri): Int {
        val tmp = copyToCache(context, uri, "preview_count.pdf") ?: return 1
        return try {
            ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { it.pageCount }
            }
        } catch (_: Exception) {
            1
        }
    }

    fun renderPdfPageThumbnail(context: Context, uri: Uri, pageIndex: Int): Bitmap? {
        val tmp = copyToCache(context, uri, "preview_render.pdf") ?: return null
        return runCatching {
            ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val safeIdx = pageIndex.coerceIn(0, (renderer.pageCount - 1).coerceAtLeast(0))
                    renderer.openPage(safeIdx).use { page ->
                        val scale = 1100f / maxOf(page.width, page.height).toFloat()
                        val w = (page.width * scale).toInt().coerceAtLeast(1)
                        val h = (page.height * scale).toInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    }
                }
            }
        }.getOrNull()
    }

    fun composeUrisToPdf(context: Context, uris: List<Uri>, cfg: ComposeConfig): ByteArray {
        if (uris.size == 1 && isPdf(context, uris[0])) {
            val uri = uris[0]
            val fastDirect = cfg.pageFilter == PageFilterOption.ALL &&
                !cfg.reverse &&
                cfg.paperSize == PaperSizeOption.A4 &&
                cfg.orientation == OrientationOption.AUTO
            if (fastDirect) {
                return readUriBytes(context, uri)
                    ?: throw IllegalStateException("تعذر قراءة ملف PDF")
            }
            return recomposePdf(context, uri, cfg)
        }
        return composeImagesToPdf(context, uris, cfg)
    }

    private fun recomposePdf(context: Context, uri: Uri, cfg: ComposeConfig): ByteArray {
        val tmp = copyToCache(context, uri, "work_input.pdf")
            ?: throw IllegalStateException("تعذر نسخ ملف PDF")
        val pdf = PdfDocument()
        try {
            ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val pageNums = PageRangeParser.parse(renderer.pageCount, cfg.pageFilter, cfg.pageRangeText, cfg.reverse)
                    val (baseW, baseH) = pageSizePt(cfg)
                    val marginPt = cfg.margin.mm * MM_TO_PT

                    var outIdx = 1
                    for (pNum in pageNums) {
                        renderer.openPage(pNum - 1).use { srcPage ->
                            val srcLandscape = srcPage.width > srcPage.height
                            val (pw, ph) = applyOrientation(baseW, baseH, cfg.orientation, srcLandscape)
                            val info = PdfDocument.PageInfo.Builder(pw, ph, outIdx++).create()
                            val outPage = pdf.startPage(info)
                            val canvas = outPage.canvas
                            canvas.drawColor(Color.WHITE)

                            val renderScale = 2.5f
                            val rw = (srcPage.width * renderScale).toInt().coerceAtMost(3200).coerceAtLeast(1)
                            val rh = (srcPage.height * renderScale).toInt().coerceAtMost(4000).coerceAtLeast(1)
                            val bmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(Color.WHITE)
                            try {
                                srcPage.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                drawBitmapFit(canvas, bmp, RectF(marginPt, marginPt, pw - marginPt, ph - marginPt))
                            } finally {
                                bmp.recycle()
                            }
                            pdf.finishPage(outPage)
                        }
                    }
                }
            }
            val out = ByteArrayOutputStream()
            pdf.writeTo(out)
            return out.toByteArray()
        } finally {
            pdf.close()
        }
    }

    private fun composeImagesToPdf(context: Context, uris: List<Uri>, cfg: ComposeConfig): ByteArray {
        val pdf = PdfDocument()
        try {
            val ordered = if (cfg.reverse) uris.reversed() else uris
            val nUp = cfg.nUp.coerceAtLeast(1)
            val (baseW, baseH) = pageSizePt(cfg)
            val marginPt = cfg.margin.mm * MM_TO_PT
            val (cols, rows) = gridFor(nUp)

            var outIdx = 1
            var i = 0
            while (i < ordered.size) {
                val batch = ordered.subList(i, (i + nUp).coerceAtMost(ordered.size))
                i += nUp

                val bitmaps = mutableListOf<Bitmap>()
                for (u in batch) {
                    decodeAndRotateBitmap(context, u)?.let { bitmaps.add(it) }
                }
                if (bitmaps.isEmpty()) continue

                val firstLandscape = bitmaps.first().width > bitmaps.first().height
                val (pw, ph) = applyOrientation(baseW, baseH, cfg.orientation, if (nUp > 1) false else firstLandscape)
                val info = PdfDocument.PageInfo.Builder(pw, ph, outIdx++).create()
                val page = pdf.startPage(info)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)

                try {
                    if (nUp == 1 && cfg.pictureSize != PictureSizeOption.FIT_PAGE) {
                        drawPictureSized(canvas, bitmaps.first(), pw.toFloat(), ph.toFloat(), cfg.pictureSize)
                    } else {
                        val gap = if (nUp > 1) 8f else 0f
                        val cellW = (pw - marginPt * 2 - gap * (cols - 1)) / cols
                        val cellH = (ph - marginPt * 2 - gap * (rows - 1)) / rows
                        for (idx in bitmaps.indices) {
                            val r = idx / cols
                            val c = idx % cols
                            val left = marginPt + c * (cellW + gap)
                            val top = marginPt + r * (cellH + gap)
                            drawBitmapFit(canvas, bitmaps[idx], RectF(left, top, left + cellW, top + cellH))
                        }
                    }
                } finally {
                    bitmaps.forEach { it.recycle() }
                }
                pdf.finishPage(page)
            }
            if (outIdx == 1) {
                val detail = lastDecodeError?.let { "\n($it)" } ?: ""
                throw IllegalStateException("تعذر قراءة الصورة$detail")
            }
            val out = ByteArrayOutputStream()
            pdf.writeTo(out)
            return out.toByteArray()
        } finally {
            pdf.close()
        }
    }

    fun composeIdCardPdf(context: Context, frontUri: Uri, backUri: Uri): ByteArray {
        val pdf = PdfDocument()
        try {
            val pw = (210f * MM_TO_PT).toInt()
            val ph = (297f * MM_TO_PT).toInt()
            val cardW = 85.6f * MM_TO_PT
            val cardH = 54.0f * MM_TO_PT
            val info = PdfDocument.PageInfo.Builder(pw, ph, 1).create()
            val page = pdf.startPage(info)
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)

            val front = decodeAndRotateBitmap(context, frontUri)
            val back = decodeAndRotateBitmap(context, backUri)
            val left = (pw - cardW) / 2f
            val topFront = 110f
            val topBack = topFront + cardH + 60f

            if (front != null) {
                try { drawBitmapFit(canvas, front, RectF(left, topFront, left + cardW, topFront + cardH)) } finally { front.recycle() }
            }
            if (back != null) {
                try { drawBitmapFit(canvas, back, RectF(left, topBack, left + cardW, topBack + cardH)) } finally { back.recycle() }
            }
            pdf.finishPage(page)
            val out = ByteArrayOutputStream()
            pdf.writeTo(out)
            return out.toByteArray()
        } finally {
            pdf.close()
        }
    }

    private fun pageSizePt(cfg: ComposeConfig): Pair<Int, Int> {
        val wMm = if (cfg.paperSize == PaperSizeOption.CUSTOM) cfg.customWidthMm.coerceAtLeast(50f) else cfg.paperSize.widthMm
        val hMm = if (cfg.paperSize == PaperSizeOption.CUSTOM) cfg.customHeightMm.coerceAtLeast(50f) else cfg.paperSize.heightMm
        return (wMm * MM_TO_PT).toInt() to (hMm * MM_TO_PT).toInt()
    }

    private fun applyOrientation(w: Int, h: Int, opt: OrientationOption, contentLandscape: Boolean): Pair<Int, Int> {
        val min = minOf(w, h)
        val max = maxOf(w, h)
        return when (opt) {
            OrientationOption.PORTRAIT -> min to max
            OrientationOption.LANDSCAPE -> max to min
            OrientationOption.AUTO -> if (contentLandscape) (max to min) else (min to max)
        }
    }

    private fun gridFor(nUp: Int): Pair<Int, Int> = when (nUp) {
        2 -> 1 to 2
        4 -> 2 to 2
        6 -> 2 to 3
        8 -> 2 to 4
        9 -> 3 to 3
        10 -> 2 to 5
        12 -> 3 to 4
        16 -> 4 to 4
        24 -> 4 to 6
        else -> 1 to 1
    }

    private fun drawBitmapFit(canvas: Canvas, bmp: Bitmap, target: RectF) {
        val scale = minOf(target.width() / bmp.width.toFloat(), target.height() / bmp.height.toFloat())
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        val left = target.left + (target.width() - dw) / 2f
        val top = target.top + (target.height() - dh) / 2f
        val m = Matrix().apply {
            postScale(scale, scale)
            postTranslate(left, top)
        }
        canvas.drawBitmap(bmp, m, null)
    }

    private fun drawPictureSized(canvas: Canvas, bmp: Bitmap, pw: Float, ph: Float, pic: PictureSizeOption) {
        if (pic == PictureSizeOption.ORIGINAL) {
            val left = (pw - bmp.width.coerceAtMost(pw.toInt())) / 2f
            val top = (ph - bmp.height.coerceAtMost(ph.toInt())) / 2f
            drawBitmapFit(canvas, bmp, RectF(left, top, pw - left, ph - top))
            return
        }
        val tw = pic.widthMm * MM_TO_PT
        val th = pic.heightMm * MM_TO_PT
        val boxW = if (bmp.width > bmp.height) maxOf(tw, th) else minOf(tw, th)
        val boxH = if (bmp.width > bmp.height) minOf(tw, th) else maxOf(tw, th)
        val left = (pw - boxW.coerceAtMost(pw)) / 2f
        val top = (ph - boxH.coerceAtMost(ph)) / 2f
        drawBitmapFit(canvas, bmp, RectF(left, top, left + boxW.coerceAtMost(pw), top + boxH.coerceAtMost(ph)))
    }

    private fun readUriBytes(context: Context, uri: Uri): ByteArray? {
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { return it.readBytes() }
        }.onFailure { lastDecodeError = it.message }

        runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { return it.readBytes() }
            }
        }.onFailure { lastDecodeError = it.message }

        return null
    }

    fun decodeAndRotateBitmap(context: Context, uri: Uri): Bitmap? {
        lastDecodeError = null
        val bytes = readUriBytes(context, uri)
        if (bytes == null || bytes.isEmpty()) {
            lastDecodeError = lastDecodeError ?: "تعذر فتح ملف الصورة"
            return null
        }

        // Preferred on Android 9+ (API 28+): handles HEIC, WebP, PNG, JPEG & EXIF in one pass
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    val maxSide = maxOf(w, h)
                    if (maxSide > MAX_DIM) {
                        val scale = MAX_DIM.toFloat() / maxSide.toFloat()
                        decoder.setTargetSize(
                            (w * scale).toInt().coerceAtLeast(1),
                            (h * scale).toInt().coerceAtLeast(1)
                        )
                    }
                }
            }.onFailure { lastDecodeError = it.message }
        }

        // Fallback for older devices or ImageDecoder edge cases
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calcSampleSize(bounds.outWidth, bounds.outHeight, MAX_DIM)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: throw IllegalStateException("BitmapFactory returned null")
            val rot = readExifRotation(bytes)
            if (rot == 0f) return@runCatching raw
            val m = Matrix().apply { postRotate(rot) }
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
            if (rotated != raw) raw.recycle()
            rotated
        }.onFailure { lastDecodeError = it.message }.getOrNull()
    }

    private fun calcSampleSize(w: Int, h: Int, maxDim: Int): Int {
        var s = 1
        var cw = w
        var ch = h
        while (cw > maxDim || ch > maxDim) {
            s *= 2
            cw /= 2
            ch /= 2
        }
        return s.coerceAtLeast(1)
    }

    private fun readExifRotation(bytes: ByteArray): Float = runCatching {
        ByteArrayInputStream(bytes).use { stream ->
            when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }
    }.getOrDefault(0f)

    private fun copyToCache(context: Context, uri: Uri, filename: String): File? = runCatching {
        val bytes = readUriBytes(context, uri) ?: return null
        val out = File(context.cacheDir, filename)
        FileOutputStream(out).use { it.write(bytes) }
        out
    }.getOrNull()
}
