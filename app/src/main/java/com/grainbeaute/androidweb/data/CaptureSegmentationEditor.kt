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
import com.grainbeaute.localisation.ImaPlusPlusLocalizationEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal enum class SegmentationModel(val label: String) {
    OPENCV("OpenCV auto"), FIXED("OpenCV seuil fixe"), HYSTERESIS("OpenCV hystérésis"), SAM("SAM 2.1");

    val usesPoint: Boolean get() = this == SAM
}

internal enum class LocalizationMode(val label: String) {
    IMA("Localisation IMA++"), FIELD("OpenCV · embout entier"),
}

internal data class ProcessingOptions(
    val localization: LocalizationMode = LocalizationMode.IMA,
    val model: SegmentationModel = SegmentationModel.OPENCV,
    val threshold: Float = .3f,
    val factor: Float = 2f,
    val core: Float = .75f,
    val probe: Float = .85f,
    val wide: Float = .9f,
    val growth: Float = 1.30f,
    val samThreshold: Float = 0f,
) {
    fun validate() {
        require(threshold in 0f..1f && factor in .25f..3f) {
            "IMA++ : seuil entre 0 et 1 et coefficient entre 0,25 et 3."
        }
        require(core in .01f..1f && probe in .01f..1f && wide in .01f..1f && growth in 1f..10f &&
            samThreshold in -20f..20f) { "Les paramètres de détourage sont hors limites." }
        require(model != SegmentationModel.OPENCV || (core <= probe && core <= wide)) {
            "Le seuil cœur doit être inférieur ou égal aux seuils de comparaison et d’hystérésis."
        }
        require(model != SegmentationModel.HYSTERESIS || core <= wide) {
            "Le seuil cœur doit être inférieur ou égal au seuil large."
        }
    }

    fun localizationSettings() = ImaPlusPlusLocalizationEngine.Settings(threshold, factor)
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

private fun PyObject.setRegion(region: ImaPlusPlusLocalizationEngine.NativeCrop?) {
    if (region == null) callAttr("use_full_field")
    else callAttr("use_localized_region", region.left, region.top, region.side)
}

internal class CaptureSegmentationEditor(private val context: Context, capture: LocalCapture) {
    private val sourcePath = capture.imagePath
    internal val captureId = capture.id
    internal val previousResultPath = capture.analyzedImagePath
    private val lock = Mutex()
    private var directory: File? = null
    private lateinit var session: PyObject
    private lateinit var crop: Bitmap
    private lateinit var automaticPoint: SegmentationPoint
    private var probabilities: ImaPlusPlusLocalizationEngine.Prediction? = null
    private var samImageKey: String? = null
    private var previewFile: File? = null
    private var revision = 0

    data class Source(val photo: Bitmap, val previous: Bitmap?)
    data class Preview(
        val image: Bitmap,
        val area: Double,
        val diameter: Double,
        val options: ProcessingOptions,
        val point: SegmentationPoint?,
        val region: ImaPlusPlusLocalizationEngine.NativeCrop?,
        val revision: Int,
        val durationMs: Long,
        val predictionTimes: SamEngine.PredictionTimes? = null,
    )

    suspend fun open(): Source = onWorker {
        val folder = File(context.cacheDir, "segmentation-${UUID.randomUUID()}")
        check(folder.mkdir()) { "Impossible de préparer le détourage." }
        directory = folder
        val photo = File(folder, "crop.png")
        session = processingSession(sourcePath, photo)
        crop = decodePhoto(photo)
        val point = JSONArray(session.callAttr("automatic_point").toString())
        automaticPoint = SegmentationPoint(point.getDouble(0).toFloat(), point.getDouble(1).toFloat())
        Source(crop, previousResultPath?.let { BitmapFactory.decodeFile(it) })
    }

    suspend fun preview(options: ProcessingOptions, requestedPoint: SegmentationPoint?): Preview = onWorker {
        val started = SystemClock.elapsedRealtime()
        revision += 1
        options.validate()
        val region = if (options.localization == LocalizationMode.IMA) {
            val prediction = probabilities ?: ProductionLocalization.predict(context, crop).also { probabilities = it }
            requireNotNull(ImaPlusPlusLocalizationEngine.selectCrop(prediction, options.localizationSettings(), crop.width)) {
                "IMA++ ne propose aucune zone. Baisse le seuil ou sélectionne l’embout entier."
            }
        } else null
        session.setRegion(region)
        val suggested = region?.let {
            SegmentationPoint(
                ((it.left + it.side / 2f) / crop.width).coerceIn(0f, .999999f),
                ((it.top + it.side / 2f) / crop.height).coerceIn(0f, .999999f),
            )
        } ?: automaticPoint
        val appliedPoint = if (options.model.usesPoint) {
            requestedPoint?.takeIf { region == null || region.contains(it) } ?: suggested
        } else {
            null
        }
        val folder = checkNotNull(directory)
        val output = File(folder, "preview-$revision.png")
        previewFile?.delete()
        previewFile = output
        var predictionTimes: SamEngine.PredictionTimes? = null
        val result = if (appliedPoint == null) {
            session.callAttr("preview_opencv", options.model.name, options.core, options.probe,
                options.wide, options.growth, output.path)
        } else {
            val input = if (region == null) crop else {
                val file = File(folder, "sam-input.png")
                session.callAttr("write_region_input", file.path)
                decodePhoto(file)
            }
            val x = (appliedPoint.x * crop.width - (region?.left ?: 0)).coerceIn(0f, input.width - .001f)
            val y = (appliedPoint.y * crop.height - (region?.top ?: 0)).coerceIn(0f, input.height - .001f)
            val key = "${folder.name}:$region"
            val logits = File(folder, "sam-mask.f32")
            try {
                samImageKey = key
                predictionTimes = SamEngineCache.predict(context, key, input, PointF(x, y), logits)
                session.callAttr("preview_sam", logits.path, x / input.width, y / input.height,
                    options.samThreshold, output.path)
            } finally {
                logits.delete()
                if (input !== crop) input.recycle()
            }
        }
        val fields = JSONObject(result.toString())
        val image = checkNotNull(BitmapFactory.decodeFile(output.path))
        Preview(image, fields.getDouble("area"), fields.getDouble("diameter"), options, appliedPoint, region, revision,
            durationMs = SystemClock.elapsedRealtime() - started, predictionTimes = predictionTimes)
    }

    suspend fun save(preview: Preview, output: File): String = onWorker {
        check(preview.revision == revision) { "Cet aperçu a été remplacé. Recalcule le détourage." }
        session.callAttr("save", output.path).toString()
    }

    suspend fun close() = onWorker {
        try {
            samImageKey?.let { SamEngineCache.releaseImage(it) }
        } finally {
            directory?.deleteRecursively()
        }
    }

    private suspend fun <T> onWorker(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { block() }
    }

    private fun ImaPlusPlusLocalizationEngine.NativeCrop.contains(point: SegmentationPoint): Boolean {
        val x = point.x * crop.width
        val y = point.y * crop.height
        return x >= left && x < left + side && y >= top && y < top + side
    }

    companion object {
        suspend fun automatic(context: Context, imagePath: String, output: File): Pair<String, ProcessingOptions> {
            val folder = File(context.cacheDir, "automatic-${UUID.randomUUID()}")
            check(folder.mkdir()) { "Impossible de préparer l’analyse." }
            try {
                val nativePhoto = File(folder, "crop.png")
                val session = processingSession(imagePath, nativePhoto)
                val photo = decodePhoto(nativePhoto)
                val defaults = ProcessingOptions()
                val region = try {
                    val prediction = ProductionLocalization.predict(context, photo)
                    ImaPlusPlusLocalizationEngine.selectCrop(prediction, defaults.localizationSettings(), photo.width)
                } finally {
                    photo.recycle()
                }
                session.setRegion(region)
                val applied = if (region == null) defaults.copy(localization = LocalizationMode.FIELD) else defaults
                return session.callAttr("process_automatic", output.path).toString() to applied
            } finally {
                folder.deleteRecursively()
            }
        }
    }
}
