package com.hozinking.stickermaker

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Suara stiker: ekstrak audio dari video/audio, decode ke PCM,
 * resample ke 48 kHz, encode ke Opus (MediaCodec "audio/opus"),
 * bungkus jadi Ogg/Opus (.opus) lewat OggOpus.
 *
 * Hanya API Android bawaan — tanpa FFmpeg, tanpa library native.
 * Alasannya: build manual di sini tidak membawa NDK/FFmpeg, dan
 * encoder Opus software (OMX.google.opus.encoder) tersedia di
 * sebagian besar perangkat Android 5.0+. Kalau perangkat tidak
 * punya encoder Opus, hasOpusEncoder() false dan penempelan suara
 * ditolak dengan pesan jujur (bukan crash).
 *
 * Batasan yang dinyatakan apa adanya:
 * - WebP yang dibuat aplikasi ini STATIS (512x512). Android tidak
 *   punya encoder WebP animasi publik (Bitmap.compress hanya
 *   menulis WebP statis). WebP animasi ala bot (FFmpeg/libwebp)
 *   tidak bisa dibuat di sini — jadi pasangan yang diekspor adalah
 *   WebP statis + Opus, bukan WebP animasi + Opus.
 * - Audio dipotong maks 30 detik (bot memakai maks 25 detik;
 *   stiker suara WhatsApp memang klip pendek).
 * - Opus 48 kHz, 32 kbps, channel dipertahankan (mono/stereo).
 *   >2 channel diturunkan ke stereo (ambil 2 channel pertama).
 * - Granule position tiap paket dihitung dari jumlah sampel yang
 *   sudah di-encode (frame 20 ms = 960 sampel @48 kHz), paket
 *   terakhir di-clamp ke total sampel — cukup akurat untuk
 *   pemutaran/durasi, bukan sample-perfect seperti FFmpeg.
 */
object AudioUtils {

    const val OPUS_SAMPLE_RATE = 48000
    const val MAX_SOUND_SECONDS = 30
    const val OPUS_BITRATE = 32000

    private const val FRAME_SAMPLES = 960 // 20 ms @ 48 kHz
    private const val MAX_INPUT_SIZE = FRAME_SAMPLES * 2 * 2 // frame stereo 16-bit

    data class SoundResult(
        val opusBytes: ByteArray,
        val durationMs: Long,
        val channels: Int,
    )

    private data class PcmData(
        val samples: ShortArray, // interleaved, 48 kHz
        val channels: Int,
    ) {
        val totalFrames: Int get() = if (channels > 0) samples.size / channels else 0
    }

