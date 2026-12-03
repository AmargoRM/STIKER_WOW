package com.soundsticker.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.soundsticker.app.providers.StickerStorage
import java.io.FileNotFoundException

/**
 * Official WhatsApp Third-Party Animated Sticker Pack ContentProvider (Zero login required).
 * Exposes saved 512x512 animated WebP stickers (<= 500 KB) to WhatsApp & WhatsApp Business
 * via `com.whatsapp.intent.action.ENABLE_STICKER_PACK`.
 */
class StickerContentProvider : ContentProvider() {

    companion object {
        const val STICKER_PACK_IDENTIFIER_IN_QUERY = "sticker_pack_identifier"
        const val STICKER_PACK_NAME_IN_QUERY = "sticker_pack_name"
        const val STICKER_PACK_PUBLISHER_IN_QUERY = "sticker_pack_publisher"
        const val STICKER_PACK_ICON_IN_QUERY = "sticker_pack_icon"
        const val ANDROID_APP_DOWNLOAD_LINK_IN_QUERY = "android_play_store_link"
        const val IOS_APP_DOWNLOAD_LINK_IN_QUERY = "ios_app_download_link"
        const val PUBLISHER_EMAIL = "sticker_pack_publisher_email"
        const val PUBLISHER_WEBSITE = "sticker_pack_publisher_website"
        const val PRIVACY_POLICY_WEBSITE = "sticker_pack_privacy_policy_website"
        const val LICENSE_AGREEMENT_WEBSITE = "sticker_pack_license_agreement_website"
        const val IMAGE_DATA_VERSION = "image_data_version"
        const val AVOID_CACHE = "whatsapp_will_not_cache_stickers"
        const val ANIMATED_STICKER_PACK = "animated_sticker_pack"

        const val STICKER_FILE_NAME_IN_QUERY = "sticker_file_name"
        const val STICKER_FILE_EMOJI_IN_QUERY = "sticker_emoji"
        const val STICKER_FILE_ACCESSIBILITY_TEXT_IN_QUERY = "sticker_accessibility_text"

        const val METADATA = "metadata"
        const val STICKERS = "stickers"
        const val STICKERS_ASSET = "stickers_asset"
        const val TRAY_ICON_FILE = "tray.png"

        private const val METADATA_CODE = 1
        private const val METADATA_CODE_FOR_SINGLE_PACK = 2
        private const val STICKERS_CODE = 3
        private const val STICKERS_ASSET_CODE = 4

        private val STARTER_FILES = listOf("starter_1.webp", "starter_2.webp")

        fun authorityFor(packageName: String): String = "$packageName.stickercontentprovider"
    }

