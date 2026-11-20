package com.techbysh.phonebuddy.engine.speech

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import com.techbysh.phonebuddy.core.gateway.EngineUnavailableException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

sealed interface SpeechEvent {
    data class Partial(val text: String) : SpeechEvent
    data class Final(val text: String) : SpeechEvent
    data class Level(val rmsDb: Float) : SpeechEvent
}

/**
 * Platform speech: on-device recognition when the OS offers it (API 31+), else the default
 * recognizer, which may use a network service — [recognitionIsOnDevice] tells the UI which,
 * and privacy-locked conversations must not use the non-on-device path.
 */
@Singleton
class PlatformSpeech @Inject constructor(@ApplicationContext private val context: Context) {

    val recognitionAvailable: Boolean get() = SpeechRecognizer.isRecognitionAvailable(context)

    val recognitionIsOnDevice: Boolean
        get() = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    fun hasMicPermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Live dictation. Must be collected on the main thread (SpeechRecognizer requirement). */
    fun listen(language: String? = null, requireOnDevice: Boolean): Flow<SpeechEvent> = callbackFlow {
        if (!hasMicPermission()) throw EngineUnavailableException("Microphone permission is required")
        val recognizer = when {
            recognitionIsOnDevice -> SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            requireOnDevice -> throw EngineUnavailableException("On-device speech recognition is not available on this device")
            recognitionAvailable -> SpeechRecognizer.createSpeechRecognizer(context)
            else -> throw EngineUnavailableException("No speech recognizer installed")
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) { trySend(SpeechEvent.Level(rmsdB)) }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) close()
                else close(EngineUnavailableException("Speech recognition error $error"))
            }
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                trySend(SpeechEvent.Final(text))
                close()
            }
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.let { trySend(SpeechEvent.Partial(it)) }
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, requireOnDevice)
            language?.let { putExtra(RecognizerIntent.EXTRA_LANGUAGE, it) }
        }
        recognizer.startListening(intent)
        awaitClose {
            recognizer.cancel()
            recognizer.destroy()
        }
    }

    // ---------------- TTS ----------------

    private var tts: TextToSpeech? = null

    private suspend fun ttsReady(): TextToSpeech = tts ?: withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            var engine: TextToSpeech? = null
            engine = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    engine!!.language = Locale.getDefault()
                    tts = engine
                    cont.resume(engine!!)
                } else {
                    engine?.shutdown()
                    cont.resumeWith(Result.failure(EngineUnavailableException("Text-to-speech engine failed to start")))
                }
            }
        }
    }

    /** Speaks [text] and suspends until playback ends. Cancelling stops playback. */
    suspend fun speak(text: String) {
        val engine = ttsReady()
        val id = UUID.randomUUID().toString()
        suspendCancellableCoroutine { cont ->
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) { if (utteranceId == id && cont.isActive) cont.resume(Unit) }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { if (utteranceId == id && cont.isActive) cont.resume(Unit) }
            })
            // TextToSpeech has a per-call input limit; split long answers on sentence boundaries.
            val chunks = chunkForTts(text, TextToSpeech.getMaxSpeechInputLength())
            chunks.forEachIndexed { i, c ->
                engine.speak(c, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, if (i == chunks.lastIndex) id else "$id-$i")
            }
            cont.invokeOnCancellation { engine.stop() }
        }
    }

    fun stopSpeaking() {
        tts?.stop()
    }

    fun shutdown() {
        tts?.shutdown()
        tts = null
    }

    companion object {
        fun chunkForTts(text: String, max: Int): List<String> {
            if (text.length <= max) return listOf(text)
            val out = mutableListOf<String>()
            val sb = StringBuilder()
            for (sentence in text.split(Regex("(?<=[.!?])\\s+"))) {
                if (sb.length + sentence.length + 1 > max && sb.isNotEmpty()) { out += sb.toString(); sb.clear() }
                if (sentence.length > max) sentence.chunked(max).forEach { out += it } else sb.append(sentence).append(' ')
            }
            if (sb.isNotBlank()) out += sb.toString().trim()
            return out
        }
    }
}

/** Records 16 kHz mono PCM16 to WAV bytes, for remote STT providers (Whisper-style APIs). */
class WavRecorder(private val context: Context) {
    @Volatile private var stopRequested = false

    /** Ends the current [record] call; it returns what was captured so far. */
    fun stop() {
        stopRequested = true
    }

    /** Records until [stop], cancellation, or [maxMillis]; reports RMS amplitude through [onLevel]. */
    suspend fun record(maxMillis: Long = 120_000, onLevel: (Float) -> Unit = {}): ByteArray = withContext(Dispatchers.IO) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw EngineUnavailableException("Microphone permission is required")
        }
        stopRequested = false
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        @Suppress("MissingPermission")
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, min * 2)
        val pcm = ByteArrayOutputStream()
        val buf = ShortArray(min)
        val end = System.currentTimeMillis() + maxMillis
        rec.startRecording()
        try {
            while (isActive && !stopRequested && System.currentTimeMillis() < end) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                var sum = 0.0
                val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until n) { bb.putShort(buf[i]); sum += buf[i] * buf[i].toDouble() }
                pcm.write(bb.array())
                onLevel(kotlin.math.sqrt(sum / n).toFloat())
            }
        } finally {
            rec.stop()
            rec.release()
        }
        wav(pcm.toByteArray())
    }

    companion object {
        const val RATE = 16_000

        fun wav(pcm: ByteArray): ByteArray {
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVE".toByteArray())
                put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(RATE); putInt(RATE * 2); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(pcm.size)
            }
            return header.array() + pcm
        }
    }
}

/** Plays encoded audio returned by a remote TTS provider; suspends until playback ends. */
class AudioBytesPlayer(private val context: Context) {
    suspend fun play(bytes: ByteArray) {
        val file = java.io.File.createTempFile("tts", ".wav", context.cacheDir)
        try {
            withContext(Dispatchers.IO) { file.writeBytes(bytes) }
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val mp = android.media.MediaPlayer()
                    mp.setDataSource(file.absolutePath)
                    mp.setOnCompletionListener { it.release(); if (cont.isActive) cont.resume(Unit) }
                    mp.setOnErrorListener { m, _, _ -> m.release(); if (cont.isActive) cont.resume(Unit); true }
                    mp.prepare()
                    mp.start()
                    cont.invokeOnCancellation { runCatching { mp.stop(); mp.release() } }
                }
            }
        } finally {
            file.delete()
        }
    }
}
