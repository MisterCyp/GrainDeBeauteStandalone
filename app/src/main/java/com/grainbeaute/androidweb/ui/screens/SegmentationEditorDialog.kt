package com.grainbeaute.androidweb.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.grainbeaute.androidweb.data.CaptureSegmentationEditor
import com.grainbeaute.androidweb.data.LocalRepository
import com.grainbeaute.androidweb.data.ProcessingOptions
import com.grainbeaute.androidweb.data.SegmentationModel
import com.grainbeaute.androidweb.model.LocalCapture
import com.grainbeaute.androidweb.model.SegmentationPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private enum class EditMode(val label: String) {
    NAVIGATE("Déplacer / zoomer"), INDICATE("Indiquer le grain"), ADD("Ajouter"), REMOVE("Retirer")
}

private enum class PreviewImage(val label: String) {
    NEW("Correction"), PREVIOUS("Avant"), PHOTO("Photo")
}

private fun initialOptions(capture: LocalCapture): ProcessingOptions {
    val persisted = runCatching {
        val metadata = JsonParser.parseString(capture.processingMetadata ?: "{}").asJsonObject
        Gson().fromJson(metadata.get("options"), ProcessingOptions::class.java).also { it.validate() }
    }.getOrNull()
    return (persisted ?: ProcessingOptions()).copy(
        model = SegmentationModel.IMA,
        threshold = capture.automaticThreshold ?: ProcessingOptions.DEFAULT_THRESHOLD,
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
    var options by remember { mutableStateOf(initialOptions(capture)) }
    var point by remember { mutableStateOf(capture.segmentationPoint) }
    var preview by remember { mutableStateOf<CaptureSegmentationEditor.Preview?>(null) }
    var shown by remember { mutableStateOf(PreviewImage.NEW) }
    var editMode by remember { mutableStateOf(EditMode.NAVIGATE) }
    var brushSize by remember { mutableFloatStateOf(18f) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var generation by remember { mutableIntStateOf(0) }

    LaunchedEffect(editor) {
        try {
            source = editor.open()
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.localizedMessage ?: "Impossible de préparer cette photo."
            loading = false
        } finally {
            withContext(NonCancellable) { editor.close() }
        }
    }

    LaunchedEffect(source, options, point, generation) {
        if (source == null) return@LaunchedEffect
        loading = true
        error = null
        try {
            preview = editor.preview(options, point.takeIf { options.model == SegmentationModel.IMA })
            shown = PreviewImage.NEW
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.localizedMessage ?: "Impossible de calculer le contour."
        } finally {
            loading = false
        }
    }

    fun runManual(action: suspend () -> CaptureSegmentationEditor.Preview) {
        loading = true
        error = null
        scope.launch {
            try {
                preview = action()
                shown = PreviewImage.NEW
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.localizedMessage ?: "Impossible de modifier le masque."
            } finally {
                loading = false
            }
        }
    }

    Dialog(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Corriger le détourage") },
                    navigationIcon = {
                        IconButton(onClick = onDismiss, enabled = !saving) {
                            Icon(Icons.Default.Close, contentDescription = "Annuler la correction")
                        }
                    },
                )
            },
            bottomBar = {
                Surface(shadowElevation = 4.dp) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onDismiss, enabled = !saving, modifier = Modifier.weight(1f)) {
                            Text("Annuler")
                        }
                        Button(
                            onClick = {
                                val candidate = preview ?: return@Button
                                saving = true
                                scope.launch {
                                    try {
                                        onSave(repository.saveSegmentation(editor, candidate))
                                    } catch (e: Exception) {
                                        error = e.localizedMessage ?: "Impossible d’enregistrer la correction."
                                    } finally {
                                        saving = false
                                    }
                                }
                            },
                            enabled = preview != null && !loading && !saving && (preview?.area ?: 0.0) > 0.0,
                            modifier = Modifier.weight(1f),
                        ) { Text(if (saving) "Enregistrement…" else "Valider") }
                    }
                }
            },
        ) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                source?.let { opened ->
                    EditableSegmentationPhoto(
                        photo = opened.photo,
                        overlay = when (shown) {
                            PreviewImage.NEW -> preview?.image
                            PreviewImage.PREVIOUS -> opened.previous
                            PreviewImage.PHOTO -> null
                        },
                        point = point.takeIf { shown == PreviewImage.NEW },
                        mode = editMode,
                        enabled = !loading && !saving && shown == PreviewImage.NEW,
                        onPoint = {
                            point = it
                            options = options.copy(model = SegmentationModel.IMA)
                            editMode = EditMode.NAVIGATE
                        },
                        onStroke = { points ->
                            if (options.model != SegmentationModel.MANUAL) {
                                options = options.copy(model = SegmentationModel.MANUAL)
                            }
                            runManual { editor.brush(points, brushSize, editMode == EditMode.ADD, options) }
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

                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                preview?.let {
                    Text(
                        String.format(Locale.getDefault(), "Surface %.2f mm²  ·  Diamètre max. %.2f mm", it.area, it.diameter),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    it.thresholdUsed?.takeIf { used -> used != options.threshold }?.let { used ->
                        Text("Point retrouvé au seuil ${formatThreshold(used)}.", style = MaterialTheme.typography.bodySmall)
                    }
                }

                Text("Méthode", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SegmentationModel.entries.forEach { candidate ->
                        FilterChip(
                            selected = options.model == candidate,
                            onClick = {
                                options = options.copy(model = candidate)
                                editMode = if (candidate == SegmentationModel.MANUAL) EditMode.ADD else EditMode.NAVIGATE
                            },
                            label = { Text(candidate.label) },
                        )
                    }
                }

                if (options.model == SegmentationModel.IMA) {
                    Text("Contour plus large", style = MaterialTheme.typography.bodySmall)
                    Slider(
                        value = options.threshold,
                        onValueChange = { options = options.copy(threshold = it) },
                        valueRange = ProcessingOptions.MIN_THRESHOLD..ProcessingOptions.MAX_THRESHOLD,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Large", style = MaterialTheme.typography.labelSmall)
                        Text("Seuil ${formatThreshold(options.threshold)}", style = MaterialTheme.typography.labelSmall)
                        Text("Serré", style = MaterialTheme.typography.labelSmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { editMode = EditMode.INDICATE }) { Text("Indiquer le grain") }
                        TextButton(onClick = {
                            point = null
                            options = options.copy(threshold = ProcessingOptions.DEFAULT_THRESHOLD)
                        }) { Text("Valeur par défaut") }
                    }
                    if (editMode == EditMode.INDICATE) {
                        Text("Touchez directement le grain dans l’image.", color = MaterialTheme.colorScheme.primary)
                    }
                }

                if (options.model == SegmentationModel.OPENCV) {
                    OpenCvControls(options) { options = it }
                }

                Text("Retouche manuelle", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditMode.entries.filter { it != EditMode.INDICATE }.forEach { mode ->
                        FilterChip(selected = editMode == mode, onClick = { editMode = mode }, label = { Text(mode.label) })
                    }
                }
                Text("Taille du pinceau : ${brushSize.toInt()} px", style = MaterialTheme.typography.bodySmall)
                Slider(value = brushSize, onValueChange = { brushSize = it }, valueRange = 2f..80f)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { runManual { editor.undo(options) } }) { Text("Annuler trait") }
                    OutlinedButton(onClick = { runManual { editor.redo(options) } }) { Text("Rétablir") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        options = ProcessingOptions()
                        point = null
                        editMode = EditMode.NAVIGATE
                        generation++
                    }) { Text("Restaurer l’automatique") }
                    TextButton(onClick = {
                        options = options.copy(model = SegmentationModel.MANUAL)
                        editMode = EditMode.ADD
                        runManual { editor.beginManual(true, options) }
                    }) { Text("Masque vide") }
                }

                error?.let {
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium) {
                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            Text(it, color = MaterialTheme.colorScheme.onErrorContainer)
                            TextButton(onClick = { generation++ }) { Text("Réessayer") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OpenCvControls(options: ProcessingOptions, onChange: (ProcessingOptions) -> Unit) {
    var core by remember(options.core) { mutableStateOf(options.core.toString()) }
    var probe by remember(options.probe) { mutableStateOf(options.probe.toString()) }
    var wide by remember(options.wide) { mutableStateOf(options.wide.toString()) }
    var growth by remember(options.growth) { mutableStateOf(options.growth.toString()) }
    Text("Réglages OpenCV existants", style = MaterialTheme.typography.bodySmall)
    listOf("Seuil cœur" to core, "Seuil comparaison" to probe, "Seuil large" to wide, "Croissance" to growth)
        .forEachIndexed { index, (label, value) ->
            OutlinedTextField(
                value = value,
                onValueChange = { changed ->
                    when (index) { 0 -> core = changed; 1 -> probe = changed; 2 -> wide = changed; else -> growth = changed }
                },
                label = { Text(label) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    Button(onClick = {
        fun String.number(fallback: Float) = replace(',', '.').toFloatOrNull() ?: fallback
        val candidate = options.copy(
            core = core.number(options.core), probe = probe.number(options.probe),
            wide = wide.number(options.wide), growth = growth.number(options.growth),
        )
        runCatching { candidate.validate() }.onSuccess { onChange(candidate) }
    }) { Text("Appliquer OpenCV") }
}

@Composable
private fun EditableSegmentationPhoto(
    photo: Bitmap,
    overlay: Bitmap?,
    point: SegmentationPoint?,
    mode: EditMode,
    enabled: Boolean,
    onPoint: (SegmentationPoint) -> Unit,
    onStroke: (List<SegmentationPoint>) -> Unit,
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var translation by remember { mutableStateOf(Offset.Zero) }
    val shown = overlay ?: photo

    fun normalized(position: Offset, width: Float, height: Float): SegmentationPoint? {
        if (width <= 0f || height <= 0f) return null
        val center = Offset(width / 2f, height / 2f)
        val source = Offset(
            (position.x - center.x - translation.x) / scale + center.x,
            (position.y - center.y - translation.y) / scale + center.y,
        )
        if (source.x !in 0f..width || source.y !in 0f..height) return null
        return SegmentationPoint((source.x / width).coerceIn(0f, .999999f), (source.y / height).coerceIn(0f, .999999f))
    }

    val gestures = when {
        !enabled -> Modifier
        mode == EditMode.NAVIGATE -> Modifier.pointerInput(Unit) {
            detectTransformGestures { _, pan, zoom, _ ->
                scale = (scale * zoom).coerceIn(1f, 5f)
                translation += pan
            }
        }
        mode == EditMode.INDICATE -> Modifier.pointerInput(scale, translation) {
            detectTapGestures { normalized(it, size.width.toFloat(), size.height.toFloat())?.let(onPoint) }
        }
        else -> Modifier.pointerInput(mode, scale, translation) {
            val points = mutableListOf<SegmentationPoint>()
            detectDragGestures(
                onDragStart = { points.clear(); normalized(it, size.width.toFloat(), size.height.toFloat())?.let(points::add) },
                onDragEnd = { if (points.isNotEmpty()) onStroke(points.toList()) },
                onDragCancel = { points.clear() },
            ) { change, _ ->
                normalized(change.position, size.width.toFloat(), size.height.toFloat())?.let(points::add)
                change.consume()
            }
        }
    }

    Box(
        Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant).then(gestures),
    ) {
        Image(
            bitmap = remember(shown) { shown.asImageBitmap() },
            contentDescription = "Photo et contour du grain",
            contentScale = ContentScale.Fit,
            modifier = Modifier.matchParentSize().graphicsLayer {
                scaleX = scale; scaleY = scale
                translationX = translation.x; translationY = translation.y
            },
        )
        point?.let { marker ->
            Canvas(Modifier.matchParentSize()) {
                val center = Offset(
                    (marker.x * size.width - size.width / 2f) * scale + size.width / 2f + translation.x,
                    (marker.y * size.height - size.height / 2f) * scale + size.height / 2f + translation.y,
                )
                drawCircle(Color.Black, 10.dp.toPx(), center, style = Stroke(4.dp.toPx()))
                drawCircle(Color(0xFFFFDD37), 10.dp.toPx(), center, style = Stroke(2.dp.toPx()))
            }
        }
    }
}

private fun formatThreshold(value: Float) = String.format(Locale.getDefault(), "%.3f", value)
