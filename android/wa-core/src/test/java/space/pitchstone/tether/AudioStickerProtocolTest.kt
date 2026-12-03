package space.pitchstone.tether

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import space.pitchstone.tether.auth.PairCodeCrypto
import space.pitchstone.tether.client.AudioStickerProto
import space.pitchstone.tether.crypto.Curve25519
import space.pitchstone.tether.media.MediaCrypto
import space.pitchstone.tether.media.MediaKind
import space.pitchstone.tether.media.MediaUploader
import space.pitchstone.tether.proto.Proto
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class AudioStickerProtocolTest {

    @Test
    fun pairCode_base32AndSanitizePhone() {
        val code = PairCodeCrypto.encodeLinkingBase32(byteArrayOf(0, 0, 0, 0, 0))
        assertEquals("11111111", code)
        assertEquals("1111-1111", PairCodeCrypto.formatCode(code))

        assertEquals("919876543210", PairCodeCrypto.sanitizePhone("+91 98765-43210"))
    }

    @Test
    fun pairCode_fullHelloAndFinishCryptoRoundTrip() {
        val hello = PairCodeCrypto.generateCompanionHello()
        assertEquals(8, hello.rawCode.length)
        assertEquals(9, hello.formattedCode.length)
        assertEquals(80, hello.wrappedEphemeralPub.size)

        // Simulate primary phone wrapping its ephemeral pubkey with the same 8-char code
        val primaryEph = Curve25519.generateKeyPair()
        val primaryIdent = Curve25519.generateKeyPair()
        val salt = ByteArray(32) { (it + 7).toByte() }
        val iv = ByteArray(16) { (it + 3).toByte() }
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(hello.rawCode.toCharArray(), salt, 2 shl 16, 256)).encoded
        val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }
        val wrappedPrimary = salt + iv + cipher.doFinal(primaryEph.publicKey)

        val compIdent = Curve25519.generateKeyPair()
        val finish = PairCodeCrypto.computeCompanionFinish(
            rawCode = hello.rawCode,
            companionEphemeralPriv = hello.ephemeralKeyPair.privateKey,
            companionIdentityKey = compIdent,
            wrappedPrimaryEphemeralPub = wrappedPrimary,
            primaryIdentityPub = primaryIdent.publicKey,
        )
        assertEquals(32, finish.advSecretKey.size)
        // 32 salt + 12 nonce + (96 plaintext + 16 GCM tag) = 156 bytes
        assertEquals(156, finish.wrappedKeyBundle.size)
    }

    @Test
    fun mediaUploader_encryptRoundTripsWithMediaCryptoDecrypt() {
        val webpPlain = "RIFFxxxxWEBPVP8Xanimatedstickerpayload1234567890".toByteArray()
        val encWebp = MediaUploader.encryptMedia(webpPlain, MediaKind.STICKER)
        val decWebp = MediaCrypto.decrypt(
            encWebp.encryptedPayload,
            MediaCrypto.keys(encWebp.mediaKey, MediaKind.STICKER),
            encWebp.fileEncSha256,
            encWebp.fileSha256,
        )
        assertArrayEquals(webpPlain, decWebp)

        val oggPlain = "OggS\u0000\u0002OpusHeadOpusTagsAudioDataPayload".toByteArray()
        val encOgg = MediaUploader.encryptMedia(oggPlain, MediaKind.AUDIO)
        val decOgg = MediaCrypto.decrypt(
            encOgg.encryptedPayload,
            MediaCrypto.keys(encOgg.mediaKey, MediaKind.AUDIO),
            encOgg.fileEncSha256,
            encOgg.fileSha256,
        )
        assertArrayEquals(oggPlain, decOgg)
    }

    @Test
    fun audioStickerProto_buildsExact134_1_26_26WireStructureAndPadsCleanly() {
        val dummyMedia = MediaUploader.UploadedMedia(
            url = "https://mmg.whatsapp.net/o1/v/t62/test",
            directPath = "/o1/v/t62/test",
            mediaKey = ByteArray(32) { 1 },
            fileSha256 = ByteArray(32) { 2 },
            fileEncSha256 = ByteArray(32) { 3 },
            fileLength = 12345L,
            mediaKeyTimestamp = 1796118000L,
        )
        val msgBytes = AudioStickerProto.buildTopLevelStickerMessage(
            sticker = dummyMedia,
            audio = dummyMedia,
            audioSeconds = 5,
            width = 512,
            height = 512,
            isAnimated = true,
        )
        val topFields = Proto.lengthDelimitedFields(msgBytes)
        assertNotNull("Expected field 134 (audioStickerMessage)", topFields[134])
        assertNotNull("Expected field 35 (messageContextInfo)", topFields[35])

        val fpFields = Proto.lengthDelimitedFields(topFields[134]!!)
        assertNotNull("Expected FutureProofMessage field 1 (message)", fpFields[1])

        val innerMsgFields = Proto.lengthDelimitedFields(fpFields[1]!!)
        assertNotNull("Expected inner Message field 26 (stickerMessage)", innerMsgFields[26])

        val stickerFields = Proto.lengthDelimitedFields(innerMsgFields[26]!!)
        assertNotNull("Expected StickerMessage field 26 (audioMessage)", stickerFields[26])
        assertEquals("image/webp", String(stickerFields[5]!!, Charsets.UTF_8))

        val audioFields = Proto.lengthDelimitedFields(stickerFields[26]!!)
        assertEquals("audio/ogg; codecs=opus", String(audioFields[2]!!, Charsets.UTF_8))

        // DeviceSentMessage wrapper
        val dsm = AudioStickerProto.wrapDeviceSentMessage("919876543210@s.whatsapp.net", msgBytes)
        val dsmTop = Proto.lengthDelimitedFields(dsm)
        assertNotNull(dsmTop[31])

        // Padding check
        val padded = AudioStickerProto.padMessage(msgBytes)
        val padLen = padded.last().toInt() and 0xFF
        assertTrue(padLen in 1..15)
        assertArrayEquals(msgBytes, padded.copyOfRange(0, padded.size - padLen))
    }
}
