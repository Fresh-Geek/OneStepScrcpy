package org.client.scrcpy;

import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Log;

import org.client.scrcpy.model.VideoPacket;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * 把收到的 H.264/H.265 和 AAC 数据原样写进 MP4（不重新编码），每 10 分钟分一段。
 * 一台设备一个实例；连接断开时 {@link #endSegment()}，新连接接着送数据就会另起一段。
 */
public class Recorder {

    public interface Listener {
        /** 写文件失败，录像已无法继续。在网络线程触发。 */
        void onRecordError(Recorder recorder, String reason);
    }

    private static final long SEGMENT_US = 10 * 60 * 1_000_000L;
    private static final long AUDIO_WAIT_MS = 3000;

    private final Context context;
    private final String name;
    private final Listener listener;
    private volatile int rotation;
    private int savedCount = 0;
    private boolean failed = false;

    // 当前连接的编码参数
    private boolean hevc;
    private boolean expectAudio;
    private byte[] videoConfig;
    private byte[] audioConfig;
    private int width;
    private int height;
    private long firstKeyWaitStart;

    // 当前分段
    private MediaMuxer muxer;
    private ParcelFileDescriptor descriptor;
    private Uri uri;
    private File file;
    private int videoTrack = -1;
    private int audioTrack = -1;
    private long segmentStartNanos;
    private long videoFirstPts, videoOffset, videoLast;
    private long audioFirstPts, audioOffset, audioLast;

    public Recorder(Context context, String deviceName, int rotation, Listener listener) {
        this.context = context.getApplicationContext();
        this.name = deviceName.replaceAll("[^\\p{L}\\p{N}_-]+", "_");
        this.rotation = rotation;
        this.listener = listener;
    }

    public void setRotation(int degrees) {
        rotation = degrees; // 从下一段开始生效
    }

    public synchronized int savedCount() {
        return savedCount;
    }

    /** 新连接开始送数据之前调用。 */
    public synchronized void begin(boolean hevc, boolean expectAudio, int width, int height,
                                   byte[] videoConfig, byte[] audioConfig) {
        endSegment();
        this.hevc = hevc;
        this.expectAudio = expectAudio;
        this.width = width;
        this.height = height;
        this.videoConfig = videoConfig;
        this.audioConfig = audioConfig;
        firstKeyWaitStart = 0;
    }

    public synchronized void onVideoSize(int newWidth, int newHeight) {
        if (newWidth != width || newHeight != height) {
            endSegment();
            width = newWidth;
            height = newHeight;
        }
    }

    public synchronized void onVideoConfig(byte[] config) {
        if (!Arrays.equals(config, videoConfig)) {
            endSegment();
            videoConfig = config.clone();
        }
    }

    public synchronized void onAudioConfig(byte[] config) {
        audioConfig = config.clone();
    }

    public synchronized void onVideo(byte[] data, long pts, boolean keyFrame) {
        if (failed || videoConfig == null || width <= 0) return;
        try {
            if (muxer != null && keyFrame && videoLast >= SEGMENT_US) endSegment();
            if (muxer == null) {
                if (!keyFrame) return;
                if (expectAudio && audioConfig == null) {
                    // 声音参数还没到，稍等；一直没有（被控端采集不了声音）就只录画面
                    long now = SystemClock.elapsedRealtime();
                    if (firstKeyWaitStart == 0) firstKeyWaitStart = now;
                    if (now - firstKeyWaitStart < AUDIO_WAIT_MS) return;
                }
                startSegment();
                videoFirstPts = pts;
                videoOffset = 0;
                videoLast = -1;
            }
            videoLast = Math.max(videoLast + 1, pts - videoFirstPts + videoOffset);
            write(videoTrack, data, videoLast, keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        } catch (IOException | RuntimeException e) {
            fail(e);
        }
    }

    public synchronized void onAudio(byte[] data, long pts) {
        if (failed || muxer == null || audioTrack < 0) return;
        try {
            if (audioFirstPts < 0) {
                // 摄像头和麦克风的时间戳基准可能不同，两条轨各自按到达时间对齐
                audioFirstPts = pts;
                audioOffset = (System.nanoTime() - segmentStartNanos) / 1000;
            }
            audioLast = Math.max(audioLast + 1, pts - audioFirstPts + audioOffset);
            write(audioTrack, data, audioLast, 0);
        } catch (RuntimeException e) {
            fail(e);
        }
    }

    private void write(int track, byte[] data, long timeUs, int flags) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        info.set(0, data.length, timeUs, flags);
        muxer.writeSampleData(track, ByteBuffer.wrap(data), info);
    }

    // ---- 用户自选的存储文件夹（录像、截图、接收的文件共用）

    static void setFolder(Context context, Uri tree) {
        context.getSharedPreferences("save_folder", Context.MODE_PRIVATE).edit()
                .putString("tree", tree == null ? null : tree.toString()).apply();
    }

    /** 所选文件夹的名字；没有设置或已经不能访问时返回 null。 */
    static String folderName(Context context) {
        String tree = context.getSharedPreferences("save_folder", Context.MODE_PRIVATE)
                .getString("tree", null);
        if (tree == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null;
        Uri uri = Uri.parse(tree);
        Uri folder = DocumentsContract.buildDocumentUriUsingTree(
                uri, DocumentsContract.getTreeDocumentId(uri));
        try (android.database.Cursor c = context.getContentResolver().query(folder,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            return c != null && c.moveToFirst() ? c.getString(0) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 在所选文件夹里新建文件；返回 null 时调用方改用默认位置。 */
    static Uri createInFolder(Context context, String name, String mime) {
        if (folderName(context) == null) return null;
        Uri tree = Uri.parse(context.getSharedPreferences("save_folder", Context.MODE_PRIVATE)
                .getString("tree", null));
        try {
            return DocumentsContract.createDocument(context.getContentResolver(),
                    DocumentsContract.buildDocumentUriUsingTree(
                            tree, DocumentsContract.getTreeDocumentId(tree)), mime, name);
        } catch (Exception e) {
            Log.w("Scrcpy", "create in chosen folder failed: " + e);
            return null;
        }
    }

    private void startSegment() throws IOException {
        String title = "MultiDeck_" + name + "_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        Uri custom = createInFolder(context, title, "video/mp4");
        if (custom != null) {
            uri = custom;
            descriptor = context.getContentResolver().openFileDescriptor(uri, "rw");
            if (descriptor == null) throw new IOException("无法打开录像文件");
            muxer = new MediaMuxer(descriptor.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, title);
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/MultiDeck");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
            uri = context.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("无法创建录像文件");
            descriptor = context.getContentResolver().openFileDescriptor(uri, "rw");
            if (descriptor == null) throw new IOException("无法打开录像文件");
            muxer = new MediaMuxer(descriptor.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        } else {
            File dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
            file = new File(dir, title);
            muxer = new MediaMuxer(file.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        }
        MediaFormat video = MediaFormat.createVideoFormat(hevc ? "video/hevc" : "video/avc", width, height);
        VideoPacket.StreamSettings settings = VideoPacket.getStreamSettings(videoConfig.clone(), hevc);
        video.setByteBuffer("csd-0", settings.sps);
        if (settings.pps != null) video.setByteBuffer("csd-1", settings.pps);
        videoTrack = muxer.addTrack(video);
        audioTrack = -1;
        if (expectAudio && audioConfig != null) {
            MediaFormat audio = MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 2);
            audio.setByteBuffer("csd-0", ByteBuffer.wrap(audioConfig.clone()));
            audioTrack = muxer.addTrack(audio);
        }
        muxer.setOrientationHint(rotation);
        muxer.start();
        segmentStartNanos = System.nanoTime();
        audioFirstPts = -1;
        audioLast = -1;
    }

    /** 结束并保存当前分段；没有分段时什么也不做。 */
    public synchronized void endSegment() {
        if (muxer == null && uri == null && file == null) return;
        boolean ok = false;
        if (muxer != null) {
            try {
                muxer.stop();
                ok = true;
            } catch (RuntimeException e) {
                Log.w("Scrcpy", "stop recording failed: " + e);
            }
            muxer.release();
            muxer = null;
        }
        try {
            if (descriptor != null) descriptor.close();
        } catch (IOException ignored) {
        }
        descriptor = null;
        if (uri != null && DocumentsContract.isDocumentUri(context, uri)) {
            if (!ok) {
                try {
                    DocumentsContract.deleteDocument(context.getContentResolver(), uri);
                } catch (Exception e) {
                    Log.w("Scrcpy", "delete failed: " + e);
                }
            }
            uri = null;
        }
        if (uri != null) {
            if (ok) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.IS_PENDING, 0);
                context.getContentResolver().update(uri, values, null, null);
            } else {
                context.getContentResolver().delete(uri, null, null);
            }
            uri = null;
        }
        if (file != null) {
            if (!ok && !file.delete()) Log.w("Scrcpy", "delete failed: " + file);
            file = null;
        }
        if (ok) savedCount++;
    }

    private void fail(Exception e) {
        Log.e("Scrcpy", "recording failed", e);
        failed = true;
        endSegment();
        listener.onRecordError(this, String.valueOf(e.getMessage()));
    }
}
