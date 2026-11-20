package com.techbysh.phonebuddy.core.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File
import java.security.SecureRandom

class Converters {
    private val list = ListSerializer(String.serializer())

    @TypeConverter fun fromList(v: List<String>): String = Json.encodeToString(list, v)
    @TypeConverter fun toList(v: String): List<String> = if (v.isEmpty()) emptyList() else Json.decodeFromString(list, v)
}

@Database(
    entities = [
        ConversationEntity::class, MessageEntity::class, InstalledModelEntity::class,
        KnowledgeDocEntity::class, ChunkEntity::class, ImageJobEntity::class,
    ],
    version = 4,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun conversations(): ConversationDao
    abstract fun messages(): MessageDao
    abstract fun installedModels(): InstalledModelDao
    abstract fun knowledge(): KnowledgeDao
    abstract fun imageJobs(): ImageJobDao

    companion object {
        const val NAME = "phonebuddy.db"

        /** v2: per-model image presets for on-device diffusion. */
        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE installed_models ADD COLUMN presetJson TEXT")
            }
        }

        /** v3: remember charger-deferred batches so a stopped job returns to the right state. */
        val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE image_jobs ADD COLUMN deferredBatch INTEGER NOT NULL DEFAULT 0")
            }
        }
        /** v4: chat messages can show an image job inline. */
        val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN imageJobId TEXT")
            }
        }
        private const val KEY_FILE = "db.key.enc"

        /** Opens the SQLCipher-encrypted database. The 32-byte passphrase is wrapped by the Keystore. */
        fun open(context: Context, cipher: KeystoreCipher = KeystoreCipher(), name: String = NAME): AppDatabase {
            System.loadLibrary("sqlcipher")
            val passphrase = passphrase(context, cipher, name)
            return Room.databaseBuilder(context, AppDatabase::class.java, context.getDatabasePath(name).absolutePath)
                .openHelperFactory(SupportOpenHelperFactory(passphrase))
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .build()
        }

        private fun passphrase(context: Context, cipher: KeystoreCipher, name: String): ByteArray {
            val file = File(context.noBackupFilesDir, "$name.$KEY_FILE")
            if (file.exists()) return cipher.decrypt(file.readBytes())
            check(!context.getDatabasePath(name).exists()) {
                "Encrypted database exists but its key is missing; refusing to overwrite it."
            }
            val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(cipher.encrypt(key))
            check(tmp.renameTo(file)) { "Could not persist database key" }
            return key
        }
    }
}
