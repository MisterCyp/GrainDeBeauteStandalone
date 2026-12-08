package com.grainbeaute.androidweb.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.grainbeaute.androidweb.data.CaptureSegmentationEditor
import com.grainbeaute.androidweb.data.LocalRepository
import com.grainbeaute.androidweb.data.LocalizationMode
import com.grainbeaute.androidweb.data.ProcessingOptions
import com.grainbeaute.androidweb.data.SegmentationModel
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.grainbeaute.androidweb.model.LocalCapture
import com.grainbeaute.androidweb.model.SegmentationPoint
import com.grainbeaute.localisation.ImaPlusPlusLocalizationEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private enum class PreviewImage(val label: String) {
    PREVIOUS("Précédent"), NEW("Nouveau"), PHOTO("Photo seule"),
}

private enum class Parameter(val label: String) {
    THRESHOLD("Seuil IMA++"), FACTOR("Coefficient"), CORE("Seuil cœur / fixe"),
    PROBE("Seuil de comparaison"), WIDE("Seuil large"), GROWTH("Ratio de croissance"),
    SAM("Seuil des logits SAM"),
}

private fun ProcessingOptions.fields() = mapOf(
    Parameter.THRESHOLD to threshold.toString(), Parameter.FACTOR to factor.toString(),
    Parameter.CORE to core.toString(), Parameter.PROBE to probe.toString(),
    Parameter.WIDE to wide.toString(), Parameter.GROWTH to growth.toString(),
    Parameter.SAM to samThreshold.toString(),
)

