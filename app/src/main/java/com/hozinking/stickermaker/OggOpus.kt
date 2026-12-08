package com.hozinking.stickermaker

import java.io.ByteArrayOutputStream

/**
 * Penulis container Ogg minimal untuk audio Opus (Ogg/Opus, RFC 7845).
 *
 * Dipakai AudioUtils untuk membungkus paket Opus mentah dari
 * MediaCodec ("audio/opus") jadi file .opus (Ogg/Opus) yang bisa
 * dibaca WhatsApp / FFmpeg / pemutar lain.
 *
 * Format Ogg: halaman "OggS" berisi tabel segmen (maks 255 segmen,
 * tiap segmen maks 255 byte; paket yang panjangnya kelipatan 255
 * ditutup segmen 0). Tiap halaman punya CRC-32 Ogg (polinomial
 * 0x04C11DB7, tanpa refleksi, init 0) yang dihitung dengan field
 * CRC di-nol-kan dulu.
 *
 * Paket pertama WAJIB OpusHead (19 byte), kedua OpusTags, baru
 * paket audio. Granule position halaman = granule paket terakhir
 * yang selesai di halaman itu (header: 0; halaman yang tidak
 * menyelesaikan paket: -1).
 *
 * Kode ini murni Kotlin (tanpa API Android) supaya bisa diuji
 * di JVM dengan kotlinc biasa; logika halaman + CRC-nya yang
 * paling rawan salah, jadi diuji terpisah sebelum build APK.
 */
object OggOpus {

    /** Satu paket Ogg: payload + granule position akhirnya. */
    data class Packet(val bytes: ByteArray, val granulePosition: Long, val last: Boolean = false)

    private const val CRC_POLY = 0x04C11DB7

    private val CRC_TABLE: IntArray = IntArray(256) { n ->
        var crc = n shl 24
        repeat(8) {
            crc = if (crc and Int.MIN_VALUE != 0) (crc shl 1) xor CRC_POLY else crc shl 1
        }
        crc
    }

    /** CRC-32 Ogg (tabel). Dipakai produksi. */
    fun crc32(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0
        for (i in offset until offset + length) {
            crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }

    /** CRC-32 Ogg (bit-per-bit, tanpa tabel). Dipakai test untuk silang-cek tabel. */
    fun crc32Bitwise(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0
        for (i in offset until offset + length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if (crc and Int.MIN_VALUE != 0) (crc shl 1) xor CRC_POLY else crc shl 1
            }
        }
        return crc
    }

