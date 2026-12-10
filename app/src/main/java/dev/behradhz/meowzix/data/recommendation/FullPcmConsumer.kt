package dev.behradhz.meowzix.data.recommendation

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import dev.behradhz.meowzix.domain.recommendation.AcousticPcmInput
import dev.behradhz.meowzix.domain.recommendation.AcousticVector
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal interface PcmConsumer {
    val full: Boolean
    fun updateFormat(format: MediaFormat)
    suspend fun accept(buffer: ByteBuffer, info: MediaCodec.BufferInfo)
}

internal class FullPcmConsumer(
    private var rate: Int,
    private var channels: Int,
    private val checkpoint: suspend () -> Unit,
    private val vectors: Set<AcousticVector>,
) : PcmConsumer {
    private var encoding = AudioFormat.ENCODING_PCM_16BIT
    private var pipeline: AcousticPcmInput? = null
    private var frame = DoubleArray(channels)
    private var untilCheckpoint = 0
    private var firstPts: Long? = null
    override val full = false

    override fun updateFormat(format: MediaFormat) {
        val r = format.integer(MediaFormat.KEY_SAMPLE_RATE, rate)
        val c = format.integer(MediaFormat.KEY_CHANNEL_COUNT, channels)
        val e = format.integer(MediaFormat.KEY_PCM_ENCODING, encoding)
        require(r in 8000..192000 && c in 1..16)
        require(pipeline == null || (rate == r && channels == c && encoding == e)) { "PCM format changed mid-track" }
        rate = r
        channels = c
        encoding = e
        frame = DoubleArray(channels)
    }

    override suspend fun accept(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        require(rate in 8000..192000 && channels in 1..16)
        val pcm = pipeline ?: AcousticPcmInput(rate, channels, vectors).also { pipeline = it }
        val start = firstPts ?: info.presentationTimeUs.also { firstPts = it }
        if (info.presentationTimeUs > start) {
            val expected = pcm.nativeFrames * 1_000_000 / rate
            require(info.presentationTimeUs - start <= expected + 500_000) { "Discontinuous decoded PCM" }
        }
        val data = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        data.position(info.offset)
        data.limit(info.offset + info.size)
        val bytes = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
            else -> error("Unsupported PCM encoding")
        }
        require(data.remaining() % (channels * bytes) == 0) { "Unaligned decoded PCM" }
        while (data.hasRemaining()) {
            if (untilCheckpoint == 0) {
                checkpoint()
                untilCheckpoint = 2048
            }
            for (i in frame.indices) frame[i] = when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> ((data.get().toInt() and 0xff) - 128) / 128.0
                AudioFormat.ENCODING_PCM_16BIT -> data.short / 32768.0
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                    val a = data.get().toInt() and 255
                    val b = data.get().toInt() and 255
                    val c = data.get().toInt()
                    ((c shl 16) or (b shl 8) or a) / 8388608.0
                }
                AudioFormat.ENCODING_PCM_32BIT -> data.int / 2147483648.0
                else -> data.float.toDouble()
            }
            pcm.accept(frame)
            untilCheckpoint--
        }
    }

    fun finish() = pipeline?.takeIf { it.nativeFrames > 0 }?.finish()

    private fun MediaFormat.integer(key: String, fallback: Int) = if (containsKey(key)) getInteger(key) else fallback
}
