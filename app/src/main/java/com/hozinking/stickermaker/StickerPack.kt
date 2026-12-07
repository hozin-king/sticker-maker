package com.hozinking.stickermaker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Model pack stiker + penyimpanan lokal.
 *
 * Format metadata (metadata.json) mengikuti skema pack resmi WhatsApp:
 * identifier / name / publisher / tray_image_file /
 * stickers[] { image_file, emojis[] }.
 * Tidak ada kolom audio di skema ini — jalur import resmi memang
 * image/webp saja (lihat README.md, bukti dari dump WA 2.26.47.82).
 */
data class StickerEntry(
    val imageFile: String,
    val emojis: List<String>,
)

data class StickerPack(
    val identifier: String,
    val name: String,
    val publisher: String,
    val trayImageFile: String = "tray.webp",
    val stickers: List<StickerEntry> = emptyList(),
) {
    val stickerCount: Int get() = stickers.size
}

object PackStore {
    const val MAX_STICKERS_PER_PACK = 100

    private fun packsDir(context: Context): File =
        File(context.filesDir, "sticker_packs").apply { mkdirs() }

    fun packDir(context: Context, identifier: String): File =
        File(packsDir(context), sanitize(identifier))

    /** Identifier hanya [a-z0-9_-], dipakai sebagai nama folder + id pack. */
    fun sanitize(raw: String): String {
        val clean = raw.lowercase()
            .replace(Regex("[^a-z0-9_-]"), "")
            .trim('-', '_')
        return clean.ifEmpty { "pack-" + UUID.randomUUID().toString().take(8) }
    }

    fun newIdentifier(name: String): String {
        val base = sanitize(name).ifEmpty { "pack" }
        return base + "-" + UUID.randomUUID().toString().take(8)
    }

    fun listPacks(context: Context): List<StickerPack> {
        val dir = packsDir(context)
        if (!dir.exists()) return emptyList()
        return dir.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { readPack(it) }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()
    }

    fun readPack(dir: File): StickerPack? {
        val meta = File(dir, "metadata.json")
        if (!meta.exists()) return null
        return try {
            val json = JSONObject(meta.readText())
            val stickers = mutableListOf<StickerEntry>()
            val arr = json.optJSONArray("stickers") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i)
                val emojis = mutableListOf<String>()
                val eArr = s.optJSONArray("emojis") ?: JSONArray()
                for (j in 0 until eArr.length()) emojis.add(eArr.getString(j))
                stickers.add(StickerEntry(s.getString("image_file"), emojis))
            }
            StickerPack(
                identifier = json.getString("identifier"),
                name = json.getString("name"),
                publisher = json.optString("publisher", ""),
                trayImageFile = json.optString("tray_image_file", "tray.webp"),
                stickers = stickers,
            )
        } catch (e: Exception) {
            null
        }
    }

    fun readPack(context: Context, identifier: String): StickerPack? =
        readPack(packDir(context, identifier))

    fun savePack(context: Context, pack: StickerPack) {
        val dir = packDir(context, pack.identifier).apply { mkdirs() }
        val json = JSONObject().apply {
            put("identifier", pack.identifier)
            put("name", pack.name)
            put("publisher", pack.publisher)
            put("tray_image_file", pack.trayImageFile)
            val arr = JSONArray()
            for (s in pack.stickers) {
                arr.put(JSONObject().apply {
                    put("image_file", s.imageFile)
                    put("emojis", JSONArray(s.emojis))
                })
            }
            put("stickers", arr)
        }
        File(dir, "metadata.json").writeText(json.toString(2))
    }

    fun deletePack(context: Context, identifier: String) {
        packDir(context, identifier).deleteRecursively()
    }

    /** Tambah stiker. Return null bila pack sudah 100 stiker. */
    fun addSticker(
        context: Context,
        pack: StickerPack,
        webpBytes: ByteArray,
        emojis: List<String> = listOf("\uD83D\uDE00"),
    ): StickerPack? {
        if (pack.stickers.size >= MAX_STICKERS_PER_PACK) return null
        val dir = packDir(context, pack.identifier).apply { mkdirs() }
        var fileName: String
        do {
            fileName = UUID.randomUUID().toString().take(8) + ".webp"
        } while (File(dir, fileName).exists())
        File(dir, fileName).writeBytes(webpBytes)
        val updated = pack.copy(stickers = pack.stickers + StickerEntry(fileName, emojis))
        savePack(context, updated)
        return updated
    }

    fun removeSticker(context: Context, pack: StickerPack, imageFile: String): StickerPack {
        File(packDir(context, pack.identifier), sanitizeFileName(imageFile)).delete()
        val updated = pack.copy(stickers = pack.stickers.filter { it.imageFile != imageFile })
        savePack(context, updated)
        return updated
    }

    fun updateStickerEmojis(
        context: Context,
        pack: StickerPack,
        imageFile: String,
        emojis: List<String>,
    ): StickerPack {
        val updated = pack.copy(stickers = pack.stickers.map {
            if (it.imageFile == imageFile) it.copy(emojis = emojis) else it
        })
        savePack(context, updated)
        return updated
    }

    /** Nama file di dalam folder pack — tolak path traversal. */
    fun sanitizeFileName(raw: String): String {
        val base = File(raw).name
        return if (base.matches(Regex("[A-Za-z0-9._-]+"))) base else "invalid.webp"
    }
}
