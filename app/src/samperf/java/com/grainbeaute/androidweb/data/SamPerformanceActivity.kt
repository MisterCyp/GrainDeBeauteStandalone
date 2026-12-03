package com.grainbeaute.androidweb.data

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import java.io.File
import kotlin.concurrent.thread

class SamPerformanceActivity : Activity() {
    private lateinit var results: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        results = TextView(this).apply {
            text = "Benchmark de l’encodage SAM…"
            textSize = 17f
            setPadding(32, 48, 32, 24)
        }
        setContentView(results)
        thread(name = "sam-perf") {
            try {
                measure()
                Log.i(TAG, "COMPLETE")
            } catch (e: Exception) {
                Log.e(TAG, "FAILED", e)
                runOnUiThread { results.append("\n${e.localizedMessage}") }
            } finally {
                runOnUiThread { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            }
        }
    }

    private fun measure() {
        val sample = File(cacheDir, "sam-sample.png")
        val photo = checkNotNull(BitmapFactory.decodeFile(sample.path)) { "Crop de test manquant." }
        val parallelFallback = intent.getBooleanExtra("parallel_fallback", false)
        val compared = listOf(SamBackend.CPU, if (parallelFallback) SamBackend.XNNPACK_CPU4 else SamBackend.XNNPACK)
        try {
            repeat(if (parallelFallback) 2 else 3) { round ->
                val order = if (round % 2 == 0) compared else compared.reversed()
                for (backend in order) {
                    val timing = SamEngine(applicationContext, backend).use { it.measureEncoding(photo) }
                    val row = "${backend.name} essai=${round + 1} charge_ms=${timing.loadMs}" +
                        " première_ms=${timing.firstImageMs} suivante_ms=${timing.nextImageMs}"
                    Log.i(TAG, row)
                    runOnUiThread { results.append("\n$row") }
                    Thread.sleep(1000)
                }
            }
        } finally {
            photo.recycle()
        }
    }

    private companion object {
        const val TAG = "GrainSamPerf"
    }
}
