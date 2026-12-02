package fr.ywc.app

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.security.MessageDigest

object QrCode {
    const val SALT = "paH3tGeqmugkUT5Ls"
    const val WINDOW_MS = 10_000L

    fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Next 10-second mark, in epoch seconds. */
    fun boundary(nowMs: Long): Long = (Math.floorDiv(nowMs, WINDOW_MS) + 1) * 10

    /** `{gestixiId}-{sha256(SALT + token + boundary + SALT)}-arkose+` */
    fun payload(gestixiId: String, token: String, nowMs: Long): String =
        "$gestixiId-${sha256Hex(SALT + token + boundary(nowMs) + SALT)}-arkose+"

    /** Stands in for the rotating hash when no usable QR token is held. */
    val ZERO_HASH = "0".repeat(64)

    /**
     * Placeholder shown when there is no QR token, mirroring the official app's zeroed
     * code. It never opens the turnstile. Exact format of the official placeholder not
     * verified: `{gestixiId or "null"}-000…000-arkose+`.
     */
    fun zeroPayload(gestixiId: String?): String = "${gestixiId ?: "null"}-$ZERO_HASH-arkose+"

    fun render(content: String, sizePx: Int = 720): Bitmap {
        val matrix = QRCodeWriter().encode(
            content, BarcodeFormat.QR_CODE, sizePx, sizePx,
            mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8"),
        )
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) pixels[row + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
