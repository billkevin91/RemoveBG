package com.example.removebg

import android.graphics.Bitmap

object ImageUtils {

    /**
     * Recorta los márgenes transparentes: devuelve solo el rectángulo que contiene al sujeto.
     * Si no hay nada que recortar (o la imagen está vacía) devuelve la misma imagen.
     */
    fun cropToContent(src: Bitmap, minAlpha: Int = 8): Bitmap {
        val w = src.width
        val h = src.height
        val row = IntArray(w)
        var top = -1
        var bottom = -1
        var left = w
        var right = -1
        for (y in 0 until h) {
            src.getPixels(row, 0, w, 0, y, w, 1)
            var any = false
            for (x in 0 until w) {
                if ((row[x] ushr 24) >= minAlpha) {
                    if (x < left) left = x
                    if (x > right) right = x
                    any = true
                }
            }
            if (any) {
                if (top < 0) top = y
                bottom = y
            }
        }
        if (top < 0) return src
        if (left == 0 && top == 0 && right == w - 1 && bottom == h - 1) return src
        return Bitmap.createBitmap(src, left, top, right - left + 1, bottom - top + 1)
    }
}
