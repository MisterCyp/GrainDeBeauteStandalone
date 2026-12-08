package com.grainbeaute.localisation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.round

/**
 * Localisation IMA++ indépendante de l'interface du Labo.
 *
 * L'entrée est le carré natif de l'embout. Chaque appelant sérialise les inférences et
 * conserve l'instance pour réutiliser la session ONNX.
 */
class ImaPlusPlusLocalizationEngine(private val context: Context) : AutoCloseable {
    data class Settings(
        val probabilityThreshold: Float = DEFAULT_THRESHOLD,
        val cropFactor: Float = DEFAULT_CROP_FACTOR,
    ) {
        init {
            require(probabilityThreshold in 0f..1f) { "Le seuil doit être compris entre 0 et 1." }
            require(cropFactor.isFinite() && cropFactor > 0f) { "Le coefficient de recadrage doit être positif." }
        }
    }

    data class NativeCrop(val left: Int, val top: Int, val side: Int)

    data class Component(
        val mask: BooleanArray,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val mass: Double,
        val normalizedDistance: Double,
        val score: Double,
    )

    data class Timings(
        val preprocessingMs: Double,
        val inferenceMs: Double,
        val postprocessingMs: Double,
        val totalMs: Double,
    )

    data class Result(
        /** Probabilités sigmoïdes en ordre ligne-major, dans le repère 192 x 192. */
        val probabilities: FloatArray,
        /** Masque de la seule composante center_weighted retenue, ou masque vide. */
        val localizationMask: Bitmap,
        val selectedComponent: Component?,
        /** Coordonnées non bornées dans le repère du crop natif. */
        val nativeCrop: NativeCrop?,
        /** Carré natif, avec remplissage noir hors champ. */
        val croppedBitmap: Bitmap?,
        val timings: Timings,
    )

    private val environment = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null

