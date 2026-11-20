package com.techbysh.phonebuddy.feature.image

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.techbysh.phonebuddy.core.storage.ImageJobEntity
import com.techbysh.phonebuddy.feature.image.plan.IntentPlan
import com.techbysh.phonebuddy.feature.image.plan.PlanAspect
import com.techbysh.phonebuddy.feature.image.plan.PlanQuality
import com.techbysh.phonebuddy.feature.image.plan.PlanStyle

/** One AI-planned session: plan review, then the candidates with their check results. */
@Composable
internal fun StudioCard(
    s: StudioSession,
    jobs: List<ImageJobEntity>,
    loadResult: suspend (String) -> ByteArray?,
    autoCheck: (IntentPlan) -> Boolean,
    /** Only fast on-device models (CFG 1) can run images, so the "Avoid" field has no effect. */
    negativeIgnored: Boolean,
    onPlanChange: (IntentPlan) -> Unit,
    onGenerate: (Boolean) -> Unit,
    onRefine: () -> Unit,
    onVariation: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("“${s.request.take(80)}”", style = MaterialTheme.typography.titleSmall)
            s.planInfo?.let { info ->
                val where = info.tier?.let { " (${it.label})" }.orEmpty()
                Text("Planned by ${info.source}$where in ${info.latencyMs} ms", style = MaterialTheme.typography.labelSmall)
            }
            when (s.state) {
                StudioState.PLANNING -> {
                    Text("Planning…", style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                StudioState.REVIEW -> s.plan?.let { PlanEditor(it, autoCheck(it), negativeIgnored, onPlanChange, onGenerate) }
                else -> Rounds(s, jobs, loadResult)
            }
            s.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary) }
            Row {
                if (s.busy) TextButton(onCancel) { Text("Cancel") }
                if (s.state == StudioState.DONE && s.plan?.constraints?.isNotEmpty() == true) TextButton(onRefine) { Text("Check & refine") }
                if (!s.busy && s.plan != null) TextButton(onVariation) { Text("Variation") }
                if (!s.busy) TextButton(onDismiss) { Text(if (s.state == StudioState.REVIEW) "Discard" else "Close") }
            }
        }
    }
}

@Composable
private fun PlanEditor(plan: IntentPlan, defaultCheck: Boolean, negativeIgnored: Boolean, onChange: (IntentPlan) -> Unit, onGenerate: (Boolean) -> Unit) {
    var check by remember { mutableStateOf(defaultCheck) }
    var constraints by remember { mutableStateOf(plan.constraints.joinToString(", ")) }
    Text("Mode: ${IntentPlan.modeWire(plan.mode)}" + (plan.maskTarget?.let { " · repaint $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(plan.positivePrompt, { onChange(plan.copy(positivePrompt = it)) }, Modifier.fillMaxWidth(), label = { Text("Prompt") }, minLines = 2)
    OutlinedTextField(
        plan.negative, { onChange(plan.copy(negative = it)) }, Modifier.fillMaxWidth(), label = { Text("Avoid") },
        supportingText = if (negativeIgnored) {
            { Text("Fast on-device models ignore this. Describe what you want in the prompt instead.") }
        } else null,
    )
    ChipRow("Style", PlanStyle.entries, plan.style, { it.wire }) { onChange(plan.copy(style = it)) }
    ChipRow("Shape", PlanAspect.entries, plan.aspect, { it.wire }) { onChange(plan.copy(aspect = it)) }
    ChipRow("Quality", PlanQuality.entries, plan.quality, { it.wire }) { onChange(plan.copy(quality = it)) }
    OutlinedTextField(
        constraints,
        {
            constraints = it
            onChange(plan.copy(constraints = it.split(',').map(String::trim).filter(String::isNotEmpty).take(IntentPlan.MAX_CONSTRAINTS)))
        },
        Modifier.fillMaxWidth(), label = { Text("Checks (comma-separated, up to 5)") },
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Check & refine", Modifier.weight(1f))
        Switch(check, { check = it }, enabled = plan.constraints.isNotEmpty())
    }
    Button({ onGenerate(check && plan.constraints.isNotEmpty()) }, enabled = plan.positivePrompt.isNotBlank()) { Text("Generate") }
}

@Composable
private fun <T> ChipRow(label: String, values: List<T>, selected: T, name: (T) -> String, onSelect: (T) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(56.dp))
        values.forEach { v -> FilterChip(v == selected, { onSelect(v) }, label = { Text(name(v)) }) }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun Rounds(s: StudioSession, jobs: List<ImageJobEntity>, loadResult: suspend (String) -> ByteArray?) {
    val stateText = when (s.state) {
        StudioState.GENERATING -> "Generating…"
        StudioState.CHECKING -> "Checking the image" + (s.checkedWith?.let { " with $it" } ?: "") + "…"
        StudioState.DONE -> "Done" + (s.checkedWith?.let { " · checked with $it" } ?: "")
        StudioState.FAILED -> "Failed"
        StudioState.CANCELLED -> "Cancelled"
        else -> ""
    }
    Text(stateText, style = MaterialTheme.typography.bodySmall)
    if (s.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    val best = s.best?.let { b -> jobs.firstOrNull { it.id == b.jobId } }
    best?.resultPath?.let { path -> ResultImage(path, loadResult, Modifier.fillMaxWidth()) }
    if (s.rounds.size > 1 || s.rounds.any { it.verdict != null }) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            s.rounds.forEach { r ->
                val j = jobs.firstOrNull { it.id == r.jobId }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val mod = Modifier.size(84.dp).let {
                        if (r.jobId == s.bestJobId) it.border(BorderStroke(2.dp, MaterialTheme.colorScheme.primary)) else it
                    }
                    j?.resultPath?.let { ResultImage(it, loadResult, mod) } ?: Text(j?.state?.lowercase() ?: "…", style = MaterialTheme.typography.labelSmall)
                    val v = r.verdict
                    Text(
                        if (v == null) r.label.substringBefore(':') else "${v.passed}/${v.constraints.size} checks",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
    s.best?.verdict?.let { v ->
        v.constraints.forEachIndexed { i, c ->
            val a = v.answers.getOrNull(i)
            Text("${if (a == true) "✓" else if (a == false) "✗" else "?"} $c", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ResultImage(path: String, loadResult: suspend (String) -> ByteArray?, modifier: Modifier) {
    val bmp by produceState<ImageBitmap?>(null, path) {
        value = loadResult(path)?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
    }
    bmp?.let { Image(it, "Generated image", modifier) }
}

/** The free-text box that starts a planned session. */
@Composable
internal fun DescribeBox(hasImage: Boolean, enabled: Boolean, onPickImage: () -> Unit, onClearImage: () -> Unit, onPlan: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("Describe the image, or what to change") }, minLines = 2)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onPickImage) { Text(if (hasImage) "Change image" else "Attach image") }
        if (hasImage) TextButton(onClearImage) { Text("Remove") }
        Button({ onPlan(text); text = "" }, enabled = enabled && text.isNotBlank()) { Text("Plan") }
    }
}
