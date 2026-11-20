package com.techbysh.phonebuddy.feature.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.techbysh.phonebuddy.core.gateway.Candidate
import com.techbysh.phonebuddy.core.gateway.ProviderRegistry
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.storage.ConversationEntity
import com.techbysh.phonebuddy.core.storage.MessageEntity
import com.techbysh.phonebuddy.engine.speech.PlatformSpeech
import com.techbysh.phonebuddy.engine.speech.SpeechEvent
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import javax.inject.Inject

@HiltViewModel
class ConversationListViewModel @Inject constructor(private val chat: ChatService) : ViewModel() {
    val conversations = chat.all.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    suspend fun create(): String = chat.create()
    fun delete(id: String) = viewModelScope.launch { chat.delete(id) }
}

data class Attachment(val name: String, val jpeg: ByteArray)

@HiltViewModel
class ChatViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val chat: ChatService,
    private val registry: ProviderRegistry,
    private val speech: PlatformSpeech,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    val conversationId: String = checkNotNull(savedState["id"])

    val conversation: StateFlow<ConversationEntity?> =
        chat.observe(conversationId).stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val messages: StateFlow<List<MessageEntity>> =
        chat.observeMessages(conversationId).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val streaming: StateFlow<StreamingTurn?> =
        chat.streaming.map { it[conversationId] }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Text-capable models for the manual picker ("Auto" = router decides). */
    val models: StateFlow<List<Candidate>> = registry.candidates
        .map { list -> list.filter { Capability.TEXT in it.model.capabilities } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val overrideModelId = MutableStateFlow<String?>(null)
    val input = MutableStateFlow("")
    val attachments = MutableStateFlow<List<Attachment>>(emptyList())
    val error = MutableStateFlow<String?>(null)
    val listening = MutableStateFlow(false)
    val speakingMessageId = MutableStateFlow<String?>(null)
    private var listenJob: Job? = null
    private var speakJob: Job? = null

    val speechOnDevice get() = speech.recognitionIsOnDevice

    fun hasMic() = speech.hasMicPermission()

    fun send() {
        val text = input.value.trim()
        val imgs = attachments.value
        if (text.isEmpty() && imgs.isEmpty()) return
        viewModelScope.launch {
            try {
                chat.send(conversationId, text, imgs.map { it.name to it.jpeg }, overrideModelId.value)
                input.value = ""
                attachments.value = emptyList()
            } catch (e: Exception) {
                error.value = e.message
            }
        }
    }

    fun stop() = chat.cancel(conversationId)

    fun escalate(fromModelId: String) {
        if (chat.isBusy(conversationId)) return
        chat.escalate(conversationId, fromModelId)
    }

    fun updateConversation(transform: (ConversationEntity) -> ConversationEntity) {
        val c = conversation.value ?: return
        viewModelScope.launch { chat.update(transform(c)) }
    }

    /** Pins the model that answered last (or clears the pin). */
    fun pin(modelId: String?) = updateConversation { it.copy(pinnedModelId = modelId) }

    fun attach(uri: Uri) {
        viewModelScope.launch {
            try {
                val jpeg = withContext(Dispatchers.IO) { downscale(uri) }
                attachments.value = attachments.value + Attachment(uri.lastPathSegment ?: "image", jpeg)
            } catch (e: Exception) {
                error.value = "Could not read image: ${e.message}"
            }
        }
    }

    fun removeAttachment(a: Attachment) {
        attachments.value = attachments.value - a
    }

    suspend fun image(name: String) = chat.image(name)
    fun imageJob(id: String) = chat.imageJob(id)
    suspend fun imageResult(name: String) = chat.imageResult(name)

    /** Dictation into the input box. Privacy-locked chats require on-device recognition. */
    fun toggleListening() {
        if (listening.value) {
            listenJob?.cancel(); listening.value = false; return
        }
        val requireOnDevice = conversation.value?.privacyLocked == true
        listenJob = viewModelScope.launch(Dispatchers.Main) {
            listening.value = true
            val base = input.value.let { if (it.isBlank()) "" else "$it " }
            try {
                speech.listen(requireOnDevice = requireOnDevice).collect { e ->
                    when (e) {
                        is SpeechEvent.Partial -> input.value = base + e.text
                        is SpeechEvent.Final -> input.value = base + e.text
                        is SpeechEvent.Level -> Unit
                    }
                }
            } catch (e: Exception) {
                error.value = e.message
            } finally {
                listening.value = false
            }
        }
    }

    fun speak(m: MessageEntity) {
        speakJob?.cancel()
        if (speakingMessageId.value == m.id) { speakingMessageId.value = null; speech.stopSpeaking(); return }
        speakJob = viewModelScope.launch {
            speakingMessageId.value = m.id
            try { speech.speak(m.text) } catch (e: Exception) { error.value = e.message } finally { speakingMessageId.value = null }
        }
    }

    /** Decodes, downsizes to ≤1024 px on the long side and re-encodes as JPEG to bound upload/prefill cost. */
    private fun downscale(uri: Uri): ByteArray {
        val cr = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0) { "Unsupported image" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            ?: error("Decode failed")
        val scale = MAX_SIDE.toFloat() / maxOf(bmp.width, bmp.height)
        val out = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        return ByteArrayOutputStream().use { s -> out.compress(Bitmap.CompressFormat.JPEG, 88, s); s.toByteArray() }
    }

    override fun onCleared() {
        speech.stopSpeaking()
    }

    private companion object {
        const val MAX_SIDE = 1024
    }
}
