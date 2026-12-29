package org.client.scrcpy.decoder;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * AAC 解码并播放。所有方法只在声音读取线程里调用，因此不需要加锁。
 */
public class AudioDecoder {

    private static final String MIME = "audio/mp4a-latm";
    private static final int SAMPLE_RATE = 48000;
    private static final int BYTES_PER_SECOND = SAMPLE_RATE * 2 * 2;

    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private MediaCodec codec;
    private AudioTrack track;

    public void configure(byte[] config) throws IOException {
        release();
        MediaFormat format = MediaFormat.createAudioFormat(MIME, SAMPLE_RATE, 2);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(config));
        codec = MediaCodec.createDecoderByType(MIME);
        codec.configure(format, null, null, 0);
        codec.start();

        int min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        // 缓冲区上限约 200ms（不小于系统要求）：太小时网络稍有抖动就会丢样本产生杂音
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                .setBufferSizeInBytes(Math.max(min * 2, BYTES_PER_SECOND / 5))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        track.play();
    }

    public void decode(byte[] data, long presentationTimeUs) {
        if (codec == null) {
            return;
        }
        int input = codec.dequeueInputBuffer(20_000);
        if (input >= 0) {
            ByteBuffer buffer = codec.getInputBuffer(input);
            if (buffer != null) {
                buffer.clear();
                buffer.put(data);
                codec.queueInputBuffer(input, 0, data.length, presentationTimeUs, 0);
            }
        }
        int output;
        while ((output = codec.dequeueOutputBuffer(info, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
            if (output < 0) {
                continue; // 格式变化等通知
            }
            ByteBuffer pcm = codec.getOutputBuffer(output);
            if (pcm != null) {
                pcm.position(info.offset);
                pcm.limit(info.offset + info.size);
                // 不阻塞：网络卡顿后积压的数据直接丢掉，避免延迟越来越大
                track.write(pcm, info.size, AudioTrack.WRITE_NON_BLOCKING);
            }
            codec.releaseOutputBuffer(output, false);
        }
    }

    public void release() {
        if (codec != null) {
            codec.release();
            codec = null;
        }
        if (track != null) {
            track.release();
            track = null;
        }
    }
}
