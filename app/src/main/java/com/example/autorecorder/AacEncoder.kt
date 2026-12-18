package com.example.autorecorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AacEncoder(file: File, sampleRate: Int) {
    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var trackIdx = -1
    private var started = false

    init {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    fun encode(pcm: ShortArray, count: Int) {
        val idx = codec.dequeueInputBuffer(10_000)
        if (idx >= 0) {
            val ib = codec.getInputBuffer(idx) ?: return
            ib.clear()
            val bb = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) bb.putShort(pcm[i])
            bb.flip()
            ib.put(bb)
            codec.queueInputBuffer(idx, 0, count * 2, System.nanoTime() / 1000, 0)
        }
        drain(false)
    }

    private fun drain(eos: Boolean) {
        while (true) {
            val oi = codec.dequeueOutputBuffer(info, if (eos) 10_000 else 0)
            when {
                oi == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    trackIdx = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    started = true
                }
                oi >= 0 -> {
                    val ob = codec.getOutputBuffer(oi) ?: continue
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && started) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIdx, ob, info)
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    fun finish() {
        try {
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx >= 0)
                codec.queueInputBuffer(idx, 0, 0, System.nanoTime() / 1000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
        } catch (_: Exception) {}
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        try { if (started) muxer.stop() } catch (_: Exception) {}
        try { muxer.release() } catch (_: Exception) {}
    }
}
