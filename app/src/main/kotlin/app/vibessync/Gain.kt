package app.vibessync

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.nio.ByteOrder
import java.util.Locale

/**
 * ReplayGain: hoe hard een nummer is, als tag in de mp3 (REPLAYGAIN_TRACK_GAIN, ReplayGain 2.0,
 * t.o.v. -18 LUFS). Zo weet een speler het volume al voor het nummer begint, zoals Spotify.
 * Gemeten op dezelfde manier als Vibes MP3 doet: stukjes verspreid door het nummer.
 */
object Gain {
    const val REFERENCE_LUFS = -18.0
    private const val SNIPPETS = 12
    private const val SNIPPET_S = 3.0

    fun tagValue(lufs: Double) = String.format(Locale.US, "%.2f dB", REFERENCE_LUFS - lufs)

    /** Meet een nummer: decodeert [SNIPPETS] stukjes (of alles, bij een kort nummer). */
    fun measure(file: java.io.File): Double? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            val index = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            ex.selectTrack(index)
            val format = ex.getTrackFormat(index)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val durUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else return null
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                var meter: LoudnessMeter? = null
                var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                var float = false
                val snippetUs = (SNIPPET_S * 1_000_000).toLong()
                val starts = if (durUs < SNIPPETS * snippetUs * 3 / 2) listOf(0L)
                else (0 until SNIPPETS).map { i -> (durUs * (0.06 + 0.88 * i / (SNIPPETS - 1))).toLong().coerceAtMost(durUs - snippetUs) }
                val wantFrames = { if (starts.size == 1) Long.MAX_VALUE else (rate * SNIPPET_S).toLong() }
                val info = MediaCodec.BufferInfo()
                var buf = FloatArray(0)
                for ((n, startUs) in starts.withIndex()) {
                    ex.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    if (n > 0) codec.flush()
                    meter?.newSegment()
                    var inputDone = false
                    var got = 0L
                    var guard = 0
                    while (got < wantFrames() && guard++ < 20_000) {
                        if (!inputDone) {
                            val i = codec.dequeueInputBuffer(5_000)
                            if (i >= 0) {
                                val size = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                                if (size < 0) {
                                    codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    codec.queueInputBuffer(i, 0, size, ex.sampleTime, 0)
                                    ex.advance()
                                }
                            }
                        }
                        val o = codec.dequeueOutputBuffer(info, 5_000)
                        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val f = codec.outputFormat
                            rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        } else if (o >= 0) {
                            val out = codec.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN)
                            out.position(info.offset); out.limit(info.offset + info.size)
                            val samples = if (float) info.size / 4 else info.size / 2
                            if (buf.size < samples) buf = FloatArray(samples)
                            if (float) out.asFloatBuffer().get(buf, 0, samples)
                            else { val sb = out.asShortBuffer(); for (k in 0 until samples) buf[k] = sb.get(k) / 32768f }
                            val m = meter ?: LoudnessMeter(rate, channels).also { meter = it }
                            val frames = samples / channels
                            m.add(buf, frames, channels)
                            got += frames
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            codec.releaseOutputBuffer(o, false)
                            if (eos) break
                        }
                    }
                }
                return meter?.integrated()
            } finally {
                runCatching { codec.stop() }
                codec.release()
            }
        } finally {
            ex.release()
        }
    }
}
