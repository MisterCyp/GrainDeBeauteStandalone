package com.grainbeaute.androidweb.data

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.chaquo.python.Python
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.grainbeaute.androidweb.data.db.*
import com.grainbeaute.androidweb.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class LocalRepository(private val context: Context) {

    private val db = AppDatabase.getInstance(context)
    private val moleDao = db.moleDao()
    private val captureDao = db.captureDao()
    private val visitDao = db.dermatologistVisitDao()
    private val diagnosisDao = db.moleDiagnosisDao()
    private val settingsDao = db.appSettingsDao()
    private val gson = Gson()

    val imagesDir: File
        get() = File(context.filesDir, "images").also { it.mkdirs() }

    // ──────────────────────────────────────────────────────────
    // MOLES
    // ──────────────────────────────────────────────────────────

    suspend fun getMoles(): List<LocalMole> = withContext(Dispatchers.IO) {
        moleDao.getAll().map { mole ->
            val captures = captureDao.getByMole(mole.id).map { it.toLocalCapture() }
            val latestDiag = diagnosisDao.getLatestByMole(mole.id)?.let { diag ->
                val visit = visitDao.getById(diag.visitId)
                diag.toLocalDiagnosis(visit)
            }
            mole.toLocalMole(
                captures = captures,
                lastCapture = captures.firstOrNull(),
                latestDiagnosis = latestDiag
            )
        }
    }

    suspend fun getMole(id: Int): LocalMole? = withContext(Dispatchers.IO) {
        val mole = moleDao.getById(id) ?: return@withContext null
        val captures = captureDao.getByMole(id).map { it.toLocalCapture() }
        val latestDiag = diagnosisDao.getLatestByMole(id)?.let { diag ->
            val visit = visitDao.getById(diag.visitId)
            diag.toLocalDiagnosis(visit)
        }
        mole.toLocalMole(
            captures = captures,
            lastCapture = captures.firstOrNull(),
            latestDiagnosis = latestDiag
        )
    }

    suspend fun createMole(name: String, bodyPart: String?): LocalMole = withContext(Dispatchers.IO) {
        val entity = MoleEntity(name = name, bodyPart = bodyPart)
        val id = moleDao.insert(entity).toInt()
        entity.copy(id = id).toLocalMole()
    }

    /**
     * Crée un grain avec un nom auto-généré ("Grain #N") et une position optionnelle.
     * Utilisé par le flow BodyMapPicker.
     */
    suspend fun createMoleWithPosition(bodyPosition: BodyPosition?): LocalMole = withContext(Dispatchers.IO) {
        val count = moleDao.getAll().size
        val name = "Grain #${count + 1}"
        val entity = MoleEntity(
            name = name,
            bodyPart = bodyPosition?.zoneName,
            bodyPositionX = bodyPosition?.x,
            bodyPositionY = bodyPosition?.y,
            bodyFace = bodyPosition?.face,
        )
        val id = moleDao.insert(entity).toInt()
        entity.copy(id = id).toLocalMole()
    }

    suspend fun deleteMole(id: Int) = withContext(Dispatchers.IO) {
        val entity = moleDao.getById(id) ?: return@withContext
        moleDao.delete(entity)
    }

    suspend fun updateMole(id: Int, name: String, bodyPart: String?) = withContext(Dispatchers.IO) {
        val entity = moleDao.getById(id) ?: return@withContext
        moleDao.update(entity.copy(name = name, bodyPart = bodyPart))
    }

    /**
     * Met à jour uniquement la position d'un grain (utilisé depuis MoleDetailScreen).
     * Si position est null, efface la position existante.
     */
    suspend fun updateMolePosition(moleId: Int, position: BodyPosition?) = withContext(Dispatchers.IO) {
        val entity = moleDao.getById(moleId) ?: return@withContext
        moleDao.update(entity.copy(
            bodyPart = position?.zoneName ?: entity.bodyPart,
            bodyPositionX = position?.x,
            bodyPositionY = position?.y,
            bodyFace = position?.face,
        ))
    }

    // ──────────────────────────────────────────────────────────
    // VISITS & DIAGNOSES
    // ──────────────────────────────────────────────────────────

    suspend fun getVisits(): List<LocalDermatologistVisit> = withContext(Dispatchers.IO) {
        visitDao.getAll().map { visit ->
            val diagnoses = diagnosisDao.getByVisit(visit.id).map { it.toLocalDiagnosis(visit) }
            visit.toLocalVisit(diagnoses)
        }
    }

    suspend fun getVisit(id: Int): LocalDermatologistVisit? = withContext(Dispatchers.IO) {
        val visit = visitDao.getById(id) ?: return@withContext null
        val diagnoses = diagnosisDao.getByVisit(id).map { it.toLocalDiagnosis(visit) }
        visit.toLocalVisit(diagnoses)
    }

    suspend fun createVisit(date: Long, practitionerName: String?, practitionerAddress: String?, globalNote: String?, diagnoses: List<Pair<Int, LocalMoleDiagnosis>>): Int = withContext(Dispatchers.IO) {
        val visitId = visitDao.insert(DermatologistVisitEntity(date = date, practitionerName = practitionerName, practitionerAddress = practitionerAddress, globalNote = globalNote)).toInt()
        val diagnosisEntities = diagnoses.map { (_, diag) ->
            MoleDiagnosisEntity(
                visitId = visitId,
                moleId = diag.moleId,
                moleName = diag.moleName,
                category = diag.category.name.lowercase(),
                note = diag.note
            )
        }
        diagnosisDao.insertAll(diagnosisEntities)
        visitId
    }

    suspend fun updateVisit(visitId: Int, date: Long, practitionerName: String?, practitionerAddress: String?, globalNote: String?, diagnoses: List<LocalMoleDiagnosis>) = withContext(Dispatchers.IO) {
        visitDao.update(DermatologistVisitEntity(id = visitId, date = date, practitionerName = practitionerName, practitionerAddress = practitionerAddress, globalNote = globalNote))
        val diagnosisEntities = diagnoses.map { diag ->
            MoleDiagnosisEntity(
                visitId = visitId,
                moleId = diag.moleId,
                moleName = diag.moleName,
                category = diag.category.name.lowercase(),
                note = diag.note
            )
        }
        diagnosisDao.replaceDiagnosesForVisit(visitId, diagnosisEntities)
    }

    suspend fun deleteVisit(id: Int) = withContext(Dispatchers.IO) {
        val visit = visitDao.getById(id) ?: return@withContext
        visitDao.delete(visit)
    }

    suspend fun getDiagnosesForMole(moleId: Int): List<LocalMoleDiagnosis> = withContext(Dispatchers.IO) {
        diagnosisDao.getByMole(moleId).map { diag ->
            val visit = visitDao.getById(diag.visitId)
            diag.toLocalDiagnosis(visit)
        }
    }

    // ──────────────────────────────────────────────────────────
    // SETTINGS
    // ──────────────────────────────────────────────────────────

    suspend fun getAppSettings(): LocalAppSettings = withContext(Dispatchers.IO) {
        settingsDao.get()?.toLocalSettings() ?: LocalAppSettings(
            nextAppointmentDate = null,
            practitionerName = null,
            practitionerAddress = null,
            reminderDaysBefore = 7,
            bodyGender = "female",
        )
    }

    suspend fun updateAppSettings(settings: LocalAppSettings) = withContext(Dispatchers.IO) {
        settingsDao.upsert(
            AppSettingsEntity(
                nextAppointmentDate = settings.nextAppointmentDate,
                practitionerName = settings.practitionerName,
                practitionerAddress = settings.practitionerAddress,
                reminderDaysBefore = settings.reminderDaysBefore,
                bodyGender = settings.bodyGender,
            )
        )
    }

    // ──────────────────────────────────────────────────────────
    // CAPTURES — lecture
    // ──────────────────────────────────────────────────────────

    suspend fun getCaptures(moleId: Int): List<LocalCapture> = withContext(Dispatchers.IO) {
        captureDao.getByMole(moleId).map { it.toLocalCapture() }
    }

    suspend fun getCapture(id: Int): LocalCapture? = withContext(Dispatchers.IO) {
        captureDao.getById(id)?.toLocalCapture()
    }

    suspend fun getUnassignedCaptures(): List<LocalCapture> = withContext(Dispatchers.IO) {
        captureDao.getUnassigned().map { it.toLocalCapture() }
    }

    suspend fun getEvolution(moleId: Int): List<LocalEvolutionPoint> = withContext(Dispatchers.IO) {
        captureDao.getByMoleChronological(moleId)
            .filter { it.status == "done" }
            .map { cap ->
                LocalEvolutionPoint(
                    captureId = cap.id,
                    date = cap.createdAt,
                    areaMm2 = cap.areaMm2,
                    maxDimensionMm = cap.maxDimensionMm,
                    circularity = cap.circularity,
                    asymmetry = cap.asymmetry,
                    colorVariation = cap.colorVariation,
                )
            }
    }

    // ──────────────────────────────────────────────────────────
    // CAPTURES — écriture
    // ──────────────────────────────────────────────────────────

    suspend fun deleteCapture(id: Int) = withContext(Dispatchers.IO) {
        val entity = captureDao.getById(id) ?: return@withContext
        listOfNotNull(entity.imagePath, entity.analyzedImagePath, entity.croppedImagePath,
            entity.automaticMaskPath, entity.finalMaskPath)
            .forEach { File(it).delete() }
        captureDao.delete(entity)
    }

    suspend fun assignCapture(captureId: Int, moleId: Int) = withContext(Dispatchers.IO) {
        captureDao.assign(captureId, moleId)
    }

    // ──────────────────────────────────────────────────────────
    // UPLOAD + ANALYSE
    // ──────────────────────────────────────────────────────────

    suspend fun uploadCapture(moleId: Int?, sourceFile: File): LocalCapture = withContext(Dispatchers.IO) {
        val destFile = File(imagesDir, "original_${System.currentTimeMillis()}.jpg")
        sourceFile.copyTo(destFile, overwrite = true)

        val entity = CaptureEntity(
            moleId = moleId,
            imagePath = destFile.absolutePath,
            status = "pending",
        )
        val captureId = captureDao.insert(entity).toInt()
        val inserted = entity.copy(id = captureId)

        CoroutineScope(Dispatchers.IO).launch {
            runAnalysis(captureId, destFile.absolutePath)
        }

        inserted.toLocalCapture()
    }

    suspend fun reanalyzeCapture(captureId: Int) = withContext(Dispatchers.IO) {
        val entity = captureDao.getById(captureId) ?: return@withContext
        captureDao.update(entity.copy(status = "pending", errorMessage = null))
        CoroutineScope(Dispatchers.IO).launch {
            runAnalysis(captureId, entity.imagePath)
        }
    }

    private suspend fun runAnalysis(captureId: Int, imagePath: String) {
        Log.d("GrainAnalysis", "START captureId=$captureId imagePath=$imagePath")
        try {
            val (jsonStr, options) = CaptureSegmentationEditor.automatic(context, imagePath, imagesDir)
            val result = JsonParser.parseString(jsonStr).asJsonObject
            Log.d("GrainAnalysis", "run_analysis OK method=${result.get("method_used")?.asString}")

            var saved = false
            try {
                saved = db.withTransaction {
                    val entity = captureDao.getById(captureId) ?: return@withTransaction false
                    if (entity.status != "pending" || entity.imagePath != imagePath) return@withTransaction false
                    captureDao.update(analysisResult(entity, result, null, options))
                    true
                }
            } finally {
                if (!saved) result.deleteImages()
            }
            Log.d("GrainAnalysis", "DONE captureId=$captureId status=done area=${result.get("area_mm2")?.asFloat}")
        } catch (e: Exception) {
            val fullTrace = e.stackTraceToString()
            Log.e("GrainAnalysis", "FAILED captureId=$captureId\n$fullTrace")
            val entity = captureDao.getById(captureId) ?: return
            if (entity.status == "pending" && entity.imagePath == imagePath) {
                captureDao.update(entity.copy(status = "error", errorMessage = e.message ?: "Erreur inconnue"))
            }
        }
    }

    internal suspend fun saveSegmentation(
        editor: CaptureSegmentationEditor,
        preview: CaptureSegmentationEditor.Preview,
    ): LocalCapture = withContext(Dispatchers.IO + NonCancellable) {
        val result = JsonParser.parseString(editor.save(preview, imagesDir)).asJsonObject
        var saved = false
        try {
            val updated = db.withTransaction {
                val current = checkNotNull(captureDao.getById(editor.captureId)) { "Cette photo a été supprimée." }
                check(current.status != "pending" && current.analyzedImagePath == editor.previousResultPath) {
                    "L’analyse a changé. Rouvre la photo avant de modifier le détourage."
                }
                analysisResult(current, result, preview.point, preview.options).also { captureDao.update(it) }
            }
            saved = true
            updated.toLocalCapture()
        } finally {
            if (!saved) result.deleteImages()
        }
    }

    private suspend fun analysisResult(
        entity: CaptureEntity,
        result: JsonObject,
        point: SegmentationPoint?,
        options: ProcessingOptions,
    ): CaptureEntity {
        val vector: List<Float>? = result.get("feature_vector")?.takeUnless { it.isJsonNull }
            ?.let { gson.fromJson(it, object : TypeToken<List<Float>>() {}.type) }
        val match = vector?.let { runMatching(entity.id, it) }
        val metadata = JsonObject().apply {
            add("options", gson.toJsonTree(options))
            add("spacer_radius_px", result.get("spacer_radius_px"))
            add("automatic_threshold", result.get("automatic_threshold"))
            add("final_threshold", result.get("final_threshold"))
            add("model_version", result.get("model_version"))
            add("postprocessing_version", result.get("postprocessing_version"))
            addProperty("point_x", point?.x)
            addProperty("point_y", point?.y)
        }
        return entity.copy(
            status = "done",
            errorMessage = null,
            analyzedImagePath = result.path("analyzed_image_path"),
            croppedImagePath = result.path("cropped_image_path"),
            areaMm2 = result.get("area_mm2")?.asFloat,
            maxDimensionMm = result.get("max_dimension_mm")?.asFloat,
            circularity = result.get("circularity")?.asFloat,
            asymmetry = result.get("asymmetry")?.asFloat,
            colorVariation = result.get("color_variation")?.asFloat,
            methodUsed = result.path("method_used"),
            segmentationPointX = point?.x,
            segmentationPointY = point?.y,
            processingMetadata = metadata.toString(),
            automaticMaskPath = result.path("automatic_mask_path"),
            finalMaskPath = result.path("final_mask_path"),
            automaticThreshold = result.floatPath("automatic_threshold"),
            finalThreshold = result.floatPath("final_threshold"),
            hasManualEdits = result.get("manual_edits")?.takeUnless { it.isJsonNull }?.asBoolean ?: false,
            segmentationModelVersion = result.path("model_version"),
            postprocessingVersion = result.path("postprocessing_version"),
            featureVector = vector?.let { gson.toJson(it) },
            suggestions = match?.first,
            isConfident = match?.second ?: false,
        )
    }

    private fun JsonObject.path(name: String): String? = get(name)?.takeUnless { it.isJsonNull }?.asString
    private fun JsonObject.floatPath(name: String): Float? = get(name)?.takeUnless { it.isJsonNull }?.asFloat

    private fun JsonObject.deleteImages() {
        listOfNotNull(path("analyzed_image_path"), path("cropped_image_path"),
            path("automatic_mask_path"), path("final_mask_path")).forEach { File(it).delete() }
    }

    private suspend fun runMatching(
        excludeCaptureId: Int,
        featureVector: List<Float>,
    ): Pair<String, Boolean>? {
        return try {
            val references = captureDao.getAllWithFeatureVector()
                .filter { it.id != excludeCaptureId }
            if (references.isEmpty()) return null

            val moleMap = moleDao.getAll().associateBy { it.id }

            data class Candidate(
                val mole_id: Int,
                val mole_name: String,
                val body_part: String?,
                val last_capture_id: Int,
                val cropped_image_path: String?,
                val feature_vector: List<Float>,
            )

            val candidates = references.mapNotNull { cap ->
                val m = cap.moleId?.let { moleMap[it] } ?: return@mapNotNull null
                val fv: List<Float> = cap.featureVector?.let {
                    gson.fromJson(it, object : TypeToken<List<Float>>() {}.type)
                } ?: return@mapNotNull null
                Candidate(m.id, m.name, m.bodyPart, cap.id, cap.croppedImagePath, fv)
            }

            if (candidates.isEmpty()) return null

            val candidatesJson = gson.toJson(candidates)
            val featureVectorJson = gson.toJson(featureVector)

            val py = Python.getInstance()
            val matchingModule = py.getModule("matching_service_local")
            val matchJsonStr = matchingModule.callAttr(
                "find_matching_moles_json",
                featureVectorJson,
                candidatesJson,
            ).toString()
            val matchResult = JsonParser.parseString(matchJsonStr).asJsonObject

            val matchesArray = matchResult.getAsJsonArray("matches") ?: return null
            val matchesList = matchesArray.map { elem ->
                val m = elem.asJsonObject
                LocalMoleCandidate(
                    moleId = m.get("mole_id").asInt,
                    moleName = m.get("mole_name").asString,
                    bodyPart = m.get("body_part")?.takeIf { !it.isJsonNull }?.asString,
                    score = m.get("score").asDouble,
                    lastCaptureId = m.get("last_capture_id").asInt,
                    croppedImagePath = m.get("cropped_image_path")?.takeIf { !it.isJsonNull }?.asString,
                )
            }
            val isConfident = matchResult.get("is_confident")?.asBoolean ?: false

            Pair(gson.toJson(matchesList), isConfident)
        } catch (_: Exception) {
            null
        }
    }

    // ──────────────────────────────────────────────────────────
    // CONVERSIONS Entity → LocalModel
    // ──────────────────────────────────────────────────────────

    private fun MoleEntity.toLocalMole(
        captures: List<LocalCapture> = emptyList(),
        lastCapture: LocalCapture? = null,
        latestDiagnosis: LocalMoleDiagnosis? = null,
    ) = LocalMole(
        id = id, name = name, bodyPart = bodyPart,
        bodyPositionX = bodyPositionX,
        bodyPositionY = bodyPositionY,
        bodyFace = bodyFace,
        createdAt = createdAt, lastCapture = lastCapture, captures = captures,
        latestDiagnosis = latestDiagnosis,
    )

    fun CaptureEntity.toLocalCapture(): LocalCapture {
        val suggestionsList: List<LocalMoleCandidate>? = suggestions?.let {
            try {
                gson.fromJson(it, object : TypeToken<List<LocalMoleCandidate>>() {}.type)
            } catch (_: Exception) { null }
        }
        val ar = if (areaMm2 != null) LocalAnalysisResult(
            id = 0, captureId = id,
            areaMm2 = areaMm2, maxDimensionMm = maxDimensionMm,
            circularity = circularity, asymmetry = asymmetry,
            colorVariation = colorVariation, methodUsed = methodUsed,
        ) else null
        return LocalCapture(
            id = id, moleId = moleId,
            imagePath = imagePath,
            analyzedImagePath = analyzedImagePath,
            croppedImagePath = croppedImagePath,
            status = status, errorMessage = errorMessage,
            isConfident = isConfident,
            suggestions = suggestionsList,
            analysisResult = ar,
            createdAt = createdAt,
            segmentationPoint = segmentationPointX?.let { x -> segmentationPointY?.let { y -> SegmentationPoint(x, y) } },
            processingMetadata = processingMetadata,
            automaticMaskPath = automaticMaskPath,
            finalMaskPath = finalMaskPath,
            automaticThreshold = automaticThreshold,
            finalThreshold = finalThreshold,
            hasManualEdits = hasManualEdits,
            segmentationModelVersion = segmentationModelVersion,
            postprocessingVersion = postprocessingVersion,
        )
    }

    private fun DermatologistVisitEntity.toLocalVisit(diagnoses: List<LocalMoleDiagnosis>) =
        LocalDermatologistVisit(id = id, date = date, practitionerName = practitionerName, practitionerAddress = practitionerAddress, globalNote = globalNote, diagnoses = diagnoses)

    private fun MoleDiagnosisEntity.toLocalDiagnosis(visit: DermatologistVisitEntity? = null) =
        LocalMoleDiagnosis(
            id = id,
            visitId = visitId,
            moleId = moleId,
            moleName = moleName,
            category = try {
                DiagnosisCategory.valueOf(category.uppercase())
            } catch (_: Exception) {
                DiagnosisCategory.BENIGN
            },
            note = note,
            visitDate = visit?.date ?: 0L,
            visitPractitionerName = visit?.practitionerName,
        )

    private fun AppSettingsEntity.toLocalSettings() = LocalAppSettings(
        nextAppointmentDate = nextAppointmentDate,
        practitionerName = practitionerName,
        practitionerAddress = practitionerAddress,
        reminderDaysBefore = reminderDaysBefore,
        bodyGender = bodyGender,
    )
}
