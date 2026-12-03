package space.pitchstone.tether.client

import space.pitchstone.tether.media.MediaUploader
import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/**
 * Exact protobuf wire serializer for WhatsApp Audio Stickers:
 *   Message {
 *     field 134 (audioStickerMessage: FutureProofMessage) {
 *       field 1 (message: Message) {
 *         field 26 (stickerMessage: StickerMessage) {
 *           ... standard StickerMessage fields ...
 *           field 26 (audioMessage: AudioMessage) { ... }
 *         }
 *       }
 *     }
 *   }
 *
 * Also wraps into `DeviceSentMessage` (field 31) for sending to our own devices (Self Chat / phone sync),
 * and applies WhatsApp v2 Signal padding (`padMessage`).
 */
internal object AudioStickerProto {

    private const val WIRE_VARINT = 0
    private const val WIRE_LEN = 2
    private val rng = SecureRandom()

    private class PbWriter {
        private val out = ByteArrayOutputStream()

        fun varintField(field: Int, value: Long) {
            writeVarint(((field shl 3) or WIRE_VARINT).toLong())
            writeVarint(value)
        }

        fun boolField(field: Int, value: Boolean) {
            varintField(field, if (value) 1L else 0L)
        }

        fun bytesField(field: Int, value: ByteArray) {
            writeVarint(((field shl 3) or WIRE_LEN).toLong())
            writeVarint(value.size.toLong())
            out.write(value)
        }

        fun stringField(field: Int, value: String) {
            bytesField(field, value.toByteArray(Charsets.UTF_8))
        }

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun writeVarint(value: Long) {
            var v = value
            while (true) {
                val b = (v and 0x7FL).toInt()
                v = v ushr 7
                if (v != 0L) out.write(b or 0x80) else { out.write(b); break }
            }
        }
    }

    /** Encodes `Message.AudioMessage` matching WAProto field numbers. */
    fun encodeAudioMessage(audio: MediaUploader.UploadedMedia, seconds: Int): ByteArray {
        val w = PbWriter()
        w.stringField(1, audio.url)
        w.stringField(2, "audio/ogg; codecs=opus")
        w.bytesField(3, audio.fileSha256)
        w.varintField(4, audio.fileLength)
        w.varintField(5, maxOf(1, seconds).toLong())
        w.boolField(6, false) // ptt = false
        w.bytesField(7, audio.mediaKey)
        w.bytesField(8, audio.fileEncSha256)
        w.stringField(9, audio.directPath)
        w.varintField(10, audio.mediaKeyTimestamp)
        return w.toByteArray()
    }

    /** Encodes `Message.StickerMessage`, optionally embedding `AudioMessage` in field 26. */
    fun encodeStickerMessage(
        sticker: MediaUploader.UploadedMedia,
        width: Int,
        height: Int,
        isAnimated: Boolean,
        embeddedAudioBytes: ByteArray?,
    ): ByteArray {
        val w = PbWriter()
        w.stringField(1, sticker.url)
        w.bytesField(2, sticker.fileSha256)
        w.bytesField(3, sticker.fileEncSha256)
        w.bytesField(4, sticker.mediaKey)
        w.stringField(5, "image/webp")
        w.varintField(6, height.toLong())
        w.varintField(7, width.toLong())
        w.stringField(8, sticker.directPath)
        w.varintField(9, sticker.fileLength)
        w.varintField(10, sticker.mediaKeyTimestamp)
        w.boolField(13, isAnimated)
        w.varintField(18, System.currentTimeMillis()) // stickerSentTs
        w.boolField(19, false) // isAvatar
        w.boolField(20, false) // isAiSticker
        w.boolField(21, false) // isLottie
        if (embeddedAudioBytes != null) {
            w.bytesField(26, embeddedAudioBytes) // oneof audio { AudioMessage audioMessage = 26 }
        }
        return w.toByteArray()
    }

    /**
     * Builds the top-level `Message` bytes:
     * - With audio: `134 (FutureProofMessage) -> 1 (Message) -> 26 (StickerMessage + 26: AudioMessage)`
     * - Without audio: `26 (StickerMessage)`
     */
    fun buildTopLevelStickerMessage(
        sticker: MediaUploader.UploadedMedia,
        audio: MediaUploader.UploadedMedia?,
        audioSeconds: Int,
        width: Int = 512,
        height: Int = 512,
        isAnimated: Boolean = true,
    ): ByteArray {
        if (audio == null) {
            val stickerBytes = encodeStickerMessage(sticker, width, height, isAnimated, null)
            return PbWriter().apply { bytesField(26, stickerBytes) }.toByteArray()
        }

        val audioBytes = encodeAudioMessage(audio, audioSeconds)
        val stickerWithAudio = encodeStickerMessage(sticker, width, height, isAnimated, audioBytes)
        val innerMessage = PbWriter().apply { bytesField(26, stickerWithAudio) }.toByteArray()
        val futureProof = PbWriter().apply { bytesField(1, innerMessage) }.toByteArray()
        val msgSecret = ByteArray(32).also(rng::nextBytes)
        val msgContextInfo = PbWriter().apply { bytesField(3, msgSecret) }.toByteArray()
        return PbWriter().apply {
            bytesField(134, futureProof)
            bytesField(35, msgContextInfo)
        }.toByteArray()
    }

    /**
     * Wraps a serialized `Message` inside `Message.deviceSentMessage` (field 31) for syncing
     * to our own devices (primary phone `device 0` and other linked devices).
     */
    fun wrapDeviceSentMessage(destinationJid: String, innerMessageBytes: ByteArray): ByteArray {
        val dsm = PbWriter().apply {
            stringField(1, destinationJid)
            bytesField(2, innerMessageBytes)
        }.toByteArray()
        return PbWriter().apply { bytesField(31, dsm) }.toByteArray()
    }

    /** WhatsApp v2 Signal plaintext padding (exact port of whatsmeow `padMessage`). */
    fun padMessage(plaintext: ByteArray): ByteArray {
        val b = ByteArray(1).also(rng::nextBytes)
        var padLen = b[0].toInt() and 0x0F
        if (padLen == 0) padLen = 0x0F
        val out = ByteArray(plaintext.size + padLen)
        plaintext.copyInto(out, 0)
        for (i in plaintext.size until out.size) {
            out[i] = padLen.toByte()
        }
        return out
    }
}
