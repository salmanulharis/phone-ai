package com.techbysh.phonebuddy.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.feature.ui.KeyValue
import com.techbysh.phonebuddy.feature.ui.SectionCard
import com.techbysh.phonebuddy.feature.ui.formatBytes
import com.techbysh.phonebuddy.feature.ui.formatRate
import kotlinx.coroutines.launch
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: SettingsViewModel = hiltViewModel()) {
    val message by vm.message.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<ProviderDraft?>(null) }
    Scaffold(topBar = { TopAppBar(title = { Text("Settings") }) }) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad)) {
            message?.let { item { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.primary) } }
            item { PerformancePanel(vm) }
            item { ProvidersSection(vm) { editing = it } }
            item { PolicySection(vm) }
            item { EmbeddingSection(vm) }
            item { CatalogSection(vm) }
        }
    }
    editing?.let { d -> ProviderDialog(d, vm, onDismiss = { editing = null }) }
}

@Composable
private fun PerformancePanel(vm: SettingsViewModel) {
    val state by vm.device.collectAsStateWithLifecycle()
    val profile by vm.profile.collectAsStateWithLifecycle()
    val probing by vm.probing.collectAsStateWithLifecycle()
    val loaded by vm.loaded.collectAsStateWithLifecycle()
    val last by vm.lastRun.collectAsStateWithLifecycle()
    SectionCard("Performance") {
        profile?.let { p ->
            KeyValue("Device", "${p.manufacturer} ${p.model} · Android API ${p.sdkInt}")
            KeyValue("SoC", "${p.socModel} (${p.socManufacturer}) · ${p.cpuCores} cores")
            KeyValue("RAM / tier", "${formatBytes(p.totalRamBytes)} · ${p.deviceTier.name.lowercase()}")
            // Driver strings are long ("Mali-G72 r0p1 | OpenCL 3.0 v1.r38p1-…"); show device + API version.
            KeyValue("GPU (OpenCL)", if (p.openClWorks) p.openClDevice?.split(" | ")?.let { parts ->
                listOfNotNull(parts.firstOrNull(), parts.getOrNull(1)?.split(' ')?.take(2)?.joinToString(" ")).joinToString(" · ")
            } ?: "works" else "not usable")
            KeyValue("Vulkan / GLES", "${p.vulkanLevel?.let { "level $it" } ?: "none"} / ${p.glesVersion}")
            KeyValue("NPU", p.npuVendor ?: "none detected")
            KeyValue("CPU benchmark", String.format(Locale.US, "%.1f GFLOPS (fp32 matmul)", p.cpuGflops))
        } ?: Text(if (probing) "Probing hardware (≈5 s)…" else "Not probed yet")
        KeyValue("Thermal", "${state.thermal.name.lowercase()} · headroom ${if (state.thermalHeadroom.isNaN()) "n/a" else String.format(Locale.US, "%.2f", state.thermalHeadroom)}")
        KeyValue("Battery", "${state.batteryPercent}%${if (state.charging) " (charging)" else ""} · ${state.batteryTempC?.let { "$it °C" } ?: "–"}")
        KeyValue("Drain while open", state.drainPercentPerHour?.let { String.format(Locale.US, "%.1f %%/h", it) } ?: "measuring…")
        KeyValue("Free RAM", formatBytes(state.availableRamBytes) + if (state.lowMemory) " (low!)" else "")
        KeyValue("Network", state.network.name.lowercase() + if (state.vpn) " · VPN" else "")
        loaded?.let { l ->
            KeyValue("Resident model", l.modelId)
            l.status?.let { s ->
                KeyValue("Backend", "requested ${s.requestedBackend.name.lowercase()} → actual ${s.actualBackend.name.lowercase()}")
                KeyValue("Model memory (PSS Δ)", formatBytes(s.memoryBytes))
                s.note?.let { KeyValue("Note", it) }
            }
        } ?: KeyValue("Resident model", "none")
        last?.let { r ->
            KeyValue("Last answer", "${r.model.displayName} · ${r.status.actualBackend.name.lowercase()} · ${r.model.tier.label}")
            KeyValue("Speed", "${formatRate(r.usage.tokensPerSecond)} · TTFT ${r.usage.timeToFirstTokenMs ?: "–"} ms")
            KeyValue("Tokens", "${r.usage.promptTokens ?: "–"} in / ${r.usage.completionTokens ?: "–"} out")
        }
        OutlinedButton(vm::reprobe, enabled = !probing) { Text("Re-run hardware probe") }
    }
}

