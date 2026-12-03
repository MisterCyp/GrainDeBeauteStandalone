package com.grainbeaute.androidweb.data

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.floor

/** Un seul thread appelle le moteur. L'encodage est réutilisé lorsque le point bouge. */
internal class SamEngine(private val context: Context) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private var encoder: OrtSession? = null
    private var decoder: OrtSession? = null
    private var features: OrtSession.Result? = null
    private var imageKey: String? = null

    data class Prediction(val mask: Bitmap, val score: Float, val encoded: Boolean, val area: Int)

    private fun session(fileName: String): OrtSession {
        val directory = File(context.noBackupFilesDir, "sam2-onnx-v1").apply { mkdirs() }
        val model = File(directory, fileName)
        if (!model.isFile) {
            val staging = File(directory, "$fileName.tmp")
            context.assets.open("sam-$fileName").use { input -> staging.outputStream().use { input.copyTo(it) } }
            check(staging.renameTo(model)) { "Impossible de préparer $fileName" }
        }
        return OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(4)
            environment.createSession(model.absolutePath, options)
        }
    }

    private fun encode(bitmap: Bitmap): OrtSession.Result {
        val input = Bitmap.createScaledBitmap(bitmap, INPUT, INPUT, true)
        val pixels = IntArray(INPUT * INPUT)
        input.getPixels(pixels, 0, INPUT, 0, 0, INPUT, INPUT)
        if (input !== bitmap) input.recycle()
        val channels = FloatArray(pixels.size * 3)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            channels[i] = (((pixel ushr 16) and 255) / 255f - 0.485f) / 0.229f
            channels[i + pixels.size] = (((pixel ushr 8) and 255) / 255f - 0.456f) / 0.224f
            channels[i + pixels.size * 2] = ((pixel and 255) / 255f - 0.406f) / 0.225f
        }
        val active = encoder ?: session("encoder.onnx").also { encoder = it }
        return OnnxTensor.createTensor(
            environment, FloatBuffer.wrap(channels), longArrayOf(1, 3, INPUT.toLong(), INPUT.toLong())
        ).use { active.run(mapOf("image" to it)) }
    }

    fun predict(key: String, bitmap: Bitmap, point: PointF): Prediction {
        val needsEncoding = key != imageKey
        if (needsEncoding) {
            features?.close()
            features = null
            imageKey = null
            features = encode(bitmap)
            imageKey = key
        }
        val active = decoder ?: session("decoder.onnx").also { decoder = it }
        val embedding = checkNotNull(features)
        val coords = floatArrayOf(point.x * INPUT / bitmap.width, point.y * INPUT / bitmap.height)
        return OnnxTensor.createTensor(environment, FloatBuffer.wrap(coords), longArrayOf(1, 1, 2)).use { coordinates ->
            OnnxTensor.createTensor(environment, LongBuffer.wrap(longArrayOf(1)), longArrayOf(1, 1)).use { labels ->
                val inputs = FEATURE_NAMES.associateWith { embedding.get(it).get() as OnnxTensor }.toMutableMap()
                inputs["point_coords"] = coordinates
                inputs["point_labels"] = labels
                active.run(inputs).use { output ->
                    val scores = (output.get("iou").get() as OnnxTensor).floatBuffer
                    val index = (1..3).maxBy { scores.get(it) }
                    val logits = (output.get("mask_logits").get() as OnnxTensor).floatBuffer
                    makeMask(bitmap, logits, index, scores.get(index), needsEncoding)
                }
            }
        }
    }

    private fun makeMask(image: Bitmap, logits: FloatBuffer, index: Int, score: Float, encoded: Boolean): Prediction {
        val width = image.width
        val height = image.height
        val pixels = IntArray(width * height)
        image.getPixels(pixels, 0, width, 0, 0, width, height)
        val offset = index * GRID * GRID
        var area = 0
        fun sample(x: Int, y: Int) = logits.get(offset + y * GRID + x)
        for (y in 0 until height) {
            val sy = ((y + 0.5f) * GRID / height - 0.5f).coerceIn(0f, GRID - 1f)
            val y0 = floor(sy).toInt()
            val y1 = minOf(y0 + 1, GRID - 1)
            for (x in 0 until width) {
                val pixel = y * width + x
                if (pixels[pixel] ushr 24 == 0) continue
                val sx = ((x + 0.5f) * GRID / width - 0.5f).coerceIn(0f, GRID - 1f)
                val x0 = floor(sx).toInt()
                val x1 = minOf(x0 + 1, GRID - 1)
                val top = sample(x0, y0) + (sample(x1, y0) - sample(x0, y0)) * (sx - x0)
                val bottom = sample(x0, y1) + (sample(x1, y1) - sample(x0, y1)) * (sx - x0)
                val inside = top + (bottom - top) * (sy - y0) > 0
                pixels[pixel] = if (inside) -1 else 0
                if (inside) area++
            }
        }
        return Prediction(Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888), score, encoded, area)
    }

    override fun close() {
        features?.close()
        encoder?.close()
        decoder?.close()
    }

    private companion object {
        const val INPUT = 1024
        const val GRID = 256
        val FEATURE_NAMES = listOf("image_embed", "high_res_0", "high_res_1")
    }
}
