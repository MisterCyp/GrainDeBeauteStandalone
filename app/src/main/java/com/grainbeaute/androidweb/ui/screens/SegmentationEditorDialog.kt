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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.grainbeaute.androidweb.data.CaptureSegmentationEditor
import com.grainbeaute.androidweb.data.LocalRepository
import com.grainbeaute.androidweb.data.SegmentationModel
import com.grainbeaute.androidweb.model.LocalCapture
import com.grainbeaute.androidweb.model.SegmentationPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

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
    var model by remember {
        mutableStateOf(when (capture.analysisResult?.methodUsed) {
            "SAM", "EFFICIENT_SAM" -> SegmentationModel.SAM
            else -> if (capture.status == "error") SegmentationModel.SAM else SegmentationModel.OPENCV
        })
    }
    var point by remember { mutableStateOf(capture.segmentationPoint) }
    var preview by remember { mutableStateOf<CaptureSegmentationEditor.Preview?>(null) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var showOriginal by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var recalculateOpenCv by remember { mutableStateOf(false) }

    LaunchedEffect(editor) {
        try {
            val opened = editor.open()
            point = point ?: opened.automaticPoint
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

    val selectedPoint = point.takeIf { model.usesPoint }
    val ready = preview?.takeIf { it.model == model && it.point == selectedPoint && !loading }
    LaunchedEffect(source, model, selectedPoint, attempt, recalculateOpenCv) {
        val opened = source ?: return@LaunchedEffect
        loading = true
        preview = null
        error = null
        try {
            preview = editor.preview(model, selectedPoint ?: opened.automaticPoint, recalculateOpenCv)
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
                    title = { Text("Corriger le détourage") },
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
                        enabled = ready != null && !ready.alreadySaved && !saving,
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    ) {
                        Text(when {
                            saving -> "Enregistrement…"
                            ready?.alreadySaved == true -> "Détourage déjà enregistré"
                            else -> "Utiliser ce détourage"
                        })
                    }
                }
            },
        ) { padding ->
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentationModel.entries.forEachIndexed { index, candidate ->
                        SegmentedButton(
                            selected = model == candidate,
                            onClick = { model = candidate; showOriginal = false; recalculateOpenCv = false },
                            shape = SegmentedButtonDefaults.itemShape(index, SegmentationModel.entries.size),
                            enabled = source != null && !saving,
                        ) { Text(candidate.label) }
                    }
                }
                Text(
                    if (model.usesPoint) "Touchez le grain ou faites glisser le point jaune."
                    else "OpenCV repère le grain automatiquement. Avec SAM, vous pouvez guider le contour avec un point.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                source?.let { opened ->
                    SegmentationPhoto(
                        photo = opened.photo,
                        overlay = ready?.image?.takeUnless { showOriginal },
                        point = selectedPoint,
                        editable = model.usesPoint && !saving,
                        onPoint = { point = it; showOriginal = false },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = showOriginal,
                            onClick = { showOriginal = !showOriginal },
                            label = { Text("Photo seule") },
                            enabled = ready != null,
                        )
                        if (model.usesPoint) {
                            TextButton(
                                enabled = !saving && point != opened.automaticPoint,
                                onClick = { point = opened.automaticPoint; showOriginal = false },
                            ) { Text("Point suggéré") }
                        }
                    }
                }
                if (loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (source == null) "Préparation de la photo…" else "Calcul du contour ${model.label}…",
                        style = MaterialTheme.typography.bodySmall)
                }
                ready?.let {
                    Text(String.format(Locale.getDefault(), "Surface %.2f mm²  ·  Diamètre max. %.2f mm", it.area, it.diameter),
                        style = MaterialTheme.typography.titleSmall)
                    it.durationMs?.let { ms ->
                        Text(String.format(Locale.getDefault(), "Calcul : %.2f s", ms / 1000.0),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    it.predictionTimes?.let { times ->
                        val encoding = times.encodeMs?.let { ms -> formatMillis(ms) } ?: "en cache"
                        Text(
                            "Chargement ${formatMillis(times.modelLoadMs)} · Encodage $encoding · Masque ${formatMillis(times.decodeMs)}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (it.alreadySaved) {
                        TextButton(onClick = {
                            preview = null
                            showOriginal = false
                            recalculateOpenCv = true
                        }) { Text("Recalculer avec OpenCV") }
                    }
                }
                error?.let {
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium) {
                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            Text(it, color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodyMedium)
                            if (source != null && !saving && ready == null) {
                                TextButton(onClick = { attempt++ }) { Text("Réessayer") }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatMillis(value: Long) = String.format(Locale.getDefault(), "%.2f s", value / 1000.0)

@Composable
private fun SegmentationPhoto(
    photo: Bitmap,
    overlay: Bitmap?,
    point: SegmentationPoint?,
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
            val marker = dragPoint ?: point ?: return@Canvas
            val frame = photo.fit(size.width, size.height)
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