@Composable
private fun ProvidersSection(vm: SettingsViewModel, onEdit: (ProviderDraft) -> Unit) {
    val providers by vm.providers.collectAsStateWithLifecycle()
    val health by vm.health.collectAsStateWithLifecycle()
    val candidates by vm.candidates.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var presetMenu by remember { mutableStateOf(false) }
    SectionCard("Providers") {
        providers.forEach { p ->
            val h = health[p.id]
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Circle, h?.health?.name,
                    tint = when (h?.health) { Health.OK -> Color(0xFF2E7D32); Health.DEGRADED -> Color(0xFFF9A825); Health.DOWN -> Color(0xFFC62828); else -> Color.Gray },
                    modifier = Modifier.padding(end = 8.dp).padding(2.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text("${p.name} · ${p.tier.label}", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        listOfNotNull(
                            p.baseUrl.ifEmpty { null },
                            "${candidates.count { it.model.providerId == p.id }} models",
                            h?.latencyMs?.let { "$it ms" },
                            h?.message?.takeIf { h.health == Health.DOWN },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(p.enabled, { vm.setEnabled(p, it) })
                if (!p.kind.local) TextButton({ scope.launch { onEdit(vm.draftFor(p)) } }) { Text("Edit") }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column {
                Button({ presetMenu = true }) { Text("Add provider") }
                DropdownMenu(presetMenu, { presetMenu = false }) {
                    ProviderDraft.presets.forEach { (label, d) -> DropdownMenuItem(text = { Text(label) }, onClick = { presetMenu = false; onEdit(d) }) }
                    DropdownMenuItem(text = { Text("Custom") }, onClick = { presetMenu = false; onEdit(ProviderDraft()) })
                }
            }
            OutlinedButton(vm::refresh) { Text("Check all") }
        }
    }
}

@Composable
private fun PolicySection(vm: SettingsViewModel) {
    val p by vm.policy.collectAsStateWithLifecycle()
    var cap by remember(p.cloudCostCapCents) { mutableStateOf(p.cloudCostCapCents?.let { (it / 100.0).toString() }.orEmpty()) }
    SectionCard("Routing & privacy") {
        Toggle("Privacy lock everywhere", "Never send any conversation to cloud providers.", p.privacyLockAll) { v -> vm.updatePolicy { it.copy(privacyLockAll = v) } }
        Toggle("Offline mode", "Only on-device models.", p.offlineOnly) { v -> vm.updatePolicy { it.copy(offlineOnly = v) } }
        Toggle("Allow large resident models", "Let a model use more than 30% of RAM (risk of the app being killed).", p.allowLargeResidentModels) { v ->
            vm.updatePolicy { it.copy(allowLargeResidentModels = v) }
        }
        Toggle("Wi-Fi only downloads", "Model downloads wait for an unmetered network.", p.wifiOnlyDownloads) { v -> vm.updatePolicy { it.copy(wifiOnlyDownloads = v) } }
        Toggle("Image batches wait for charger", "Batches of 2+ images start only while charging.", p.deferImageBatchesUntilCharging) { v ->
            vm.updatePolicy { it.copy(deferImageBatchesUntilCharging = v) }
        }
        Toggle(
            "Chat content filter",
            "Tell chat models to decline sexually explicit content. Cloud providers apply their own rules too. Requests involving minors are always refused.",
            p.chatAdultFilter,
        ) { v -> vm.updatePolicy { it.copy(chatAdultFilter = v) } }
        Toggle("Image content filter", "Refuse image prompts with explicit sexual content. Requests involving minors are always refused.", p.nsfwFilter) { v ->
            vm.updatePolicy { it.copy(nsfwFilter = v) }
        }
        Toggle(
            "Check & refine AI-planned images",
            "A vision model checks each planned image against its plan (2+ checks) and retries up to 2 times on the phone, 3 on a PC. Slow on phones.",
            p.autoCheckImages,
        ) { v -> vm.updatePolicy { it.copy(autoCheckImages = v) } }
        Toggle("Share anonymous diagnostics", "Stored as your preference only: this build contains no telemetry and sends nothing.", p.telemetryOptIn) { v ->
            vm.updatePolicy { it.copy(telemetryOptIn = v) }
        }
        Text("Cloud spend this month: $${String.format(Locale.US, "%.2f", p.spentThisMonthCents / 100.0)} (from provider prices you enter)", style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(cap, { cap = it.filter { c -> c.isDigit() || c == '.' } }, Modifier.weight(1f), label = { Text("Monthly cloud cap (USD, empty = none)") }, singleLine = true)
            OutlinedButton({ vm.updatePolicy { it.copy(cloudCostCapCents = cap.toDoubleOrNull()?.let { d -> (d * 100).toInt() }) } }) { Text("Set") }
        }
    }
}

@Composable
private fun EmbeddingSection(vm: SettingsViewModel) {
    val current by vm.embedder.collectAsStateWithLifecycle()
    val options by vm.embedderOptions.collectAsStateWithLifecycle()
    SectionCard("Knowledge embeddings") {
        if (options.isEmpty()) Text("Install an embedding model on the Models tab.", style = MaterialTheme.typography.bodySmall)
        options.forEach { (choice, label) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(current == choice, { vm.chooseEmbedder(choice) }, label = { Text(label) })
            }
        }
    }
}

@Composable
private fun CatalogSection(vm: SettingsViewModel) {
    val url by vm.catalogUrl.collectAsStateWithLifecycle()
    SectionCard("Model catalog") {
        Text("Optional HTTPS URL of an updated catalog JSON. Entries are validated; files are still SHA-256-checked.", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(url, { vm.catalogUrl.value = it }, Modifier.fillMaxWidth(), label = { Text("Catalog URL") }, singleLine = true)
        OutlinedButton(vm::saveCatalogUrl) { Text("Save & refresh") }
    }
}

@Composable
private fun Toggle(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    // The whole row toggles (bigger touch target; read as one switch by TalkBack).
    Row(Modifier.toggleable(checked, role = Role.Switch, onValueChange = onChange), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
private fun ProviderDialog(initial: ProviderDraft, vm: SettingsViewModel, onDismiss: () -> Unit) {
    var d by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.id == null) "Add provider" else "Edit provider") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(d.kind == ProviderKind.OPENAI_COMPATIBLE, { d = d.copy(kind = ProviderKind.OPENAI_COMPATIBLE) }, label = { Text("OpenAI-compatible") })
                    FilterChip(d.kind == ProviderKind.COMFYUI, { d = d.copy(kind = ProviderKind.COMFYUI) }, label = { Text("ComfyUI") })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(d.tier == Tier.PERSONAL, { d = d.copy(tier = Tier.PERSONAL) }, label = { Text("My computer") })
                    FilterChip(d.tier == Tier.CLOUD, { d = d.copy(tier = Tier.CLOUD) }, label = { Text("Cloud") })
                }
                OutlinedTextField(d.name, { d = d.copy(name = it) }, label = { Text("Name") }, singleLine = true)
                OutlinedTextField(d.baseUrl, { d = d.copy(baseUrl = it) }, label = { Text(if (d.kind == ProviderKind.COMFYUI) "Server URL" else "API base URL (…/v1)") }, singleLine = true)
                OutlinedTextField(
                    d.apiKey, { d = d.copy(apiKey = it) }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    label = { Text(if (d.hasStoredKey) "API key (stored; leave empty to keep)" else "API key (optional)") },
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Allow plain HTTP on private network", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Switch(d.allowInsecureLan, { d = d.copy(allowInsecureLan = it) })
                }
                OutlinedTextField(d.certPins, { d = d.copy(certPins = it) }, label = { Text("Certificate pins (sha256/…, optional)") })
                if (d.kind == ProviderKind.OPENAI_COMPATIBLE) {
                    OutlinedTextField(d.extraModels, { d = d.copy(extraModels = it) }, label = { Text("Extra model ids (comma-separated)") })
                    OutlinedTextField(d.centsPerMillion, { d = d.copy(centsPerMillion = it.filter(Char::isDigit)) }, label = { Text("Price, US cents per 1M tokens") }, singleLine = true)
                    OutlinedTextField(d.sttModel, { d = d.copy(sttModel = it) }, label = { Text("Speech-to-text model (optional)") }, singleLine = true)
                    OutlinedTextField(d.ttsModel, { d = d.copy(ttsModel = it) }, label = { Text("Text-to-speech model (optional)") }, singleLine = true)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton({ scope.launch { error = vm.save(d); if (error == null) onDismiss() } }) { Text("Save") } },
        dismissButton = {
            Row {
                if (initial.id != null) {
                    TextButton({ vm.providers.value.firstOrNull { it.id == initial.id }?.let(vm::delete); onDismiss() }) { Text("Delete") }
                }
                TextButton(onDismiss) { Text("Cancel") }
            }
        },
    )
}
