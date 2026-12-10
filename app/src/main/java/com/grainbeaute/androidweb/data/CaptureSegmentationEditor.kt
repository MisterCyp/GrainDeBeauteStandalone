package com.grainbeaute.androidweb.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.grainbeaute.androidweb.model.LocalCapture
import com.grainbeaute.androidweb.model.SegmentationPoint
import com.grainbeaute.localisation.ImaPlusPlusLocalizationEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

internal enum class SegmentationModel(val label: String) {
    IMA("Réseau IMA++"), OPENCV("OpenCV"), MANUAL("Correction manuelle")
}

internal data class ProcessingOptions(
    val model: SegmentationModel = SegmentationModel.IMA,
    val threshold: Float = DEFAULT_THRESHOLD,
    val core: Float = .75f,
    val probe: Float = .85f,
    val wide: Float = .9f,
    val growth: Float = 1.30f,
) {
    fun validate() {
        require(threshold in MIN_THRESHOLD..MAX_THRESHOLD) { "Le réglage du contour est hors limites." }
        require(core in .01f..1f && probe in .01f..1f && wide in .01f..1f && growth in 1f..10f) {
            "Les paramètres OpenCV sont hors limites."
        }
        require(core <= probe && core <= wide) {
            "Le seuil cœur doit être inférieur ou égal aux autres seuils OpenCV."
        }
    }

    companion object {
        const val DEFAULT_THRESHOLD = .65f
        const val MIN_THRESHOLD = .025f
        const val MAX_THRESHOLD = .99f
    }
}

private object ProductionLocalization {
    private val lock = Mutex()
    private var engine: ImaPlusPlusLocalizationEngine? = null

    suspend fun predict(context: Context, photo: Bitmap) = lock.withLock {
        val active = engine ?: ImaPlusPlusLocalizationEngine(context.applicationContext).also { engine = it }
        active.predict(photo)
    }
}

private fun processingSession(sourcePath: String, nativePhoto: File): PyObject =
    Python.getInstance().getModule("segmentation_editor")
        .callAttr("SegmentationEditor", sourcePath, nativePhoto.path)

private fun decodePhoto(file: File): Bitmap =
    checkNotNull(BitmapFactory.decodeFile(file.path)) { "Impossible d’afficher la photo." }

