package org.client.scrcpy.decoder;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.text.TextUtils;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * 视频解码到 Surface。配置、停止、送数据、取画面来自不同线程，
 * 所有对 MediaCodec 的访问都在同一把锁里，保证停止后 Surface 一定被释放。
 */
public class VideoDecoder {
    private static final String TAG = "Scrcpy";

    private final Object lock = new Object();
    private MediaCodec codec;       // 只有配置成功后才非空
    private Thread outputThread;    // 非空表示解码器处于启动状态

    public void start() {
        synchronized (lock) {
            if (outputThread == null) {
                outputThread = new Thread(this::drainOutput, "video-output");
                outputThread.start();
            }
        }
    }

    public void stop() {
        synchronized (lock) {
            outputThread = null;
            releaseCodec();
        }
    }

    public void configure(Surface surface, int width, int height, ByteBuffer csd0, ByteBuffer csd1, String mimeType) {
        synchronized (lock) {
            if (outputThread == null || surface == null || !surface.isValid()) {
                return;
            }
            releaseCodec();
            String mime = TextUtils.isEmpty(mimeType) ? "video/avc" : mimeType;
            MediaFormat format = MediaFormat.createVideoFormat(mime, Math.max(width, 16), Math.max(height, 16));
            if (csd0 != null) {
                format.setByteBuffer("csd-0", csd0);
            }
            // H.264 uses SPS/PPS; HEVC prefers a single csd-0 with VPS/SPS/PPS
            if (csd1 != null && "video/avc".equals(mime)) {
                format.setByteBuffer("csd-1", csd1);
            }
            MediaCodec created = null;
            try {
                created = MediaCodec.createDecoderByType(mime);
                created.configure(format, surface, null, 0);
                created.start();
                codec = created;
            } catch (IOException e) {
                throw new RuntimeException("Failed to create codec for " + mime, e);
            } finally {
                // 配置失败的解码器也要释放，否则会一直占着 Surface
                if (created != null && codec != created) {
                    created.release();
                }
            }
        }
    }

    /** 返回 false 表示解码器没有空闲输入缓冲，本帧已丢弃。 */
    public boolean decodeSample(byte[] data, int offset, int size, long presentationTimeUs, int flags) {
        // 最多等约 100ms；每次短暂等待后让出锁，取画面的线程才能腾出缓冲
        for (int attempt = 0; attempt < 20; attempt++) {
            synchronized (lock) {
                if (codec == null) {
                    return true;
                }
                try {
                    int index = codec.dequeueInputBuffer(5_000);
                    if (index >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(index);
                        if (buffer != null) {
                            buffer.put(data, offset, size);
                            codec.queueInputBuffer(index, 0, size, presentationTimeUs, flags);
                        }
                        return true;
                    }
                } catch (IllegalStateException e) {
                    Log.w(TAG, "decode skipped: " + e.getMessage());
                    return false;
                }
            }
            Thread.yield();
        }
        Log.w(TAG, "VideoDecoder has no input buffer, frame dropped");
        return false;
    }

    private void drainOutput() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            boolean rendered = false;
            synchronized (lock) {
                if (outputThread != Thread.currentThread()) {
                    return;
                }
                if (codec != null) {
                    try {
                        int index = codec.dequeueOutputBuffer(info, 0);
                        if (index >= 0) {
                            codec.releaseOutputBuffer(index, true);
                            rendered = true;
                        }
                    } catch (IllegalStateException e) {
                        Log.w(TAG, "video output failed: " + e.getMessage());
                    }
                }
            }
            if (!rendered) {
                try {
                    Thread.sleep(3);
                } catch (InterruptedException ignore) {
                }
            }
        }
    }

    private void releaseCodec() {
        if (codec != null) {
            codec.release();
            codec = null;
        }
    }
}
