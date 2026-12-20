package com.fixprint.plugin.util

import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import java.io.ByteArrayOutputStream

object TestPageGenerator {
    fun generateCmykTestPdf(printerName: String, ip: String): ByteArray {
        val pdf = PdfDocument()
        try {
            val info = PdfDocument.PageInfo.Builder(595, 842, 1).create()
            val page = pdf.startPage(info)
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)

            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.color = Color.BLACK
            paint.textSize = 20f
            paint.isFakeBoldText = true
            canvas.drawText("FixPrint v2.0 — CMYK Diagnostic Test Page", 40f, 55f, paint)

            paint.textSize = 13f
            paint.isFakeBoldText = false
            canvas.drawText("Printer: $printerName  |  IP: $ip", 40f, 80f, paint)

            val barColors = listOf(Color.CYAN, Color.MAGENTA, Color.YELLOW, Color.BLACK)
            val labels = listOf("C (Cyan)", "M (Magenta)", "Y (Yellow)", "K (Black)")
            var y = 115f
            for (i in barColors.indices) {
                paint.color = barColors[i]
                canvas.drawRect(40f, y, 555f, y + 65f, paint)
                paint.color = if (barColors[i] == Color.YELLOW) Color.BLACK else Color.WHITE
                paint.textSize = 14f
                canvas.drawText(labels[i], 55f, y + 38f, paint)
                y += 80f
            }

            y += 15f
            val steps = 10
            val stepW = 515f / steps
            for (s in 0 until steps) {
                val g = (255 * (steps - 1 - s)) / (steps - 1)
                paint.color = Color.rgb(g, g, g)
                canvas.drawRect(40f + s * stepW, y, 40f + (s + 1) * stepW, y + 55f, paint)
            }
            paint.color = Color.BLACK
            paint.textSize = 11f
            canvas.drawText("Grayscale Density Ramp (0% -> 100%)", 40f, y + 72f, paint)

            y += 105f
            paint.strokeWidth = 0.8f
            for (i in 0..10) {
                canvas.drawLine(40f, y + i * 18f, 555f, y + i * 18f, paint)
            }
            for (i in 0..10) {
                canvas.drawLine(40f + i * 51.5f, y, 40f + i * 51.5f, y + 180f, paint)
            }

            paint.strokeWidth = 2f
            canvas.drawLine(15f, 15f, 45f, 15f, paint)
            canvas.drawLine(15f, 15f, 15f, 45f, paint)
            canvas.drawLine(550f, 827f, 580f, 827f, paint)
            canvas.drawLine(580f, 797f, 580f, 827f, paint)

            pdf.finishPage(page)
            val out = ByteArrayOutputStream()
            pdf.writeTo(out)
            return out.toByteArray()
        } finally {
            pdf.close()
        }
    }
}
