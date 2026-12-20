package com.fixprint.plugin.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.fixprint.plugin.data.OrientationOption
import com.fixprint.plugin.data.PageFilterOption
import com.fixprint.plugin.data.PageMarginOption
import com.fixprint.plugin.data.PaperSizeOption
import com.fixprint.plugin.data.PictureSizeOption
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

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
    private const val MAX_DIM = 2200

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
                        val scale = 900f / maxOf(page.width, page.height).toFloat()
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
                return context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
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

                            val renderScale = 2.0f
                            val rw = (srcPage.width * renderScale).toInt().coerceAtMost(2400).coerceAtLeast(1)
                            val rh = (srcPage.height * renderScale).toInt().coerceAtMost(3200).coerceAtLeast(1)
                            val bmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(Color.WHITE)
                            try {
                                srcPage.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                val avail = RectF(marginPt, marginPt, pw - marginPt, ph - marginPt)
                                drawBitmapFit(canvas, bmp, avail)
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
            val (baseW, baseH) = pageSizePt(cfg)
            val marginPt = cfg.margin.mm * MM_TO_PT
            val nUp = cfg.nUp.coerceIn(1, 6)
            val groups = uris.chunked(nUp)

            var outIdx = 1
            for (group in groups) {
                val firstBmp = decodeAndRotateBitmap(context, group[0]) ?: continue
                val firstLandscape = firstBmp.width > firstBmp.height
                val (pw, ph) = applyOrientation(baseW, baseH, cfg.orientation, firstLandscape && nUp == 1)

                val info = PdfDocument.PageInfo.Builder(pw, ph, outIdx++).create()
                val page = pdf.startPage(info)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)

                val (cols, rows) = gridFor(nUp)
                val gap = if (nUp > 1) 8f else 0f
                val cellW = (pw - marginPt * 2 - gap * (cols - 1)) / cols
                val cellH = (ph - marginPt * 2 - gap * (rows - 1)) / rows

                for (i in group.indices) {
                    val bmp = if (i == 0) firstBmp else decodeAndRotateBitmap(context, group[i]) ?: continue
                    try {
                        val col = i % cols
                        val row = i / cols
                        val left = marginPt + col * (cellW + gap)
                        val top = marginPt + row * (cellH + gap)
                        val cellRect = RectF(left, top, left + cellW, top + cellH)

                        if (nUp == 1 && cfg.pictureSize != PictureSizeOption.FIT_PAGE) {
                            drawPictureSized(canvas, bmp, pw.toFloat(), ph.toFloat(), cfg.pictureSize)
                        } else {
                            drawBitmapFit(canvas, bmp, cellRect)
                        }
                    } finally {
                        bmp.recycle()
                    }
                }
                pdf.finishPage(page)
            }
            if (outIdx == 1) throw IllegalStateException("تعذر قراءة الصورة")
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

    fun decodeAndRotateBitmap(context: Context, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        } ?: return null
        val opts = BitmapFactory.Options().apply { inSampleSize = calcSampleSize(bounds.outWidth, bounds.outHeight, MAX_DIM) }
        val raw = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null
        val rot = readExifRotation(context, uri)
        if (rot == 0f) return raw
        val m = Matrix().apply { postRotate(rot) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        if (rotated != raw) raw.recycle()
        return rotated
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

    private fun readExifRotation(context: Context, uri: Uri): Float = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } ?: 0f
    }.getOrDefault(0f)

    private fun copyToCache(context: Context, uri: Uri, filename: String): File? = runCatching {
        val out = File(context.cacheDir, filename)
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(out).use { output -> input.copyTo(output) }
        } ?: return null
        out
    }.getOrNull()
}
