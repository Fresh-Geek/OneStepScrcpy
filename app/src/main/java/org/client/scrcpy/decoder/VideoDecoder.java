package org.client.scrcpy.decoder;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.text.TextUtils;
import android.util.Log;
import android.view.Surface;


import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

public class VideoDecoder {
    private static final String TAG = "Scrcpy";
    private MediaCodec mCodec;
    private Worker mWorker;
    private AtomicBoolean mIsConfigured = new AtomicBoolean(false);

    /** 返回 false 表示解码器没有空闲输入缓冲，本帧已丢弃 */
    public boolean decodeSample(byte[] data, int offset, int size, long presentationTimeUs, int flags) {
        Worker worker = mWorker;
        try {
            return worker == null || worker.decodeSample(data, offset, size, presentationTimeUs, flags);
        } catch (IllegalStateException e) {
            // 界面切走时解码器可能刚被停掉：丢掉这一帧即可，不要断开连接
            Log.w(TAG, "decode skipped: " + e.getMessage());
            return false;
        }
    }

    public void configure(Surface surface, int width, int height, ByteBuffer csd0, ByteBuffer csd1) {
        configure(surface, width, height, csd0, csd1, "video/avc");
    }

    public void configure(Surface surface, int width, int height, ByteBuffer csd0, ByteBuffer csd1, String mimeType) {
        if (mWorker != null) {
            mWorker.configure(surface, width, height, csd0, csd1, mimeType);
        }
    }


    public void start() {
        if (mWorker == null) {
            mWorker = new Worker();
            mWorker.setRunning(true);
            mWorker.start();
        }
    }

    public void stop() {
        if (mWorker != null) {
            mWorker.setRunning(false);
            mWorker = null;
            mIsConfigured.set(false);
            if (mCodec != null) {
                try {
                    mCodec.stop();
                } catch (IllegalStateException ignore) {
                }
                mCodec.release();
                mCodec = null;
            }
        }
    }

    private class Worker extends Thread {

        private AtomicBoolean mIsRunning = new AtomicBoolean(false);

        Worker() {
        }

        private void setRunning(boolean isRunning) {
            mIsRunning.set(isRunning);
        }

        private void configure(Surface surface, int width, int height, ByteBuffer csd0, ByteBuffer csd1, String mimeType) {
            if (surface == null) {
                Log.e(TAG, "VideoDecoder configure skipped: surface is null");
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !surface.isValid()) {
                Log.e(TAG, "VideoDecoder configure skipped: surface is invalid");
                return;
            }
            if (mIsConfigured.get()) {
                mIsConfigured.set(false);
                if (mCodec != null) {
                    try {
                        mCodec.stop();
                    } catch (IllegalStateException ignore) {
                    }
                    try {
                        mCodec.release();
                    } catch (IllegalStateException ignore) {
                    }
                    mCodec = null;
                }

            }
            String mime = TextUtils.isEmpty(mimeType) ? "video/avc" : mimeType;
            int safeW = Math.max(width, 16);
            int safeH = Math.max(height, 16);
            MediaFormat format = MediaFormat.createVideoFormat(mime, safeW, safeH);
            if (csd0 != null) {
                format.setByteBuffer("csd-0", csd0);
            }
            // H.264 uses SPS/PPS; HEVC prefers a single csd-0 with VPS/SPS/PPS
            if (csd1 != null && "video/avc".equals(mime)) {
                format.setByteBuffer("csd-1", csd1);
            }
            try {
                mCodec = MediaCodec.createDecoderByType(mime);
            } catch (IOException e) {
                throw new RuntimeException("Failed to create codec for " + mime, e);
            }
            mCodec.configure(format, surface, null, 0);
            mCodec.start();
            mIsConfigured.set(true);
        }


        @SuppressWarnings("deprecation")
        private boolean decodeSample(byte[] data, int offset, int size, long presentationTimeUs, int flags) {
            if (mIsConfigured.get() && mIsRunning.get()) {
                // 不能无限等待：调用方同时负责收画面和发送触摸事件
                int index = mCodec.dequeueInputBuffer(100_000);
                if (index >= 0) {
                    ByteBuffer buffer;

                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                        buffer = mCodec.getInputBuffers()[index];
                        buffer.clear();
                    } else {
                        buffer = mCodec.getInputBuffer(index);
                    }
                    if (buffer != null) {
                        buffer.put(data, offset, size);
                        mCodec.queueInputBuffer(index, 0, size, presentationTimeUs, flags);
                    }
                } else {
                    Log.w(TAG, "VideoDecoder has no input buffer, frame dropped");
                    return false;
                }
            }
            return true;
        }

        @Override
        public void run() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (mIsRunning.get()) {
                if (mIsConfigured.get()) {
                    try {
                        int index = mCodec.dequeueOutputBuffer(info, 0);
                        if (index >= 0) {
                            // setting true is telling system to render frame onto Surface
                            mCodec.releaseOutputBuffer(index, true);
                            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) == MediaCodec.BUFFER_FLAG_END_OF_STREAM) {
                                break;
                            }
                        }
                    } catch (IllegalStateException | NullPointerException e) {
                        // 旋转时解码器正在另一个线程重建：跳过这一轮，不能让输出线程退出
                        Log.w(TAG, "VideoDecoder output skipped: " + e.getMessage());
                        pause();
                    }
                } else {
                    // just waiting to be configured, then decode and render
                    pause();
                }
            }
        }

        private void pause() {
            try {
                Thread.sleep(5);
            } catch (InterruptedException ignore) {
            }
        }
    }
}