    /** Header OpusHead 19 byte: "OpusHead", versi 1, channel, pre-skip 0, rate, gain 0, mapping 0. */
    fun opusHead(channels: Int, inputSampleRate: Int = 48000): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("OpusHead".toByteArray(Charsets.US_ASCII))
        out.write(1) // version
        out.write(channels)
        writeLe16(out, 0) // pre-skip
        writeLe32(out, inputSampleRate)
        writeLe16(out, 0) // output gain
        out.write(0) // channel mapping family
        return out.toByteArray()
    }

    /** Header OpusTags: "OpusTags" + vendor, tanpa komentar. */
    fun opusTags(vendor: String = "StickerMaker"): ByteArray {
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write("OpusTags".toByteArray(Charsets.US_ASCII))
        writeLe32(out, vendorBytes.size)
        out.write(vendorBytes)
        writeLe32(out, 0) // user comment count
        return out.toByteArray()
    }

    /**
     * Bangun satu stream Ogg/Opus lengkap: OpusHead + OpusTags +
     * paket audio. Paket terakhir (last = true) menutup stream
     * (halaman terakhir ber-flag EOS).
     */
    fun writeStream(serial: Int, channels: Int, audioPackets: List<Packet>): ByteArray {
        val all = ArrayList<Packet>(audioPackets.size + 2)
        all.add(Packet(opusHead(channels), 0L))
        all.add(Packet(opusTags(), 0L))
        all.addAll(audioPackets)
        return writePages(serial, all)
    }

    private data class Seg(val len: Int, val packetIdx: Int, val lastOfPacket: Boolean)

    private fun writePages(serial: Int, packets: List<Packet>): ByteArray {
        // Gabung semua payload + catat offset tiap paket.
        val allData = ByteArrayOutputStream()
        val packetOffsets = IntArray(packets.size)
        for ((i, p) in packets.withIndex()) {
            packetOffsets[i] = allData.size()
            allData.write(p.bytes)
        }
        val allBytes = allData.toByteArray()

        // Pecah tiap paket jadi segmen-segmen <= 255 byte.
        val segs = ArrayList<Seg>()
        for ((pi, p) in packets.withIndex()) {
            var remaining = p.bytes.size
            while (remaining > 0) {
                val take = minOf(remaining, 255)
                remaining -= take
                segs.add(Seg(take, pi, remaining == 0))
            }
            // Panjang kelipatan 255 (termasuk paket kosong) ditutup segmen 0.
            if (p.bytes.size % 255 == 0) segs.add(Seg(0, pi, true))
        }

        val out = ByteArrayOutputStream()
        var seq = 0
        var pageSegs = ArrayList<Seg>()
        var dataOffset = 0
        var pageDataOffset = 0
        var pageContinuesPacket = false
        var pageGranule = -1L
        var pageHasCompletedPacket = false
        var pageIsFirst = true
        var lastAddedPacketIdx = -1
        var lastAddedPacketCompleted = true

        fun flushPage(isLastPage: Boolean) {
            var headerType = 0
            if (pageIsFirst) headerType = headerType or 0x02 // BOS
            if (pageContinuesPacket) headerType = headerType or 0x01 // continued
            if (isLastPage) headerType = headerType or 0x04 // EOS
            val pageBytes = ByteArrayOutputStream()
            pageBytes.write("OggS".toByteArray(Charsets.US_ASCII))
            pageBytes.write(0) // version
            pageBytes.write(headerType)
            writeLe64(pageBytes, if (pageHasCompletedPacket) pageGranule else -1L)
            writeLe32(pageBytes, serial)
            writeLe32(pageBytes, seq++)
            writeLe32(pageBytes, 0) // CRC placeholder, ditambal setelah hitung
            pageBytes.write(pageSegs.size)
            for (s in pageSegs) pageBytes.write(s.len)
            val dataLen = dataOffset - pageDataOffset
            pageBytes.write(allBytes, pageDataOffset, dataLen)
            val page = pageBytes.toByteArray()
            val crc = crc32(page)
            page[22] = (crc and 0xFF).toByte()
            page[23] = ((crc ushr 8) and 0xFF).toByte()
            page[24] = ((crc ushr 16) and 0xFF).toByte()
            page[25] = ((crc ushr 24) and 0xFF).toByte()
            out.write(page)
            pageSegs = ArrayList()
            pageDataOffset = dataOffset
            pageContinuesPacket = false
            pageHasCompletedPacket = false
            pageGranule = -1L
            pageIsFirst = false
        }

        for (seg in segs) {
            if (pageSegs.size == 255) {
                val continues = seg.packetIdx == lastAddedPacketIdx && !lastAddedPacketCompleted
                flushPage(false)
                pageContinuesPacket = continues
            }
            pageSegs.add(seg)
            dataOffset += seg.len
            lastAddedPacketIdx = seg.packetIdx
            lastAddedPacketCompleted = seg.lastOfPacket
            if (seg.lastOfPacket) {
                pageGranule = packets[seg.packetIdx].granulePosition
                pageHasCompletedPacket = true
            }
        }
        flushPage(true)
        return out.toByteArray()
    }

    private fun writeLe16(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    private fun writeLe32(out: ByteArrayOutputStream, v: Int) {
        for (i in 0..3) out.write((v ushr (8 * i)) and 0xFF)
    }

    private fun writeLe64(out: ByteArrayOutputStream, v: Long) {
        for (i in 0..7) out.write(((v ushr (8 * i)) and 0xFF).toInt())
    }
}
