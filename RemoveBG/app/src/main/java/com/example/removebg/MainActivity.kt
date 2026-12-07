package com.example.removebg

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var imagePreview: BrushImageView
    private lateinit var progress: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var btnPick: Button
    private lateinit var btnBatch: Button
    private lateinit var btnSave: Button
    private lateinit var btnShare: Button
    private lateinit var btnClear: Button
    private lateinit var btnTrim: Button
    private lateinit var btnBrush: Button
    private lateinit var btnUndo: Button
    private lateinit var btnRestore: Button
    private lateinit var seekSize: SeekBar

    private var remover: BackgroundRemover? = null
    private var resultBitmap: Bitmap? = null

    /** Foto original (con su fondo): los pinceles la usan para saber qué color tenía el fondo. */
    private var originalBitmap: Bitmap? = null

    /** Versiones anteriores para el botón Deshacer (las más antiguas se descartan). */
    private val history = ArrayDeque<Bitmap>()
    private var brushMode = MODE_NONE
    private var busy = false

    private val pickMedia =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) processImage(uri)
        }

    private val pickMultiple =
        registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_BATCH)) { uris ->
            if (uris.isNotEmpty()) processBatch(uris)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        imagePreview = findViewById(R.id.imagePreview)
        progress = findViewById(R.id.progress)
        statusText = findViewById(R.id.statusText)
        btnPick = findViewById(R.id.btnPick)
        btnBatch = findViewById(R.id.btnBatch)
        btnSave = findViewById(R.id.btnSave)
        btnShare = findViewById(R.id.btnShare)
        btnClear = findViewById(R.id.btnClear)
        btnTrim = findViewById(R.id.btnTrim)
        btnBrush = findViewById(R.id.btnBrush)
        btnUndo = findViewById(R.id.btnUndo)
        btnRestore = findViewById(R.id.btnRestore)
        seekSize = findViewById(R.id.seekSize)

        // Fondo de cuadros para que se note la transparencia
        findViewById<View>(R.id.previewContainer).background = checkerboard()

        btnPick.setOnClickListener {
            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        btnBatch.setOnClickListener {
            pickMultiple.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        btnSave.setOnClickListener { saveResult() }
        btnShare.setOnClickListener { shareResult() }
        btnClear.setOnClickListener { clearImage() }
        btnTrim.setOnClickListener { trimEdge() }
        btnUndo.setOnClickListener { undo() }
        btnBrush.setOnClickListener { selectMode(MODE_ERASE) }
        btnRestore.setOnClickListener { selectMode(MODE_RESTORE) }
        // Tamaño del pincel (radio en dp); mientras se arrastra se muestra el círculo en el centro
        imagePreview.brushRadiusDp = BRUSH_MIN_DP + seekSize.progress
        seekSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                imagePreview.brushRadiusDp = BRUSH_MIN_DP + progress
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                imagePreview.showSizePreview = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                imagePreview.showSizePreview = false
            }
        })
        imagePreview.onStroke = { xs, ys, radius ->
            if (brushMode == MODE_RESTORE) restoreStroke(xs, ys, radius) else eraseStroke(xs, ys, radius)
        }

        setBusy(false, getString(R.string.status_idle))
    }

    /**
     * Aplica una edición a la imagen actual en segundo plano. Guarda la versión anterior
     * para poder deshacer. Si la edición devuelve la misma imagen, no cambió nada.
     */
    private fun applyEdit(
        busyMessage: Int,
        doneMessage: Int,
        nothingMessage: Int,
        edit: (BackgroundRemover, Bitmap) -> Bitmap
    ) {
        val current = resultBitmap ?: return
        val r = remover ?: return
        setBusy(true, getString(busyMessage))
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.Default) { edit(r, current) }
                if (result !== current) {
                    history.addLast(current)
                    while (history.size > MAX_UNDO) history.removeFirst()
                    resultBitmap = result
                    imagePreview.setImageBitmap(result)
                    setBusy(false, getString(doneMessage))
                } else {
                    setBusy(false, getString(nothingMessage))
                }
            } catch (e: Throwable) {
                setBusy(false, getString(R.string.status_error, e.message ?: e.javaClass.simpleName))
            }
        }
    }

    /** Recorta un poco más el contorno de la imagen ya procesada (se puede pulsar varias veces). */
    private fun trimEdge() {
        applyEdit(R.string.status_trimming, R.string.status_trimmed, R.string.status_trimmed) { r, b ->
            r.trimEdge(b)
        }
    }

    /** Pincel inteligente: limpia el borde solo donde pasó el dedo. */
    private fun eraseStroke(xs: FloatArray, ys: FloatArray, radius: Float) {
        if (busy) return
        val original = originalBitmap ?: return
        applyEdit(R.string.status_erasing, R.string.status_erased, R.string.status_nothing) { r, b ->
            r.smartErase(b, original, xs, ys, radius)
        }
    }

    /** Pincel "Restaurar": devuelve lo que se borró por error, desde la foto original. */
    private fun restoreStroke(xs: FloatArray, ys: FloatArray, radius: Float) {
        if (busy) return
        val original = originalBitmap ?: return
        applyEdit(R.string.status_restoring, R.string.status_restored, R.string.status_nothing_restore) { r, b ->
            r.restoreRegion(b, original, xs, ys, radius)
        }
    }

    /** Activa o desactiva un pincel; al pulsar el que ya está activo, se apaga. */
    private fun selectMode(mode: Int) {
        brushMode = if (brushMode == mode) MODE_NONE else mode
        val message = when (brushMode) {
            MODE_ERASE -> R.string.status_brush_hint
            MODE_RESTORE -> R.string.status_restore_hint
            else -> R.string.status_done
        }
        setBusy(false, getString(message))
    }

    /** Vuelve un paso atrás (hasta [MAX_UNDO] pasos). */
    private fun undo() {
        val prev = history.removeLastOrNull() ?: return
        resultBitmap = prev
        imagePreview.setImageBitmap(prev)
        setBusy(false, getString(R.string.status_undone))
    }

    /** Quita la imagen cargada y deja la app lista para elegir otra. */
    private fun clearImage() {
        resultBitmap = null
        originalBitmap = null
        history.clear()
        brushMode = MODE_NONE
        imagePreview.setImageDrawable(null)
        setBusy(false, getString(R.string.status_idle))
    }

    private fun processImage(uri: Uri) {
        setBusy(true, getString(R.string.status_processing))
        lifecycleScope.launch {
            try {
                val (original, result) = withContext(Dispatchers.Default) {
                    val bitmap = loadBitmap(uri)
                    // La primera vez copia el modelo a almacenamiento interno (tarda unos segundos)
                    val r = remover ?: BackgroundRemover(applicationContext).also { remover = it }
                    bitmap to r.removeBackground(bitmap)
                }
                originalBitmap = original
                resultBitmap = result
                history.clear()
                imagePreview.setImageBitmap(result)
                setBusy(false, getString(R.string.status_done))
            } catch (e: Throwable) {
                setBusy(false, getString(R.string.status_error, e.message ?: e.javaClass.simpleName))
            }
        }
    }

    /**
     * Varias fotos: cada una se procesa y se guarda sola como PNG recortado.
     * Al terminar se muestra la última para poder retocarla.
     */
    private fun processBatch(uris: List<Uri>) {
        if (uris.size == 1) {
            processImage(uris[0])
            return
        }
        setBusy(true, getString(R.string.status_batch_progress, 1, uris.size))
        lifecycleScope.launch {
            var saved = 0
            var failed = 0
            var lastOriginal: Bitmap? = null
            var lastResult: Bitmap? = null
            for ((i, uri) in uris.withIndex()) {
                statusText.text = getString(R.string.status_batch_progress, i + 1, uris.size)
                try {
                    val (original, result) = withContext(Dispatchers.Default) {
                        val bitmap = loadBitmap(uri)
                        val r = remover ?: BackgroundRemover(applicationContext).also { remover = it }
                        bitmap to r.removeBackground(bitmap)
                    }
                    val ok = withContext(Dispatchers.IO) { savePng(ImageUtils.cropToContent(result)) }
                    if (ok) saved++ else failed++
                    lastOriginal = original
                    lastResult = result
                } catch (e: Throwable) {
                    failed++
                }
            }
            if (lastResult != null) {
                originalBitmap = lastOriginal
                resultBitmap = lastResult
                history.clear()
                imagePreview.setImageBitmap(lastResult)
            }
            val message = if (failed == 0) {
                getString(R.string.status_batch_done, saved)
            } else {
                getString(R.string.status_batch_done_errors, saved, failed)
            }
            setBusy(false, message)
        }
    }

    /** Decodifica la foto respetando la rotación EXIF y limitando el tamaño para no quedarse sin memoria. */
    private fun loadBitmap(uri: Uri): Bitmap {
        val source = ImageDecoder.createSource(contentResolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val maxSide = maxOf(w, h)
            if (maxSide > MAX_SIDE) {
                val scale = MAX_SIDE.toFloat() / maxSide
                decoder.setTargetSize(
                    (w * scale).toInt().coerceAtLeast(1),
                    (h * scale).toInt().coerceAtLeast(1)
                )
            }
        }
    }

    private fun saveResult() {
        val bmp = resultBitmap ?: return
        setBusy(true, getString(R.string.status_saving))
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { savePng(ImageUtils.cropToContent(bmp)) }
            setBusy(false, getString(if (ok) R.string.status_saved else R.string.status_save_error))
            if (ok) Toast.makeText(this@MainActivity, R.string.status_saved, Toast.LENGTH_LONG).show()
        }
    }

    /** Comparte el PNG (recortado) con otra app, por ejemplo WhatsApp. */
    private fun shareResult() {
        val bmp = resultBitmap ?: return
        setBusy(true, getString(R.string.status_sharing))
        lifecycleScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val dir = File(cacheDir, "shared").apply { mkdirs() }
                    dir.listFiles()?.forEach { it.delete() }
                    val file = File(dir, "sin_fondo_${System.currentTimeMillis()}.png")
                    file.outputStream().use { out ->
                        ImageUtils.cropToContent(bmp).compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", file)
                }
                setBusy(false, getString(R.string.status_done))
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, getString(R.string.btn_share)))
            } catch (e: Throwable) {
                setBusy(false, getString(R.string.status_share_error))
            }
        }
    }

    /** Guarda como PNG (el JPG no soporta transparencia) en Pictures/RemoveBG. */
    private fun savePng(bmp: Bitmap): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "sin_fondo_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RemoveBG")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            } ?: throw IllegalStateException("No se pudo abrir el archivo de salida")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }

    private fun setBusy(isBusy: Boolean, message: String) {
        busy = isBusy
        val hasImage = resultBitmap != null
        if (!hasImage) brushMode = MODE_NONE
        progress.visibility = if (isBusy) View.VISIBLE else View.GONE
        btnPick.isEnabled = !isBusy
        btnBatch.isEnabled = !isBusy
        btnSave.isEnabled = !isBusy && hasImage
        btnShare.isEnabled = !isBusy && hasImage
        btnClear.isEnabled = !isBusy && hasImage
        btnTrim.isEnabled = !isBusy && hasImage
        btnBrush.isEnabled = !isBusy && hasImage
        btnRestore.isEnabled = !isBusy && hasImage
        btnUndo.isEnabled = !isBusy && history.isNotEmpty()
        btnUndo.text = if (history.isEmpty()) {
            getString(R.string.btn_undo)
        } else {
            getString(R.string.btn_undo_count, history.size)
        }
        btnBrush.setText(if (brushMode == MODE_ERASE) R.string.btn_brush_on else R.string.btn_brush)
        btnRestore.setText(if (brushMode == MODE_RESTORE) R.string.btn_restore_on else R.string.btn_restore)
        imagePreview.brushColor = if (brushMode == MODE_RESTORE) 0x6630D158 else 0x66FF3B30
        imagePreview.brushEnabled = brushMode != MODE_NONE && !isBusy && hasImage
        statusText.text = message
    }

    private fun checkerboard(): Drawable {
        val cell = (12 * resources.displayMetrics.density).toInt().coerceAtLeast(4)
        val size = cell * 2
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint()
        paint.color = 0xFFEDEDED.toInt()
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        paint.color = 0xFFC8C8C8.toInt()
        canvas.drawRect(0f, 0f, cell.toFloat(), cell.toFloat(), paint)
        canvas.drawRect(cell.toFloat(), cell.toFloat(), size.toFloat(), size.toFloat(), paint)
        return BitmapDrawable(resources, bmp).apply {
            setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        remover?.close()
        remover = null
    }

    companion object {
        private const val MAX_SIDE = 2048
        private const val MAX_UNDO = 6
        private const val MAX_BATCH = 30
        private const val BRUSH_MIN_DP = 6f
        private const val MODE_NONE = 0
        private const val MODE_ERASE = 1
        private const val MODE_RESTORE = 2
    }
}
