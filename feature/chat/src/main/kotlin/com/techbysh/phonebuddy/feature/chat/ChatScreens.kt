package com.techbysh.phonebuddy.feature.chat

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.storage.ConversationEntity
import com.techbysh.phonebuddy.core.storage.MessageEntity
import com.techbysh.phonebuddy.feature.knowledge.Citation
import com.techbysh.phonebuddy.feature.ui.TierBadge
import com.techbysh.phonebuddy.feature.ui.formatRate
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationListScreen(onOpen: (String) -> Unit, vm: ConversationListViewModel = hiltViewModel()) {
    val list by vm.conversations.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    Scaffold(
        topBar = { TopAppBar(title = { Text("Chats") }) },
        floatingActionButton = {
            FloatingActionButton(onClick = { scope.launch { onOpen(vm.create()) } }) { Icon(Icons.Default.Add, "New chat") }
        },
    ) { pad ->
        if (list.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                Text("Start a chat. Answers run on this phone, your own computer, or the cloud — each one is labelled.", Modifier.padding(32.dp))
            }
        }
        LazyColumn(Modifier.fillMaxSize().padding(pad)) {
            items(list, key = { it.id }) { c ->
                ListItem(
                    headlineContent = { Text(c.title, maxLines = 1) },
                    supportingContent = { Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(c.updatedAt))) },
                    leadingContent = { if (c.privacyLocked) Icon(Icons.Default.Lock, "Private") },
                    trailingContent = { IconButton({ vm.delete(c.id) }) { Icon(Icons.Default.Delete, "Delete") } },
                    modifier = Modifier.clickable { onOpen(c.id) },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(onBack: () -> Unit, vm: ChatViewModel = hiltViewModel()) {
    val conv by vm.conversation.collectAsStateWithLifecycle()
    val messages by vm.messages.collectAsStateWithLifecycle()
    val streaming by vm.streaming.collectAsStateWithLifecycle()
    val models by vm.models.collectAsStateWithLifecycle()
    val override by vm.overrideModelId.collectAsStateWithLifecycle()
    val input by vm.input.collectAsStateWithLifecycle()
    val attachments by vm.attachments.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val listening by vm.listening.collectAsStateWithLifecycle()
    val speaking by vm.speakingMessageId.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }
    var pickerOpen by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) vm.toggleListening() }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(vm::attach) }

    LaunchedEffect(messages.size, streaming?.text?.length) {
        val count = messages.size + if (streaming != null) 1 else 0
        if (count > 0) listState.animateScrollToItem(count - 1)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(conv?.title ?: "", maxLines = 1) },
                navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    if (conv?.privacyLocked == true) Icon(Icons.Default.Lock, "Privacy lock on", Modifier.padding(end = 4.dp))
                    IconButton({ showSettings = true }) { Icon(Icons.Default.Tune, "Conversation settings") }
                },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).imePadding()) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
                items(messages, key = { it.id }) { m ->
                    MessageBubble(m, vm, speaking == m.id)
                }
                streaming?.let { s ->
                    item(key = s.messageId) { StreamingBubble(s) }
                }
            }
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp).clickable { vm.error.value = null })
            }
            // Model picker: Auto lets the router decide; any pick overrides it for the next turn.
            Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box {
                    AssistChip(
                        onClick = { pickerOpen = true },
                        label = { Text(models.firstOrNull { it.model.id == override }?.model?.displayName ?: "Auto (router)", maxLines = 1) },
                    )
                    DropdownMenu(pickerOpen, { pickerOpen = false }) {
                        DropdownMenuItem(text = { Text("Auto (router)") }, onClick = { vm.overrideModelId.value = null; pickerOpen = false })
                        models.forEach { c ->
                            DropdownMenuItem(
                                text = { Text("${c.model.displayName} · ${c.model.tier.label}") },
                                onClick = { vm.overrideModelId.value = c.model.id; pickerOpen = false },
                            )
                        }
                    }
                }
            }
            if (attachments.isNotEmpty()) {
                LazyRow(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(attachments) { a ->
                        Box {
                            val bmp = remember(a) { BitmapFactory.decodeByteArray(a.jpeg, 0, a.jpeg.size)?.asImageBitmap() }
                            bmp?.let { Image(it, null, Modifier.size(64.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop) }
                            IconButton({ vm.removeAttachment(a) }, Modifier.size(24.dp).align(Alignment.TopEnd)) { Icon(Icons.Default.Close, "Remove") }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                    Icon(Icons.Default.Image, "Attach image")
                }
                IconButton({ if (vm.hasMic()) vm.toggleListening() else micPermission.launch(android.Manifest.permission.RECORD_AUDIO) }) {
                    Icon(Icons.Default.Mic, if (listening) "Stop dictation" else "Dictate", tint = if (listening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                }
                OutlinedTextField(input, { vm.input.value = it }, Modifier.weight(1f), placeholder = { Text("Message") }, maxLines = 6)
                if (streaming != null) {
                    IconButton(vm::stop) { Icon(Icons.Default.Stop, "Stop") }
                } else {
                    IconButton(vm::send, enabled = input.isNotBlank() || attachments.isNotEmpty()) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
                }
            }
        }
    }
    if (showSettings) conv?.let { c -> ConversationSettingsSheet(c, vm, onDismiss = { showSettings = false }) }
}

@Composable
private fun StreamingBubble(s: StreamingTurn) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        s.model?.let { TierBadge(it.tier, "${it.displayName} · generating…") }
            ?: Text("Routing…", style = MaterialTheme.typography.labelSmall)
        if (s.reasoning.isNotEmpty()) ReasoningBlock(s.reasoning, expandedByDefault = s.text.isEmpty())
        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.padding(top = 4.dp)) {
            Text(s.text.ifEmpty { if (s.reasoning.isNotEmpty()) "Thinking…" else "…" }, Modifier.padding(12.dp))
        }
    }
}

