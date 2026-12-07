package com.example.removebg

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Quita el fondo usando isnet-general-use.onnx (IS-Net, entrada 1024x1024) 100% offline.
 * El modelo debe estar en app/src/main/assets/isnet-general-use.onnx
 *
 * Post-procesado del borde (evita la línea/halo blanco):
 *  1) contraste de la máscara (smoothstep)  -> borde más nítido
 *  2) erosión de 1-4 px                      -> descarta píxeles que aún son fondo
 *  3) suavizado leve                         -> sin dientes de sierra
 *  4) limpieza de color (defringe)           -> los píxeles del borde toman el color
 *                                               del sujeto cercano, no el del fondo
 */
class BackgroundRemover(context: Context) : AutoCloseable {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    init {
        // Copiamos el modelo (~170 MB) a almacenamiento interno solo la primera vez,
        // así ONNX Runtime lo carga desde disco sin meterlo entero en la memoria de Java.
        // Borra la copia del modelo anterior (U2-Net, ~170 MB) si quedó de una versión vieja
        File(context.filesDir, "u2net.onnx").delete()
        val modelFile = File(context.filesDir, MODEL_NAME)
        if (!modelFile.exists() || modelFile.length() == 0L) {
            val tmp = File(context.filesDir, "$MODEL_NAME.tmp")
            context.assets.open(MODEL_NAME).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            tmp.renameTo(modelFile)
        }
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
        }
        session = env.createSession(modelFile.absolutePath, options)
    }

    /** Devuelve una copia del bitmap con transparencia en el fondo. */
    fun removeBackground(source: Bitmap): Bitmap {
        val src = if (source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, false)
        }
        val w = src.width
        val h = src.height

        // 1) Preprocesado: 320x320, normalización igual que rembg
        val small = downscale(src, SIZE)
        val px = IntArray(SIZE * SIZE)
        small.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE)
        if (small !== src) small.recycle()

        var maxV = 1f
        for (p in px) {
            val m = maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF).toFloat()
            if (m > maxV) maxV = m
        }

        val plane = SIZE * SIZE
        val data = FloatArray(3 * plane)
        for (i in px.indices) {
            val p = px[i]
            val r = ((p shr 16) and 0xFF) / maxV
            val g = ((p shr 8) and 0xFF) / maxV
            val b = (p and 0xFF) / maxV
            data[i] = (r - MEAN[0]) / STD[0]
            data[plane + i] = (g - MEAN[1]) / STD[1]
            data[2 * plane + i] = (b - MEAN[2]) / STD[2]
        }

        // 2) Inferencia
        val inputName = session.inputNames.first()
        val mask: Array<FloatArray> =
            OnnxTensor.createTensor(
                env, FloatBuffer.wrap(data), longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())
            ).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    val out = result[0].value as Array<Array<Array<FloatArray>>>
                    out[0][0]
                }
            }

        // 3) Normalizar máscara a 0..1 (min-max)
        var minM = Float.MAX_VALUE
        var maxM = -Float.MAX_VALUE
        for (row in mask) for (v in row) {
            if (v < minM) minM = v
            if (v > maxM) maxM = v
        }
        val range = (maxM - minM).coerceAtLeast(1e-6f)
        val maskSmall = FloatArray(plane)
        for (y in 0 until SIZE) {
            for (x in 0 until SIZE) {
                maskSmall[y * SIZE + x] = (mask[y][x] - minM) / range
            }
        }

        // 4) Escalar la máscara al tamaño original (bilinear) y refinar el borde
        val alpha = upscaleMask(maskSmall, w, h)
        refineAlpha(alpha, w, h)

        // 5) Limpiar el color de los píxeles del borde y aplicar la máscara como alfa
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        defringe(pixels, alpha, w, h)
        for (i in pixels.indices) {
            val a = (alpha[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            pixels[i] = (pixels[i] and 0x00FFFFFF) or (a shl 24)
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(pixels, 0, w, 0, 0, w, h)
        return result
    }

    // ---------------------------------------------------------------------------------
    // Utilidades de imagen
    // ---------------------------------------------------------------------------------

    /** Reduce a target x target en varios pasos (mitades) para evitar aliasing. */
    private fun downscale(src: Bitmap, target: Int): Bitmap {
        var cur = src
        while (cur.width / 2 >= target && cur.height / 2 >= target) {
            val next = Bitmap.createScaledBitmap(cur, cur.width / 2, cur.height / 2, true)
            if (cur !== src && cur !== next) cur.recycle()
            cur = next
        }
        val out = Bitmap.createScaledBitmap(cur, target, target, true)
        if (cur !== src && cur !== out) cur.recycle()
        return out
    }

    /** Escalado bilinear de la máscara SIZE x SIZE a w x h. */
    private fun upscaleMask(m: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        val x0s = IntArray(w)
        val x1s = IntArray(w)
        val txs = FloatArray(w)
        val sx = SIZE.toFloat() / w
        for (x in 0 until w) {
            val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, SIZE - 1f)
            val x0 = fx.toInt()
            x0s[x] = x0
            x1s[x] = min(x0 + 1, SIZE - 1)
            txs[x] = fx - x0
        }
        val sy = SIZE.toFloat() / h
        for (y in 0 until h) {
            val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, SIZE - 1f)
            val y0 = fy.toInt()
            val y1 = min(y0 + 1, SIZE - 1)
            val ty = fy - y0
            val r0 = y0 * SIZE
            val r1 = y1 * SIZE
            val row = y * w
            for (x in 0 until w) {
                val a = m[r0 + x0s[x]] * (1f - txs[x]) + m[r0 + x1s[x]] * txs[x]
                val b = m[r1 + x0s[x]] * (1f - txs[x]) + m[r1 + x1s[x]] * txs[x]
                out[row + x] = a * (1f - ty) + b * ty
            }
        }
        return out
    }

    private fun smoothstep(lo: Float, hi: Float, v: Float): Float {
        val t = ((v - lo) / (hi - lo)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Contraste + erosión + suavizado leve de la máscara (en sitio). */
    private fun refineAlpha(a: FloatArray, w: Int, h: Int) {
        val n = w * h
        for (i in 0 until n) a[i] = smoothstep(ALPHA_LO, ALPHA_HI, a[i])

        val r = (max(w, h) * ERODE_FRACTION).roundToInt().coerceIn(1, 4)
        val tmp = FloatArray(n)
        erode(a, tmp, w, h, r)

        feather(a, tmp, w, h)
    }

    /**
     * Quita un poco más de borde a un resultado ya procesado (botón "Quitar borde").
     * Cada llamada recorta ~0.1 % del lado mayor (1-3 px) y vuelve a limpiar el color.
     */
    fun trimEdge(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        val n = w * h
        val pixels = IntArray(n)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        val a = FloatArray(n)
        for (i in 0 until n) a[i] = (pixels[i] ushr 24) / 255f

        val r = (max(w, h) * TRIM_FRACTION).roundToInt().coerceIn(1, 3)
        val tmp = FloatArray(n)
        erode(a, tmp, w, h, r)
        feather(a, tmp, w, h)
        defringe(pixels, a, w, h)
        for (i in 0 until n) {
            val al = (a[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            pixels[i] = (pixels[i] and 0x00FFFFFF) or (al shl 24)
        }
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(pixels, 0, w, 0, 0, w, h)
        return result
    }

    /** Suavizado: promedio 3x3 (normalizado por el número real de vecinos). */
    private fun feather(a: FloatArray, tmp: FloatArray, w: Int, h: Int) {
        val out = FloatArray(w * h)
        boxSum(a, out, tmp, w, h, 1)
        for (y in 0 until h) {
            val cy = min(y + 1, h - 1) - max(y - 1, 0) + 1
            val row = y * w
            for (x in 0 until w) {
                val cx = min(x + 1, w - 1) - max(x - 1, 0) + 1
                a[row + x] = out[row + x] / (cx * cy)
            }
        }
    }

    /** Filtro de mínimo separable (erosión) de radio r. */
    private fun erode(a: FloatArray, tmp: FloatArray, w: Int, h: Int, r: Int) {
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var m = a[row + x]
                for (k in max(0, x - r)..min(w - 1, x + r)) {
                    if (a[row + k] < m) m = a[row + k]
                }
                tmp[row + x] = m
            }
        }
        for (y in 0 until h) {
            val y0 = max(0, y - r)
            val y1 = min(h - 1, y + r)
            for (x in 0 until w) {
                var m = tmp[y * w + x]
                for (k in y0..y1) {
                    val v = tmp[k * w + x]
                    if (v < m) m = v
                }
                a[y * w + x] = m
            }
        }
    }

    /**
     * Suma de ventana (2r+1)x(2r+1) con bordes recortados (sin dividir).
     * src -> dst, usando tmp como buffer intermedio.
     */
    private fun boxSum(src: FloatArray, dst: FloatArray, tmp: FloatArray, w: Int, h: Int, r: Int) {
        for (y in 0 until h) {
            val row = y * w
            var s = 0f
            for (x in 0..min(r, w - 1)) s += src[row + x]
            for (x in 0 until w) {
                tmp[row + x] = s
                val add = x + r + 1
                if (add < w) s += src[row + add]
                val sub = x - r
                if (sub >= 0) s -= src[row + sub]
            }
        }
        for (x in 0 until w) {
            var s = 0f
            for (y in 0..min(r, h - 1)) s += tmp[y * w + x]
            for (y in 0 until h) {
                dst[y * w + x] = s
                val add = y + r + 1
                if (add < h) s += tmp[add * w + x]
                val sub = y - r
                if (sub >= 0) s -= tmp[sub * w + x]
            }
        }
    }

    /**
     * Los píxeles semitransparentes del borde conservan el color del fondo original
     * (de ahí la línea blanca). Aquí los pintamos con el promedio del color de los
     * píxeles seguros (alfa ~1) que tienen cerca.
     */
    private fun defringe(px: IntArray, a: FloatArray, w: Int, h: Int) {
        val n = w * h
        val rad = (max(w, h) * FRINGE_FRACTION).roundToInt().coerceIn(6, 16)

        // "Núcleo" seguro: píxeles con alfa ~1 alejados del borde. Todo lo que quede entre
        // el núcleo y el exterior (incluidos píxeles opacos pegados al borde) se recolorea.
        val tw = FloatArray(n)
        for (i in 0 until n) if (a[i] >= TRUST) tw[i] = 1f

        val tmp = FloatArray(n)
        erode(tw, tmp, w, h, (rad / 3).coerceAtLeast(2))
        val bw = FloatArray(n)
        boxSum(tw, bw, tmp, w, h, rad)

        val v = FloatArray(n)
        val bv = FloatArray(n)
        for (shift in intArrayOf(16, 8, 0)) {
            for (i in 0 until n) {
                v[i] = if (tw[i] > 0f) ((px[i] shr shift) and 0xFF).toFloat() else 0f
            }
            boxSum(v, bv, tmp, w, h, rad)
            val keep = (0xFF shl shift).inv()
            for (i in 0 until n) {
                val ai = a[i]
                if (ai > 0f && tw[i] == 0f && bw[i] > 0.5f) {
                    val c = (bv[i] / bw[i]).roundToInt().coerceIn(0, 255)
                    px[i] = (px[i] and keep) or (c shl shift)
                }
            }
        }
    }

    /**
     * Pincel inteligente. Dentro de la zona pintada (puntos xs/ys con ese radio, en píxeles del
     * bitmap) quita el borde o tinte del fondo: avanza desde lo transparente hacia adentro y se
     * detiene en cuanto el color se parece al del sujeto. Devuelve [source] si no quitó nada.
     */
    fun smartErase(
        source: Bitmap,
        original: Bitmap,
        xs: FloatArray,
        ys: FloatArray,
        radius: Float
    ): Bitmap {
        val w = source.width
        val h = source.height
        if (xs.isEmpty() || original.width != w || original.height != h) return source
        val depth = (max(w, h) * ERASE_DEPTH_FRACTION).roundToInt().coerceIn(12, 150)

        // Zona de trabajo: caja de la pincelada más un margen
        var minX = xs[0]
        var maxX = xs[0]
        var minY = ys[0]
        var maxY = ys[0]
        for (i in xs.indices) {
            minX = min(minX, xs[i]); maxX = max(maxX, xs[i])
            minY = min(minY, ys[i]); maxY = max(maxY, ys[i])
        }
        val margin = (radius + depth * 2 + 2).toInt()
        val x0 = max(0, minX.toInt() - margin)
        val y0 = max(0, minY.toInt() - margin)
        val x1 = min(w, maxX.toInt() + margin + 1)
        val y1 = min(h, maxY.toInt() + margin + 1)
        val rw = x1 - x0
        val rh = y1 - y0
        if (rw <= 0 || rh <= 0) return source
        val n = rw * rh

        val px = IntArray(n)
        source.getPixels(px, 0, rw, x0, y0, rw, rh)
        // Colores ORIGINALES de la foto (el resultado ya perdió el color de lo transparente)
        val op = IntArray(n)
        original.getPixels(op, 0, rw, x0, y0, rw, rh)
        val a = FloatArray(n)
        for (i in 0 until n) a[i] = (px[i] ushr 24) / 255f

        // Máscara de la pincelada (círculos a lo largo del trazo)
        val stroke = BooleanArray(n)
        val r2 = radius * radius
        fun stamp(cx: Float, cy: Float) {
            val lx = cx - x0
            val ly = cy - y0
            val ya = max(0, (ly - radius).toInt())
            val yb = min(rh - 1, (ly + radius).toInt() + 1)
            val xa = max(0, (lx - radius).toInt())
            val xb = min(rw - 1, (lx + radius).toInt() + 1)
            for (yy in ya..yb) {
                val dy = yy - ly
                for (xx in xa..xb) {
                    val dx = xx - lx
                    if (dx * dx + dy * dy <= r2) stroke[yy * rw + xx] = true
                }
            }
        }
        val step = max(1f, radius / 3f)
        for (i in xs.indices) {
            stamp(xs[i], ys[i])
            if (i > 0) {
                val dx = xs[i] - xs[i - 1]
                val dy = ys[i] - ys[i - 1]
                val k = (kotlin.math.sqrt(dx * dx + dy * dy) / step).toInt()
                for (j in 1 until k) {
                    val t = j.toFloat() / k
                    stamp(xs[i - 1] + dx * t, ys[i - 1] + dy * t)
                }
            }
        }

        // Distancia (en píxeles) a lo transparente, hasta "depth". El orden de la cola
        // ya va de menor a mayor distancia.
        val dist = IntArray(n) { -1 }
        val queue = IntArray(n)
        var tail = 0
        for (i in 0 until n) {
            if (a[i] < 0.5f) {
                dist[i] = 0
                queue[tail++] = i
            }
        }
        var head = 0
        while (head < tail) {
            val p = queue[head++]
            val d = dist[p]
            if (d >= depth) continue
            val x = p % rw
            val y = p / rw
            if (x > 0 && dist[p - 1] < 0) { dist[p - 1] = d + 1; queue[tail++] = p - 1 }
            if (x < rw - 1 && dist[p + 1] < 0) { dist[p + 1] = d + 1; queue[tail++] = p + 1 }
            if (y > 0 && dist[p - rw] < 0) { dist[p - rw] = d + 1; queue[tail++] = p - rw }
            if (y < rh - 1 && dist[p + rw] < 0) { dist[p + rw] = d + 1; queue[tail++] = p + rw }
        }

        // Referencias locales de color:
        //  - sujeto: promedio de los colores del sujeto lejos del borde
        //  - fondo: promedio de los colores ORIGINALES de lo que ya es transparente
        val tw = FloatArray(n)
        val tb = FloatArray(n)
        for (i in 0 until n) {
            if (dist[i] < 0 && a[i] >= TRUST) tw[i] = 1f
            if (dist[i] == 0) tb[i] = 1f
        }
        val tmp = FloatArray(n)
        val coreW = FloatArray(n)
        val bgW = FloatArray(n)
        val window = depth + depth / 2
        boxSum(tw, coreW, tmp, rw, rh, window)
        boxSum(tb, bgW, tmp, rw, rh, window)
        val v = FloatArray(n)
        val coreRef = Array(3) { FloatArray(n) }
        val bgRef = Array(3) { FloatArray(n) }
        for ((k, shift) in intArrayOf(16, 8, 0).withIndex()) {
            for (i in 0 until n) {
                v[i] = if (tw[i] > 0f) ((op[i] shr shift) and 0xFF).toFloat() else 0f
            }
            boxSum(v, coreRef[k], tmp, rw, rh, window)
            for (i in 0 until n) {
                v[i] = if (tb[i] > 0f) ((op[i] shr shift) and 0xFF).toFloat() else 0f
            }
            boxSum(v, bgRef[k], tmp, rw, rh, window)
        }

        // Quitar de afuera hacia adentro dentro de la pincelada. Un píxel del borde es una
        // mezcla de sujeto y fondo: t = cuánto de esa mezcla es fondo (0 = sujeto, 1 = fondo).
        val removed = BooleanArray(n)
        var any = false
        val perp2Max = ERASE_PERP * ERASE_PERP
        val minContrast2 = ERASE_MIN_CONTRAST * ERASE_MIN_CONTRAST
        for (qi in 0 until tail) {
            val p = queue[qi]
            if (dist[p] == 0 || !stroke[p] || coreW[p] <= 0.5f || bgW[p] <= 0.5f) continue
            val x = p % rw
            val y = p / rw
            val touches =
                (x > 0 && (dist[p - 1] == 0 || removed[p - 1])) ||
                    (x < rw - 1 && (dist[p + 1] == 0 || removed[p + 1])) ||
                    (y > 0 && (dist[p - rw] == 0 || removed[p - rw])) ||
                    (y < rh - 1 && (dist[p + rw] == 0 || removed[p + rw]))
            if (!touches) continue

            val cr = coreRef[0][p] / coreW[p]
            val cg = coreRef[1][p] / coreW[p]
            val cb = coreRef[2][p] / coreW[p]
            val dr = bgRef[0][p] / bgW[p] - cr
            val dg = bgRef[1][p] / bgW[p] - cg
            val db = bgRef[2][p] / bgW[p] - cb
            val len2 = dr * dr + dg * dg + db * db
            if (len2 < minContrast2) continue // fondo y sujeto muy parecidos: no se puede distinguir

            val c = op[p]
            val pr = ((c shr 16) and 0xFF) - cr
            val pg = ((c shr 8) and 0xFF) - cg
            val pb = (c and 0xFF) - cb
            val t = (pr * dr + pg * dg + pb * db) / len2
            val perp2 = pr * pr + pg * pg + pb * pb - t * t * len2
            if (t >= ERASE_MIX_MIN && perp2 <= perp2Max) {
                removed[p] = true
                any = true
            }
        }
        if (!any) return source

        for (i in 0 until n) if (removed[i]) a[i] = 0f
        // Bordes suaves solo dentro de la pincelada
        val af = a.copyOf()
        feather(af, tmp, rw, rh)
        for (i in 0 until n) if (stroke[i]) a[i] = af[i]
        defringe(px, a, rw, rh)

        for (i in 0 until n) {
            val al = (a[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            px[i] = (px[i] and 0x00FFFFFF) or (al shl 24)
        }
        val result = source.copy(Bitmap.Config.ARGB_8888, true) ?: return source
        result.setPixels(px, 0, rw, x0, y0, rw, rh)
        return result
    }

    /**
     * Pincel "Restaurar": devuelve, dentro de la zona pintada, lo que el modelo borró por error,
     * tomándolo de la foto original. Solo recupera lo que NO se parece al fondo y está conectado
     * con el sujeto, así que si pintas un poco de más no vuelve el fondo.
     */
    fun restoreRegion(
        source: Bitmap,
        original: Bitmap,
        xs: FloatArray,
        ys: FloatArray,
        radius: Float
    ): Bitmap {
        val w = source.width
        val h = source.height
        if (xs.isEmpty() || original.width != w || original.height != h) return source
        val depth = (max(w, h) * ERASE_DEPTH_FRACTION).roundToInt().coerceIn(12, 150)
        // El color del fondo se mide fuera de la pincelada, así que la ventana debe ser más grande que ella
        val window = (radius * 1.5f).toInt() + depth

        var minX = xs[0]
        var maxX = xs[0]
        var minY = ys[0]
        var maxY = ys[0]
        for (i in xs.indices) {
            minX = min(minX, xs[i]); maxX = max(maxX, xs[i])
            minY = min(minY, ys[i]); maxY = max(maxY, ys[i])
        }
        val margin = (radius + window + 2).toInt()
        val x0 = max(0, minX.toInt() - margin)
        val y0 = max(0, minY.toInt() - margin)
        val x1 = min(w, maxX.toInt() + margin + 1)
        val y1 = min(h, maxY.toInt() + margin + 1)
        val rw = x1 - x0
        val rh = y1 - y0
        if (rw <= 0 || rh <= 0) return source
        val n = rw * rh

        val px = IntArray(n)
        source.getPixels(px, 0, rw, x0, y0, rw, rh)
        val op = IntArray(n)
        original.getPixels(op, 0, rw, x0, y0, rw, rh)
        val a = FloatArray(n)
        for (i in 0 until n) a[i] = (px[i] ushr 24) / 255f

        val stroke = rasterizeStroke(rw, rh, x0, y0, xs, ys, radius)

        // Color local del fondo: píxeles transparentes FUERA de la pincelada (colores originales)
        val tb = FloatArray(n)
        for (i in 0 until n) if (a[i] < 0.5f && !stroke[i]) tb[i] = 1f
        val tmp = FloatArray(n)
        val bgW = FloatArray(n)
        boxSum(tb, bgW, tmp, rw, rh, window)
        val v = FloatArray(n)
        val bgRef = Array(3) { FloatArray(n) }
        for ((k, shift) in intArrayOf(16, 8, 0).withIndex()) {
            for (i in 0 until n) {
                v[i] = if (tb[i] > 0f) ((op[i] shr shift) and 0xFF).toFloat() else 0f
            }
            boxSum(v, bgRef[k], tmp, rw, rh, window)
        }

        // Candidatos: transparentes dentro de la pincelada que no se parecen al fondo
        val cand = BooleanArray(n)
        val diff2 = RESTORE_DIFF * RESTORE_DIFF
        for (i in 0 until n) {
            if (!stroke[i] || a[i] >= 0.5f) continue
            if (bgW[i] > 0.5f) {
                val dr = ((op[i] shr 16) and 0xFF) - bgRef[0][i] / bgW[i]
                val dg = ((op[i] shr 8) and 0xFF) - bgRef[1][i] / bgW[i]
                val db = (op[i] and 0xFF) - bgRef[2][i] / bgW[i]
                cand[i] = dr * dr + dg * dg + db * db > diff2
            } else {
                cand[i] = true // sin referencia de fondo: se restaura todo lo pintado
            }
        }

        // Crecer desde el sujeto (píxeles opacos) hacia los candidatos conectados
        val restored = BooleanArray(n)
        val queue = IntArray(n)
        var head = 0
        var tail = 0
        for (i in 0 until n) {
            if (!cand[i]) continue
            val x = i % rw
            val y = i / rw
            val nextToSubject =
                (x > 0 && a[i - 1] >= 0.5f) || (x < rw - 1 && a[i + 1] >= 0.5f) ||
                    (y > 0 && a[i - rw] >= 0.5f) || (y < rh - 1 && a[i + rw] >= 0.5f)
            if (nextToSubject) {
                restored[i] = true
                queue[tail++] = i
            }
        }
        while (head < tail) {
            val p = queue[head++]
            val x = p % rw
            val y = p / rw
            if (x > 0 && cand[p - 1] && !restored[p - 1]) { restored[p - 1] = true; queue[tail++] = p - 1 }
            if (x < rw - 1 && cand[p + 1] && !restored[p + 1]) { restored[p + 1] = true; queue[tail++] = p + 1 }
            if (y > 0 && cand[p - rw] && !restored[p - rw]) { restored[p - rw] = true; queue[tail++] = p - rw }
            if (y < rh - 1 && cand[p + rw] && !restored[p + rw]) { restored[p + rw] = true; queue[tail++] = p + rw }
        }
        if (tail == 0) return source

        for (i in 0 until n) {
            if (restored[i]) {
                a[i] = 1f
                px[i] = op[i]
            } else if (stroke[i] && a[i] < 0.5f) {
                px[i] = op[i] // color original para el suavizado del borde
            }
        }
        // Bordes suaves solo dentro de la pincelada
        val af = a.copyOf()
        feather(af, tmp, rw, rh)
        for (i in 0 until n) if (stroke[i]) a[i] = af[i]
        defringe(px, a, rw, rh)

        for (i in 0 until n) {
            val al = (a[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            px[i] = (px[i] and 0x00FFFFFF) or (al shl 24)
        }
        val result = source.copy(Bitmap.Config.ARGB_8888, true) ?: return source
        result.setPixels(px, 0, rw, x0, y0, rw, rh)
        return result
    }

    /** Máscara de la pincelada (círculos a lo largo del trazo) dentro de una zona rw x rh en (x0, y0). */
    private fun rasterizeStroke(
        rw: Int, rh: Int, x0: Int, y0: Int,
        xs: FloatArray, ys: FloatArray, radius: Float
    ): BooleanArray {
        val stroke = BooleanArray(rw * rh)
        val r2 = radius * radius
        fun stamp(cx: Float, cy: Float) {
            val lx = cx - x0
            val ly = cy - y0
            val ya = max(0, (ly - radius).toInt())
            val yb = min(rh - 1, (ly + radius).toInt() + 1)
            val xa = max(0, (lx - radius).toInt())
            val xb = min(rw - 1, (lx + radius).toInt() + 1)
            for (yy in ya..yb) {
                val dy = yy - ly
                for (xx in xa..xb) {
                    val dx = xx - lx
                    if (dx * dx + dy * dy <= r2) stroke[yy * rw + xx] = true
                }
            }
        }
        val step = max(1f, radius / 3f)
        for (i in xs.indices) {
            stamp(xs[i], ys[i])
            if (i > 0) {
                val dx = xs[i] - xs[i - 1]
                val dy = ys[i] - ys[i - 1]
                val k = (kotlin.math.sqrt(dx * dx + dy * dy) / step).toInt()
                for (j in 1 until k) {
                    val t = j.toFloat() / k
                    stamp(xs[i - 1] + dx * t, ys[i - 1] + dy * t)
                }
            }
        }
        return stroke
    }

    override fun close() {
        session.close()
    }

    companion object {
        private const val MODEL_NAME = "isnet-general-use.onnx"
        private const val SIZE = 1024
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(1f, 1f, 1f)

        // --- Ajustes del borde (puedes tocarlos) ---
        /** Contraste de la máscara: valores < LO pasan a 0, > HI pasan a 1. */
        private const val ALPHA_LO = 0.20f
        private const val ALPHA_HI = 0.80f
        /** Erosión como fracción del lado mayor (2048 px -> ~2 px). Sube si aún ves línea blanca. */
        private const val ERODE_FRACTION = 0.0012f
        /** Radio de búsqueda del color del sujeto para limpiar el borde. */
        private const val FRINGE_FRACTION = 0.006f
        /** Cuánto recorta cada pulsación de "Quitar borde" (fracción del lado mayor). */
        private const val TRIM_FRACTION = 0.001f
        /** Pincel inteligente: hasta qué profundidad desde el borde puede quitar (fracción del lado mayor). */
        private const val ERASE_DEPTH_FRACTION = 0.05f
        /** Pincel inteligente: desde qué proporción de fondo en la mezcla se quita (0 = sujeto, 1 = fondo). Más bajo quita más. */
        private const val ERASE_MIX_MIN = 0.30f
        /** Pincel inteligente: qué tan lejos de la mezcla sujeto-fondo puede estar un color para quitarse. */
        private const val ERASE_PERP = 70f
        /** Pincel inteligente: si sujeto y fondo difieren menos que esto, no se toca nada. */
        private const val ERASE_MIN_CONTRAST = 35f
        /** Pincel Restaurar: cuánto debe diferir un color del fondo para considerarse parte del sujeto (0-441). */
        private const val RESTORE_DIFF = 40f
        /** Alfa a partir del cual un píxel se considera "seguro" (sujeto). */
        private const val TRUST = 0.98f
    }
}
