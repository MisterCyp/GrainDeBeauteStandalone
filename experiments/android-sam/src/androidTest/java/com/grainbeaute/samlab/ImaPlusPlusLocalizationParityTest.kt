package com.grainbeaute.samlab

import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.grainbeaute.localisation.ImaPlusPlusLocalizationEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Parité PyTorch PC -> ONNX Runtime PC -> ONNX Runtime Android, composante et crop inclus. */
@RunWith(AndroidJUnit4::class)
class ImaPlusPlusLocalizationParityTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val fixtures = instrumentation.context.assets

    @Test
    fun pytorchOnnxAndroidParity() {
        val expected = fixtures.open("ima-localisation-expected.json").bufferedReader().use {
            JSONObject(it.readText())
        }
        assertEquals(29, expected.getInt("checkpoint_epoch"))
        assertEquals(200_993, expected.getInt("parameter_count"))
        assertTrue(expected.getBoolean("pytorch_onnx_selection_match"))
        val bitmap = fixtures.open("ima-localisation-input.png").use { BitmapFactory.decodeStream(it) }
        assertNotNull(bitmap)

        ImaPlusPlusLocalizationEngine(context).use { engine ->
            val androidInput = engine.preprocess(bitmap)
            val pcInput = floats("ima-localisation-preprocessed.f32")
            // Le rééchantillonneur Kotlin diffère au plus d'un niveau uint8 de l'arrondi SIMD OpenCV.
            assertMaxError("prétraitement INTER_AREA", pcInput, androidInput, 0.004f)

            val result = engine.localize(bitmap)
            val pcProbabilities = floats("ima-localisation-probabilities.f32")
            assertMaxError("probabilités", pcProbabilities, result.probabilities, 1e-4f)

            val component = checkNotNull(result.selectedComponent)
            val expectedComponent = expected.getJSONObject("component")
            assertEquals(expectedComponent.getInt("x"), component.x)
            assertEquals(expectedComponent.getInt("y"), component.y)
            assertEquals(expectedComponent.getInt("width"), component.width)
            assertEquals(expectedComponent.getInt("height"), component.height)
            assertEquals(expectedComponent.getDouble("mass"), component.mass, 1e-2)
            assertEquals(expectedComponent.getDouble("score"), component.score, 1e-2)

            val crop = checkNotNull(result.nativeCrop)
            val expectedCrop = expected.getJSONObject("native_crop")
            assertEquals(expectedCrop.getInt("left"), crop.left)
            assertEquals(expectedCrop.getInt("top"), crop.top)
            assertEquals(expectedCrop.getInt("side"), crop.side)
            val croppedBitmap = checkNotNull(result.croppedBitmap)
            assertEquals(crop.side, croppedBitmap.width)
            assertEquals(crop.side, croppedBitmap.height)
        }
    }

    @Test
    fun noComponentIsExplicit() {
        val probabilities = FloatArray(ImaPlusPlusLocalizationEngine.SIZE * ImaPlusPlusLocalizationEngine.SIZE)
        assertEquals(null, ImaPlusPlusLocalizationEngine.selectCenterWeighted(probabilities, 0.025f))
    }

    private fun floats(asset: String): FloatArray {
        val bytes = fixtures.open(asset).use { it.readBytes() }
        val values = FloatArray(bytes.size / Float.SIZE_BYTES)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(values)
        return values
    }

    private fun assertMaxError(label: String, expected: FloatArray, actual: FloatArray, tolerance: Float) {
        assertEquals(expected.size, actual.size)
        var maximum = 0f
        for (i in expected.indices) maximum = maxOf(maximum, abs(expected[i] - actual[i]))
        assertTrue("$label: erreur maximale $maximum > $tolerance", maximum <= tolerance)
    }
}
