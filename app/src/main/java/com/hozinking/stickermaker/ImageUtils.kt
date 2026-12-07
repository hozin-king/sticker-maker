package com.hozinking.stickermaker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream

/**
 * Olah gambar jadi stiker WebP 512x512.
 *
 * Aturan validasi mengikuti syarat stiker WhatsApp:
 * gambar stiker 512x512 WebP, ukuran file maks 100 KB;
 * tray image 96x96 WebP, maks 50 KB.
 * Bila kualitas 90 masih > batas, kualitas diturunkan bertahap
 * sampai 40; kalau tetap kebesaran, gambar ditolak (return null).
 */
object ImageUtils {

    const val STICKER_SIZE_PX = 512
    const val TRAY_SIZE_PX = 96
    const val MAX_STICKER_BYTES = 100 * 1024
    const val MAX_TRAY_BYTES = 50 * 1024

    private fun webpFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }

    /** Decode Uri -> bitmap persegi 512x512 (center-crop + scale). */
    fun decodeStickerBitmap(context: Context, uri: Uri): Bitmap? {
        val raw = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input)
            }
        } catch (e: Exception) {
            null
        } ?: return null
        val scaled = squareCropAndScale(raw, STICKER_SIZE_PX)
        raw.recycle()
        return scaled
    }

    fun decodeTrayBitmap(context: Context, uri: Uri): Bitmap? {
        val raw = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input)
            }
        } catch (e: Exception) {
            null
        } ?: return null
        val scaled = squareCropAndScale(raw, TRAY_SIZE_PX)
        raw.recycle()
        return scaled
    }

    /** Center-crop persegi lalu scale ke [size] px. */
    fun squareCropAndScale(src: Bitmap, size: Int): Bitmap {
        val side = minOf(src.width, src.height)
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        val cropped = Bitmap.createBitmap(src, x, y, side, side)
        val scaled = Bitmap.createScaledBitmap(cropped, size, size, true)
        if (cropped != scaled) cropped.recycle()
        return scaled
    }

    /** Encode bitmap ke WebP, turunkan kualitas sampai <= [maxBytes]. Null bila gagal. */
    fun encodeWebp(bitmap: Bitmap, maxBytes: Int): ByteArray? {
        for (quality in listOf(90, 75, 60, 50, 40)) {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(webpFormat(), quality, out)) return null
            val bytes = out.toByteArray()
            if (bytes.size <= maxBytes) return bytes
        }
        return null
    }

    fun processSticker(context: Context, uri: Uri): ByteArray? {
        val bitmap = decodeStickerBitmap(context, uri) ?: return null
        return try {
            encodeWebp(bitmap, MAX_STICKER_BYTES)
        } finally {
            bitmap.recycle()
        }
    }

    fun processTray(context: Context, uri: Uri): ByteArray? {
        val bitmap = decodeTrayBitmap(context, uri) ?: return null
        return try {
            encodeWebp(bitmap, MAX_TRAY_BYTES)
        } finally {
            bitmap.recycle()
        }
    }

    /** Tray default (wajah senyum) bila pengguna tidak memilih gambar tray. */
    fun defaultTrayWebp(): ByteArray {
        val bitmap = Bitmap.createBitmap(TRAY_SIZE_PX, TRAY_SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.parseColor("#FFD93B")
        canvas.drawCircle(48f, 48f, 44f, paint)
        paint.color = Color.BLACK
        canvas.drawCircle(34f, 40f, 5f, paint)
        canvas.drawCircle(62f, 40f, 5f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 4f
        canvas.drawArc(28f, 44f, 68f, 76f, 20f, 140f, false, paint)
        val out = ByteArrayOutputStream()
        bitmap.compress(webpFormat(), 90, out)
        bitmap.recycle()
        return out.toByteArray()
    }
}