private fun File.writeProbabilities(values: FloatArray) {
    val bytes = ByteBuffer.allocate(values.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    for (value in values) bytes.putFloat(value)
    writeBytes(bytes.array())
}

internal class CaptureSegmentationEditor(private val context: Context, capture: LocalCapture) {
    private val sourcePath = capture.imagePath
    internal val captureId = capture.id
    internal val previousResultPath = capture.analyzedImagePath
    private val lock = Mutex()
    private var directory: File? = null
    private lateinit var session: PyObject
    private lateinit var crop: Bitmap
    private var probabilitiesLoaded = false
    private var anchorPoint: SegmentationPoint? = capture.segmentationPoint
    private var previewFile: File? = null
    private var revision = 0

    data class Source(val photo: Bitmap, val previous: Bitmap?)
    data class Preview(
        val image: Bitmap,
        val area: Double,
        val diameter: Double,
        val options: ProcessingOptions,
        val point: SegmentationPoint?,
        val revision: Int,
        val durationMs: Long,
        val thresholdUsed: Float? = null,
    )

    suspend fun open(): Source = onWorker {
        val folder = File(context.cacheDir, "segmentation-${UUID.randomUUID()}")
        check(folder.mkdir()) { "Impossible de préparer le détourage." }
        directory = folder
        val photo = File(folder, "crop.png")
        session = processingSession(sourcePath, photo)
        crop = decodePhoto(photo)
        Source(crop, previousResultPath?.let { BitmapFactory.decodeFile(it) })
    }

    private suspend fun ensureProbabilities() {
        if (probabilitiesLoaded) return
        val prediction = ProductionLocalization.predict(context, crop)
        val file = File(checkNotNull(directory), "ima-probabilities.f32")
        try {
            file.writeProbabilities(prediction.probabilities)
            session.callAttr("load_ima_probabilities", file.path)
            probabilitiesLoaded = true
        } finally {
            file.delete()
        }
    }

    suspend fun preview(options: ProcessingOptions, point: SegmentationPoint?): Preview = onWorker {
        val started = SystemClock.elapsedRealtime()
        options.validate()
        revision += 1
        val output = nextPreviewFile()
        val result = when (options.model) {
            SegmentationModel.IMA -> {
                anchorPoint = point
                ensureProbabilities()
                session.callAttr(
                    "preview_ima", options.threshold, point?.x ?: -1f, point?.y ?: -1f, output.path,
                )
            }
            SegmentationModel.OPENCV -> session.callAttr(
                "preview_opencv", "OPENCV", options.core, options.probe, options.wide, options.growth, output.path,
            )
            SegmentationModel.MANUAL -> session.callAttr("begin_manual", false, output.path)
        }
        previewFrom(result, output, options, point, started)
    }

    suspend fun beginManual(empty: Boolean, options: ProcessingOptions): Preview = onWorker {
        val started = SystemClock.elapsedRealtime()
        revision += 1
        val output = nextPreviewFile()
        previewFrom(session.callAttr("begin_manual", empty, output.path), output,
            options.copy(model = SegmentationModel.MANUAL), null, started)
    }

    suspend fun brush(points: List<SegmentationPoint>, radiusPx: Float, add: Boolean,
                      options: ProcessingOptions): Preview = onWorker {
        val started = SystemClock.elapsedRealtime()
        revision += 1
        val output = nextPreviewFile()
        val json = JSONArray().apply {
            points.forEach { put(JSONArray().put(it.x.toDouble()).put(it.y.toDouble())) }
        }
        previewFrom(session.callAttr("apply_brush", json.toString(), radiusPx, add, output.path), output,
            options.copy(model = SegmentationModel.MANUAL), null, started)
    }

    suspend fun undo(options: ProcessingOptions) = manualCommand("undo_manual", options)
    suspend fun redo(options: ProcessingOptions) = manualCommand("redo_manual", options)
    suspend fun restoreAutomatic(options: ProcessingOptions): Preview = onWorker {
        val started = SystemClock.elapsedRealtime()
        revision += 1
        val output = nextPreviewFile()
        previewFrom(session.callAttr("restore_automatic", output.path), output,
            options.copy(model = SegmentationModel.IMA, threshold = ProcessingOptions.DEFAULT_THRESHOLD), null, started)
    }

    private suspend fun manualCommand(command: String, options: ProcessingOptions): Preview = onWorker {
        val started = SystemClock.elapsedRealtime()
        revision += 1
        val output = nextPreviewFile()
        previewFrom(session.callAttr(command, output.path), output,
            options.copy(model = SegmentationModel.MANUAL), null, started)
    }

    private fun nextPreviewFile(): File {
        val output = File(checkNotNull(directory), "preview-$revision.png")
        previewFile?.delete()
        previewFile = output
        return output
    }

    private fun previewFrom(result: PyObject, output: File, options: ProcessingOptions,
                            point: SegmentationPoint?, started: Long): Preview {
        val fields = JSONObject(result.toString())
        return Preview(
            image = decodePhoto(output),
            area = fields.getDouble("area"),
            diameter = fields.getDouble("diameter"),
            options = options,
            point = point ?: anchorPoint,
            revision = revision,
            durationMs = SystemClock.elapsedRealtime() - started,
            thresholdUsed = fields.optDouble("threshold_used").takeUnless(Double::isNaN)?.toFloat(),
        )
    }

    suspend fun save(preview: Preview, output: File): String = onWorker {
        check(preview.revision == revision) { "Cet aperçu a été remplacé. Recalcule le détourage." }
        session.callAttr("save", output.path).toString()
    }

    suspend fun close() = onWorker { directory?.deleteRecursively() }

    private suspend fun <T> onWorker(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { block() }
    }

    companion object {
        suspend fun automatic(context: Context, imagePath: String, output: File): Pair<String, ProcessingOptions> {
            val folder = File(context.cacheDir, "automatic-${UUID.randomUUID()}")
            check(folder.mkdir()) { "Impossible de préparer l’analyse." }
            try {
                val nativePhoto = File(folder, "crop.png")
                val session = processingSession(imagePath, nativePhoto)
                val photo = decodePhoto(nativePhoto)
                val probabilities = try {
                    ProductionLocalization.predict(context, photo).probabilities
                } finally {
                    photo.recycle()
                }
                val probabilityFile = File(folder, "ima-probabilities.f32")
                probabilityFile.writeProbabilities(probabilities)
                session.callAttr("load_ima_probabilities", probabilityFile.path)
                val preview = File(folder, "preview.png")
                session.callAttr("preview_ima", ProcessingOptions.DEFAULT_THRESHOLD, -1f, -1f, preview.path)
                return session.callAttr("save", output.path).toString() to ProcessingOptions()
            } finally {
                folder.deleteRecursively()
            }
        }
    }
}
