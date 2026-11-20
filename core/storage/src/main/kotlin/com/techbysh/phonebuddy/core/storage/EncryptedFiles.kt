package com.techbysh.phonebuddy.core.storage

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Small binary blobs (chat image attachments, generated images) encrypted at rest with the
 * Keystore key. Names are random UUIDs; callers store only the returned name.
 */
@Singleton
class EncryptedFiles @Inject constructor(@ApplicationContext context: Context) {
    private val dir = File(context.filesDir, "blobs").apply { mkdirs() }
    private val cipher = KeystoreCipher()

    suspend fun write(bytes: ByteArray): String = withContext(Dispatchers.IO) {
        val name = UUID.randomUUID().toString()
        val tmp = File(dir, "$name.tmp")
        tmp.writeBytes(cipher.encrypt(bytes))
        check(tmp.renameTo(File(dir, name))) { "Could not store blob" }
        name
    }

    suspend fun read(name: String): ByteArray? = withContext(Dispatchers.IO) {
        require(NAME.matches(name)) { "Invalid blob name" }
        val f = File(dir, name)
        if (!f.exists()) null else runCatching { cipher.decrypt(f.readBytes()) }.getOrNull()
    }

    suspend fun delete(name: String) = withContext(Dispatchers.IO) {
        if (NAME.matches(name)) File(dir, name).delete()
    }

    private companion object {
        val NAME = Regex("^[0-9a-f-]{36}$")
    }
}
