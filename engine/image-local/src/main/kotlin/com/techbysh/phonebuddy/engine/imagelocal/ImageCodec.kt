package com.techbysh.phonebuddy.engine.imagelocal

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream

/** Bitmap ↔ sd.cpp pixel buffers, plus the geometry helpers local editing needs. */
internal object ImageCodec {

    fun decode(bytes: ByteArray): Bitmap =
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IllegalArgumentException("Unreadable image")

    fun png(b: Bitmap): ByteArray = ByteArrayOutputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }

    fun toBitmap(raw: RawImage): Bitmap {
        val px = IntArray(raw.width * raw.height)
        val c = raw.channels
        for (i in px.indices) {
            val o = i * c
            val r = raw.pixels[o].toInt() and 0xFF
            val g = if (c >= 3) raw.pixels[o + 1].toInt() and 0xFF else r
            val b = if (c >= 3) raw.pixels[o + 2].toInt() and 0xFF else r
            px[i] = Color.rgb(r, g, b)
        }
        return Bitmap.createBitmap(px, raw.width, raw.height, Bitmap.Config.ARGB_8888)
    }

    fun rgb(b: Bitmap): ByteArray {
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        val out = ByteArray(px.size * 3)
        for (i in px.indices) {
            out[i * 3] = Color.red(px[i]).toByte()
            out[i * 3 + 1] = Color.green(px[i]).toByte()
            out[i * 3 + 2] = Color.blue(px[i]).toByte()
        }
        return out
    }

    /** 1-channel mask: 255 = repaint (from the white parts of the mask image), 0 = keep. */
    fun mask(b: Bitmap): ByteArray {
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        return ByteArray(px.size) { i -> if ((Color.red(px[i]) + Color.green(px[i]) + Color.blue(px[i])) / 3 > 127) 255.toByte() else 0 }
    }

    /** Scales so the long side is ≤ [maxSide] and both sides are multiples of 8 (diffusion latent grid). */
    fun fit(b: Bitmap, maxSide: Int): Bitmap {
        val s = minOf(1f, maxSide.toFloat() / maxOf(b.width, b.height))
        val w = ((b.width * s).toInt() / 8 * 8).coerceAtLeast(64)
        val h = ((b.height * s).toInt() / 8 * 8).coerceAtLeast(64)
        return if (w == b.width && h == b.height) b else Bitmap.createScaledBitmap(b, w, h, true)
    }

    /**
     * Outpaint as inpaint: shrinks the image to leave [pad] px on every side of a canvas of the
     * original size, fills the border with edge-stretched pixels (a better start than black), and
     * returns the canvas plus a mask that is white only in the border.
     */
    fun outpaintCanvas(src: Bitmap, pad: Int): Pair<Bitmap, Bitmap> {
        val w = src.width
        val h = src.height
        val p = pad.coerceIn(8, minOf(w, h) / 3) / 8 * 8
        val canvas = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(canvas).apply {
            drawBitmap(Bitmap.createScaledBitmap(src, w, h, true), null, android.graphics.Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
            drawBitmap(src, null, android.graphics.Rect(p, p, w - p, h - p), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val mask = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(mask).apply {
            drawColor(Color.WHITE)
            drawRect(p.toFloat(), p.toFloat(), (w - p).toFloat(), (h - p).toFloat(), Paint().apply { color = Color.BLACK })
        }
        return canvas to mask
    }
}
