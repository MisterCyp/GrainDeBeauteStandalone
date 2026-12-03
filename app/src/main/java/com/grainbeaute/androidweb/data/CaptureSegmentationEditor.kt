package com.grainbeaute.androidweb.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.os.SystemClock
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.grainbeaute.androidweb.model.LocalCapture
import com.grainbeaute.androidweb.model.SegmentationPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal enum class SegmentationModel(val label: String) {
    OPENCV("OpenCV"), SAM("SAM 2.1");

    val usesPoint: Boolean get() = this == SAM
}

internal class CaptureSegmentationEditor(private val context: Context, capture: LocalCapture) {
    private val sourcePath = capture.imagePath
    internal val captureId = capture.id
    internal val previousResultPath = capture.analyzedImagePath
    private val savedOpenCv = capture.analysisResult
        ?.takeIf { capture.status == "done" && it.methodUsed in setOf("HYST", "FIXE") }
    private val lock = Mutex()
    private var directory: File? = null
    private lateinit var session: PyObject
    private lateinit var crop: Bitmap
    private var previewFile: File? = null
    private var revision = 0

    data class Source(val photo: Bitmap, val automaticPoint: SegmentationPoint)
    data class Preview(
        val image: Bitmap,
        val area: Double,
        val diameter: Double,
        val model: SegmentationModel,
        val point: SegmentationPoint?,
        val revision: Int,
        val alreadySaved: Boolean = false,
        val durationMs: Long? = null,
        val predictionTimes: SamEngine.PredictionTimes? = null,
    )

    suspend fun open(): Source = onWorker {
        val folder = File(context.cacheDir, "segmentation-${UUID.randomUUID()}")
        check(folder.mkdir()) { "Impossible de préparer le détourage." }
        directory = folder
        val photo = File(folder, "crop.png")
        session = Python.getInstance().getModule("segmentation_editor")
            .callAttr("SegmentationEditor", sourcePath, photo.path)
        crop = checkNotNull(BitmapFactory.decodeFile(photo.path)) { "Impossible d’afficher la photo." }
        val point = JSONArray(session.callAttr("automatic_point").toString())
        Source(crop, SegmentationPoint(point.getDouble(0).toFloat(), point.getDouble(1).toFloat()))
    }

    suspend fun preview(model: SegmentationModel, point: SegmentationPoint, recalculate: Boolean): Preview = onWorker {
        val started = SystemClock.elapsedRealtime()
        revision += 1
        if (model == SegmentationModel.OPENCV && !recalculate && savedOpenCv != null) {
            val saved = previousResultPath?.let { BitmapFactory.decodeFile(it) }
            val area = savedOpenCv.areaMm2
            val diameter = savedOpenCv.maxDimensionMm
            if (saved != null && area != null && diameter != null) {
                return@onWorker Preview(saved, area.toDouble(), diameter.toDouble(), model, null, revision,
                    alreadySaved = true)
            }
        }
        val folder = checkNotNull(directory)
        val output = File(folder, "preview-$revision.png")
        previewFile?.delete()
        previewFile = output
        val appliedPoint = point.takeIf { model.usesPoint }
        var predictionTimes: SamEngine.PredictionTimes? = null
        val result = if (appliedPoint == null) {
            session.callAttr("preview_opencv", output.path)
        } else {
            val x = point.x * crop.width
            val y = point.y * crop.height
            val logits = File(folder, "sam-mask.f32")
            try {
                predictionTimes = SamEngineCache.predict(context, folder.name, crop, PointF(x, y), logits)
                session.callAttr("preview_sam", logits.path, point.x, point.y, output.path)
            } finally {
                logits.delete()
            }
        }
        val fields = JSONObject(result.toString())
        val image = checkNotNull(BitmapFactory.decodeFile(output.path))
        Preview(image, fields.getDouble("area"), fields.getDouble("diameter"), model, appliedPoint, revision,
            durationMs = SystemClock.elapsedRealtime() - started, predictionTimes = predictionTimes)
    }

    suspend fun save(preview: Preview, output: File): String = onWorker {
        check(preview.revision == revision) { "Cet aperçu a été remplacé. Recalcule le détourage." }
        check(!preview.alreadySaved) { "Ce détourage est déjà enregistré." }
        session.callAttr("save", output.path).toString()
    }

    suspend fun close() = onWorker {
        try {
            directory?.let { SamEngineCache.releaseImage(it.name) }
        } finally {
            directory?.deleteRecursively()
        }
    }

    private suspend fun <T> onWorker(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { block() }
    }
}
