package space.pitchstone.tether.session

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import space.pitchstone.tether.auth.CredentialStore
import space.pitchstone.tether.auth.DeviceCredentials
import space.pitchstone.tether.auth.SignedPreKey
import space.pitchstone.tether.crypto.KeyPair25519
import space.pitchstone.tether.store.KeyValueStore

data class ObservedChat(
    val jid: String,
    val name: String,
    val isGroup: Boolean,
    val lastSeenMs: Long,
)

/**
 * Lightweight zero-Room SQLite persistence for WhatsApp Multi-Device credentials,
 * Signal sessions/pre-keys/identities, and observed recent chats.
 */
class SqliteWaStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "soundsticker_wa.db", null, 1),
    KeyValueStore,
    CredentialStore {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS wa_kv (
                namespace TEXT NOT NULL,
                name TEXT NOT NULL,
                value BLOB NOT NULL,
                PRIMARY KEY (namespace, name)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS wa_credentials (
                id INTEGER PRIMARY KEY,
                noisePriv BLOB NOT NULL,
                noisePub BLOB NOT NULL,
                identityPriv BLOB NOT NULL,
                identityPub BLOB NOT NULL,
                spkKeyId INTEGER NOT NULL,
                spkPriv BLOB NOT NULL,
                spkPub BLOB NOT NULL,
                spkSig BLOB NOT NULL,
                registrationId INTEGER NOT NULL,
                advSecret BLOB NOT NULL,
                deviceJid TEXT,
                accountSignedDeviceIdentity BLOB,
                pushName TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS wa_chats (
                jid TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                isGroup INTEGER NOT NULL,
                lastSeenMs INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Initial version
    }

    // --- KeyValueStore ---

    @Synchronized
    override fun get(namespace: String, key: String): ByteArray? {
        readableDatabase.rawQuery(
            "SELECT value FROM wa_kv WHERE namespace = ? AND name = ?",
            arrayOf(namespace, key),
        ).use { c ->
            return if (c.moveToFirst()) WaKeystoreCipher.decrypt(c.getBlob(0)) else null
        }
    }

    @Synchronized
    override fun put(namespace: String, key: String, value: ByteArray) {
        val cv = ContentValues().apply {
            put("namespace", namespace)
            put("name", key)
            put("value", WaKeystoreCipher.encrypt(value))
        }
        writableDatabase.insertWithOnConflict("wa_kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    override fun delete(namespace: String, key: String) {
        writableDatabase.delete("wa_kv", "namespace = ? AND name = ?", arrayOf(namespace, key))
    }

    @Synchronized
    override fun keys(namespace: String): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT name FROM wa_kv WHERE namespace = ?", arrayOf(namespace)).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    @Synchronized
    override fun values(namespace: String): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        readableDatabase.rawQuery("SELECT value FROM wa_kv WHERE namespace = ?", arrayOf(namespace)).use { c ->
            while (c.moveToNext()) out.add(WaKeystoreCipher.decrypt(c.getBlob(0)))
        }
        return out
    }

    @Synchronized
    override fun clearAll() {
        writableDatabase.delete("wa_kv", null, null)
        writableDatabase.delete("wa_chats", null, null)
    }

    // --- CredentialStore ---

    override suspend fun load(): DeviceCredentials? = synchronized(this) {
        readableDatabase.rawQuery("SELECT * FROM wa_credentials WHERE id = 0", null).use { c ->
            if (!c.moveToFirst()) return@synchronized null
            DeviceCredentials(
                noiseKey = KeyPair25519(WaKeystoreCipher.decrypt(c.getBlob(1)), c.getBlob(2)),
                identityKey = KeyPair25519(WaKeystoreCipher.decrypt(c.getBlob(3)), c.getBlob(4)),
                signedPreKey = SignedPreKey(c.getInt(5), KeyPair25519(WaKeystoreCipher.decrypt(c.getBlob(6)), c.getBlob(7)), c.getBlob(8)),
                registrationId = c.getInt(9),
                advSecretKey = WaKeystoreCipher.decrypt(c.getBlob(10)),
                deviceJid = c.getString(11),
                accountSignedDeviceIdentity = c.getBlob(12),
                pushName = c.getString(13),
            )
        }
    }

    override suspend fun save(credentials: DeviceCredentials) {
        synchronized(this) {
            val cv = ContentValues().apply {
                put("id", 0)
                put("noisePriv", WaKeystoreCipher.encrypt(credentials.noiseKey.privateKey))
                put("noisePub", credentials.noiseKey.publicKey)
                put("identityPriv", WaKeystoreCipher.encrypt(credentials.identityKey.privateKey))
                put("identityPub", credentials.identityKey.publicKey)
                put("spkKeyId", credentials.signedPreKey.keyId)
                put("spkPriv", WaKeystoreCipher.encrypt(credentials.signedPreKey.keyPair.privateKey))
                put("spkPub", credentials.signedPreKey.keyPair.publicKey)
                put("spkSig", credentials.signedPreKey.signature)
                put("registrationId", credentials.registrationId)
                put("advSecret", WaKeystoreCipher.encrypt(credentials.advSecretKey))
                put("deviceJid", credentials.deviceJid)
                put("accountSignedDeviceIdentity", credentials.accountSignedDeviceIdentity)
                put("pushName", credentials.pushName)
            }
            writableDatabase.insertWithOnConflict("wa_credentials", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override suspend fun clear() {
        synchronized(this) {
            writableDatabase.delete("wa_credentials", null, null)
        }
    }

    // --- Observed Recent Chats ---

    @Synchronized
    fun recordChat(jid: String, name: String, isGroup: Boolean) {
        if (jid.isBlank() || jid.endsWith("@broadcast") || jid.endsWith("@newsletter")) return
        val cv = ContentValues().apply {
            put("jid", jid)
            put("name", name.trim().take(64).ifBlank { jid.substringBefore('@') })
            put("isGroup", if (isGroup) 1 else 0)
            put("lastSeenMs", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("wa_chats", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun recentChats(limit: Int = 25): List<ObservedChat> {
        val out = mutableListOf<ObservedChat>()
        readableDatabase.rawQuery(
            "SELECT jid, name, isGroup, lastSeenMs FROM wa_chats ORDER BY lastSeenMs DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(ObservedChat(c.getString(0), c.getString(1), c.getInt(2) != 0, c.getLong(3)))
            }
        }
        return out
    }
}
