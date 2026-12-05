package com.example.removebg

import android.content.ContentValues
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
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var imagePreview: ImageView
    private lateinit var progress: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var btnPick: Button
    private lateinit var btnSave: Button
    private lateinit var btnClear: Button
    private lateinit var btnTrim: Button

    private var remover: BackgroundRemover? = null
    private var resultBitmap: Bitmap? = null

    private val pickMedia =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) processImage(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        imagePreview = findViewById(R.id.imagePreview)
        progress = findViewById(R.id.progress)
        statusText = findViewById(R.id.statusText)
        btnPick = findViewById(R.id.btnPick)
        btnSave = findViewById(R.id.btnSave)
        btnClear = findViewById(R.id.btnClear)
        btnTrim = findViewById(R.id.btnTrim)

        // Fondo de cuadros para que se note la transparencia
        findViewById<View>(R.id.previewContainer).background = checkerboard()

        btnPick.setOnClickListener {
            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        btnSave.setOnClickListener { saveResult() }
        btnClear.setOnClickListener { clearImage() }
        btnTrim.setOnClickListener { trimEdge() }
        btnSave.isEnabled = false
        btnClear.isEnabled = false
        btnTrim.isEnabled = false
    }

    /** Recorta un poco más el contorno de la imagen ya procesada (se puede pulsar varias veces). */
    private fun trimEdge() {
        val current = resultBitmap ?: return
        val r = remover ?: return
        setBusy(true, getString(R.string.status_trimming))
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.Default) { r.trimEdge(current) }
                resultBitmap = result
                imagePreview.setImageBitmap(result)
                setBusy(false, getString(R.string.status_trimmed))
            } catch (e: Throwable) {
                setBusy(false, getString(R.string.status_error, e.message ?: e.javaClass.simpleName))
            }
        }
    }

    /** Quita la imagen cargada y deja la app lista para elegir otra. */
    private fun clearImage() {
        resultBitmap = null
        imagePreview.setImageDrawable(null)
        setBusy(false, getString(R.string.status_idle))
    }

    private fun processImage(uri: Uri) {
        setBusy(true, getString(R.string.status_processing))
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    val bitmap = loadBitmap(uri)
                    // La primera vez copia el modelo a almacenamiento interno (tarda unos segundos)
                    val r = remover ?: BackgroundRemover(applicationContext).also { remover = it }
                    r.removeBackground(bitmap)
                }
                resultBitmap = result
                imagePreview.setImageBitmap(result)
                btnSave.isEnabled = true
                setBusy(false, getString(R.string.status_done))
            } catch (e: Throwable) {
                setBusy(false, getString(R.string.status_error, e.message ?: e.javaClass.simpleName))
            }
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
            val ok = withContext(Dispatchers.IO) { savePng(bmp) }
            setBusy(false, getString(if (ok) R.string.status_saved else R.string.status_save_error))
            if (ok) Toast.makeText(this@MainActivity, R.string.status_saved, Toast.LENGTH_LONG).show()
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

    private fun setBusy(busy: Boolean, message: String) {
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        btnPick.isEnabled = !busy
        val hasImage = resultBitmap != null
        btnSave.isEnabled = !busy && hasImage
        btnClear.isEnabled = !busy && hasImage
        btnTrim.isEnabled = !busy && hasImage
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
    }
}