    /** Apakah perangkat ini punya encoder Opus. */
    fun hasOpusEncoder(): Boolean {
        return try {
            val format = MediaFormat.createAudioFormat("audio/opus", OPUS_SAMPLE_RATE, 1)
            MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) != null
        } catch (e: Exception) {
            false
        }
    }

    /** Durasi sumber (ms) via metadata, atau null bila tidak terbaca. */
    fun probeDurationMs(context: Context, uri: Uri): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } catch (e: Exception) {
            null
        } finally {
            try { retriever.release() } catch (e: Exception) { /* abaikan */ }
        }
    }

    /** Frame pertama video (detik 0) sebagai bitmap, atau null. */
    fun extractFirstFrame(context: Context, uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (e: Exception) {
            null
        } finally {
            try { retriever.release() } catch (e: Exception) { /* abaikan */ }
        }
    }

    /**
     * Ubah audio/video jadi Ogg/Opus. Return null bila: tidak ada
     * trek audio, audio tidak bisa di-decode, encoder Opus tidak ada,
     * atau hasil encode kosong.
     */
    fun encodeSound(context: Context, uri: Uri): SoundResult? {
        val pcm = decodeToPcm48k(context, uri) ?: return null
        return encodePcmToOpus(pcm)
    }

    // ---------- decode sumber -> PCM 48 kHz ----------

    private fun decodeToPcm48k(context: Context, uri: Uri): PcmData? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
        } catch (e: Exception) {
            extractor.release()
            return null
        }
        var trackIndex = -1
        var mime: String? = null
        var srcRate = 0
        var channels = 0
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val m = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (m.startsWith("audio/")) {
                trackIndex = i
                mime = m
                srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                } else 0
                channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else 0
                break
            }
        }
        if (trackIndex < 0 || mime == null) {
            extractor.release()
            return null
        }
        if (srcRate <= 0) srcRate = 44100
        if (channels <= 0) channels = 1
        val maxSrcFrames = MAX_SOUND_SECONDS * srcRate

        val decoder = try {
            MediaCodec.createDecoderByType(mime)
        } catch (e: Exception) {
            extractor.release()
            return null
        }
        val pcmBytes = ByteArrayOutputStream()
        val bufferInfo = MediaCodec.BufferInfo()
        var outRate = srcRate
        var outChannels = channels
        var outFloat = false
        var decodedFrames = 0
        var inputEos = false
        var outputEos = false
        var guard = 0
        try {
            extractor.selectTrack(trackIndex)
            decoder.configure(extractor.getTrackFormat(trackIndex), null, null, 0)
            decoder.start()
            while (!outputEos && guard++ < 200_000) {
                if (!inputEos) {
                    val inIndex = decoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuf = decoder.getInputBuffer(inIndex)
                        if (inBuf == null) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, 0)
                        } else if (decodedFrames >= maxSrcFrames) {
                            // Cap 30 detik: berhenti baca, kirim EOS.
                            decoder.queueInputBuffer(
                                inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputEos = true
                        } else {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEos = true
                            } else {
                                decoder.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }
                val outIndex = decoder.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIndex >= 0 -> {
                        val outBuf = decoder.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0 &&
                            bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            val chunk = ByteArray(bufferInfo.size)
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            outBuf.get(chunk)
                            pcmBytes.write(chunk)
                            val bytesPerFrame = 2 * outChannels
                            if (bytesPerFrame > 0) decodedFrames += bufferInfo.size / bytesPerFrame
                        }
                        decoder.releaseOutputBuffer(outIndex, false)
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputEos = true
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = decoder.outputFormat
                        if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outChannels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            // AudioFormat.ENCODING_PCM_FLOAT = 4
                            outFloat = f.getInteger(MediaFormat.KEY_PCM_ENCODING) == 4
                        }
                    }
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> { /* tunggu giliran berikut */ }
                }
            }
        } catch (e: Exception) {
            return null
        } finally {
            try { decoder.stop() } catch (e: Exception) { /* abaikan */ }
            decoder.release()
            extractor.release()
        }
        if (guard >= 200_000) return null

        val rawBytes = pcmBytes.toByteArray()
        if (rawBytes.isEmpty()) return null
        var shorts: ShortArray
        if (outFloat) {
            val count = rawBytes.size / 4
            shorts = ShortArray(count) { i ->
                val bits = ByteBuffer.wrap(rawBytes, i * 4, 4)
                    .order(ByteOrder.LITTLE_ENDIAN).int
                val f = java.lang.Float.intBitsToFloat(bits).coerceIn(-1f, 1f)
                (f * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            }
        } else {
            val count = rawBytes.size / 2
            shorts = ShortArray(count) { i ->
                val lo = rawBytes[i * 2].toInt() and 0xFF
                val hi = rawBytes[i * 2 + 1].toInt()
                ((hi shl 8) or lo).toShort()
            }
        }
        // >2 channel -> stereo (ambil 2 channel pertama).
        var ch = outChannels.coerceAtLeast(1)
        if (ch > 2) {
            val frames = shorts.size / ch
            val stereo = ShortArray(frames * 2)
            for (f in 0 until frames) {
                stereo[f * 2] = shorts[f * ch]
                stereo[f * 2 + 1] = shorts[f * ch + 1]
            }
            shorts = stereo
            ch = 2
        }
        // Resample ke 48 kHz (interpolasi linear per channel).
        val resampled = if (outRate != OPUS_SAMPLE_RATE && outRate > 0) {
            resample(shorts, ch, outRate, OPUS_SAMPLE_RATE)
        } else {
            shorts
        }
        if (resampled.isEmpty()) return null
        return PcmData(resampled, ch)
    }

    private fun resample(input: ShortArray, channels: Int, srcRate: Int, dstRate: Int): ShortArray {
        val inFrames = input.size / channels
        if (inFrames <= 0) return ShortArray(0)
        val outFrames = ((inFrames.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val out = ShortArray(outFrames * channels)
        for (o in 0 until outFrames) {
            val pos = o.toDouble() * srcRate / dstRate
            val i0 = pos.toInt().coerceAtMost(inFrames - 1)
            val i1 = (i0 + 1).coerceAtMost(inFrames - 1)
            val frac = (pos - i0).toFloat()
            for (c in 0 until channels) {
                val s0 = input[i0 * channels + c].toInt()
                val s1 = input[i1 * channels + c].toInt()
                out[o * channels + c] =
                    (s0 + ((s1 - s0) * frac)).roundToInt().coerceIn(-32768, 32767).toShort()
            }
        }
        return out
    }

    // ---------- encode PCM 48 kHz -> Ogg/Opus ----------

    private fun encodePcmToOpus(pcm: PcmData): SoundResult? {
        if (pcm.totalFrames <= 0) return null
        val encoder = try {
            MediaCodec.createEncoderByType("audio/opus")
        } catch (e: Exception) {
            return null
        }
        val format = MediaFormat.createAudioFormat("audio/opus", OPUS_SAMPLE_RATE, pcm.channels)
        format.setInteger(MediaFormat.KEY_BIT_RATE, OPUS_BITRATE)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            encoder.release()
            return null
        }
        encoder.start()
        val packets = ArrayList<OggOpus.Packet>()
        val bufferInfo = MediaCodec.BufferInfo()
        var inputOffset = 0 // frame per channel yang sudah dimasukkan
        var inputEos = false
        var outputEos = false
        var encodedFrames = 0
        var guard = 0
        try {
            while (!outputEos && guard++ < 100_000) {
                if (!inputEos) {
                    val inIndex = encoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuf = encoder.getInputBuffer(inIndex)
                        if (inBuf == null) {
                            encoder.queueInputBuffer(inIndex, 0, 0, 0, 0)
                        } else {
                            val remaining = pcm.totalFrames - inputOffset
                            if (remaining <= 0) {
                                encoder.queueInputBuffer(
                                    inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEos = true
                            } else {
                                val take = minOf(FRAME_SAMPLES, remaining)
                                val bytes = take * pcm.channels * 2
                                inBuf.clear()
                                inBuf.order(ByteOrder.LITTLE_ENDIAN)
                                inBuf.limit(bytes)
                                val shortBuf = inBuf.asShortBuffer()
                                val base = inputOffset * pcm.channels
                                for (i in 0 until take * pcm.channels) {
                                    shortBuf.put(pcm.samples[base + i])
                                }
                                val ptsUs = inputOffset.toLong() * 1_000_000L / OPUS_SAMPLE_RATE
                                encoder.queueInputBuffer(inIndex, 0, bytes, ptsUs, 0)
                                inputOffset += take
                            }
                        }
                    }
                }
                val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIndex >= 0 -> {
                        val outBuf = encoder.getOutputBuffer(outIndex)
                        val isConfig = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (outBuf != null && bufferInfo.size > 0 && !isConfig) {
                            val packet = ByteArray(bufferInfo.size)
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            outBuf.get(packet)
                            // Satu paket ~ satu frame 20 ms (960 sampel).
                            encodedFrames = minOf(encodedFrames + FRAME_SAMPLES, pcm.totalFrames)
                            packets.add(OggOpus.Packet(packet, encodedFrames.toLong()))
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputEos = true
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { /* format output diabaikan */ }
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> { /* tunggu giliran berikut */ }
                }
            }
        } catch (e: Exception) {
            return null
        } finally {
            try { encoder.stop() } catch (e: Exception) { /* abaikan */ }
            encoder.release()
        }
        if (packets.isEmpty()) return null
        val lastIndex = packets.size - 1
        packets[lastIndex] = packets[lastIndex].copy(
            granulePosition = pcm.totalFrames.toLong(),
            last = true,
        )
        val serial = (System.currentTimeMillis() and 0xFFFFFFFFL).toInt()
        val opusBytes = OggOpus.writeStream(serial, pcm.channels, packets)
        val durationMs = pcm.totalFrames * 1000L / OPUS_SAMPLE_RATE
        return SoundResult(opusBytes, durationMs, pcm.channels)
    }
}