    private val matcher = UriMatcher(UriMatcher.NO_MATCH)
    private lateinit var authority: String

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        authority = authorityFor(ctx.packageName)
        matcher.addURI(authority, METADATA, METADATA_CODE)
        matcher.addURI(authority, "$METADATA/*", METADATA_CODE_FOR_SINGLE_PACK)
        matcher.addURI(authority, "$STICKERS/*", STICKERS_CODE)
        matcher.addURI(authority, "$STICKERS_ASSET/*/*", STICKERS_ASSET_CODE)
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val ctx = context ?: throw IllegalStateException("Context missing")
        val storage = StickerStorage(ctx.filesDir)
        return when (matcher.match(uri)) {
            METADATA_CODE, METADATA_CODE_FOR_SINGLE_PACK -> buildPackMetadataCursor(uri, storage)
            STICKERS_CODE -> buildStickersCursor(uri, storage)
            else -> throw IllegalArgumentException("Unknown URI: $uri")
        }
    }

    private fun buildPackMetadataCursor(uri: Uri, storage: StickerStorage): Cursor {
        val cursor = MatrixCursor(
            arrayOf(
                STICKER_PACK_IDENTIFIER_IN_QUERY,
                STICKER_PACK_NAME_IN_QUERY,
                STICKER_PACK_PUBLISHER_IN_QUERY,
                STICKER_PACK_ICON_IN_QUERY,
                ANDROID_APP_DOWNLOAD_LINK_IN_QUERY,
                IOS_APP_DOWNLOAD_LINK_IN_QUERY,
                PUBLISHER_EMAIL,
                PUBLISHER_WEBSITE,
                PRIVACY_POLICY_WEBSITE,
                LICENSE_AGREEMENT_WEBSITE,
                IMAGE_DATA_VERSION,
                AVOID_CACHE,
                ANIMATED_STICKER_PACK
            )
        )

        val requestedId = if (matcher.match(uri) == METADATA_CODE_FOR_SINGLE_PACK) uri.lastPathSegment else null
        if (requestedId == null || requestedId == StickerStorage.PACK_ID) {
            val (packName, publisher, version) = storage.getPackMeta()
            cursor.newRow().apply {
                add(StickerStorage.PACK_ID)
                add(packName)
                add(publisher)
                add(TRAY_ICON_FILE)
                add("")
                add("")
                add("")
                add("")
                add("")
                add("")
                add(version.toString())
                add(0) // allow cache
                add(1) // animated_sticker_pack = true
            }
        }
        context?.contentResolver?.let { cursor.setNotificationUri(it, uri) }
        return cursor
    }

    private fun buildStickersCursor(uri: Uri, storage: StickerStorage): Cursor {
        val cursor = MatrixCursor(
            arrayOf(
                STICKER_FILE_NAME_IN_QUERY,
                STICKER_FILE_EMOJI_IN_QUERY,
                STICKER_FILE_ACCESSIBILITY_TEXT_IN_QUERY
            )
        )
        val requestedId = uri.lastPathSegment
        if (requestedId == StickerStorage.PACK_ID) {
            // WhatsApp allows max 30 stickers per pack and requires at least 3 valid 512x512 animated WebPs <= 500 KB
            val validUserStickers = storage.list()
                .filter { item ->
                    val f = storage.findWebpByFileName(item.webpFile)
                    val side = item.info.optInt("lado", 512)
                    f != null && f.length() in 1..500_000L && side == 512
                }
                .take(30)

            for (item in validUserStickers) {
                cursor.addRow(arrayOf(item.webpFile, "😂,🔥", item.name))
            }

            // If the user has fewer than 3 custom stickers so far, pad with starter animated stickers
            // so WhatsApp accepts the pack immediately on sticker #1!
            val neededPad = maxOf(0, 3 - validUserStickers.size)
            for (i in 0 until minOf(neededPad, STARTER_FILES.size)) {
                cursor.addRow(arrayOf(STARTER_FILES[i], "🎵,✨", "SoundSticker"))
            }
            // Edge case: 0 user stickers -> add 3rd entry only if needed (user always has >= 1 when clicking Add)
        }
        context?.contentResolver?.let { cursor.setNotificationUri(it, uri) }
        return cursor
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        if (matcher.match(uri) != STICKERS_ASSET_CODE) {
            throw FileNotFoundException("Unsupported asset URI: $uri")
        }
        val ctx = context ?: throw FileNotFoundException("Context missing")
        val segments = uri.pathSegments
        if (segments.size != 3) throw FileNotFoundException("Invalid URI segments: $uri")
        val packId = segments[1]
        val fileName = segments[2]
        if (packId != StickerStorage.PACK_ID) throw FileNotFoundException("Unknown pack: $packId")

        // Tray icon or starter pad animated WebP — materialize once to internal storage so ParcelFileDescriptor always succeeds
        if (fileName == TRAY_ICON_FILE || fileName in STARTER_FILES) {
            val outDir = java.io.File(ctx.filesDir, "stickers/_pack_assets").apply { mkdirs() }
            val outFile = java.io.File(outDir, fileName)
            if (!outFile.exists() || outFile.length() == 0L) {
                ctx.assets.open("pack/$fileName").use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
            }
            val pfd = ParcelFileDescriptor.open(outFile, ParcelFileDescriptor.MODE_READ_ONLY)
            return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
        }

        // User-created 512x512 animated WebP from internal stickers storage
        val storage = StickerStorage(ctx.filesDir)
        val file = storage.findWebpByFileName(fileName)
            ?: throw FileNotFoundException("Sticker not found: $fileName")
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun getType(uri: Uri): String = when (matcher.match(uri)) {
        METADATA_CODE -> "vnd.android.cursor.dir/vnd.$authority.$METADATA"
        METADATA_CODE_FOR_SINGLE_PACK -> "vnd.android.cursor.item/vnd.$authority.$METADATA"
        STICKERS_CODE -> "vnd.android.cursor.dir/vnd.$authority.$STICKERS"
        STICKERS_ASSET_CODE -> if (uri.lastPathSegment == TRAY_ICON_FILE) "image/png" else "image/webp"
        else -> throw IllegalArgumentException("Unknown URI: $uri")
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Read-only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read-only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read-only")
}
