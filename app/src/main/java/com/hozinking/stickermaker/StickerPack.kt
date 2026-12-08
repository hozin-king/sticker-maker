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
 * Tidak ada kolom audio di skema resmi — jalur import resmi memang
 * image/webp saja (lihat README.md, bukti dari dump WA 2.26.47.82).
 *
 * Suara disimpan sebagai kolom TAMBAHAN aplikasi ini sendiri
 * ("audio_file", "audio_duration_ms") di metadata.json. Kolom ini
 * TIDAK dibaca/dikirim StickerContentProvider — provider hanya
 * menyajikan image_file + emojis sesuai skema resmi — jadi import
 * resmi tetap jalan seperti biasa dan tetap bisu. File .opus
 * disimpan berdampingan dengan .webp di folder pack yang sama.
 */
data class StickerEntry(
    val imageFile: String,
    val emojis: List<String>,
    val audioFile: String? = null,
    val audioDurationMs: Long = 0,
) {
    val hasSound: Boolean get() = audioFile != null
}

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
                stickers.add(
                    StickerEntry(
                        s.getString("image_file"),
                        emojis,
                        // Kolom tambahan aplikasi ini; metadata lama tidak punya -> null.
                        s.optString("audio_file").takeIf { it.isNotEmpty() },
                        s.optLong("audio_duration_ms", 0),
                    ),
                )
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
                    // Kolom tambahan aplikasi ini; provider resmi tidak membacanya.
                    if (s.audioFile != null) {
                        put("audio_file", s.audioFile)
                        put("audio_duration_ms", s.audioDurationMs)
                    }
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
        audioBytes: ByteArray? = null,
        audioDurationMs: Long = 0,
    ): StickerPack? {
        if (pack.stickers.size >= MAX_STICKERS_PER_PACK) return null
        val dir = packDir(context, pack.identifier).apply { mkdirs() }
        var fileName: String
        do {
            fileName = UUID.randomUUID().toString().take(8) + ".webp"
        } while (File(dir, fileName).exists())
        File(dir, fileName).writeBytes(webpBytes)
        var audioFile: String? = null
        if (audioBytes != null) {
            audioFile = fileName.substringBeforeLast('.') + ".opus"
            File(dir, audioFile).writeBytes(audioBytes)
        }
        val updated = pack.copy(
            stickers = pack.stickers + StickerEntry(fileName, emojis, audioFile, audioDurationMs),
        )
        savePack(context, updated)
        return updated
    }

    /** Tempel (atau ganti) suara Opus pada stiker yang sudah ada. */
    fun setStickerAudio(
        context: Context,
        pack: StickerPack,
        imageFile: String,
        opusBytes: ByteArray,
        audioDurationMs: Long,
    ): StickerPack {
        val dir = packDir(context, pack.identifier).apply { mkdirs() }
        val entry = pack.stickers.firstOrNull { it.imageFile == imageFile }
            ?: return pack
        // Hapus file suara lama bila ada, lalu tulis yang baru.
        entry.audioFile?.let { File(dir, sanitizeFileName(it)).delete() }
        val audioFile = imageFile.substringBeforeLast('.') + ".opus"
        File(dir, audioFile).writeBytes(opusBytes)
        val updated = pack.copy(stickers = pack.stickers.map {
            if (it.imageFile == imageFile) it.copy(audioFile = audioFile, audioDurationMs = audioDurationMs) else it
        })
        savePack(context, updated)
        return updated
    }

    /** Hapus suara dari stiker (gambar tetap ada). */
    fun removeStickerAudio(context: Context, pack: StickerPack, imageFile: String): StickerPack {
        val dir = packDir(context, pack.identifier)
        val entry = pack.stickers.firstOrNull { it.imageFile == imageFile }
            ?: return pack
        entry.audioFile?.let { File(dir, sanitizeFileName(it)).delete() }
        val updated = pack.copy(stickers = pack.stickers.map {
            if (it.imageFile == imageFile) it.copy(audioFile = null, audioDurationMs = 0) else it
        })
        savePack(context, updated)
        return updated
    }

    fun removeSticker(context: Context, pack: StickerPack, imageFile: String): StickerPack {
        val dir = packDir(context, pack.identifier)
        val entry = pack.stickers.firstOrNull { it.imageFile == imageFile }
        File(dir, sanitizeFileName(imageFile)).delete()
        entry?.audioFile?.let { File(dir, sanitizeFileName(it)).delete() }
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
