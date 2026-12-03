package com.grainbeaute.samlab

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.os.SystemClock
import java.nio.FloatBuffer

/** Un seul thread appelle le moteur, modèle chargé pour les essais successifs. */
internal class UnetLocator(context: Context) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private val session = context.assets.open(ASSET).use { input ->
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(4)
            environment.createSession(input.readBytes(), options)
        }
    }

    data class Result(val point: PointF?, val outline: Bitmap?, val inferenceMs: Double, val totalMs: Double)

    fun locate(crop: Bitmap): Result {
        val start = SystemClock.elapsedRealtimeNanos()
        val resized = Bitmap.createScaledBitmap(crop, SIZE, SIZE, true)
        val pixels = IntArray(SIZE * SIZE)
        try {
            resized.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        } finally {
            if (resized !== crop) resized.recycle()
        }
        val channels = FloatArray(pixels.size * 3)
        val visible = BooleanArray(pixels.size)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            val alpha = pixel ushr 24
            visible[i] = alpha >= 128
            val scale = alpha / 65025f
            channels[i] = ((pixel ushr 16) and 255) * scale
            channels[i + pixels.size] = ((pixel ushr 8) and 255) * scale
            channels[i + 2 * pixels.size] = (pixel and 255) * scale
        }
        val foreground = BooleanArray(pixels.size)
        val inferenceMs = OnnxTensor.createTensor(
            environment, FloatBuffer.wrap(channels), longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())
        ).use { tensor ->
            val beforeInference = SystemClock.elapsedRealtimeNanos()
            session.run(mapOf("image" to tensor)).use { output ->
                val elapsed = elapsedMs(beforeInference)
                val logits = (output.get("logits").get() as OnnxTensor).floatBuffer
                check(logits.remaining() == foreground.size) { "Sortie U-Net inattendue." }
                for (i in foreground.indices) foreground[i] = visible[i] && logits.get(i) > 0f
                elapsed
            }
        }
        val region = InteriorPoint.find(foreground, SIZE, SIZE)
        val point = region?.let {
            PointF((it.point % SIZE + .5f) * crop.width / SIZE, (it.point / SIZE + .5f) * crop.height / SIZE)
        }
        val totalMs = elapsedMs(start)
        val outline = region?.let { makeOutline(it.pixels) }
        return Result(point, outline, inferenceMs, totalMs)
    }

    private fun makeOutline(region: BooleanArray): Bitmap {
        val color = Color.rgb(255, 143, 49)
        val pixels = IntArray(region.size)
        for (i in region.indices) {
            if (!region[i]) continue
            val x = i % SIZE
            val y = i / SIZE
            if (x == 0 || !region[i - 1] || x == SIZE - 1 || !region[i + 1] ||
                y == 0 || !region[i - SIZE] || y == SIZE - 1 || !region[i + SIZE]
            ) {
                pixels[i] = color
            }
        }
        return Bitmap.createBitmap(pixels, SIZE, SIZE, Bitmap.Config.ARGB_8888)
    }

    override fun close() = session.close()

    companion object {
        const val ASSET = "unet-adapte.onnx"
        private const val SIZE = 192
        fun elapsedMs(start: Long): Double = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
    }
}
