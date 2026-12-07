package com.hozinking.stickermaker

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Content provider untuk import pack pihak ketiga WhatsApp.
 *
 * Mengikuti protokol resmi (sample sticker pack WhatsApp):
 *   content://<authority>/sticker_packs
 *       -> metadata semua pack
 *   content://<authority>/sticker_packs/<identifier>
 *       -> metadata satu pack
 *   content://<authority>/sticker_packs/<identifier>/stickers
 *       -> daftar stiker (image_file, emojis)
 *   content://<authority>/sticker_packs/<identifier>/stickers/<image_file>
 *       -> satu stiker
 *   content://<authority>/sticker_packs/<identifier>/tray
 *       -> tray image (lewat openFile)
 *
 * WhatsApp (com.whatsapp) membaca provider ini lewat
 * StickerContentProviderFetcher dan mengecek version code aplikasi
 * lewat provider whitelist-nya. File disajikan dari filesDir aplikasi
 * (sticker_packs/<identifier>/...), bukan dari assets.
 *
 * Kolom metadata mengikuti skema sample: identifier, name, publisher,
 * tray_image_file, publisher_email, publisher_website,
 * privacy_policy_website, license_agreement_website,
 * image_data_version, avoid_cache, animated_sticker_pack.
 * Tidak ada kolom audio — skema resmi memang image/webp saja.
 */
class StickerContentProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.hozinking.stickermaker.stickercontentprovider"

        private const val CODE_PACKS = 1
        private const val CODE_PACK = 2
        private const val CODE_STICKERS = 3
        private const val CODE_STICKER = 4
        private const val CODE_TRAY = 5

        private val PACK_COLUMNS = arrayOf(
            "identifier",
            "name",
            "publisher",
            "tray_image_file",
            "publisher_email",
            "publisher_website",
            "privacy_policy_website",
            "license_agreement_website",
            "image_data_version",
            "avoid_cache",
            "animated_sticker_pack",
        )
        private val STICKER_COLUMNS = arrayOf("image_file", "emojis")

        private val MATCHER = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "sticker_packs", CODE_PACKS)
            addURI(AUTHORITY, "sticker_packs/*", CODE_PACK)
            addURI(AUTHORITY, "sticker_packs/*/stickers", CODE_STICKERS)
            addURI(AUTHORITY, "sticker_packs/*/stickers/*", CODE_STICKER)
            addURI(AUTHORITY, "sticker_packs/*/tray", CODE_TRAY)
        }
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val ctx = context ?: return null
        return when (MATCHER.match(uri)) {
            CODE_PACKS -> {
                val cursor = MatrixCursor(PACK_COLUMNS)
                for (pack in PackStore.listPacks(ctx)) addPackRow(cursor, pack)
                cursor
            }
            CODE_PACK -> {
                val id = uri.pathSegments.getOrNull(1) ?: return null
                val pack = PackStore.readPack(ctx, id) ?: return null
                MatrixCursor(PACK_COLUMNS).also { addPackRow(it, pack) }
            }
            CODE_STICKERS -> {
                val id = uri.pathSegments.getOrNull(1) ?: return null
                val pack = PackStore.readPack(ctx, id) ?: return null
                val cursor = MatrixCursor(STICKER_COLUMNS)
                for (sticker in pack.stickers) {
                    cursor.newRow()
                        .add("image_file", sticker.imageFile)
                        .add("emojis", sticker.emojis.joinToString(","))
                }
                cursor
            }
            CODE_STICKER -> {
                val id = uri.pathSegments.getOrNull(1) ?: return null
                val file = uri.pathSegments.getOrNull(3) ?: return null
                val pack = PackStore.readPack(ctx, id) ?: return null
                val sticker = pack.stickers.firstOrNull { it.imageFile == file } ?: return null
                MatrixCursor(STICKER_COLUMNS).also {
                    it.newRow()
                        .add("image_file", sticker.imageFile)
                        .add("emojis", sticker.emojis.joinToString(","))
                }
            }
            CODE_TRAY -> {
                val id = uri.pathSegments.getOrNull(1) ?: return null
                val pack = PackStore.readPack(ctx, id) ?: return null
                MatrixCursor(arrayOf("tray_image_file")).also {
                    it.newRow().add("tray_image_file", pack.trayImageFile)
                }
            }
            else -> null
        }
    }

    private fun addPackRow(cursor: MatrixCursor, pack: StickerPack) {
        cursor.newRow()
            .add("identifier", pack.identifier)
            .add("name", pack.name)
            .add("publisher", pack.publisher)
            .add("tray_image_file", pack.trayImageFile)
            .add("publisher_email", "")
            .add("publisher_website", "")
            .add("privacy_policy_website", "")
            .add("license_agreement_website", "")
            .add("image_data_version", "1")
            .add("avoid_cache", 0)
            .add("animated_sticker_pack", 0)
    }

    override fun getType(uri: Uri): String? {
        return when (MATCHER.match(uri)) {
            CODE_PACKS -> "vnd.android.cursor.dir/vnd.com.hozinking.stickermaker.sticker_pack"
            CODE_PACK -> "vnd.android.cursor.item/vnd.com.hozinking.stickermaker.sticker_pack"
            CODE_STICKERS -> "vnd.android.cursor.dir/vnd.com.hozinking.stickermaker.sticker"
            CODE_STICKER, CODE_TRAY -> "image/webp"
            else -> null
        }
    }

    /**
     * Sajikan file tray / stiker. Bentuk URI yang diterima:
     *   sticker_packs/<id>/tray
     *   sticker_packs/<id>/stickers/<image_file>
     *   sticker_packs/<id>/<image_file>
     * Nama file dibersihkan lewat PackStore.sanitizeFileName supaya
     * tidak bisa keluar dari folder pack (path traversal).
     */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: throw FileNotFoundException("no context")
        val segments = uri.pathSegments
        if (segments.size < 2 || segments[0] != "sticker_packs") {
            throw FileNotFoundException("uri tidak dikenal: $uri")
        }
        val packId = segments[1]
        val dir = PackStore.packDir(ctx, packId)
        val file: File = when {
            segments.size >= 3 && segments[2] == "tray" -> File(dir, "tray.webp")
            segments.size >= 3 -> File(dir, PackStore.sanitizeFileName(segments.last()))
            else -> throw FileNotFoundException("uri tidak dikenal: $uri")
        }
        if (!file.exists() || !file.isFile) throw FileNotFoundException("file tidak ada: $uri")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