    private fun activeSession(): OrtSession = session ?: OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(4)
        context.assets.openFd(ASSET).use { asset ->
            asset.createInputStream().use { stream ->
                val model = stream.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.length)
                environment.createSession(model, options).also { session = it }
            }
        }
    }

    data class Prediction(val probabilities: FloatArray, val preprocessingMs: Double, val inferenceMs: Double)

    fun predict(nativeCircularBitmap: Bitmap): Prediction {
        require(nativeCircularBitmap.width == nativeCircularBitmap.height) {
            "Le crop circulaire natif doit être carré."
        }
        val preprocessingStart = SystemClock.elapsedRealtimeNanos()
        val input = preprocess(nativeCircularBitmap)
        val preprocessingMs = elapsedMs(preprocessingStart)

        val inferenceStart = SystemClock.elapsedRealtimeNanos()
        val logits = OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(input),
            longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong()),
        ).use { tensor ->
            activeSession().run(mapOf(INPUT_NAME to tensor)).use { output ->
                val values = (output.get(OUTPUT_NAME).orElseThrow {
                    IllegalStateException("Sortie ONNX '$OUTPUT_NAME' absente.")
                } as OnnxTensor).floatBuffer
                check(values.remaining() == SIZE * SIZE) { "Sortie ONNX inattendue." }
                FloatArray(SIZE * SIZE).also { values.get(it) }
            }
        }
        val inferenceMs = elapsedMs(inferenceStart)
        return Prediction(FloatArray(logits.size) { i -> sigmoid(logits[i]) }, preprocessingMs, inferenceMs)
    }

    fun localize(nativeCircularBitmap: Bitmap, settings: Settings = Settings()): Result {
        val totalStart = SystemClock.elapsedRealtimeNanos()
        val prediction = predict(nativeCircularBitmap)

        val postprocessingStart = SystemClock.elapsedRealtimeNanos()
        val probabilities = prediction.probabilities
        val component = selectCenterWeighted(probabilities, settings.probabilityThreshold)
        val nativeCrop = component?.let {
            mapCropToNative(it, settings.cropFactor, nativeCircularBitmap.width)
        }
        val cropped = nativeCrop?.let { cropWithBlackPadding(nativeCircularBitmap, it) }
        val mask = maskBitmap(component?.mask ?: BooleanArray(SIZE * SIZE))
        val postprocessingMs = elapsedMs(postprocessingStart)
        return Result(
            probabilities = probabilities,
            localizationMask = mask,
            selectedComponent = component,
            nativeCrop = nativeCrop,
            croppedBitmap = cropped,
            timings = Timings(
                preprocessingMs = prediction.preprocessingMs,
                inferenceMs = prediction.inferenceMs,
                postprocessingMs = postprocessingMs,
                totalMs = elapsedMs(totalStart),
            ),
        )
    }

    /** Équivalent d'un cv2.resize(..., INTER_AREA), RGB NCHW float32 / 255. */
    internal fun preprocess(bitmap: Bitmap): FloatArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val output = FloatArray(3 * SIZE * SIZE)
        val scaleX = width.toDouble() / SIZE
        val scaleY = height.toDouble() / SIZE
        val sourceArea = scaleX * scaleY
        for (dy in 0 until SIZE) {
            val sy0 = dy * scaleY
            val sy1 = (dy + 1) * scaleY
            val firstY = floor(sy0).toInt()
            val lastY = ceil(sy1).toInt().coerceAtMost(height)
            for (dx in 0 until SIZE) {
                val sx0 = dx * scaleX
                val sx1 = (dx + 1) * scaleX
                val firstX = floor(sx0).toInt()
                val lastX = ceil(sx1).toInt().coerceAtMost(width)
                var red = 0.0
                var green = 0.0
                var blue = 0.0
                for (sy in firstY until lastY) {
                    val wy = minOf(sy1, sy + 1.0) - maxOf(sy0, sy.toDouble())
                    for (sx in firstX until lastX) {
                        val wx = minOf(sx1, sx + 1.0) - maxOf(sx0, sx.toDouble())
                        val weight = wx * wy
                        val pixel = pixels[sy * width + sx]
                        // Bitmap Android est prémultiplié, mais les pixels alpha < 128 doivent de toute
                        // façon être remplacés par du noir avant toute interpolation.
                        if ((pixel ushr 24) and 255 >= 128) {
                            red += ((pixel ushr 16) and 255) * weight
                            green += ((pixel ushr 8) and 255) * weight
                            blue += (pixel and 255) * weight
                        }
                    }
                }
                val index = dy * SIZE + dx
                // OpenCV conserve ici un uint8 : arrondi avant la conversion float32 / 255.
                output[index] = (round(red / sourceArea).coerceIn(0.0, 255.0) / 255.0).toFloat()
                output[index + SIZE * SIZE] =
                    (round(green / sourceArea).coerceIn(0.0, 255.0) / 255.0).toFloat()
                output[index + 2 * SIZE * SIZE] =
                    (round(blue / sourceArea).coerceIn(0.0, 255.0) / 255.0).toFloat()
            }
        }
        return output
    }

    fun renderOverlay(nativeCircularBitmap: Bitmap, result: Result): Bitmap {
        val output = nativeCircularBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(output)
        val scale = output.width.toFloat() / SIZE
        result.selectedComponent?.mask?.let { mask ->
            val paint = Paint().apply {
                color = Color.rgb(0, 160, 255)
                style = Paint.Style.FILL
            }
            for (y in 0 until SIZE) for (x in 0 until SIZE) {
                val i = y * SIZE + x
                if (!mask[i]) continue
                val boundary = x == 0 || y == 0 || x == SIZE - 1 || y == SIZE - 1 ||
                    !mask[i - 1] || !mask[i + 1] || !mask[i - SIZE] || !mask[i + SIZE]
                if (boundary) canvas.drawRect(x * scale, y * scale, (x + 1) * scale, (y + 1) * scale, paint)
            }
        }
        result.nativeCrop?.let { crop ->
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(255, 220, 0)
                style = Paint.Style.STROKE
                strokeWidth = max(1f, output.width / 192f)
            }
            canvas.drawRect(
                RectF(crop.left.toFloat(), crop.top.toFloat(), (crop.left + crop.side).toFloat(),
                    (crop.top + crop.side).toFloat()),
                paint,
            )
        }
        return output
    }

    override fun close() {
        session?.close()
        session = null
    }

    companion object {
        const val ASSET = "ima-plusplus-localisation-192.onnx"
        const val SIZE = 192
        const val DEFAULT_THRESHOLD = 0.025f
        const val DEFAULT_CROP_FACTOR = 2f
        private const val INPUT_NAME = "image"
        private const val OUTPUT_NAME = "logits"
        private const val CENTER = 95.5
        private const val RADIUS = 96.0

        fun selectCrop(prediction: Prediction, settings: Settings, nativeSize: Int): NativeCrop? =
            selectCenterWeighted(prediction.probabilities, settings.probabilityThreshold)
                ?.let { mapCropToNative(it, settings.cropFactor, nativeSize) }

        internal fun elapsedMs(start: Long): Double =
            (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0

        internal fun sigmoid(value: Float): Float = when {
            value >= 0f -> (1.0 / (1.0 + exp(-value.toDouble()))).toFloat()
            else -> {
                val exponential = exp(value.toDouble())
                (exponential / (1.0 + exponential)).toFloat()
            }
        }

        /** Traduction directe de components(...)["center_weighted"] d'EXP007. */
        internal fun selectCenterWeighted(probabilities: FloatArray, threshold: Float): Component? {
            require(probabilities.size == SIZE * SIZE)
            val active = BooleanArray(probabilities.size)
            for (y in 0 until SIZE) for (x in 0 until SIZE) {
                val dx = x - CENTER
                val dy = y - CENTER
                val i = y * SIZE + x
                active[i] = probabilities[i] >= threshold && dx * dx + dy * dy <= RADIUS * RADIUS
            }
            val visited = BooleanArray(active.size)
            var best: Component? = null
            val queue = IntArray(active.size)
            for (seed in active.indices) {
                if (!active[seed] || visited[seed]) continue
                var head = 0
                var tail = 0
                queue[tail++] = seed
                visited[seed] = true
                var mass = 0.0
                var sumX = 0.0
                var sumY = 0.0
                var minX = SIZE
                var minY = SIZE
                var maxX = -1
                var maxY = -1
                while (head < tail) {
                    val index = queue[head++]
                    val x = index % SIZE
                    val y = index / SIZE
                    mass += probabilities[index]
                    sumX += x
                    sumY += y
                    minX = minOf(minX, x)
                    minY = minOf(minY, y)
                    maxX = maxOf(maxX, x)
                    maxY = maxOf(maxY, y)
                    for (ny in maxOf(0, y - 1)..minOf(SIZE - 1, y + 1)) {
                        for (nx in maxOf(0, x - 1)..minOf(SIZE - 1, x + 1)) {
                            val next = ny * SIZE + nx
                            if (active[next] && !visited[next]) {
                                visited[next] = true
                                queue[tail++] = next
                            }
                        }
                    }
                }
                val distance = hypot(sumX / tail - CENTER, sumY / tail - CENTER) / RADIUS
                val score = mass * exp(-2.0 * distance * distance)
                if (best == null || score > best.score) {
                    val mask = BooleanArray(active.size)
                    for (i in 0 until tail) mask[queue[i]] = true
                    best = Component(mask, minX, minY, maxX - minX + 1, maxY - minY + 1,
                        mass, distance, score)
                }
            }
            return best
        }

        internal fun mapCropToNative(component: Component, factor: Float, nativeSize: Int): NativeCrop {
            val side = ceil(factor * max(component.width, component.height)).toInt()
            val left = floor(component.x + component.width / 2.0 - side / 2.0).toInt()
            val top = floor(component.y + component.height / 2.0 - side / 2.0).toInt()
            val scale = nativeSize.toDouble() / SIZE
            val nativeLeft = floor(left * scale).toInt()
            val nativeTop = floor(top * scale).toInt()
            val nativeSide = max(
                ceil((left + side) * scale).toInt() - nativeLeft,
                ceil((top + side) * scale).toInt() - nativeTop,
            )
            return NativeCrop(nativeLeft, nativeTop, nativeSide)
        }

        private fun cropWithBlackPadding(source: Bitmap, crop: NativeCrop): Bitmap {
            val output = Bitmap.createBitmap(crop.side, crop.side, Bitmap.Config.ARGB_8888)
            Canvas(output).apply {
                drawColor(Color.BLACK)
                drawBitmap(source, -crop.left.toFloat(), -crop.top.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))
            }
            return output
        }

        private fun maskBitmap(mask: BooleanArray): Bitmap {
            val pixels = IntArray(mask.size) { if (mask[it]) Color.WHITE else Color.BLACK }
            return Bitmap.createBitmap(pixels, SIZE, SIZE, Bitmap.Config.ARGB_8888)
        }
    }
}
