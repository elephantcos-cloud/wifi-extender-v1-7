package com.extender.wifi

import android.graphics.Bitmap
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** Everything the second phone needs to join the extender, carried inside the QR code. */
data class ExtenderConfig(
    val ssid: String,
    val pass: String,
    val host: String,
    val port: Int,
    val dnsPort: Int
) {
    fun toUriString(): String = Uri.Builder()
        .scheme("wifiext")
        .authority("connect")
        .appendQueryParameter("s", ssid)
        .appendQueryParameter("p", pass)
        .appendQueryParameter("h", host)
        .appendQueryParameter("o", port.toString())
        .appendQueryParameter("d", dnsPort.toString())
        .build()
        .toString()

    /** Standard Wi-Fi QR: any phone camera / Google Lens can join the network with it (no app needed). */
    fun toWifiQr(): String {
        fun esc(v: String) = v.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace(":", "\\:").replace("\"", "\\\"")
        return "WIFI:T:WPA;S:" + esc(ssid) + ";P:" + esc(pass) + ";;"
    }

    companion object {
        private val IPV4 = Regex("^(\\d{1,3})(\\.\\d{1,3}){3}$")

        fun parse(text: String): ExtenderConfig? {
            try {
                val uri = Uri.parse(text.trim())
                if (uri.scheme != "wifiext" || uri.host != "connect") return null
                val ssid = uri.getQueryParameter("s") ?: return null
                val pass = uri.getQueryParameter("p") ?: return null
                val host = uri.getQueryParameter("h") ?: return null
                val port = uri.getQueryParameter("o")?.toIntOrNull() ?: return null
                val dnsPort = uri.getQueryParameter("d")?.toIntOrNull() ?: Prefs.DNS_PORT
                if (ssid.isEmpty() || ssid.length > 32) return null
                if (pass.length !in 8..63) return null
                if (!IPV4.matches(host)) return null
                if (port !in 1..65535 || dnsPort !in 1..65535) return null
                return ExtenderConfig(ssid, pass, host, port, dnsPort)
            } catch (e: Exception) {
                return null
            }
        }
    }
}

object QrUtil {
    fun bitmap(text: String, size: Int = 720): Bitmap {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
            EncodeHintType.MARGIN to 2,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                pixels[row + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return bmp
    }
}
