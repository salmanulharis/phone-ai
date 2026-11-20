package com.techbysh.phonebuddy.feature.knowledge

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.techbysh.phonebuddy.core.storage.KnowledgeDocEntity
import com.techbysh.phonebuddy.feature.ui.SectionCard
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class KnowledgeViewModel @Inject constructor(
    private val service: KnowledgeService,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    val docs = service.docs.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val message = MutableStateFlow<String?>(null)
    val searchResults = MutableStateFlow<List<Citation>>(emptyList())

    fun addText(title: String, text: String) = launchCatching { service.add(title.ifBlank { "Note" }, text, null) }

    fun addUri(uri: Uri) = launchCatching {
        val (name, mime, text) = withContext(Dispatchers.IO) {
            val cr = context.contentResolver
            val name = cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: "Document"
            val mime = cr.getType(uri)
            require(mime == null || mime.startsWith("text/") || mime == "application/json" || mime.contains("html") || mime.contains("xml")) {
                "Only text, Markdown, CSV, JSON and HTML files are supported"
            }
            val bytes = cr.openInputStream(uri)?.use { it.readBytes() } ?: error("Cannot read file")
            Triple(name, mime, bytes.decodeToString())
        }
        service.add(name, Chunker.plainText(text, mime), uri.toString())
    }

    fun delete(id: String) = launchCatching { service.delete(id) }
    fun retry(id: String) = launchCatching { service.retry(id) }

    fun search(q: String) = launchCatching {
        searchResults.value = service.retrieve(q, 5)?.citations.orEmpty()
        if (searchResults.value.isEmpty()) message.value = "No matching passages"
    }

    private fun launchCatching(block: suspend () -> Unit) {
        viewModelScope.launch {
            try { block() } catch (e: Exception) { message.value = e.message ?: e.javaClass.simpleName }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KnowledgeScreen(vm: KnowledgeViewModel = hiltViewModel()) {
    val docs by vm.docs.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val results by vm.searchResults.collectAsStateWithLifecycle()
    var showPaste by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::addUri) }

    Scaffold(topBar = { TopAppBar(title = { Text("Knowledge") }) }) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad)) {
            item {
                SectionCard("Add sources") {
                    Text(
                        "Documents are chunked and embedded on this device and stored encrypted. " +
                            "Embeddings only leave the device if you choose a remote embedder in Settings.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { picker.launch(arrayOf("text/*", "application/json")) }) { Text("Add file") }
                        OutlinedButton(onClick = { showPaste = true }) { Text("Paste text") }
                    }
                }
            }
            item {
                SectionCard("Test retrieval") {
                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("Query") }, singleLine = true)
                    Button(onClick = { vm.search(query) }, enabled = query.isNotBlank()) { Text("Search") }
                    results.forEach { c -> Text("[${c.index}] ${c.docTitle}: ${c.snippet}", style = MaterialTheme.typography.bodySmall) }
                }
            }
            message?.let { item { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) } }
            items(docs, key = { it.id }) { d -> DocRow(d, vm::delete, vm::retry) }
        }
    }
    if (showPaste) PasteDialog(onDismiss = { showPaste = false }) { t, body -> vm.addText(t, body); showPaste = false }
}

@Composable
private fun DocRow(d: KnowledgeDocEntity, onDelete: (String) -> Unit, onRetry: (String) -> Unit) {
    ListItem(
        headlineContent = { Text(d.title) },
        supportingContent = {
            Column {
                Text(
                    when (d.state) {
                        KnowledgeService.STATE_READY -> "${d.chunkCount} passages · ${d.embeddingModel}"
                        KnowledgeService.STATE_FAILED -> "Failed: ${d.error}"
                        else -> "Indexing…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                if (d.state == KnowledgeService.STATE_INDEXING || d.state == KnowledgeService.STATE_PENDING) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                }
            }
        },
        trailingContent = {
            Row {
                if (d.state == KnowledgeService.STATE_FAILED) IconButton({ onRetry(d.id) }) { Icon(Icons.Default.Refresh, "Retry") }
                IconButton({ onDelete(d.id) }) { Icon(Icons.Default.Delete, "Delete") }
            }
        },
    )
}

@Composable
private fun PasteDialog(onDismiss: () -> Unit, onAdd: (String, String) -> Unit) {
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Paste text") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(title, { title = it }, label = { Text("Title") }, singleLine = true)
                OutlinedTextField(body, { body = it }, label = { Text("Text") }, minLines = 6, maxLines = 12)
            }
        },
        confirmButton = { TextButton({ onAdd(title, body) }, enabled = body.isNotBlank()) { Text("Add") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}
