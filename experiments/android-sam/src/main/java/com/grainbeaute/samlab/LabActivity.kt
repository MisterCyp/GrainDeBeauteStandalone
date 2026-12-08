package com.grainbeaute.samlab

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.grainbeaute.localisation.ImaPlusPlusLocalizationEngine
import org.json.JSONObject
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class LabActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var store: CaptureStore
    private var engine: SamEngine? = null
    private var locator: UnetLocator? = null
    private var imaLocator: ImaPlusPlusLocalizationEngine? = null
    private var imaBack: (() -> Unit)? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraRequest = 0
    private var busy = false
    private var page = "history"
    private var pending: File? = null
    private lateinit var layout: LinearLayout
    private lateinit var status: TextView

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) showCamera() else message("Autorisez l’accès à la caméra pour prendre une photo.")
    }

    private val exportFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) work("Export en cours…", {
            val output = checkNotNull(contentResolver.openOutputStream(uri)) { "Destination inaccessible" }
            store.export(output)
        }) { status.text = "Archive exportée." }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = CaptureStore(applicationContext)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (busy) return
                when (page) {
                    "confirm" -> { discardPending(); showCamera() }
                    "history" -> finish()
                    "ima-localisation" -> imaBack?.invoke()
                    else -> showHistory()
                }
            }
        })
        showHistory()
    }

    override fun onDestroy() {
        discardPending()
        stopCamera()
        worker.execute {
            runCatching { engine?.close() }
            runCatching { imaLocator?.close() }
            locator?.close()
        }
        worker.shutdown()
        super.onDestroy()
    }

    private fun stopCamera() {
        cameraRequest++
        cameraProvider?.unbindAll()
        cameraProvider = null
    }

    private fun discardPending() {
        pending?.delete()
        pending = null
    }

    private fun showPage(name: String, title: String, subtitle: String) {
        stopCamera()
        page = name
        imaBack = null
        layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
            setBackgroundColor(Color.rgb(17, 24, 31))
        }
        layout.addView(label(title, 24).apply { setTypeface(typeface, Typeface.BOLD) })
        layout.addView(label(subtitle, 14))
        status = label("", 14)
        setContentView(layout)
    }

    private fun showImaLocalization(folder: File, data: EditorData) {
        showPage(
            "ima-localisation",
            "Localisation IMA++",
            "Méthode expérimentale EXP006–008 · aucun impact sur les mesures définitives.",
        )
        imaBack = { openCapture(folder) }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val initial = ImageView(this).apply {
            contentDescription = "Image circulaire initiale"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            setImageBitmap(data.photo)
        }
        val overlay = ImageView(this).apply {
            contentDescription = "Contour bleu et carré de recadrage jaune"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        val nativeCrop = ImageView(this).apply {
            contentDescription = "Aperçu du recadrage natif"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        val result = label("Aucune inférence exécutée.", 14)
        val threshold = EditText(this).apply {
            hint = "Seuil"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText("0.025")
            contentDescription = "Seuil de probabilité"
        }
        val factor = EditText(this).apply {
            hint = "Coefficient"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText("2")
            contentDescription = "Coefficient de recadrage"
        }

        fun preview(title: String, view: ImageView) {
            content.addView(label(title, 15).apply { setTypeface(typeface, Typeface.BOLD) })
            content.addView(view, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(300),
            ))
        }

        fun value(field: EditText): Float? = field.text.toString().replace(',', '.').toFloatOrNull()

        fun execute() {
            val t = value(threshold)?.takeIf { it in 0f..1f }
            val f = value(factor)?.takeIf { it > 0f }
            threshold.error = if (t == null) "Valeur entre 0 et 1" else null
            factor.error = if (f == null) "Valeur strictement positive" else null
            if (t == null || f == null) return
            work("Localisation IMA++ en cours…", {
                val model = imaLocator ?: ImaPlusPlusLocalizationEngine(applicationContext).also { imaLocator = it }
                val prediction = model.localize(data.photo, ImaPlusPlusLocalizationEngine.Settings(t, f))
                prediction to model.renderOverlay(data.photo, prediction)
            }) { (prediction, rendered) ->
                overlay.setImageBitmap(rendered)
                nativeCrop.setImageBitmap(prediction.croppedBitmap)
                val timings = prediction.timings
                val timeText = String.format(
                    Locale.FRANCE,
                    "Prétraitement %.1f ms · ONNX %.1f ms\nPost-traitement %.1f ms · Total %.1f ms",
                    timings.preprocessingMs,
                    timings.inferenceMs,
                    timings.postprocessingMs,
                    timings.totalMs,
                )
                val crop = prediction.nativeCrop
                result.text = if (crop == null) {
                    status.text = "Inférence terminée · aucune composante."
                    "Aucune composante détectée au seuil ${String.format(Locale.FRANCE, "%.4f", t)}.\n$timeText"
                } else {
                    status.text = "Localisation terminée."
                    val component = checkNotNull(prediction.selectedComponent)
                    String.format(
                        Locale.FRANCE,
                        "Recadrage natif %d × %d px · origine (%d, %d)\n" +
                            "Composante %d × %d px · masse %.3f · score %.3f\n%s",
                        crop.side,
                        crop.side,
                        crop.left,
                        crop.top,
                        component.width,
                        component.height,
                        component.mass,
                        component.score,
                        timeText,
                    )
                }
            }
        }

        preview("Image circulaire initiale", initial)
        preview("Localisation (bleu) et recadrage (jaune)", overlay)
        preview("Recadrage natif avec remplissage noir", nativeCrop)
        content.addView(result)
        content.addView(label("Réglages expérimentaux", 15).apply { setTypeface(typeface, Typeface.BOLD) })
        content.addView(LinearLayout(this).apply {
            addView(threshold, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(factor, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })
        content.addView(LinearLayout(this).apply {
            addView(button("Exécuter") { execute() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(button("Valeurs par défaut") {
                threshold.setText("0.025")
                factor.setText("2")
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })
        content.addView(button("Retour au détourage") { openCapture(folder) })
        layout.addView(status)
        fill(ScrollView(this).apply { addView(content) })
        execute()
    }

    private fun label(text: String, size: Int) = TextView(this).apply {
        this.text = text
        textSize = size.toFloat()
        setTextColor(Color.rgb(235, 244, 249))
        setPadding(dp(2), dp(4), dp(2), dp(6))
    }

    private fun button(title: String, action: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        setOnClickListener { if (!busy) action() }
    }

    private fun row(vararg buttons: Button) {
        val group = LinearLayout(this).apply { gravity = Gravity.CENTER }
        buttons.forEach { group.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
        layout.addView(group)
    }

    private fun fill(view: View) {
        layout.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value + 0.5f).toInt()

    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun showHistory() {
        showPage("history", "Labo Grain — SAM", "Captures et essais conservés sur cet appareil.")
        val history = store.history()
        row(button("Prendre une photo") {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                showCamera()
            } else permission.launch(Manifest.permission.CAMERA)
        }, button("Exporter le ZIP") {
            if (history.isNotEmpty()) exportFile.launch("grain-sam-captures.zip")
            else message("Aucune capture enregistrée.")
        })
        layout.addView(status)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (history.isEmpty()) list.addView(label("Vos photos validées apparaîtront ici.", 16))
        for (folder in history) {
            val date = DateFormat.getDateTimeInstance().format(Date(folder.name.substringBefore('-').toLong()))
            list.addView(button(date) { openCapture(folder) })
        }
        fill(ScrollView(this).apply { addView(list) })
    }

    private fun showCamera() {
        showPage("camera", "Prise de vue", "Placez le dermatoscope sur le grain. Touchez l’aperçu pour faire la mise au point.")
        val request = cameraRequest
        val view = PreviewView(this)
        fill(view)
        layout.addView(status)
        val capture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setFlashMode(ImageCapture.FLASH_MODE_OFF).build()
        val shutter = button("Photographier") {
            busy = true
            shutterCapture(capture)
        }.apply { isEnabled = false }
        var toggleTorch: (() -> Unit)? = null
        val torchButton = button("Lampe") { toggleTorch?.invoke() }.apply { isEnabled = false }
        row(button("Historique") { showHistory() }, torchButton, shutter)
        val future = ProcessCameraProvider.getInstance(this)
        val ui = ContextCompat.getMainExecutor(this)
        future.addListener({
            if (request != cameraRequest) return@addListener
            runCatching {
                val provider = future.get()
                cameraProvider = provider
                val preview = Preview.Builder().build()
                preview.setSurfaceProvider(view.surfaceProvider)
                capture.targetRotation = view.display?.rotation ?: android.view.Surface.ROTATION_0
                val camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                if (camera.cameraInfo.hasFlashUnit()) {
                    var lit = true
                    camera.cameraControl.enableTorch(lit)
                    torchButton.isEnabled = true
                    toggleTorch = { lit = !lit; camera.cameraControl.enableTorch(lit) }
                }
                view.setOnTouchListener { v, event ->
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        val point = view.meteringPointFactory.createPoint(event.x, event.y)
                        camera.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                        v.performClick()
                    }
                    true
                }
                shutter.isEnabled = true
            }.onFailure { status.text = it.localizedMessage ?: "Caméra indisponible." }
        }, ui)
    }

    private fun shutterCapture(capture: ImageCapture) {
        status.text = "Capture…"
        val file = File.createTempFile("photo-", ".jpg", cacheDir)
        capture.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    if (isDestroyed) { file.delete(); return }
                    busy = false
                    pending = file
                    showConfirmation(file)
                }

                override fun onError(error: ImageCaptureException) {
                    file.delete()
                    busy = false
                    if (!isDestroyed) status.text = error.localizedMessage ?: "La prise de vue a échoué."
                }
            })
    }

    private fun showConfirmation(file: File) {
        showPage("confirm", "Vérifier la photo", "Validez la prise de vue pour la conserver et lancer un essai.")
        val preview = decodePreview(file)
        fill(ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setImageBitmap(preview) })
        layout.addView(status)
        row(button("Reprendre") {
            discardPending()
            showCamera()
        }, button("Valider") {
            work("Enregistrement…", { store.keep(file) }) { folder ->
                discardPending()
                openCapture(folder)
            }
        }.apply { isEnabled = preview != null })
    }

    private fun decodePreview(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
        val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val rotation = runCatching { ExifInterface(file.path).rotationDegrees }.getOrDefault(0)
        if (rotation == 0) return bitmap
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply {
            postRotate(rotation.toFloat())
        }, true).also { bitmap.recycle() }
    }

    private data class EditorData(
        val photo: Bitmap, val crop: JSONObject, val last: JSONObject?, val mask: Bitmap?, val outline: Bitmap?
    )

    private fun openCapture(folder: File) {
        showPage("editor", "Détourage du grain", "Repérez le grain avec U-Net, puis lancez SAM avec le point affiché.")
        layout.addView(status)
        work("Préparation du crop…", {
            val info = store.prepare(folder)
            val image = checkNotNull(BitmapFactory.decodeFile(File(folder, "crop.png").path))
            val last = store.latest(folder)
            val mask = last?.let { BitmapFactory.decodeFile(File(folder, it.getString("mask")).path) }
            val outline = store.outline(folder, info.optBoolean("ring"))?.let { BitmapFactory.decodeFile(it.path) }
            EditorData(image, info, last, mask, outline)
        }) { data -> showEditor(folder, data) }
    }

    private fun showEditor(folder: File, data: EditorData) {
        val crop = data.photo
        val center = PointF((crop.width / 2).toFloat(), (crop.height / 2).toFloat())
        val automatic = data.crop.optJSONArray("point")?.let { PointF(it.getInt(0).toFloat(), it.getInt(1).toFloat()) }
        val suggestion = automatic ?: center
        lateinit var editor: PointView
        var origin = data.last?.optString("point") ?: if (automatic == null) "centre" else "opencv"
        val timing = label("", 13).apply { visibility = View.GONE }
        val unetLayer = CheckBox(this).apply {
            text = "U-Net (orange)"
            textSize = 13f
            isChecked = true
            isEnabled = false
            setOnCheckedChangeListener { _, visible -> editor.showUnetOutline = visible; editor.invalidate() }
        }
        var unetTotal = 0.0
        var unetCount = 0

        fun locate() {
            editor.isEnabled = false
            work("U-Net repère le grain…", {
                val start = SystemClock.elapsedRealtimeNanos()
                val needsLoad = locator == null
                val model = locator ?: UnetLocator(applicationContext).also { locator = it }
                val loadingMs = if (needsLoad) UnetLocator.elapsedMs(start) else null
                model.locate(crop) to loadingMs
            }, onDone = { editor.isEnabled = true }) { (result, loadingMs) ->
                unetTotal += result.totalMs
                unetCount++
                timing.text = String.format(Locale.FRANCE, "U-Net %.1f ms · ONNX %.1f ms · moy. %.1f ms (%d)",
                    result.totalMs, result.inferenceMs, unetTotal / unetCount, unetCount)
                timing.visibility = View.VISIBLE
                editor.unetOutline = result.outline
                unetLayer.isEnabled = result.outline != null
                editor.invalidate()
                val startup = if (loadingMs == null) "" else String.format(Locale.FRANCE, " · Chargement %.0f ms", loadingMs)
                if (result.point == null) {
                    status.text = "U-Net n’a pas proposé de point.$startup"
                } else {
                    origin = "U-Net"
                    editor.point = result.point
                    editor.mask = null
                    editor.invalidate()
                    status.text = "Point et contour U-Net calculés.$startup"
                }
            }
        }

        fun run(point: PointF, source: String) {
            origin = source
            editor.point = point
            editor.mask = null
            editor.invalidate()
            editor.isEnabled = false
            work("SAM calcule le masque…", {
                val model = engine ?: SamEngine(applicationContext).also { engine = it }
                val start = SystemClock.elapsedRealtime()
                val prediction = model.predict(folder.name, crop, point)
                val duration = SystemClock.elapsedRealtime() - start
                store.record(folder, point, source, prediction, duration)
                prediction to duration
            }, onDone = { editor.isEnabled = true }) { (result, duration) ->
                editor.mask = result.mask
                editor.invalidate()
                status.text = "${result.area} px · ${duration} ms · point $source"
            }
        }
        val note = if (data.crop.optBoolean("ring")) "" else "Embout non détecté. La photo entière est affichée."
        editor = PointView(this, crop) { run(it, "manuel") }.apply {
            contentDescription = "Photo et point de segmentation"
            point = data.last?.let { PointF(it.getDouble("x").toFloat(), it.getDouble("y").toFloat()) } ?: suggestion
            mask = data.mask
            outline = data.outline
        }
        if (note.isNotEmpty()) layout.addView(label(note, 13))
        if (data.outline == null) layout.addView(label("OpenCV n’a pas trouvé de contour.", 13))
        fill(editor)
        val layers = LinearLayout(this).apply {
            addView(CheckBox(this@LabActivity).apply {
                text = "OpenCV (vert)"
                textSize = 13f
                isEnabled = data.outline != null
                isChecked = isEnabled
                setOnCheckedChangeListener { _, visible -> editor.showOutline = visible; editor.invalidate() }
            })
            addView(CheckBox(this@LabActivity).apply {
                text = "SAM (cyan)"
                textSize = 13f
                isChecked = true
                setOnCheckedChangeListener { _, visible -> editor.showMask = visible; editor.invalidate() }
            })
            addView(unetLayer)
        }
        layout.addView(layers)
        layout.addView(timing)
        val hasUnet = assets.list("").orEmpty().contains(UnetLocator.ASSET)
        row(button(if (hasUnet) "Repérer avec U-Net" else "Modèle U-Net absent") { locate() }
            .apply { isEnabled = hasUnet })
        row(button("Point OpenCV") { automatic?.let { run(it, "opencv") } }.apply { isEnabled = automatic != null },
            button("Point central") { run(center, "centre") })
        row(button("Historique") { showHistory() },
            button("Calculer SAM") { editor.point?.let { run(it, origin) } })
        row(button("Localisation IMA++") {
            if (data.crop.optBoolean("ring") && crop.width == crop.height) showImaLocalization(folder, data)
            else message("La localisation IMA++ nécessite un crop circulaire carré de l’embout.")
        })
        if (data.last != null) {
            status.text = "${data.last.optInt("area_px")} px · ${data.last.optLong("duration_ms")} ms · point $origin"
        } else {
            status.text = "Point initial : $origin"
        }
    }

    private fun <T> work(text: String, action: () -> T, onDone: () -> Unit = {}, onSuccess: (T) -> Unit) {
        busy = true
        status.text = text
        worker.execute {
            val outcome = runCatching(action)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busy = false
                onDone()
                outcome.onSuccess(onSuccess).onFailure { status.text = it.localizedMessage ?: "L’essai a échoué." }
            }
        }
    }
}
