package com.soundsticker.app.providers

import com.soundsticker.app.security.SecurityValidators
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.UUID

data class SavedSticker(
    val id: String,
    val name: String,
    val createdAt: Long,
    val webpFile: String,
    val oggFile: String,
    val info: JSONObject
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("createdAt", createdAt)
        put("webpFile", webpFile)
        put("oggFile", oggFile)
        put("info", info)
    }
}

/**
 * Local file-backed repository for created SoundStickers (.webp + .ogg + index.json + pack_meta.json).
 * Tracks `packVersion` (`image_data_version`) so WhatsApp automatically refreshes the pack when stickers change.
 */
class StickerStorage(private val rootDir: File) {
    private val stickersDir = File(rootDir, "stickers")
    private val indexFile = File(stickersDir, "index.json")
    private val metaFile = File(stickersDir, "pack_meta.json")

    companion object {
        const val PACK_ID = "soundsticker_animated_pack_1"
        const val DEFAULT_PACK_NAME = "Sticker WOW"
        const val DEFAULT_PUBLISHER = "Garúa"
        const val MAX_SAVED_STICKERS = 100
    }

    @Synchronized
    fun getPackMeta(): Triple<String, String, Int> {
        if (!metaFile.exists()) return Triple(DEFAULT_PACK_NAME, DEFAULT_PUBLISHER, 1)
        return try {
            val obj = JSONObject(metaFile.readText())
            Triple(
                obj.optString("name", DEFAULT_PACK_NAME).ifBlank { DEFAULT_PACK_NAME },
                obj.optString("publisher", DEFAULT_PUBLISHER).ifBlank { DEFAULT_PUBLISHER },
                maxOf(1, obj.optInt("version", 1))
            )
        } catch (_: Exception) {
            Triple(DEFAULT_PACK_NAME, DEFAULT_PUBLISHER, 1)
        }
    }

    @Synchronized
    fun updatePackMeta(packName: String?, publisher: String?, bumpVersion: Boolean = true): Int {
        val (curName, curPub, curVer) = getPackMeta()
        val newName = packName?.trim()?.take(128)?.ifBlank { curName } ?: curName
        val newPub = publisher?.trim()?.take(128)?.ifBlank { curPub } ?: curPub
        val newVer = if (bumpVersion) curVer + 1 else curVer
        stickersDir.mkdirs()
        metaFile.writeText(
            JSONObject().apply {
                put("name", newName)
                put("publisher", newPub)
                put("version", newVer)
            }.toString()
        )
        return newVer
    }

    @Synchronized
    fun save(
        name: String,
        webpBytes: ByteArray,
        oggBytes: ByteArray,
        info: JSONObject,
        packName: String? = null,
        publisher: String? = null
    ): SavedSticker {
        stickersDir.mkdirs()
        val id = "stk_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val webpName = "$id.webp"
        val oggName = "$id.ogg"

        File(stickersDir, webpName).writeBytes(webpBytes)
        if (oggBytes.isNotEmpty()) {
            File(stickersDir, oggName).writeBytes(oggBytes)
        }

        val item = SavedSticker(
            id = id,
            name = name.trim().ifBlank { "Sound Sticker" }.take(80),
            createdAt = System.currentTimeMillis(),
            webpFile = webpName,
            oggFile = if (oggBytes.isNotEmpty()) oggName else "",
            info = info
        )
        val existing = list().toMutableList()
        existing.add(0, item)
        // Enforce bounded storage quota so local storage cannot grow unbounded
        while (existing.size > MAX_SAVED_STICKERS) {
            val removed = existing.removeAt(existing.lastIndex)
            File(stickersDir, removed.webpFile).delete()
            if (removed.oggFile.isNotBlank()) File(stickersDir, removed.oggFile).delete()
        }
        writeIndex(existing)
        updatePackMeta(packName, publisher, bumpVersion = true)
        return item
    }

    @Synchronized
    fun list(): List<SavedSticker> {
        if (!indexFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(indexFile.readText())
            val out = mutableListOf<SavedSticker>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val webp = obj.optString("webpFile", "")
                val ogg = obj.optString("oggFile", "")
                if (id.isBlank() || webp.isBlank() || !File(stickersDir, webp).exists()) continue
                out.add(
                    SavedSticker(
                        id = id,
                        name = obj.optString("name", "Sound Sticker"),
                        createdAt = obj.optLong("createdAt", 0L),
                        webpFile = webp,
                        oggFile = if (ogg.isNotBlank() && File(stickersDir, ogg).exists()) ogg else "",
                        info = obj.optJSONObject("info") ?: JSONObject()
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun findWebpByFileName(fileName: String): File? {
        val safeName = File(fileName).name
        if (!safeName.endsWith(".webp", true) || safeName.contains("..")) return null
        val f = File(stickersDir, safeName)
        if (!SecurityValidators.isContainedInDirectory(stickersDir, f)) return null
        return if (f.exists() && f.length() > 0) f else null
    }

    @Synchronized
    fun readPayloadBase64(id: String): Triple<String, String, JSONObject>? {
        val item = list().firstOrNull { it.id == id } ?: return null
        val webpFile = File(stickersDir, item.webpFile)
        if (!webpFile.exists()) return null
        val enc = Base64.getEncoder()
        val oggB64 = if (item.oggFile.isNotBlank()) {
            val f = File(stickersDir, item.oggFile)
            if (f.exists()) enc.encodeToString(f.readBytes()) else ""
        } else ""
        return Triple(enc.encodeToString(webpFile.readBytes()), oggB64, item.info)
    }

    @Synchronized
    fun getStickerFiles(id: String): Pair<File, File?>? {
        val item = list().firstOrNull { it.id == id } ?: return null
        val webpFile = File(stickersDir, item.webpFile)
        if (!webpFile.exists()) return null
        val oggFile = if (item.oggFile.isNotBlank()) File(stickersDir, item.oggFile).takeIf { it.exists() } else null
        return webpFile to oggFile
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val existing = list()
        val target = existing.firstOrNull { it.id == id } ?: return false
        File(stickersDir, target.webpFile).delete()
        if (target.oggFile.isNotBlank()) File(stickersDir, target.oggFile).delete()
        writeIndex(existing.filter { it.id != id })
        updatePackMeta(null, null, bumpVersion = true)
        return true
    }

    private fun writeIndex(items: List<SavedSticker>) {
        stickersDir.mkdirs()
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        indexFile.writeText(arr.toString())
    }
}
