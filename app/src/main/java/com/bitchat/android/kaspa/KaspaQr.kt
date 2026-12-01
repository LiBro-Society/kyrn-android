package com.bitchat.android.kaspa

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

/** Draws a QR code for a `kaspa:` link so it can be paid from another device. */
object KaspaQr {
    fun bitmap(data: String, sizePx: Int): Bitmap? {
        if (data.isBlank() || sizePx <= 0) return null
        return try {
            val m = QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, sizePx, sizePx)
            val pixels = IntArray(m.width * m.height)
            for (y in 0 until m.height) {
                for (x in 0 until m.width) {
                    pixels[y * m.width + x] = if (m[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
                }
            }
            Bitmap.createBitmap(pixels, m.width, m.height, Bitmap.Config.ARGB_8888)
        } catch (e: Exception) {
            null
        }
    }
}
