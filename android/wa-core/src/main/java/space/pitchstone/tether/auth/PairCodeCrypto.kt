package space.pitchstone.tether.auth

import space.pitchstone.tether.crypto.Aead
import space.pitchstone.tether.crypto.Curve25519
import space.pitchstone.tether.crypto.Hkdf
import space.pitchstone.tether.crypto.KeyPair25519
import space.pitchstone.tether.crypto.X25519
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Exact Kotlin port of whatsmeow's `pair-code.go` for 8-character WhatsApp Multi-Device
 * phone-number linking (`link_code_companion_reg` stages `companion_hello` & `companion_finish`).
 */
internal object PairCodeCrypto {

    private const val LINKING_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTVWXYZ"
    private const val PBKDF2_ITERATIONS = 2 shl 16 // 131072
    private const val PBKDF2_KEY_BITS = 256
    private val rng = SecureRandom()

    data class CompanionHelloData(
        val ephemeralKeyPair: KeyPair25519,
        val wrappedEphemeralPub: ByteArray,
        val rawCode: String,
        val formattedCode: String,
    )

    data class CompanionFinishData(
        val wrappedKeyBundle: ByteArray,
        val advSecretKey: ByteArray,
    )

    /** Encodes 5 bytes (40 bits) into 8 characters using WhatsApp's custom Base32 alphabet. */
    fun encodeLinkingBase32(fiveBytes: ByteArray): String {
        require(fiveBytes.size == 5) { "linking code entropy must be exactly 5 bytes" }
        var bits = 0L
        for (b in fiveBytes) {
            bits = (bits shl 8) or (b.toLong() and 0xFFL)
        }
        val chars = CharArray(8)
        for (i in 7 downTo 0) {
            chars[i] = LINKING_ALPHABET[(bits and 0x1FL).toInt()]
            bits = bits ushr 5
        }
        return String(chars)
    }

    fun formatCode(raw8: String): String =
        if (raw8.length == 8) "${raw8.substring(0, 4)}-${raw8.substring(4)}" else raw8

    fun sanitizePhone(raw: String): String {
        val digits = raw.replace(Regex("[^0-9]"), "")
        require(digits.length > 6) { "Phone number is too short. Include your country code (e.g. 919876543210)." }
        require(!digits.startsWith("0")) { "Include country code without leading 0 (e.g. 919876543210)." }
        return digits
    }

    private fun pbkdf2Sha256(code: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(code.toCharArray(), salt, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun aesCtr(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    /** Stage 1 (`companion_hello`): generates ephemeral keypair, 8-char code, and 80-byte wrapped pubkey. */
    fun generateCompanionHello(): CompanionHelloData {
        val kp = Curve25519.generateKeyPair()
        val salt = ByteArray(32).also(rng::nextBytes)
        val iv = ByteArray(16).also(rng::nextBytes)
        val entropy = ByteArray(5).also(rng::nextBytes)
        val rawCode = encodeLinkingBase32(entropy)
        val linkKey = pbkdf2Sha256(rawCode, salt)
        val encryptedPub = aesCtr(linkKey, iv, kp.publicKey)

        val wrapped = ByteArray(80)
        salt.copyInto(wrapped, 0)
        iv.copyInto(wrapped, 32)
        encryptedPub.copyInto(wrapped, 48)
        return CompanionHelloData(
            ephemeralKeyPair = kp,
            wrappedEphemeralPub = wrapped,
            rawCode = rawCode,
            formattedCode = formatCode(rawCode),
        )
    }

    /**
     * Stage 2 (`companion_finish`): decrypts primary device's ephemeral pubkey using the 8-char code,
     * computes X25519 shared secrets, wraps key bundle with AES-256-GCM, and derives `advSecretKey`.
     */
    fun computeCompanionFinish(
        rawCode: String,
        companionEphemeralPriv: ByteArray,
        companionIdentityKey: KeyPair25519,
        wrappedPrimaryEphemeralPub: ByteArray,
        primaryIdentityPub: ByteArray,
    ): CompanionFinishData {
        require(wrappedPrimaryEphemeralPub.size >= 80) {
            "wrappedPrimaryEphemeralPub too short (${wrappedPrimaryEphemeralPub.size})"
        }
        require(primaryIdentityPub.size == 32) { "primaryIdentityPub must be 32 bytes" }

        val primarySalt = wrappedPrimaryEphemeralPub.copyOfRange(0, 32)
        val primaryIv = wrappedPrimaryEphemeralPub.copyOfRange(32, 48)
        val primaryEncPub = wrappedPrimaryEphemeralPub.copyOfRange(48, 80)

        val linkKey = pbkdf2Sha256(rawCode, primarySalt)
        val primaryEphemeralPub = aesCtr(linkKey, primaryIv, primaryEncPub)
        val ephemeralSharedSecret = X25519.sharedSecret(companionEphemeralPriv, primaryEphemeralPub)

        val advSecretRandom = ByteArray(32).also(rng::nextBytes)
        val keyBundleSalt = ByteArray(32).also(rng::nextBytes)
        val keyBundleNonce = ByteArray(12).also(rng::nextBytes)

        val bundleKey = Hkdf.derive(
            salt = keyBundleSalt,
            ikm = ephemeralSharedSecret,
            info = "link_code_pairing_key_bundle_encryption_key".toByteArray(Charsets.UTF_8),
            length = 32,
        )
        val plaintextBundle = companionIdentityKey.publicKey + primaryIdentityPub + advSecretRandom
        val encryptedBundle = Aead.encrypt(bundleKey, keyBundleNonce, ByteArray(0), plaintextBundle)
        val wrappedKeyBundle = keyBundleSalt + keyBundleNonce + encryptedBundle

        val identitySharedSecret = X25519.sharedSecret(companionIdentityKey.privateKey, primaryIdentityPub)
        val advSecret = Hkdf.derive(
            salt = ByteArray(0),
            ikm = ephemeralSharedSecret + identitySharedSecret + advSecretRandom,
            info = "adv_secret".toByteArray(Charsets.UTF_8),
            length = 32,
        )

        return CompanionFinishData(
            wrappedKeyBundle = wrappedKeyBundle,
            advSecretKey = advSecret,
        )
    }
}