@Composable
private fun MessageBubble(m: MessageEntity, vm: ChatViewModel, speaking: Boolean) {
    val user = m.role == "USER"
    var showWhy by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalAlignment = if (user) Alignment.End else Alignment.Start) {
        if (!user) {
            val tier = m.tier?.let { runCatching { Tier.valueOf(it) }.getOrNull() }
            if (m.modelName != null) {
                TierBadge(tier, listOfNotNull(m.modelName, m.backend?.lowercase()).joinToString(" · "), Modifier.clickable { showWhy = !showWhy })
            }
        }
        m.imagePaths.forEach { name ->
            val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, name) {
                value = vm.image(name)?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
            }
            bmp?.let { Image(it, "Attached image", Modifier.widthIn(max = 220.dp).padding(2.dp).clip(RoundedCornerShape(8.dp))) }
        }
        m.imageJobId?.let { GeneratedImage(it, vm) }
        if (!user) m.reasoning?.let { ReasoningBlock(it, expandedByDefault = false) }
        if (m.text.isNotEmpty() || m.error != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = when {
                    m.error != null -> MaterialTheme.colorScheme.errorContainer
                    user -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.surfaceVariant
                },
                modifier = Modifier.padding(top = 4.dp).widthIn(max = 340.dp),
            ) {
                SelectionContainer { Text(m.error?.let { e -> if (m.text.isEmpty()) e else "${m.text}\n\n⚠ $e" } ?: m.text, Modifier.padding(12.dp)) }
            }
        }
        if (!user) {
            m.citationsJson?.let { json ->
                val cites = remember(json) { runCatching { Json.decodeFromString(ListSerializer(Citation.serializer()), json) }.getOrDefault(emptyList()) }
                cites.forEach { c -> Text("[${c.index}] ${c.docTitle}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (m.tokensPerSecond != null || m.ttftMs != null) {
                    Text(
                        "${formatRate(m.tokensPerSecond)} · TTFT ${m.ttftMs ?: "–"} ms" + (m.completionTokens?.let { " · $it tok" } ?: ""),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (m.text.isNotEmpty()) {
                    IconButton({ vm.speak(m) }, Modifier.size(32.dp)) { Icon(Icons.AutoMirrored.Filled.VolumeUp, if (speaking) "Stop reading" else "Read aloud") }
                }
                m.modelId?.let { id ->
                    TextButton({ vm.escalate(id) }) { Icon(Icons.Default.TrendingUp, null, Modifier.size(16.dp)); Text(" Stronger model") }
                }
            }
            if (showWhy) m.routeReasons?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

/** An image job requested from chat: progress while it runs, then the picture and where it ran. */
@Composable
private fun GeneratedImage(jobId: String, vm: ChatViewModel) {
    val job by remember(jobId) { vm.imageJob(jobId) }.collectAsStateWithLifecycle(null)
    val j = job ?: return
    val bmp by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, j.resultPath) {
        value = j.resultPath?.let { vm.imageResult(it) }?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
    }
    Column(Modifier.padding(top = 4.dp)) {
        bmp?.let { Image(it, "Generated image", Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(8.dp))) }
        val status = when (j.state) {
            "DONE" -> listOfNotNull(j.tier?.let { runCatching { Tier.valueOf(it).label }.getOrNull() }, j.backend?.lowercase(), j.durationMs?.let { "${it / 1000}s" }).joinToString(" · ")
            "RUNNING" -> if (j.totalSteps > 0) "Generating… step ${j.step}/${j.totalSteps}" else "Generating…"
            "FAILED" -> "Failed: ${j.error}"
            else -> j.state.lowercase().replace('_', ' ')
        }
        Text(status, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Collapsible model reasoning ("thinking"). */
@Composable
private fun ReasoningBlock(text: String, expandedByDefault: Boolean) {
    var open by remember { mutableStateOf(expandedByDefault) }
    Column(Modifier.padding(top = 4.dp).widthIn(max = 340.dp)) {
        Text(
            if (open) "▾ Reasoning" else "▸ Reasoning (${text.length} chars)",
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.clickable { open = !open },
        )
        if (open) Text(text.trim(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConversationSettingsSheet(c: ConversationEntity, vm: ChatViewModel, onDismiss: () -> Unit) {
    var system by remember(c.id) { mutableStateOf(c.systemPrompt.orEmpty()) }
    val lastModel = vm.messages.value.lastOrNull { it.modelId != null }
    ModalBottomSheet(onDismissRequest = { vm.updateConversation { it.copy(systemPrompt = system.ifBlank { null }) }; onDismiss() }) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Conversation", style = MaterialTheme.typography.titleLarge)
            ToggleRow("Privacy lock", "Only this phone or your personal compute may answer; cloud is blocked.", c.privacyLocked) { v ->
                vm.updateConversation { it.copy(privacyLocked = v) }
            }
            ToggleRow("Let reasoning models think", "Off = faster answers from Qwen3-style models, especially on the phone.", c.thinking) { v ->
                vm.updateConversation { it.copy(thinking = v) }
            }
            ToggleRow("Use knowledge base", "Retrieve passages from your documents and cite them.", c.knowledgeEnabled) { v ->
                vm.updateConversation { it.copy(knowledgeEnabled = v) }
            }
            ToggleRow(
                "Pin model",
                c.pinnedModelId?.let { "Pinned to $it" } ?: (lastModel?.modelName?.let { "Pin $it for every turn" } ?: "Send a message first"),
                c.pinnedModelId != null,
            ) { v -> vm.pin(if (v) lastModel?.modelId else null) }
            ToggleRow("Allow switching", "Let the router change the pinned model when it is unavailable or overloaded.", c.allowSwitching) { v ->
                vm.updateConversation { it.copy(allowSwitching = v) }
            }
            if (c.privacyLocked && !vm.speechOnDevice) {
                Text("Dictation is disabled in private chats: this device has no on-device speech recognizer.", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(system, { system = it }, Modifier.fillMaxWidth(), label = { Text("System prompt") }, minLines = 3)
        }
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChange)
    }
}
