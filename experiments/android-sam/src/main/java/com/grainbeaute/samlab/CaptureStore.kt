package com.grainbeaute.samlab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class CaptureStore(private val context: Context) {
    private val root = File(context.noBackupFilesDir, "captures").apply { mkdirs() }

    fun history(): List<File> = root.listFiles().orEmpty()
        .filter { it.isDirectory && File(it, "original.jpg").isFile }
        .sortedByDescending { it.name }

    fun keep(photo: File): File {
        val folder = File(root, "${System.currentTimeMillis()}-${UUID.randomUUID()}")
        check(folder.mkdirs()) { "Impossible de créer la capture" }
        val staging = File(folder, "original.tmp")
        photo.copyTo(staging)
        check(staging.renameTo(File(folder, "original.jpg"))) { "Impossible de conserver la photo" }
        return folder
    }

    fun prepare(folder: File): JSONObject {
        val info = File(folder, "crop.json")
        if (info.isFile && File(folder, "crop.png").isFile) return JSONObject(info.readText())
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        val data = Python.getInstance().getModule("lab_crop").callAttr(
            "prepare", File(folder, "original.jpg").absolutePath, File(folder, "crop.png").absolutePath
        ).toString()
        info.writeText(data)
        return JSONObject(data)
    }

    fun outline(folder: File, hasRing: Boolean): File? {
        val outline = File(folder, "opencv-outline.png")
        if (outline.isFile) return outline
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        val staged = File(folder, "opencv-outline.tmp.png")
        val found = Python.getInstance().getModule("lab_crop").callAttr(
            "opencv_outline", File(folder, "original.jpg").absolutePath,
            File(folder, "crop.png").absolutePath, staged.absolutePath, hasRing
        ).toBoolean()
        if (!found) return null
        check(staged.renameTo(outline)) { "Impossible de conserver le contour OpenCV" }
        return outline
    }

    fun record(folder: File, point: PointF, origin: String, result: SamEngine.Prediction, milliseconds: Long) {
        val id = "${System.currentTimeMillis()}-${UUID.randomUUID()}"
        val mask = File(folder, "$id-mask.png")
        mask.outputStream().use { check(result.mask.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        val metadata = JSONObject()
            .put("model", "SAM 2.1 Hiera Tiny ONNX float")
            .put("x", point.x.toDouble()).put("y", point.y.toDouble()).put("point", origin)
            .put("mask", mask.name).put("score", result.score.toDouble())
            .put("area_px", result.area).put("duration_ms", milliseconds)
            .put("included_encoding", result.encoded)
        File(folder, "$id-essai.json").writeText(metadata.toString(2))
    }

    fun latest(folder: File): JSONObject? = folder.listFiles().orEmpty()
        .filter { it.name.endsWith("-essai.json") }.maxByOrNull { it.name }
        ?.let { JSONObject(it.readText()) }

    fun export(output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            for (folder in history()) {
                for (file in folder.listFiles().orEmpty().filter { it.extension in setOf("jpg", "png", "json") }) {
                    zip.putNextEntry(ZipEntry("${folder.name}/${file.name}"))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
    }
}
