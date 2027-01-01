package com.example.pixelcam

import android.graphics.*
import kotlin.math.*

class Frame(val jpeg: ByteArray, val crop: Rect, val rotation: Int)

/** Aligns a burst and fuses it: averages noise, keeps highlight and shadow detail. */
object Hdr {
    private fun luma(p: Int) = (((p shr 16) and 255) * 77 + ((p shr 8) and 255) * 150 + (p and 255) * 29) shr 8

    // Median-threshold alignment, unaffected by exposure differences
    private fun shift(ref: Bitmap, other: Bitmap): Pair<Int, Int> {
        val w = 256; val h = 256 * ref.height / ref.width
        fun bits(b: Bitmap): BooleanArray {
            val px = IntArray(w * h)
            Bitmap.createScaledBitmap(b, w, h, true).getPixels(px, 0, w, 0, 0, w, h)
            val l = IntArray(px.size) { luma(px[it]) }
            val median = l.sorted()[l.size / 2]
            return BooleanArray(l.size) { l[it] > median }
        }
        val a = bits(ref); val b = bits(other)
        var best = Int.MAX_VALUE; var bx = 0; var by = 0
        for (dy in -6..6) for (dx in -6..6) {
            var diff = 0
            for (y in 6 until h - 6) for (x in 6 until w - 6) if (a[y * w + x] != b[(y + dy) * w + x + dx]) diff++
            if (diff < best) { best = diff; bx = dx; by = dy }
        }
        return bx * ref.width / w to by * ref.height / h
    }

    /** The first frame is the reference. */
    fun merge(frames: List<Frame>): Bitmap {
        val maps = frames.map { BitmapFactory.decodeByteArray(it.jpeg, 0, it.jpeg.size) }
        val ref = maps[0]; val w = ref.width; val h = ref.height
        val shifts = maps.map { shift(ref, it) }
        val means = maps.map { m ->
            val s = Bitmap.createScaledBitmap(m, 64, 64, true)
            val px = IntArray(4096); s.getPixels(px, 0, 64, 0, 0, 64, 64)
            px.map { luma(it) }.average().toFloat().coerceAtLeast(1f)
        }
        val weight = FloatArray(256) { exp(-((it - 128f) / 70f).pow(2)) + 0.02f }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val rows = Array(maps.size) { IntArray(w) }
        val result = IntArray(w)
        for (y in 0 until h) {
            maps.forEachIndexed { i, m -> m.getPixels(rows[i], 0, w, 0, (y + shifts[i].second).coerceIn(0, h - 1), w, 1) }
            for (x in 0 until w) {
                val base = luma(rows[0][x])
                var r = 0f; var g = 0f; var b = 0f; var total = 0f
                for (i in maps.indices) {
                    val p = rows[i][(x + shifts[i].first).coerceIn(0, w - 1)]
                    val l = luma(p)
                    var k = weight[l]
                    // Reduce ghosting from things that moved
                    if (i > 0 && base in 30..225 && abs(l * means[0] / means[i] - base) > 45) k *= 0.03f
                    r += k * ((p shr 16) and 255); g += k * ((p shr 8) and 255); b += k * (p and 255); total += k
                }
                result[x] = Color.rgb((r / total).toInt(), (g / total).toInt(), (b / total).toInt())
            }
            out.setPixels(result, 0, w, 0, y, w, 1)
        }
        maps.forEach { it.recycle() }
        val c = frames[0].crop
        return Bitmap.createBitmap(out, c.left, c.top, c.width(), c.height(),
            Matrix().apply { postRotate(frames[0].rotation.toFloat()) }, true)
    }
}
