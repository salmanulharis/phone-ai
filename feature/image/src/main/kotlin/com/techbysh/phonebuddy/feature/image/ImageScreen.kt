package com.techbysh.phonebuddy.feature.image

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.techbysh.phonebuddy.core.gateway.DeviceStateSource
import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.storage.ImageJobEntity
import com.techbysh.phonebuddy.core.storage.SettingsStore
import com.techbysh.phonebuddy.engine.imagelocal.LocalImageSupport
import com.techbysh.phonebuddy.feature.ui.SectionCard
import com.techbysh.phonebuddy.feature.ui.TierBadge
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import javax.inject.Inject

@HiltViewModel
class ImageViewModel @Inject constructor(
    private val service: ImageJobService,
    private val studio: ImageStudio,
    private val settings: SettingsStore,
    device: DeviceStateSource,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    val jobs = service.jobs.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val previews = service.previews
    val models = service.imageModels.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    private val deviceSource = device
    val message = MutableStateFlow<String?>(null)
    val initImage = MutableStateFlow<Bitmap?>(null)

    val sessions = studio.sessions

    fun plan(request: String) = viewModelScope.launch {
        try {
            studio.startPlan(request, initImage.value?.let { png(it) }, null)
            message.value = null
        } catch (e: Exception) {
            message.value = e.message
        }
    }

    fun updatePlan(id: String, plan: com.techbysh.phonebuddy.feature.image.plan.IntentPlan) = studio.updatePlan(id, plan)
    fun autoCheck(plan: com.techbysh.phonebuddy.feature.image.plan.IntentPlan) = studio.autoCheck(plan)
    fun generatePlanned(id: String, check: Boolean) = studio.generate(id, check)
    fun refine(id: String) = studio.refine(id)
    fun variation(id: String) { studio.variation(id) }
    fun cancelSession(id: String) = studio.cancel(id)
    fun dismiss(id: String) = studio.dismiss(id)
    val canEdit get() = service.abilities().edit
    val reports = MutableStateFlow<List<com.techbysh.phonebuddy.core.gateway.EngineReport>>(emptyList())

    fun loadReports() = viewModelScope.launch {
        reports.value = withContext(Dispatchers.IO) { service.serverReports() }
    }

    fun localVerdict(referenceSeconds: Int?) = LocalImageSupport.check(deviceSource.profile.value, referenceSeconds)

    fun pickInit(uri: Uri) = viewModelScope.launch {
        initImage.value = withContext(Dispatchers.IO) { decodeBounded(uri) }
    }

    fun clearInit() { initImage.value = null }

    fun submit(spec: JobSpec, mask: Bitmap?, count: Int, highQuality: Boolean) = viewModelScope.launch {
        try {
            val init = initImage.value?.let { png(it) }
            val maskBytes = mask?.let { png(it) }
            service.submit(
                spec.copy(initImage = init, mask = maskBytes), count, highQuality,
                deferUntilCharging = settings.policy.value.deferImageBatchesUntilCharging,
            )
            message.value = if (count > 1 && settings.policy.value.deferImageBatchesUntilCharging) "Batch queued; it starts when the phone is charging." else null
        } catch (e: Exception) {
            message.value = e.message
        }
    }

    fun cancel(id: String) = viewModelScope.launch { service.cancelQueued(id) }
    fun delete(id: String) = viewModelScope.launch { service.delete(id) }
    fun spec(j: ImageJobEntity) = service.specOf(j)
    suspend fun result(name: String) = service.result(name)

    fun saveToGallery(j: ImageJobEntity) = viewModelScope.launch {
        val bytes = j.resultPath?.let { service.result(it) } ?: return@launch
        withContext(Dispatchers.IO) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "phone_ai_${j.id.take(8)}.png")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Phone AI")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext
            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        }
        message.value = "Saved to Pictures/Phone AI"
    }

    private fun decodeBounded(uri: Uri): Bitmap {
        val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: error("Cannot read image")
        val scale = 1024f / maxOf(raw.width, raw.height)
        val b = if (scale < 1f) Bitmap.createScaledBitmap(raw, (raw.width * scale).toInt(), (raw.height * scale).toInt(), true) else raw
        // Diffusion models need dimensions divisible by 8.
        return Bitmap.createBitmap(b, 0, 0, b.width / 8 * 8, b.height / 8 * 8)
    }

    private fun png(b: Bitmap) = ByteArrayOutputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageScreen(vm: ImageViewModel = hiltViewModel()) {
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val previews by vm.previews.collectAsStateWithLifecycle()
    val models by vm.models.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val init by vm.initImage.collectAsStateWithLifecycle()
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    val reports by vm.reports.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(models) { vm.loadReports() }
    val onDeviceOnly = models.isNotEmpty() && models.all { it.model.tier == Tier.ON_DEVICE }

    var mode by remember { mutableStateOf(ImageMode.TXT2IMG) }
    var prompt by remember { mutableStateOf("") }
    var negative by remember { mutableStateOf("blurry, low quality") }
    var size by remember { mutableStateOf(512) }
    var steps by remember { mutableStateOf(20f) }
    var seed by remember { mutableStateOf("") }
    var strength by remember { mutableStateOf(0.6f) }
    var count by remember { mutableStateOf(1f) }
    var hq by remember { mutableStateOf(false) }
    val strokes = remember { mutableStateListOf<List<Offset>>() }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { it?.let(vm::pickInit) }

    Scaffold(topBar = { TopAppBar(title = { Text("Images") }) }) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad)) {
            item {
                SectionCard("Where images run") {
                    val local = models.filter { it.model.tier == Tier.ON_DEVICE }
                    if (local.isNotEmpty()) Text(vm.localVerdict(REFERENCE_SECONDS).summary, style = MaterialTheme.typography.bodySmall)
                    Text(
                        if (models.isEmpty()) "No image model yet: download SDXS on the Models tab (683 MB, works offline), or add a ComfyUI server in Settings → Providers."
                        else "Available: " + models.joinToString { "${it.model.displayName} (${it.model.tier.label})" },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    reports.forEach { r ->
                        Text("Server ${r.title}", style = MaterialTheme.typography.labelLarge)
                        r.lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                    if (onDeviceOnly) {
                        Text("On-device models use fixed fast settings (steps are chosen automatically).", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item {
                SectionCard("Describe it (AI plans the settings)") {
                    DescribeBox(
                        hasImage = init != null, enabled = models.isNotEmpty(),
                        onPickImage = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        onClearImage = { vm.clearInit(); strokes.clear() },
                        onPlan = vm::plan,
                    )
                    init?.let { Image(it.asImageBitmap(), "Attached image", Modifier.size(96.dp)) }
                }
            }
            items(sessions.values.reversed(), key = { "studio-" + it.id }) { s ->
                StudioCard(
                    s, jobs, vm::result, vm::autoCheck,
                    negativeIgnored = onDeviceOnly,
                    onPlanChange = { vm.updatePlan(s.id, it) },
                    onGenerate = { vm.generatePlanned(s.id, it) },
                    onRefine = { vm.refine(s.id) },
                    onVariation = { vm.variation(s.id) },
                    onCancel = { vm.cancelSession(s.id) },
                    onDismiss = { vm.dismiss(s.id) },
                )
            }
            item {
                SectionCard("New image (manual)") {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        ImageMode.entries.filter { it != ImageMode.EDIT || vm.canEdit }.forEach { m ->
                            FilterChip(mode == m, { mode = m }, label = { Text(m.name.lowercase().replace("txt2img", "text").replace("img2img", "image")) })
                        }
                    }
                    if (mode != ImageMode.UPSCALE) {
                        OutlinedTextField(prompt, { prompt = it }, Modifier.fillMaxWidth(), label = { Text("Prompt") }, minLines = 2)
                        OutlinedTextField(negative, { negative = it }, Modifier.fillMaxWidth(), label = { Text("Negative prompt") })
                    }
                    if (mode != ImageMode.TXT2IMG) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text(if (init == null) "Choose image" else "Change image") }
                            if (init != null) TextButton({ vm.clearInit(); strokes.clear() }) { Text("Clear") }
                            if (mode == ImageMode.INPAINT && strokes.isNotEmpty()) TextButton({ strokes.clear() }) { Text("Clear mask") }
                        }
                        init?.let { bmp ->
                            if (mode == ImageMode.INPAINT) Text("Paint over the area to replace.", style = MaterialTheme.typography.bodySmall)
                            MaskPainter(bmp.asImageBitmap(), strokes, enabled = mode == ImageMode.INPAINT) { canvasSize = it }
                        }
                    }
                    if (mode == ImageMode.TXT2IMG) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(512, 768, 1024).forEach { s -> FilterChip(size == s, { size = s }, label = { Text("${s}px") }) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) { Text("High quality (prefer remote)"); Switch(hq, { hq = it }, Modifier.padding(start = 8.dp)) }
                    }
                    if (mode != ImageMode.UPSCALE) {
                        Text("Steps: ${steps.toInt()}")
                        Slider(steps, { steps = it }, valueRange = 4f..60f)
                    }
                    if (mode == ImageMode.IMG2IMG) {
                        Text("Strength: ${"%.2f".format(strength)}")
                        Slider(strength, { strength = it }, valueRange = 0.1f..1f)
                    }
                    Text("Batch: ${count.toInt()}")
                    Slider(count, { count = it }, valueRange = 1f..4f, steps = 2)
                    OutlinedTextField(seed, { seed = it.filter(Char::isDigit).take(15) }, label = { Text("Seed (empty = random)") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    Button(
                        onClick = {
                            val (w, h) = init?.let { it.width to it.height } ?: (size to size)
                            val mask = if (mode == ImageMode.INPAINT && init != null) renderMask(init!!, strokes, canvasSize) else null
                            vm.submit(
                                JobSpec(
                                    mode = mode, prompt = prompt, negative = negative, width = w, height = h, steps = steps.toInt(),
                                    seed = seed.toLongOrNull() ?: -1, strength = strength,
                                ),
                                mask, count.toInt(), hq,
                            )
                        },
                        enabled = models.isNotEmpty() && (mode == ImageMode.UPSCALE || prompt.isNotBlank()) && (mode == ImageMode.TXT2IMG || init != null) &&
                            (mode != ImageMode.INPAINT || strokes.isNotEmpty()),
                    ) { Text("Generate") }
                    message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            }
            items(jobs, key = { it.id }) { j ->
                JobCard(j, previews[j.id], vm) { s ->
                    mode = s.mode; prompt = s.prompt; negative = s.negative; steps = s.steps.toFloat()
                    seed = (j.seed ?: s.seed).takeIf { it >= 0 }?.toString().orEmpty()
                    if (s.width == s.height && s.width in listOf(512, 768, 1024)) size = s.width
                }
            }
        }
    }
}

@Composable
private fun JobCard(j: ImageJobEntity, preview: ByteArray?, vm: ImageViewModel, onReuse: (JobSpec) -> Unit) {
    val spec = remember(j.specJson) { vm.spec(j) }
    val result by produceState<ImageBitmap?>(null, j.resultPath) {
        value = j.resultPath?.let { vm.result(it) }?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
    }
    val previewBmp = remember(preview) { preview?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${spec.mode.name.lowercase()} · ${spec.prompt.take(40)}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                j.tier?.let { TierBadge(runCatching { Tier.valueOf(it) }.getOrNull(), j.backend?.lowercase() ?: "") }
            }
            (result ?: previewBmp)?.let { Image(it, "Generated image", Modifier.fillMaxWidth().aspectRatio(spec.width.toFloat() / spec.height)) }
            when (j.state) {
                ImageJobService.STATE_RUNNING -> {
                    LinearProgressIndicator(progress = { if (j.totalSteps > 0) j.step / j.totalSteps.toFloat() else 0f }, modifier = Modifier.fillMaxWidth())
                    Text("Step ${j.step}/${j.totalSteps}", style = MaterialTheme.typography.labelSmall)
                }
                ImageJobService.STATE_QUEUED -> Text("Queued", style = MaterialTheme.typography.labelSmall)
                ImageJobService.STATE_WAITING_CHARGER -> Text("Waiting for charger", style = MaterialTheme.typography.labelSmall)
                ImageJobService.STATE_FAILED -> Text("Failed: ${j.error}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                ImageJobService.STATE_DONE -> Text("Seed ${j.seed} · ${(j.durationMs ?: 0) / 1000}s", style = MaterialTheme.typography.labelSmall)
                else -> Text(j.state.lowercase(), style = MaterialTheme.typography.labelSmall)
            }
            Row {
                if (j.state in setOf(ImageJobService.STATE_RUNNING, ImageJobService.STATE_QUEUED, ImageJobService.STATE_WAITING_CHARGER)) {
                    TextButton({ vm.cancel(j.id) }) { Text("Cancel") }
                } else {
                    TextButton({ onReuse(spec) }) { Text("Reuse settings") }
                    if (j.resultPath != null) TextButton({ vm.saveToGallery(j) }) { Text("Save") }
                    TextButton({ vm.delete(j.id) }) { Text("Delete") }
                }
            }
        }
    }
}

/** Shows [image] and, when [enabled], records brush strokes (in view coordinates) for an inpaint mask. */
@Composable
private fun MaskPainter(image: ImageBitmap, strokes: MutableList<List<Offset>>, enabled: Boolean, onSize: (IntSize) -> Unit) {
    Box(Modifier.fillMaxWidth().aspectRatio(image.width.toFloat() / image.height)) {
        Image(image, "Input image", Modifier.fillMaxSize())
        androidx.compose.foundation.Canvas(
            Modifier.fillMaxSize().onSizeChanged(onSize).then(
                if (enabled) Modifier.pointerInput(Unit) {
                    var current = mutableListOf<Offset>()
                    detectDragGestures(
                        onDragStart = { current = mutableListOf(it); strokes.add(current.toList()) },
                        onDrag = { change, _ ->
                            current.add(change.position)
                            strokes[strokes.lastIndex] = current.toList()
                        },
                    )
                } else Modifier,
            ),
        ) {
            strokes.forEach { s ->
                for (i in 1 until s.size) drawLine(Color.White.copy(alpha = 0.6f), s[i - 1], s[i], strokeWidth = BRUSH_DP.dp.toPx(), cap = StrokeCap.Round)
            }
        }
    }
}

private const val BRUSH_DP = 28

/** Measured SDXS time on the reference phone (Galaxy M31, docs/IMAGE_PLAN.md §7). */
private const val REFERENCE_SECONDS = 41

/** Rasterises strokes to a black/white mask at the image's resolution (white = repaint). */
private fun renderMask(image: Bitmap, strokes: List<List<Offset>>, view: IntSize): Bitmap {
    val mask = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
    val c = Canvas(mask)
    c.drawColor(android.graphics.Color.BLACK)
    if (view.width == 0) return mask
    val sx = image.width / view.width.toFloat()
    val sy = image.height / view.height.toFloat()
    val density = android.content.res.Resources.getSystem().displayMetrics.density
    val p = Paint().apply {
        color = android.graphics.Color.WHITE; strokeWidth = BRUSH_DP * density * sx; strokeCap = Paint.Cap.ROUND; isAntiAlias = true
        style = Paint.Style.STROKE
    }
    strokes.forEach { s -> for (i in 1 until s.size) c.drawLine(s[i - 1].x * sx, s[i - 1].y * sy, s[i].x * sx, s[i].y * sy, p) }
    return mask
}
