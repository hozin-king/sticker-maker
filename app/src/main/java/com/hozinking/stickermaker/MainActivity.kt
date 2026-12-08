package com.hozinking.stickermaker

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Satu activity, dua mode:
 *  - daftar pack (RecyclerView pack)
 *  - isi pack (RecyclerView stiker, setelah pack dibuka)
 *
 * Fitur: buat pack (nama, publisher, tray image), tambah stiker dari
 * galeri (resize 512x512 + WebP), emoji per stiker, hapus stiker/pack,
 * maks 100 stiker per pack, tombol "Tambah ke WhatsApp" (intent resmi
 * ENABLE_STICKER_PACK), dan stiker bersuara:
 *
 * - Tiap stiker bisa ditempeli suara Opus (.opus, Ogg/Opus 48 kHz)
 *   dari file video/audio — frame pertama video jadi gambar stiker,
 *   audionya di-encode ke Opus lewat MediaCodec (tanpa FFmpeg).
 *   Lencana 🔊/🔇 di tiap baris menunjukkan ada tidaknya suara.
 * - JUJUR: suara TIDAK ikut lewat "Tambah ke WhatsApp". Import
 *   resmi hanya WebP, tidak ada kolom audio. Suara hanya berbunyi
 *   kalau pasangan (webp + opus) dikirim lewat bot stiker suara
 *   (protokol WhatsApp, StickerMessage + AudioMessage di protobuf
 *   field 26) atau ditempel ulang di sound sheet dalam WhatsApp.
 *   Tombol "Ekspor" menyimpan pasangan itu jadi .zip + README.
 * - WebP di sini STATIS: Android tidak punya encoder WebP animasi
 *   publik. Lihat AudioUtils untuk batasan lengkapnya.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var recyclerView: RecyclerView
    private lateinit var titleView: TextView
    private lateinit var btnAdd: Button
    private lateinit var btnWhatsApp: Button
    private lateinit var btnSoundGuide: Button
    private lateinit var btnBack: Button

    private var currentPack: StickerPack? = null
    private var pendingTrayUri: Uri? = null
    private var pendingTrayBytes: ByteArray? = null
    private var pendingSoundEntry: StickerEntry? = null
    private var pendingExportZip: ByteArray? = null

    private val pickStickerLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) onStickerPicked(uri)
        }

    // Video -> frame pertama jadi stiker + audio jadi Opus.
    private val pickVideoStickerLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) onVideoStickerPicked(uri)
        }

    // Audio -> tempel ke stiker yang sudah ada (pendingSoundEntry).
    private val pickSoundLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) onSoundPicked(uri)
        }

    // Simpan .zip pasangan (webp + opus) lewat pemilih dokumen sistem.
    private val exportZipLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            val zip = pendingExportZip
            pendingExportZip = null
            if (uri != null && zip != null) {
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(zip) }
                    Toast.makeText(this, R.string.export_saved, Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this, R.string.export_failed, Toast.LENGTH_LONG).show()
                }
            }
        }

    private val pickTrayLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                pendingTrayUri = uri
                pendingTrayBytes = ImageUtils.processTray(this, uri)
                if (pendingTrayBytes == null) {
                    Toast.makeText(this, R.string.tray_too_big, Toast.LENGTH_LONG).show()
                    pendingTrayUri = null
                } else {
                    Toast.makeText(this, R.string.tray_picked, Toast.LENGTH_SHORT).show()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Latar animasi hujan + awan (seperti video cuaca referensi).
        // Mode RAIN (tanpa kilat) + intensity rendah, dibalik scrim
        // terang di layout supaya daftar tetap terbaca.
        val background = findViewById<WeatherBackgroundView>(R.id.background)
        background.mode = WeatherBackgroundView.Mode.RAIN
        background.intensity = 0.6f

        recyclerView = findViewById(R.id.recycler)
        titleView = findViewById(R.id.title)
        btnAdd = findViewById(R.id.btn_add)
        btnWhatsApp = findViewById(R.id.btn_whatsapp)
        btnSoundGuide = findViewById(R.id.btn_sound_guide)
        btnBack = findViewById(R.id.btn_back)
        recyclerView.layoutManager = LinearLayoutManager(this)

        btnAdd.setOnClickListener {
            if (currentPack == null) showCreatePackDialog() else showAddStickerChoice()
        }
        btnBack.setOnClickListener { showPacks() }
        btnWhatsApp.setOnClickListener { addCurrentPackToWhatsApp() }
        btnSoundGuide.setOnClickListener { showSoundGuide() }

        showPacks()
    }

    override fun onBackPressed() {
        if (currentPack != null) showPacks() else super.onBackPressed()
    }

    // ---------- mode: daftar pack ----------

    private fun showPacks() {
        currentPack = null
        titleView.text = getString(R.string.packs_title)
        btnAdd.text = getString(R.string.create_pack)
        btnWhatsApp.visibility = View.GONE
        btnSoundGuide.visibility = View.GONE
        btnBack.visibility = View.GONE
        val packs = PackStore.listPacks(this)
        recyclerView.adapter = PackAdapter(packs,
            onOpen = { showStickers(it) },
            onDelete = { pack ->
                AlertDialog.Builder(this)
                    .setTitle(R.string.delete_pack_title)
                    .setMessage(getString(R.string.delete_pack_msg, pack.name))
                    .setPositiveButton(R.string.delete) { _, _ ->
                        PackStore.deletePack(this, pack.identifier)
                        showPacks()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            })
    }

    // ---------- mode: isi pack ----------

    private fun showStickers(pack: StickerPack) {
        currentPack = pack
        titleView.text = getString(R.string.pack_title, pack.name, pack.stickerCount)
        btnAdd.text = getString(R.string.add_sticker)
        btnWhatsApp.visibility = View.VISIBLE
        btnSoundGuide.visibility = View.VISIBLE
        btnBack.visibility = View.VISIBLE
        recyclerView.adapter = StickerAdapter(pack,
            onDelete = { entry ->
                val updated = PackStore.removeSticker(this, pack, entry.imageFile)
                showStickers(updated)
            },
            onEditEmoji = { entry -> showEditEmojiDialog(pack, entry) },
            onSound = { entry -> onSoundButton(entry) },
            onExport = { entry -> onExportButton(entry) })
    }

    private fun refreshCurrentPack() {
        val pack = currentPack ?: return
        val fresh = PackStore.readPack(this, pack.identifier) ?: return
        showStickers(fresh)
    }

    // ---------- buat pack ----------

    private fun showCreatePackDialog() {
        pendingTrayUri = null
        pendingTrayBytes = null
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_create_pack, null)
        val nameInput = view.findViewById<EditText>(R.id.input_name)
        val publisherInput = view.findViewById<EditText>(R.id.input_publisher)
        val trayButton = view.findViewById<Button>(R.id.btn_pick_tray)
        trayButton.setOnClickListener { pickTrayLauncher.launch("image/*") }
        AlertDialog.Builder(this)
            .setTitle(R.string.create_pack)
            .setView(view)
            .setPositiveButton(R.string.create) { _, _ ->
                val name = nameInput.text.toString().trim()
                val publisher = publisherInput.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(this, R.string.name_required, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val identifier = PackStore.newIdentifier(name)
                val trayBytes = pendingTrayBytes ?: ImageUtils.defaultTrayWebp()
                val dir = PackStore.packDir(this, identifier).apply { mkdirs() }
                File(dir, "tray.webp").writeBytes(trayBytes)
                val pack = StickerPack(
                    identifier = identifier,
                    name = name,
                    publisher = publisher.ifEmpty { getString(R.string.default_publisher) },
                )
                PackStore.savePack(this, pack)
                pendingTrayUri = null
                pendingTrayBytes = null
                showStickers(pack)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------- tambah stiker ----------

    private fun onStickerPicked(uri: Uri) {
        val pack = currentPack ?: return
        if (pack.stickers.size >= PackStore.MAX_STICKERS_PER_PACK) {
            Toast.makeText(
                this,
                getString(R.string.pack_full, PackStore.MAX_STICKERS_PER_PACK),
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val webp = ImageUtils.processSticker(this, uri)
        if (webp == null) {
            Toast.makeText(this, R.string.sticker_failed, Toast.LENGTH_LONG).show()
            return
        }
        val updated = PackStore.addSticker(this, pack, webp)
        if (updated == null) {
            Toast.makeText(
                this,
                getString(R.string.pack_full, PackStore.MAX_STICKERS_PER_PACK),
                Toast.LENGTH_LONG,
            ).show()
        } else {
            showStickers(updated)
        }
    }

    // ---------- tambah stiker: gambar atau video bersuara ----------

    private fun showAddStickerChoice() {
        AlertDialog.Builder(this)
            .setTitle(R.string.add_sticker)
            .setItems(
                arrayOf(
                    getString(R.string.add_sticker_image),
                    getString(R.string.add_sticker_video_sound),
                ),
            ) { _, which ->
                if (which == 0) pickStickerLauncher.launch("image/*")
                else pickVideoStickerLauncher.launch("video/*")
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Video -> frame pertama jadi gambar stiker (512x512 WebP statis),
     * trek audio di-encode jadi Opus (maks 30 detik). Encode jalan di
     * thread latar supaya UI tidak beku; hasilnya ditempel di UI thread.
     * Video tanpa audio (atau audio gagal di-decode) tetap ditambah
     * sebagai stiker biasa, dengan toast yang jujur.
     */
    private fun onVideoStickerPicked(uri: Uri) {
        val pack = currentPack ?: return
        if (pack.stickers.size >= PackStore.MAX_STICKERS_PER_PACK) {
            Toast.makeText(
                this,
                getString(R.string.pack_full, PackStore.MAX_STICKERS_PER_PACK),
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val frame = AudioUtils.extractFirstFrame(this, uri)
        if (frame == null) {
            Toast.makeText(this, R.string.sticker_failed, Toast.LENGTH_LONG).show()
            return
        }
        val webp = try {
            val square = ImageUtils.squareCropAndScale(frame, ImageUtils.STICKER_SIZE_PX)
            val bytes = ImageUtils.encodeWebp(square, ImageUtils.MAX_STICKER_BYTES)
            square.recycle()
            bytes
        } finally {
            frame.recycle()
        }
        if (webp == null) {
            Toast.makeText(this, R.string.sticker_failed, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, R.string.sound_processing, Toast.LENGTH_SHORT).show()
        val srcDuration = AudioUtils.probeDurationMs(this, uri)
        Thread {
            val sound = AudioUtils.encodeSound(this, uri)
            runOnUiThread {
                val fresh = PackStore.readPack(this, pack.identifier) ?: return@runOnUiThread
                if (sound == null) {
                    Toast.makeText(this, R.string.video_no_audio, Toast.LENGTH_LONG).show()
                    val updated = PackStore.addSticker(this, fresh, webp)
                    if (updated != null) showStickers(updated)
                    return@runOnUiThread
                }
                if (srcDuration != null &&
                    srcDuration > AudioUtils.MAX_SOUND_SECONDS * 1000L
                ) {
                    Toast.makeText(this, R.string.sound_trimmed, Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.sound_attached_with_duration, sound.durationMs / 1000),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                val updated = PackStore.addSticker(
                    this, fresh, webp,
                    audioBytes = sound.opusBytes,
                    audioDurationMs = sound.durationMs,
                )
                if (updated == null) {
                    Toast.makeText(
                        this,
                        getString(R.string.pack_full, PackStore.MAX_STICKERS_PER_PACK),
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    showStickers(updated)
                }
            }
        }.start()
    }

    // ---------- tempel suara ke stiker yang sudah ada ----------

    private fun onSoundButton(entry: StickerEntry) {
        val pack = currentPack ?: return
        if (entry.audioFile == null) {
            pendingSoundEntry = entry
            pickSoundLauncher.launch("audio/*")
        } else {
            AlertDialog.Builder(this)
                .setTitle(R.string.sound_manage_title)
                .setItems(
                    arrayOf(
                        getString(R.string.sound_replace),
                        getString(R.string.sound_remove),
                    ),
                ) { _, which ->
                    if (which == 0) {
                        pendingSoundEntry = entry
                        pickSoundLauncher.launch("audio/*")
                    } else {
                        val updated = PackStore.removeStickerAudio(this, pack, entry.imageFile)
                        Toast.makeText(this, R.string.sound_removed, Toast.LENGTH_SHORT).show()
                        showStickers(updated)
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun onSoundPicked(uri: Uri) {
        val entry = pendingSoundEntry ?: return
        pendingSoundEntry = null
        if (!AudioUtils.hasOpusEncoder()) {
            Toast.makeText(this, R.string.sound_no_encoder, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, R.string.sound_processing, Toast.LENGTH_SHORT).show()
        val srcDuration = AudioUtils.probeDurationMs(this, uri)
        Thread {
            val sound = AudioUtils.encodeSound(this, uri)
            runOnUiThread {
                val pack = currentPack ?: return@runOnUiThread
                if (sound == null) {
                    Toast.makeText(this, R.string.sound_failed, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val updated = PackStore.setStickerAudio(
                    this, pack, entry.imageFile, sound.opusBytes, sound.durationMs,
                )
                if (srcDuration != null &&
                    srcDuration > AudioUtils.MAX_SOUND_SECONDS * 1000L
                ) {
                    Toast.makeText(this, R.string.sound_trimmed, Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.sound_attached_with_duration, sound.durationMs / 1000),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                showStickers(updated)
            }
        }.start()
    }

    // ---------- ekspor pasangan (webp + opus) ----------

    /**
     * Ekspor pasangan stiker bersuara jadi satu .zip (webp + opus +
     * README.txt) lewat pemilih dokumen sistem. README di dalam zip
     * menjelaskan bahwa pasangan ini hanya bersuara lewat bot
     * (field 26), bukan lewat import resmi.
     */
    private fun onExportButton(entry: StickerEntry) {
        val pack = currentPack ?: return
        if (entry.audioFile == null) {
            Toast.makeText(this, R.string.export_no_sound, Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.export_title)
            .setMessage(getString(R.string.export_msg, entry.imageFile))
            .setPositiveButton(R.string.export_save_zip) { _, _ -> exportPairZip(pack, entry) }
            .setNeutralButton(R.string.export_bot_how_button) { _, _ -> showBotHowDialog() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun exportPairZip(pack: StickerPack, entry: StickerEntry) {
        val dir = PackStore.packDir(this, pack.identifier)
        val webpFile = File(dir, entry.imageFile)
        val opusFile = entry.audioFile?.let { File(dir, it) }
        if (!webpFile.exists() || opusFile == null || !opusFile.exists()) {
            Toast.makeText(this, R.string.export_failed, Toast.LENGTH_LONG).show()
            return
        }
        val base = entry.imageFile.substringBeforeLast('.')
        val zipBytes = try {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("$base.webp"))
                zip.write(webpFile.readBytes())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("$base.opus"))
                zip.write(opusFile.readBytes())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("README.txt"))
                zip.write(getString(R.string.export_readme, base).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            out.toByteArray()
        } catch (e: Exception) {
            null
        }
        if (zipBytes == null) {
            Toast.makeText(this, R.string.export_failed, Toast.LENGTH_LONG).show()
            return
        }
        pendingExportZip = zipBytes
        exportZipLauncher.launch("$base-sound-sticker.zip")
    }

    private fun showBotHowDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.export_bot_how_title)
            .setMessage(R.string.export_bot_how_text)
            .setPositiveButton(R.string.understood, null)
            .show()
    }

    private fun showEditEmojiDialog(pack: StickerPack, entry: StickerEntry) {
        val input = EditText(this)
        input.setText(entry.emojis.joinToString(" "))
        input.hint = "\uD83D\uDE00"
        AlertDialog.Builder(this)
            .setTitle(R.string.edit_emoji)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val emojis = input.text.toString().trim()
                    .split(Regex("\\s+")).filter { it.isNotEmpty() }
                    .ifEmpty { listOf("\uD83D\uDE00") }
                PackStore.updateStickerEmojis(this, pack, entry.imageFile, emojis)
                refreshCurrentPack()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------- tambah ke whatsapp ----------

    private fun addCurrentPackToWhatsApp() {
        val pack = currentPack ?: return
        if (pack.stickers.isEmpty()) {
            Toast.makeText(this, R.string.pack_empty, Toast.LENGTH_LONG).show()
            return
        }
        try {
            packageManager.getPackageInfo("com.whatsapp", 0)
        } catch (e: PackageManager.NameNotFoundException) {
            Toast.makeText(this, R.string.whatsapp_missing, Toast.LENGTH_LONG).show()
            return
        }
        val intent = Intent("com.whatsapp.intent.action.ENABLE_STICKER_PACK").apply {
            putExtra("sticker_pack_id", pack.identifier)
            putExtra("sticker_pack_authority", StickerContentProvider.AUTHORITY)
            putExtra("sticker_pack_name", pack.name)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, R.string.whatsapp_open_failed, Toast.LENGTH_LONG).show()
        }
    }

    // ---------- panduan suara ----------

    private fun showSoundGuide() {
        AlertDialog.Builder(this)
            .setTitle(R.string.sound_guide_title)
            .setMessage(R.string.sound_guide_text)
            .setPositiveButton(R.string.understood, null)
            .show()
    }

    // ---------- adapter ----------

    private inner class PackAdapter(
        private val packs: List<StickerPack>,
        private val onOpen: (StickerPack) -> Unit,
        private val onDelete: (StickerPack) -> Unit,
    ) : RecyclerView.Adapter<PackAdapter.ViewHolder>() {

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val tray: ImageView = view.findViewById(R.id.pack_tray)
            val name: TextView = view.findViewById(R.id.pack_name)
            val info: TextView = view.findViewById(R.id.pack_info)
            val delete: Button = view.findViewById(R.id.pack_delete)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_pack, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val pack = packs[position]
            holder.name.text = pack.name
            holder.info.text = getString(
                R.string.pack_info, pack.publisher, pack.stickerCount,
            )
            val trayFile = File(PackStore.packDir(this@MainActivity, pack.identifier), pack.trayImageFile)
            if (trayFile.exists()) {
                val bitmap = BitmapFactory.decodeFile(trayFile.absolutePath)
                holder.tray.setImageBitmap(bitmap)
            } else {
                holder.tray.setImageResource(R.drawable.ic_launcher)
            }
            holder.itemView.setOnClickListener { onOpen(pack) }
            holder.delete.setOnClickListener { onDelete(pack) }
        }

        override fun getItemCount(): Int = packs.size
    }

    private inner class StickerAdapter(
        private val pack: StickerPack,
        private val onDelete: (StickerEntry) -> Unit,
        private val onEditEmoji: (StickerEntry) -> Unit,
        private val onSound: (StickerEntry) -> Unit,
        private val onExport: (StickerEntry) -> Unit,
    ) : RecyclerView.Adapter<StickerAdapter.ViewHolder>() {

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val image: ImageView = view.findViewById(R.id.sticker_image)
            val emoji: TextView = view.findViewById(R.id.sticker_emoji)
            val soundBadge: TextView = view.findViewById(R.id.sticker_sound)
            val export: Button = view.findViewById(R.id.sticker_export)
            val delete: Button = view.findViewById(R.id.sticker_delete)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_sticker, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val entry = pack.stickers[position]
            val file = File(PackStore.packDir(this@MainActivity, pack.identifier), entry.imageFile)
            if (file.exists()) {
                holder.image.setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
            }
            holder.emoji.text = entry.emojis.joinToString(" ")
            holder.emoji.setOnClickListener { onEditEmoji(entry) }
            // Lencana suara: 🔊 + durasi bila ada Opus, 🔇 bila belum.
            // Ketuk untuk tempel / ganti / hapus suara.
            holder.soundBadge.text = if (entry.hasSound) {
                "\uD83D\uDD0A" + if (entry.audioDurationMs > 0) {
                    " ${entry.audioDurationMs / 1000} dtk"
                } else ""
            } else {
                "\uD83D\uDD07"
            }
            holder.soundBadge.setOnClickListener { onSound(entry) }
            // Ekspor pasangan (webp + opus) hanya bila stiker bersuara.
            holder.export.visibility = if (entry.hasSound) View.VISIBLE else View.GONE
            holder.export.setOnClickListener { onExport(entry) }
            holder.delete.setOnClickListener { onDelete(entry) }
        }

        override fun getItemCount(): Int = pack.stickers.size
    }
}
