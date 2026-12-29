package com.cleantv.signage

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

object QrGenerator {
    fun buildPayload(type: String, rawValue: String): String {
        val value = rawValue.trim()
        if (value.isEmpty()) return ""
        return when (type.lowercase()) {
            "whatsapp" -> {
                val digits = value.replace(Regex("[^0-9]"), "")
                val full = when {
                    digits.startsWith("880") -> digits
                    digits.startsWith("0") -> "88$digits"
                    else -> digits
                }
                "https://wa.me/$full"
            }
            "phone" -> "tel:${value.replace(Regex("[^0-9+]"), "")}"
            else -> if (value.startsWith("http://") || value.startsWith("https://")) value else "https://$value"
        }
    }

    fun generateBitmap(content: String, size: Int = 256): Bitmap? {
        if (content.isBlank()) return null
        return try {
            val hints = mapOf(
                EncodeHintType.MARGIN to 1,
                EncodeHintType.CHARACTER_SET to "UTF-8"
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            for (x in 0 until size) {
                for (y in 0 until size) {
                    bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            bmp
        } catch (_: Exception) {
            null
        }
    }
}
