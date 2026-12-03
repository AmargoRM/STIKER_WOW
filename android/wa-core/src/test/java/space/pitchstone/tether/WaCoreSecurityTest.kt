package space.pitchstone.tether

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import space.pitchstone.tether.media.MediaUploader
import space.pitchstone.tether.session.WaKeystoreCipher
import javax.crypto.AEADBadTagException

class WaCoreSecurityTest {

    @Test
    fun breach_keystoreCipherEncryptsDetectsTamperingAndMigratesLegacy() {
        val key = WaKeystoreCipher.generateEphemeralTestKey()
        val wrongKey = WaKeystoreCipher.generateEphemeralTestKey()
        val secretKeyMaterial = ByteArray(32) { (it * 7 + 3).toByte() }

        val enc1 = WaKeystoreCipher.encryptWithKey(secretKeyMaterial, key)
        val enc2 = WaKeystoreCipher.encryptWithKey(secretKeyMaterial, key)
        assertTrue("Envelope must carry SSE1 header", WaKeystoreCipher.isEncrypted(enc1))
        assertFalse("Ciphertext must not equal plaintext", enc1.contentEquals(secretKeyMaterial))
        assertFalse("Fresh GCM IV must randomize every encryption", enc1.contentEquals(enc2))

        // Valid decrypt round-trip
        assertArrayEquals(secretKeyMaterial, WaKeystoreCipher.decryptWithKey(enc1, key))

        // Tamper test: flip 1 bit in ciphertext/auth tag -> must throw AEADBadTagException
        val tampered = enc1.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        try {
            WaKeystoreCipher.decryptWithKey(tampered, key)
            fail("Expected AEADBadTagException on tampered ciphertext")
        } catch (_: AEADBadTagException) {
            // expected
        }

        // Wrong-key test -> must throw AEADBadTagException
        try {
            WaKeystoreCipher.decryptWithKey(enc1, wrongKey)
            fail("Expected AEADBadTagException on wrong decryption key")
        } catch (_: AEADBadTagException) {
            // expected
        }

        // Legacy plaintext migration (no SSE1 header) passes through cleanly
        assertFalse(WaKeystoreCipher.isEncrypted(secretKeyMaterial))
        assertArrayEquals(secretKeyMaterial, WaKeystoreCipher.decryptWithKey(secretKeyMaterial, key))
    }

    @Test
    fun breach_mediaUploaderBlocksSsrfAndUntrustedHosts() {
        assertTrue(MediaUploader.isAllowedMediaHost("mmg.whatsapp.net"))
        assertTrue(MediaUploader.isAllowedMediaHost("media-bom2-1.cdn.whatsapp.net"))
        assertTrue(MediaUploader.isAllowedMediaHost("scontent.fbcdn.net"))

        val badHosts = listOf(
            "127.0.0.1",
            "169.254.169.254",
            "evil.com",
            "evil-whatsapp.net",
            "mmg.whatsapp.net@evil.com",
            "mmg.whatsapp.net/../../pwn",
            "mmg.whatsapp.net:8443",
            "",
        )
        for (h in badHosts) {
            assertFalse("Must block untrusted media host: $h", MediaUploader.isAllowedMediaHost(h))
        }
    }

    @Test
    fun breach_logMaskingRedactsPhoneNumbersAndJids() {
        assertEquals("***10", WaLog.maskId("919876543210@s.whatsapp.net"))
        assertEquals("***10", WaLog.maskId("919876543210:42@s.whatsapp.net"))
        assertEquals("***10", WaLog.maskId("919876543210"))
        assertEquals("<none>", WaLog.maskId(null))
        assertFalse(WaLog.maskId("919876543210@s.whatsapp.net").contains("987654"))
    }
}