private fun initialOptions(capture: LocalCapture): ProcessingOptions {
    val persisted = runCatching {
        val metadata = JsonParser.parseString(capture.processingMetadata ?: "{}").asJsonObject
        Gson().fromJson(metadata.get("options"), ProcessingOptions::class.java)?.also { it.validate() }
    }.getOrNull()
    return persisted ?: ProcessingOptions(
        localization = if (capture.analyzedImagePath == null) LocalizationMode.IMA else LocalizationMode.FIELD,
        model = if (capture.analysisResult?.methodUsed in setOf("SAM", "EFFICIENT_SAM")) SegmentationModel.SAM
        else SegmentationModel.OPENCV,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SegmentationEditorDialog(
    capture: LocalCapture,
    repository: LocalRepository,
    onDismiss: () -> Unit,
    onSave: (LocalCapture) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val editor = remember(capture.id) { CaptureSegmentationEditor(context, capture) }
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf<CaptureSegmentationEditor.Source?>(null) }
    val initial = remember(editor) { initialOptions(capture) }
    var applied by remember(editor) { mutableStateOf(initial) }
    var localization by remember(editor) { mutableStateOf(initial.localization) }
    var model by remember(editor) { mutableStateOf(initial.model) }
    var fields by remember(editor) { mutableStateOf(initial.fields()) }
    var dirty by remember { mutableStateOf(false) }
    var point by remember { mutableStateOf(capture.segmentationPoint) }
    var preview by remember { mutableStateOf<CaptureSegmentationEditor.Preview?>(null) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf(PreviewImage.NEW) }
    var error by remember { mutableStateOf<String?>(null) }
    var inputError by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }

    fun applyOptions(options: ProcessingOptions) {
        applied = options
        dirty = false
        inputError = null
        shown = PreviewImage.NEW
        preview = null
        loading = true
        attempt++
    }

    fun recalculate() {
        fun number(parameter: Parameter): Float =
            requireNotNull(fields.getValue(parameter).trim().replace(',', '.').toFloatOrNull()) {
                "${parameter.label} : entre une valeur numérique."
            }
        try {
            val defaults = ProcessingOptions()
            val options = ProcessingOptions(
                localization = localization,
                model = model,
                threshold = if (localization == LocalizationMode.IMA) number(Parameter.THRESHOLD) else defaults.threshold,
                factor = if (localization == LocalizationMode.IMA) number(Parameter.FACTOR) else defaults.factor,
                core = if (model.usesPoint) defaults.core else number(Parameter.CORE),
                probe = if (model == SegmentationModel.OPENCV) number(Parameter.PROBE) else defaults.probe,
                wide = if (model in setOf(SegmentationModel.OPENCV, SegmentationModel.HYSTERESIS))
                    number(Parameter.WIDE) else defaults.wide,
                growth = if (model == SegmentationModel.OPENCV) number(Parameter.GROWTH) else defaults.growth,
                samThreshold = if (model.usesPoint) number(Parameter.SAM) else defaults.samThreshold,
            )
            options.validate()
            applyOptions(options)
        } catch (e: IllegalArgumentException) {
            inputError = e.message
        }
    }

    LaunchedEffect(editor) {
        try {
            val opened = editor.open()
            source = opened
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loading = false
            error = e.localizedMessage ?: "Impossible de préparer cette photo."
        } finally {
            withContext(NonCancellable) { editor.close() }
        }
    }

    val selectedPoint = point.takeIf { applied.model.usesPoint }
    val ready = preview?.takeIf { it.options == applied && !loading }
    LaunchedEffect(source, applied, selectedPoint, attempt) {
        if (source == null) return@LaunchedEffect
        loading = true
        preview = null
        error = null
        try {
            preview = editor.preview(applied, selectedPoint)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.localizedMessage ?: "Impossible de calculer le contour."
        } finally {
            loading = false
        }
    }

    Dialog(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Corriger l’analyse") },
                    navigationIcon = {
                        IconButton(onClick = onDismiss, enabled = !saving) {
                            Icon(Icons.Default.Close, contentDescription = "Fermer sans modifier l’analyse")
                        }
                    },
                )
            },
            bottomBar = {
                Surface(shadowElevation = 4.dp) {
                    Button(
                        onClick = {
                            val candidate = ready ?: return@Button
                            saving = true
                            scope.launch {
                                try {
                                    onSave(repository.saveSegmentation(editor, candidate))
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    error = e.localizedMessage ?: "Impossible d’enregistrer le contour."
                                } finally {
                                    saving = false
                                }
                            }
                        },
                        enabled = ready != null && !dirty && !saving,
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    ) {
                        Text(if (saving) "Enregistrement…" else "Valider la correction")
                    }
                }
            },
        ) { padding ->
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                source?.let { opened ->
                    SegmentationPhoto(
                        photo = opened.photo,
                        overlay = when (shown) {
                            PreviewImage.PREVIOUS -> opened.previous
                            PreviewImage.NEW -> ready?.image
                            PreviewImage.PHOTO -> null
                        },
                        point = (ready?.point ?: selectedPoint).takeUnless { shown == PreviewImage.PREVIOUS },
                        region = ready?.region.takeIf { shown == PreviewImage.NEW },
                        editable = applied.model.usesPoint && !dirty && !saving && shown != PreviewImage.PREVIOUS,
                        onPoint = {
                            if (point != it) {
                                preview = null
                                loading = true
                                point = it
                            }
                            shown = PreviewImage.NEW
                        },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PreviewImage.entries.forEach { image ->
                            FilterChip(
                                selected = shown == image,
                                onClick = { shown = image },
                                label = { Text(image.label) },
                                enabled = image != PreviewImage.PREVIOUS || opened.previous != null,
                            )
                        }
                    }
                }
                if (applied.model.usesPoint) {
                    Text("Touchez le grain dans la zone analysée pour guider SAM.")
                    TextButton(enabled = point != null && !saving && !dirty, onClick = {
                        preview = null
                        loading = true
                        point = null
                        shown = PreviewImage.NEW
                    }) { Text("Point suggéré") }
                }
                if (loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (source == null) "Préparation de la photo…" else "Calcul du contour ${applied.model.label}…",
                        style = MaterialTheme.typography.bodySmall)
                }
                if (shown == PreviewImage.PREVIOUS) {
                    capture.analysisResult?.let {
                        if (it.areaMm2 != null && it.maxDimensionMm != null) {
                            Text(String.format(Locale.getDefault(), "Surface %.2f mm²  ·  Diamètre max. %.2f mm",
                                it.areaMm2, it.maxDimensionMm))
                        }
                    }
                } else if (shown == PreviewImage.NEW) ready?.let {
                    Text(String.format(Locale.getDefault(), "Surface %.2f mm²  ·  Diamètre max. %.2f mm", it.area, it.diameter),
                        style = MaterialTheme.typography.titleSmall)
                    it.region?.let { region ->
                        Text("Cadre IMA++ (jaune) · ${region.side} × ${region.side} px",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Text(String.format(Locale.getDefault(), "Calcul %.2f s", it.durationMs / 1000.0),
                        style = MaterialTheme.typography.bodySmall)
                    it.predictionTimes?.let { times ->
                        val encoding = times.encodeMs?.let { ms -> formatMillis(ms) } ?: "en cache"
                        Text(
                            "Chargement ${formatMillis(times.modelLoadMs)} · Encodage $encoding · Masque ${formatMillis(times.decodeMs)}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                val controlsEnabled = source != null && !saving
                AlgorithmSelect("Localisation", localization, LocalizationMode.entries, { it.label }, controlsEnabled) {
                    localization = it
                    dirty = true
                }
                if (localization == LocalizationMode.IMA) {
                    for (parameter in listOf(Parameter.THRESHOLD, Parameter.FACTOR)) {
                        ParameterInput(parameter, fields.getValue(parameter), controlsEnabled) {
                            fields = fields + (parameter to it)
                            dirty = true
                        }
                    }
                }
                AlgorithmSelect("Détourage définitif", model, SegmentationModel.entries, { it.label }, controlsEnabled) {
                    model = it
                    dirty = true
                }
                val parameters = when (model) {
                    SegmentationModel.OPENCV -> listOf(Parameter.CORE, Parameter.PROBE, Parameter.WIDE, Parameter.GROWTH)
                    SegmentationModel.FIXED -> listOf(Parameter.CORE)
                    SegmentationModel.HYSTERESIS -> listOf(Parameter.CORE, Parameter.WIDE)
                    SegmentationModel.SAM -> listOf(Parameter.SAM)
                }
                for (parameter in parameters) {
                    ParameterInput(parameter, fields.getValue(parameter), controlsEnabled) {
                        fields = fields + (parameter to it)
                        dirty = true
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = ::recalculate, enabled = controlsEnabled && !loading) { Text("Recalculer") }
                    TextButton(enabled = controlsEnabled && !loading, onClick = {
                        val defaults = ProcessingOptions()
                        localization = defaults.localization
                        model = defaults.model
                        fields = defaults.fields()
                        point = null
                        applyOptions(defaults)
                    }) { Text("Rétablir les défauts") }
                }
                if (dirty) Text("Recalculez pour appliquer les réglages.", style = MaterialTheme.typography.bodySmall)
                inputError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                error?.let {
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium) {
                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            Text(it, color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodyMedium)
                            if (source != null && !saving && ready == null && !dirty) {
                                TextButton(onClick = { attempt++ }) { Text("Réessayer") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> AlgorithmSelect(
    title: String,
    selected: T,
    choices: List<T>,
    label: (T) -> String,
    enabled: Boolean,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { if (enabled) expanded = it }) {
        OutlinedTextField(
            value = label(selected), onValueChange = {}, readOnly = true, enabled = enabled,
            label = { Text(title) }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.menuAnchor().fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { candidate ->
                DropdownMenuItem(text = { Text(label(candidate)) }, onClick = {
                    expanded = false
                    onSelect(candidate)
                })
            }
        }
    }
}

@Composable
private fun ParameterInput(parameter: Parameter, value: String, enabled: Boolean, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(parameter.label) },
        singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = if (parameter == Parameter.SAM) KeyboardType.Text
        else KeyboardType.Decimal),
    )
}

private fun formatMillis(value: Long) = String.format(Locale.getDefault(), "%.2f s", value / 1000.0)

@Composable
private fun SegmentationPhoto(
    photo: Bitmap,
    overlay: Bitmap?,
    point: SegmentationPoint?,
    region: ImaPlusPlusLocalizationEngine.NativeCrop?,
    editable: Boolean,
    onPoint: (SegmentationPoint) -> Unit,
) {
    var dragPoint by remember { mutableStateOf<SegmentationPoint?>(null) }
    val updatePoint by rememberUpdatedState(onPoint)
    val shown = overlay?.takeIf { dragPoint == null } ?: photo
    val gestures = if (editable) {
        Modifier.pointerInput(photo) {
            detectTapGestures { position ->
                photo.pick(position, size.width.toFloat(), size.height.toFloat())?.let(updatePoint)
            }
        }.pointerInput(photo) {
            detectDragGestures(
                onDragStart = { dragPoint = photo.pick(it, size.width.toFloat(), size.height.toFloat()) },
                onDragEnd = {
                    dragPoint?.let(updatePoint)
                    dragPoint = null
                },
                onDragCancel = { dragPoint = null },
            ) { change, _ ->
                photo.pick(change.position, size.width.toFloat(), size.height.toFloat())?.let { dragPoint = it }
            }
        }
    } else Modifier
    Box(
        modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp).aspectRatio(1f)
            .clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.surfaceVariant).then(gestures),
    ) {
        Image(
            bitmap = remember(shown) { shown.asImageBitmap() },
            contentDescription = if (shown === photo) "Photo du grain" else "Photo et contour calculé",
            contentScale = ContentScale.Fit,
            modifier = Modifier.matchParentSize(),
        )
        Canvas(Modifier.matchParentSize()) {
            val frame = photo.fit(size.width, size.height)
            region?.let {
                val scale = frame.width / photo.width
                drawRect(Color.Yellow, topLeft = Offset(frame.left + it.left * scale, frame.top + it.top * scale),
                    size = androidx.compose.ui.geometry.Size(it.side * scale, it.side * scale),
                    style = Stroke(2.dp.toPx()))
            }
            val marker = dragPoint ?: point ?: return@Canvas
            val center = Offset(frame.left + marker.x * frame.width, frame.top + marker.y * frame.height)
            drawCircle(Color.Black, 10.dp.toPx(), center, style = Stroke(4.dp.toPx()))
            drawCircle(Color(0xFFFFDD37), 10.dp.toPx(), center, style = Stroke(2.dp.toPx()))
            drawCircle(Color(0xFFFFDD37), 2.dp.toPx(), center)
        }
    }
}

private fun Bitmap.fit(width: Float, height: Float): Rect {
    val scale = minOf(width / this.width, height / this.height)
    val w = this.width * scale
    val h = this.height * scale
    return Rect((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
}

private fun Bitmap.pick(position: Offset, width: Float, height: Float): SegmentationPoint? {
    val frame = fit(width, height)
    if (!frame.contains(position) || frame.width <= 0 || frame.height <= 0) return null
    val x = ((position.x - frame.left) / frame.width).coerceIn(0f, .999999f)
    val y = ((position.y - frame.top) / frame.height).coerceIn(0f, .999999f)
    if (getPixel((x * this.width).toInt(), (y * this.height).toInt()) ushr 24 == 0) return null
    return SegmentationPoint(x, y)
}
