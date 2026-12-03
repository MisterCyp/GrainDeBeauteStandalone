package com.grainbeaute.androidweb.data

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class SamBackend { CPU, XNNPACK, XNNPACK_CPU4 }

/** Un seul thread appelle le moteur. L'encodage est réutilisé lorsque le point bouge. */
internal class SamEngine(
    private val context: Context,
    private val backend: SamBackend = SamBackend.CPU,
) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private var encoder: OrtSession? = null
    private var decoder: OrtSession? = null
    private var features: OrtSession.Result? = null
    private var imageKey: String? = null

    private fun session(fileName: String): OrtSession {
        return OrtSession.SessionOptions().use { options ->
            if (backend != SamBackend.CPU) {
                options.setIntraOpNumThreads(if (backend == SamBackend.XNNPACK_CPU4) 4 else 1)
                options.addConfigEntry("session.intra_op.allow_spinning", "0")
                options.addXnnpack(mapOf("intra_op_num_threads" to "4"))
            } else {
                options.setIntraOpNumThreads(4)
            }
            // Gradle stocke ces assets sans compression. L’APK sert directement
            // de source au moteur, sans copie préalable sur le stockage privé.
            context.assets.openFd("sam-$fileName").use { asset ->
                asset.createInputStream().use { stream ->
                    val weights = stream.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.length)
                    environment.createSession(weights, options)
                }
            }
        }
    }

    data class EncodingTimes(val loadMs: Long, val firstImageMs: Long, val nextImageMs: Long)
    data class PredictionTimes(val modelLoadMs: Long, val encodeMs: Long?, val decodeMs: Long)

    /** Mesure l’encodeur isolément sur deux exécutions, sans le cache d’image ni le décodeur. */
    fun measureEncoding(bitmap: Bitmap): EncodingTimes {
        check(encoder == null)
        val start = SystemClock.elapsedRealtime()
        encoder = session("encoder.onnx")
        val loaded = SystemClock.elapsedRealtime()
        encode(bitmap).close()
        val first = SystemClock.elapsedRealtime()
        encode(bitmap).close()
        return EncodingTimes(loaded - start, first - loaded, SystemClock.elapsedRealtime() - first)
    }

    private fun encode(bitmap: Bitmap): OrtSession.Result {
        val input = Bitmap.createScaledBitmap(bitmap, INPUT, INPUT, true)
        val width = input.width
        val height = input.height
        val pixels = IntArray(width * height)
        input.getPixels(pixels, 0, width, 0, 0, width, height)
        if (input !== bitmap) input.recycle()
        val channels = FloatArray(pixels.size * 3)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            val r = ((pixel ushr 16) and 255) / 255f
            val g = ((pixel ushr 8) and 255) / 255f
            val b = (pixel and 255) / 255f
            channels[i] = (r - 0.485f) / 0.229f
            channels[i + pixels.size] = (g - 0.456f) / 0.224f
            channels[i + pixels.size * 2] = (b - 0.406f) / 0.225f
        }
        val active = encoder ?: session("encoder.onnx").also { encoder = it }
        return OnnxTensor.createTensor(
            environment, FloatBuffer.wrap(channels), longArrayOf(1, 3, height.toLong(), width.toLong())
        ).use { active.run(mapOf("image" to it)) }
    }

    fun predict(key: String, bitmap: Bitmap, point: PointF, destination: File): PredictionTimes {
        var modelLoadMs = 0L
        var encodeMs: Long? = null
        if (key != imageKey) {
            releaseImage()
            if (encoder == null) {
                val beforeLoad = SystemClock.elapsedRealtime()
                encoder = session("encoder.onnx")
                modelLoadMs += SystemClock.elapsedRealtime() - beforeLoad
            }
            val beforeEncode = SystemClock.elapsedRealtime()
            features = encode(bitmap)
            encodeMs = SystemClock.elapsedRealtime() - beforeEncode
            imageKey = key
        }
        val active = decoder ?: run {
            val beforeLoad = SystemClock.elapsedRealtime()
            session("decoder.onnx").also {
                decoder = it
                modelLoadMs += SystemClock.elapsedRealtime() - beforeLoad
            }
        }
        val embedding = checkNotNull(features)
        val beforeDecode = SystemClock.elapsedRealtime()
        val coords = floatArrayOf(point.x * INPUT / bitmap.width, point.y * INPUT / bitmap.height)
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(coords), longArrayOf(1, 1, 2)).use { coordinates ->
            OnnxTensor.createTensor(environment, LongBuffer.wrap(longArrayOf(1)), longArrayOf(1, 1)).use { labels ->
                val inputs = FEATURE_NAMES.associateWith { embedding.get(it).get() as OnnxTensor }.toMutableMap()
                inputs["point_coords"] = coordinates
                inputs["point_labels"] = labels
                active.run(inputs).use { output ->
                    val scores = (output.get("iou").get() as OnnxTensor).floatBuffer
                    val index = (1..3).maxBy { scores.get(it) }
                    val values = (output.get("mask_logits").get() as OnnxTensor).floatBuffer
                    writeLogits(values, index, destination)
                }
            }
        }
        return PredictionTimes(modelLoadMs, encodeMs, SystemClock.elapsedRealtime() - beforeDecode)
    }

    private fun writeLogits(values: FloatBuffer, index: Int, destination: File) {
        val maskSize = GRID * GRID
        val buffer = ByteBuffer.allocate(maskSize * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val offset = index * maskSize
        val mask = values.duplicate()
        mask.limit(offset + maskSize)
        mask.position(offset)
        buffer.asFloatBuffer().put(mask)
        destination.writeBytes(buffer.array())
    }

    fun releaseImage(key: String? = null) {
        if (key != null && imageKey != key) return
        features?.close()
        features = null
        imageKey = null
    }

    override fun close() {
        releaseImage()
        encoder?.close()
        decoder?.close()
    }

    private companion object {
        const val INPUT = 1024
        const val GRID = 256
        val FEATURE_NAMES = listOf("image_embed", "high_res_0", "high_res_1")
    }
}

/** Un seul moteur SAM à la fois, libéré après une courte période sans utilisation. */
internal object SamEngineCache {
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var engine: SamEngine? = null
    private var expiration: Job? = null

    suspend fun predict(context: Context, key: String, bitmap: Bitmap, point: PointF, destination: File) =
        lock.withLock {
            expiration?.cancel()
            val active = engine ?: SamEngine(context.applicationContext).also { engine = it }
            try {
                active.predict(key, bitmap, point, destination)
            } finally {
                expiration = scope.launch {
                    delay(30_000)
                    lock.withLock {
                        engine?.close()
                        engine = null
                    }
                }
            }
        }

    suspend fun releaseImage(key: String) = lock.withLock { engine?.releaseImage(key) }
}
