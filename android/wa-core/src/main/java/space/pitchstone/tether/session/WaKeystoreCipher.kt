package space.pitchstone.tether.session

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed AndroidKeyStore AES-256-GCM encryption for WhatsApp Signal private keys,
 * Noise keys, ADV secrets, and Signal sessions stored at rest in `soundsticker_wa.db`.
 *
 * Wire format: `MAGIC("SSE1", 4 bytes) || IV(12 bytes) || GCM_CIPHERTEXT_AND_TAG(N + 16 bytes)`.
 * Legacy unencrypted blobs (without `SSE1` header) are transparently readable during migration
 * and automatically encrypted on the next write.
 */
internal object WaKeystoreCipher {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "soundsticker_wa_db_key_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128
    private val MAGIC = byteArrayOf('S'.code.toByte(), 'S'.code.toByte(), 'E'.code.toByte(), '1'.code.toByte())

    @Volatile
    private var cachedKey: SecretKey? = null

    private fun getOrCreateKey(): SecretKey? {
        cachedKey?.let { return it }
        return synchronized(this) {
            cachedKey?.let { return@synchronized it }
            val key = runCatching {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                (ks.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
                    val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                    val spec = KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .setRandomizedEncryptionRequired(true)
                        .build()
                    kg.init(spec)
                    kg.generateKey()
                }
            }.getOrNull()
            cachedKey = key
            key
        }
    }

    fun isEncrypted(blob: ByteArray): Boolean =
        blob.size > MAGIC.size + IV_LEN + 16 &&
            blob[0] == MAGIC[0] &&
            blob[1] == MAGIC[1] &&
            blob[2] == MAGIC[2] &&
            blob[3] == MAGIC[3]

    fun encrypt(plaintext: ByteArray): ByteArray {
        val key = getOrCreateKey() ?: return plaintext
        return encryptWithKey(plaintext, key)
    }

    fun decrypt(stored: ByteArray): ByteArray {
        if (!isEncrypted(stored)) return stored // Seamless migration for pre-encryption rows
        val key = getOrCreateKey()
            ?: throw IllegalStateException("AndroidKeyStore unavailable to decrypt stored credentials")
        return decryptWithKey(stored, key)
    }

    /** Testable AES-256-GCM envelope helper used by both production AndroidKeyStore and JVM security tests. */
    internal fun encryptWithKey(plaintext: ByteArray, key: SecretKey): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv != null && iv.size == IV_LEN) { "Unexpected GCM IV length" }
        val ct = cipher.doFinal(plaintext)
        val out = ByteArray(MAGIC.size + IV_LEN + ct.size)
        MAGIC.copyInto(out, 0)
        iv.copyInto(out, MAGIC.size)
        ct.copyInto(out, MAGIC.size + IV_LEN)
        return out
    }

    internal fun decryptWithKey(stored: ByteArray, key: SecretKey): ByteArray {
        if (!isEncrypted(stored)) return stored
        val iv = stored.copyOfRange(MAGIC.size, MAGIC.size + IV_LEN)
        val ct = stored.copyOfRange(MAGIC.size + IV_LEN, stored.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ct)
    }

    /** Generates an ephemeral AES-256 key (for JVM unit tests only). */
    internal fun generateEphemeralTestKey(): SecretKey {
        val kg = KeyGenerator.getInstance("AES")
        kg.init(256, SecureRandom())
        return kg.generateKey()
    }
}
