package com.techbysh.phonebuddy.feature.models

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.techbysh.phonebuddy.core.gateway.DeviceStateSource
import com.techbysh.phonebuddy.core.modelmanager.CatalogEntry
import com.techbysh.phonebuddy.core.modelmanager.DownloadState
import com.techbysh.phonebuddy.core.modelmanager.ModelManager
import com.techbysh.phonebuddy.core.storage.SecretStore
import com.techbysh.phonebuddy.feature.ui.SectionCard
import com.techbysh.phonebuddy.feature.ui.formatBytes
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Whether a catalog model suits this device. */
data class Fit(val ok: Boolean, val note: String)

@HiltViewModel
class ModelsViewModel @Inject constructor(
    private val manager: ModelManager,
    private val secrets: SecretStore,
    private val device: DeviceStateSource,
) : ViewModel() {
    val catalog = manager.catalog
    val installed = manager.installed
    val downloads = manager.downloads.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())
    val message = MutableStateFlow<String?>(null)
    val quotaGb = MutableStateFlow("")
    val hasHfToken = MutableStateFlow(false)

    init {
        viewModelScope.launch {
            quotaGb.value = (manager.quotaBytes() / (1L shl 30)).toString()
            hasHfToken.value = secrets.has(ModelManager.HF_TOKEN_ALIAS)
        }
    }

    fun fit(e: CatalogEntry): Fit {
        val p = device.profile.value ?: return Fit(true, "")
        val budget = device.residentBudgetBytes()
        return when {
            p.deviceTier < e.minDeviceTier -> Fit(false, "Needs a ${e.minDeviceTier.name.lowercase()}-tier device; this is ${p.deviceTier.name.lowercase()}")
            e.memoryBytes > budget -> Fit(false, "Needs ~${formatBytes(e.memoryBytes)} RAM; budget is ${formatBytes(budget)} (30% of RAM). Enable large models in Settings to override.")
            e.variantFor(p) != null -> Fit(true, "Optimised build for ${p.socModel}")
            else -> Fit(true, "")
        }
    }

    fun install(id: String) = viewModelScope.launch {
        val e = manager.entry(id) ?: return@launch
        if (e.gated && !secrets.has(ModelManager.HF_TOKEN_ALIAS)) {
            message.value = "${e.displayName} is gated: add a Hugging Face token below and accept the license on huggingface.co."
            return@launch
        }
        manager.install(id)
    }

    fun cancel(id: String) = manager.cancelDownload(id)
    fun delete(id: String) = viewModelScope.launch { manager.delete(id) }

    fun saveQuota() = viewModelScope.launch {
        val gb = quotaGb.value.toLongOrNull()
        if (gb == null || gb < 1) message.value = "Quota must be at least 1 GB" else manager.setQuotaBytes(gb shl 30)
    }

    fun saveHfToken(token: String) = viewModelScope.launch {
        if (token.isBlank()) secrets.remove(ModelManager.HF_TOKEN_ALIAS) else secrets.put(ModelManager.HF_TOKEN_ALIAS, token.trim())
        hasHfToken.value = token.isNotBlank()
    }

    fun refreshCatalog() = viewModelScope.launch {
        manager.refreshCatalog().onFailure { message.value = "Catalog update failed: ${it.message}" }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelsScreen(vm: ModelsViewModel = hiltViewModel()) {
    val catalog by vm.catalog.collectAsStateWithLifecycle()
    val installed by vm.installed.collectAsStateWithLifecycle()
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val quota by vm.quotaGb.collectAsStateWithLifecycle()
    val hasToken by vm.hasHfToken.collectAsStateWithLifecycle()
    var token by remember { mutableStateOf("") }
    val installedIds = installed.map { it.id }.toSet()

    Scaffold(topBar = { TopAppBar(title = { Text("Models") }, actions = { TextButton(vm::refreshCatalog) { Text("Update catalog") } }) }) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad)) {
            message?.let { item { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) } }
            item {
                SectionCard("Storage") {
                    Text("Installed: ${formatBytes(installed.sumOf { it.sizeBytes })}. Least-recently-used models are evicted to stay within the quota.", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(quota, { vm.quotaGb.value = it.filter(Char::isDigit) }, Modifier.weight(1f), label = { Text("Quota (GB)") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        OutlinedButton(vm::saveQuota) { Text("Save") }
                    }
                }
            }
            items(catalog, key = { it.id }) { e ->
                val fit = vm.fit(e)
                ModelCard(e, fit, e.id in installedIds, downloads[e.id], vm)
            }
            item {
                SectionCard("Hugging Face token") {
                    Text(
                        if (hasToken) "A token is stored (encrypted with the Android Keystore)." else "Needed only for gated models such as Gemma. Accept the license on huggingface.co first.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), label = { Text("hf_…") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                    Row { Button({ vm.saveHfToken(token); token = "" }) { Text(if (token.isBlank() && hasToken) "Remove" else "Save") } }
                }
            }
        }
    }
}

@Composable
private fun ModelCard(e: CatalogEntry, fit: Fit, installed: Boolean, dl: DownloadState?, vm: ModelsViewModel) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(e.displayName, style = MaterialTheme.typography.titleSmall)
            Text(
                "${formatBytes(e.totalBytes)} · ${e.format.name.lowercase()} · ${e.capabilities.joinToString { it.name.lowercase() }} · ${e.license}" +
                    if (e.gated) " · gated" else "",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (fit.note.isNotEmpty()) Text(fit.note, style = MaterialTheme.typography.bodySmall, color = if (fit.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            when {
                dl is DownloadState.Running -> {
                    LinearProgressIndicator(progress = { if (dl.total > 0) dl.done / dl.total.toFloat() else 0f }, modifier = Modifier.fillMaxWidth())
                    Row { Text("${formatBytes(dl.done)} / ${formatBytes(dl.total)}", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall); TextButton({ vm.cancel(e.id) }) { Text("Cancel") } }
                }
                dl is DownloadState.Queued -> Row {
                    Text("Waiting for network (Wi-Fi only setting applies)", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                    TextButton({ vm.cancel(e.id) }) { Text("Cancel") }
                }
                installed -> Row { Text("Installed · verified SHA-256", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall); TextButton({ vm.delete(e.id) }) { Text("Delete") } }
                else -> {
                    if (dl is DownloadState.Failed) Text("Last attempt failed: ${dl.message}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                    Button({ vm.install(e.id) }) { Text(if (fit.ok) "Download" else "Download anyway") }
                }
            }
        }
    }
}
