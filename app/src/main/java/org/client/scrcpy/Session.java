package org.client.scrcpy;

import android.util.Base64;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import org.client.scrcpy.decoder.AudioDecoder;
import org.client.scrcpy.decoder.VideoDecoder;
import org.client.scrcpy.model.VideoPacket;
import org.client.scrcpy.utils.AdbHelper;
import org.client.scrcpy.utils.Util;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;


/**
 * 一台被控手机的完整连接会话，对接官方 scrcpy-server 5.2。
 *
 * 连接顺序固定：视频、声音（可选）、控制。每条都先向被控端的 Relay 发送口令。
 * 应用小窗是同样的会话，只是 server 端镜像一块新建的虚拟屏幕。缩略图由 adb 单独调用被控端小程序生成。
 */
public class Session {

    private static final int DEFAULT_PORT = 5555;
    private static final int DEVICE_NAME_LENGTH = 64;
    private static final long FLAG_CONFIG = 1L << 62;
    private static final long FLAG_KEY_FRAME = 1L << 61;
    private static final int MAX_PACKET = 8 * 1024 * 1024;

    /** 会话事件回调（与旧的 Scrcpy.ServiceCallbacks 方法完全一致）。 */
    public interface Callbacks {
        void loadNewRotation();

        void errorDisconnect();
    }

    /** 仅用于区分日志，例如 "main"、"phone2"。 */
    private final String id;

    private volatile Surface surface;
    /** 非空时：虚拟屏幕建好后在上面启动这个应用。 */
    private volatile String startApp = "";
    private volatile VideoDecoder videoDecoder;
    private String videoMimeType = "video/avc";

    private final AtomicBoolean running = new AtomicBoolean(true);
    /** 置位后由读取线程用最近一次的编码参数重新配置解码器。 */
    private final AtomicBoolean updateAvailable = new AtomicBoolean(false);
    private volatile Callbacks callbacks;
    // 官方协议里触控坐标以视频尺寸为准，这两个数组内容相同
    private final int[] remote_dev_resolution = new int[2];
    private volatile boolean socket_status = false;

    private volatile Socket videoSocket;
    private volatile Socket audioSocket;
    /** 画面离开界面时声音也静音（与旧版一致）。 */
    private volatile boolean audioMuted = false;
    /** 同一时间只有一台出声；录像不受影响。 */
    private volatile boolean playback = true;
    /** 被控端报告采集不了声音。 */
    public volatile boolean audioUnavailable = false;
    private volatile boolean paused = false;
    // 录像：以下字段在 recordLock 内读写
    private final Object recordLock = new Object();
    private Recorder recorder;
    private boolean expectAudio;
    private byte[] videoConfig;
    private byte[] audioConfig;
    private volatile Socket controlSocket;
    private volatile OutputStream controlOut;
    // 所有控制消息都经由这个单线程写出，保证顺序，也避免在主线程写 socket
    private final ExecutorService commandWriter = Executors.newSingleThreadExecutor();

    /** 剪贴板请求结果：ok=false 时 text 是失败原因。回调在网络线程触发。 */
    public interface ClipboardCallback {
        void onResult(boolean ok, String text);
    }

    private volatile ClipboardCallback pendingClipboardGet;
    private volatile ClipboardCallback pendingClipboardSet;
    private long clipboardSequence = 0;

    /** 缩略图请求结果：ok 时 jpeg 是小图字节。回调在网络线程触发。 */
    public interface ThumbnailCallback {
        void onResult(boolean ok, byte[] jpeg);
    }

    // 所有会话共用两个线程，避免同时在被控手机上启动太多进程
    private static final ExecutorService THUMBNAIL_POOL = Executors.newFixedThreadPool(2);
    private final ConcurrentHashMap<Integer, ThumbnailCallback> pendingThumbnails =
            new ConcurrentHashMap<>();
    private final AtomicInteger nextThumbnailId = new AtomicInteger(1);
    private volatile String thumbnailSerial;
    private volatile String thumbnailJar;

    public Session(String id) {
        this.id = id;
    }

    public String getId() {
        return id;
    }

    public void setCallbacks(Callbacks callbacks) {
        this.callbacks = callbacks;
    }

    /** 必须在 start() 之前调用。 */
    public void setStartApp(String packageName) {
        startApp = packageName == null ? "" : packageName;
    }

    public void setParms(Surface newSurface, int newWidth, int newHeight) {
        if (newSurface != null) {
            surface = newSurface;
        }
        if (videoDecoder != null) {
            videoDecoder.start();
        }
        updateAvailable.set(true);
    }

    public void setPlaybackEnabled(boolean enabled) {
        playback = enabled;
    }

    /** 开始（或传 null 结束）录像。 */
    public void setRecorder(Recorder next) {
        synchronized (recordLock) {
            if (recorder == next) return;
            if (recorder != null) recorder.endSegment();
            recorder = next;
            if (next == null) return;
            next.begin("video/hevc".equals(videoMimeType), expectAudio,
                    remote_dev_resolution[0], remote_dev_resolution[1], videoConfig, audioConfig);
        }
        requestNewKeyFrame(); // 录像要从关键帧开始
    }

    public void start(Surface surface, String serverAdr, int screenHeight, int screenWidth, int delay, boolean enableAudio) {
        start(surface, serverAdr, screenHeight, screenWidth, delay, enableAudio, Options.CODEC_H264);
    }

    public void start(Surface surface, String serverAdr, int screenHeight, int screenWidth, int delay, boolean enableAudio, String videoCodec) {
        String[] serverInfo = Util.getServerHostAndPort(serverAdr);
        String host = serverInfo[0];
        int port = serverInfo[1] == null ? DEFAULT_PORT : Integer.parseInt(serverInfo[1]);
        this.surface = surface;
        this.videoMimeType = Options.CODEC_H265.equalsIgnoreCase(videoCodec) ? "video/hevc" : "video/avc";
        final String token = SendCommands.relayToken(App.mContext);
        synchronized (recordLock) {
            expectAudio = enableAudio;
            if (recorder != null) {
                recorder.begin("video/hevc".equals(videoMimeType), enableAudio, 0, 0, null, null);
            }
        }
        new Thread(() -> run(host, port, token, enableAudio), "session-" + id).start();
    }

    public void pause() {
        audioMuted = true;
        paused = true;
        if (videoDecoder != null) {
            videoDecoder.stop();
        }
    }

    public void resume() {
        audioMuted = false;
        paused = false;
        if (videoDecoder != null) {
            videoDecoder.start();
        }
        updateAvailable.set(true);
        requestNewKeyFrame(); // 让 server 重新发送编码参数和关键帧
    }

    public void stop() {
        setRecorder(null);
        running.set(false);
        commandWriter.shutdown();
        closeSockets(); // 让阻塞中的读取立即返回
        if (videoDecoder != null) {
            videoDecoder.stop();
        }
    }

    public boolean isRunning() {
        return running.get();
    }


    /** 画面是否铺满裁切，触摸坐标要按同样的方式换算。 */
    public volatile boolean fillScreen = false;

    public boolean touchevent(MotionEvent event, boolean landscape, int displayW, int displayH) {
        int width = remote_dev_resolution[0];
        int height = remote_dev_resolution[1];
        if (displayW <= 0 || displayH <= 0 || width <= 0 || height <= 0) {
            return true;
        }
        int action = event.getActionMasked();
        detectDoubleTap(event, action, displayW);
        if (action == MotionEvent.ACTION_MOVE) {
            for (int i = 0; i < event.getPointerCount(); i++) {
                sendPointer(event, i, MotionEvent.ACTION_MOVE, displayW, displayH, width, height);
            }
        } else if (action == MotionEvent.ACTION_CANCEL) {
            for (int i = 0; i < event.getPointerCount(); i++) {
                sendPointer(event, i, MotionEvent.ACTION_UP, displayW, displayH, width, height);
            }
        } else if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            sendPointer(event, event.getActionIndex(), MotionEvent.ACTION_DOWN, displayW, displayH, width, height);
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
            sendPointer(event, event.getActionIndex(), MotionEvent.ACTION_UP, displayW, displayH, width, height);
        }
        return true;
    }

    private long lastTapTime;
    private float lastTapX;
    private float lastTapY;

    /**
     * 双击唤醒。官方 server 不会像旧版那样在熄屏时把双击变成电源键，这里补上。
     * WAKEUP 键只会点亮屏幕：屏幕本来就亮着时没有任何效果，不会把手机锁掉。
     */
    private void detectDoubleTap(MotionEvent event, int action, int displayW) {
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            lastTapTime = 0; // 多指操作不算点击
            return;
        }
        if (action != MotionEvent.ACTION_UP) {
            return;
        }
        long now = event.getEventTime();
        if (now - event.getDownTime() > 250) { // 长按或滑动太久
            lastTapTime = 0;
            return;
        }
        float slop = displayW / 8f;
        if (lastTapTime > 0 && now - lastTapTime < 350
                && Math.abs(event.getX() - lastTapX) < slop
                && Math.abs(event.getY() - lastTapY) < slop) {
            lastTapTime = 0;
            sendKeyevent(KeyEvent.KEYCODE_WAKEUP);
        } else {
            lastTapTime = now;
            lastTapX = event.getX();
            lastTapY = event.getY();
        }
    }

    private void sendPointer(MotionEvent event, int index, int action,
                             int displayW, int displayH, int width, int height) {
        int[] p = mapTouchToRemote(event.getX(index), event.getY(index), displayW, displayH, width, height);
        float pressure = action == MotionEvent.ACTION_UP ? 0f : 1f;
        send(ControlMessages.touch(action, event.getPointerId(index), p[0], p[1], width, height, pressure));
    }

    /**
     * Mappa il tocco dal SurfaceView ai pixel del device remoto, con letterbox
     * se l'aspect del remoto non coincide con quello del client.
     */
    private int[] mapTouchToRemote(float touchX, float touchY,
                                          int displayW, int displayH,
                                          float remoteW, float remoteH) {
        float scale = fillScreen ? Math.max(displayW / remoteW, displayH / remoteH)
                : Math.min(displayW / remoteW, displayH / remoteH);
        float contentW = remoteW * scale;
        float contentH = remoteH * scale;
        if (contentW <= 0f || contentH <= 0f) {
            return new int[]{0, 0};
        }
        float offX = (displayW - contentW) / 2f;
        float offY = (displayH - contentH) / 2f;
        int x = Math.round((touchX - offX) * remoteW / contentW);
        int y = Math.round((touchY - offY) * remoteH / contentH);
        if (x < 0) {
            x = 0;
        } else if (x >= (int) remoteW) {
            x = (int) remoteW - 1;
        }
        if (y < 0) {
            y = 0;
        } else if (y >= (int) remoteH) {
            y = (int) remoteH - 1;
        }
        return new int[]{x, y};
    }

    public int[] get_remote_device_resolution() {
        return remote_dev_resolution;
    }

    public int[] getOrientedRemoteSize(boolean landscape) {
        return new int[]{remote_dev_resolution[0], remote_dev_resolution[1]};
    }

    /** 旧协议需要手动交换宽高；官方协议旋转时会直接给出新尺寸，这里不用处理。 */
    public void applyRemoteRotation() {
    }

    public boolean check_socket_connection() {
        return socket_status;
    }

    public void sendKeyevent(int keycode) {
        send(ControlMessages.keycode(MotionEvent.ACTION_DOWN, keycode));
        send(ControlMessages.keycode(MotionEvent.ACTION_UP, keycode));
    }

    public boolean requestNewKeyFrame() {
        return send(ControlMessages.resetVideo());
    }

    private boolean send(byte[] message) {
        OutputStream out = controlOut;
        if (!running.get() || out == null) {
            return false;
        }
        try {
            commandWriter.execute(() -> {
                try {
                    out.write(message);
                    out.flush();
                } catch (IOException e) {
                    Log.w("Scrcpy", "send control failed: " + e);
                    closeSockets();
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    /** 读取被控手机剪贴板文字，结果经 callback 返回（网络线程）。 */
    public boolean requestClipboard(ClipboardCallback callback) {
        pendingClipboardGet = callback;
        if (!send(ControlMessages.getClipboard())) {
            pendingClipboardGet = null;
            return false;
        }
        return true;
    }

    /** 把文字写进被控手机剪贴板，结果经 callback 返回（网络线程）。 */
    public boolean sendClipboard(String text, ClipboardCallback callback) {
        pendingClipboardSet = callback;
        if (!send(ControlMessages.setClipboard(++clipboardSequence, text))) {
            pendingClipboardSet = null;
            return false;
        }
        return true;
    }

    /** 必须在 start() 之前调用：缩略图经由 adb 生成，需要设备序列号和已推送的 jar。 */
    public void setThumbnailSource(String serial, int relayPort) {
        thumbnailSerial = serial;
        thumbnailJar = "/data/local/tmp/multideck-relay-" + relayPort + ".jar";
    }

    /** 返回请求 id，-1 表示无法请求。回调在后台线程触发。 */
    public int requestThumbnail(String path, int maxEdge, ThumbnailCallback callback) {
        final String serial = thumbnailSerial;
        final String jar = thumbnailJar;
        if (serial == null || !running.get()) {
            return -1;
        }
        final int requestId = nextThumbnailId.getAndIncrement();
        pendingThumbnails.put(requestId, callback);
        THUMBNAIL_POOL.execute(() -> {
            if (!pendingThumbnails.containsKey(requestId)) {
                return; // 已经取消
            }
            byte[] jpeg = null;
            try {
                String encoded = Base64.encodeToString(
                        path.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                // 在被控端限时，避免卡住的解码触发 adb 超时重置
                String out = AdbHelper.adbCmd(App.mContext, "-s", serial, "shell",
                        "CLASSPATH=" + jar + " timeout 6 app_process / org.server.scrcpy.Thumbnail "
                                + maxEdge + " " + encoded);
                int start = out == null ? -1 : out.indexOf("THUMB:");
                if (start >= 0) {
                    jpeg = Base64.decode(out.substring(start + 6).trim(), Base64.DEFAULT);
                }
            } catch (RuntimeException e) {
                Log.w("Scrcpy", "thumbnail failed: " + e);
            }
            ThumbnailCallback pending = pendingThumbnails.remove(requestId);
            if (pending != null) {
                pending.onResult(jpeg != null, jpeg);
            }
        });
        return requestId;
    }

    public void cancelThumbnail(int id) {
        pendingThumbnails.remove(id);
    }

    private void run(String host, int port, String token, boolean enableAudio) {
        videoDecoder = new VideoDecoder();
        videoDecoder.start();
        try {
            DataInputStream video = connectVideo(host, port, token);
            if (video == null) {
                return;
            }
            // server 要等全部连接建立后才开始发数据，顺序必须和它 accept 的顺序一致
            DataInputStream audioIn = null;
            if (enableAudio) {
                Socket audio = open(host, port, token);
                audioSocket = audio;
                audio.setSoTimeout(0);
                audioIn = new DataInputStream(audio.getInputStream());
            }
            Socket control = open(host, port, token);
            controlSocket = control;
            control.setSoTimeout(0);
            DataInputStream controlIn = new DataInputStream(control.getInputStream());
            controlOut = control.getOutputStream();

            video.readFully(new byte[DEVICE_NAME_LENGTH]);
            video.readInt(); // 编码格式 id
            videoSocket.setSoTimeout(0); // 画面静止时可能长时间没有数据
            new Thread(() -> readDeviceMessages(controlIn), "control-" + id).start();
            if (audioIn != null) {
                final DataInputStream in = audioIn;
                new Thread(() -> readAudio(in), "audio-" + id).start();
            }
            readVideo(video);
        } catch (Exception e) {
            Log.e("Scrcpy", "[" + id + "] session ended: " + e, e);
        } finally {
            closeSockets();
            socket_status = false;
            controlOut = null;
            // 意外断开时界面不会调用 stop()，这里必须释放解码器，否则重连后画面卡住
            videoDecoder.stop();
            setRecorder(null);
            if (running.get() && callbacks != null) {
                callbacks.errorDisconnect();
            }
        }
    }

    /**
     * 声音出问题时只停掉播放，不断开画面。数据仍要读走：
     * 否则 server 端写声音会超时。
     */
    private void readAudio(DataInputStream in) {
        AudioDecoder decoder = new AudioDecoder();
        boolean broken = false;
        try {
            int codec = in.readInt();
            if (codec == 0 || codec == 1) {
                audioUnavailable = true;
                // 被控手机无法采集声音（需要 Android 11 以上，Android 11 启动时需解锁亮屏）
                Log.w("Scrcpy", "[" + id + "] audio disabled by server, code=" + codec);
                return;
            }
            while (running.get()) {
                long head = in.readLong();
                int size = in.readInt();
                if (size <= 0 || size > MAX_PACKET) {
                    throw new IOException("bad audio packet size " + size);
                }
                byte[] packet = new byte[size];
                in.readFully(packet);
                boolean config = (head & FLAG_CONFIG) != 0;
                long pts = head & (FLAG_KEY_FRAME - 1);
                synchronized (recordLock) {
                    if (config) {
                        audioConfig = packet;
                        if (recorder != null) recorder.onAudioConfig(packet);
                    } else if (recorder != null) {
                        recorder.onAudio(packet, pts);
                    }
                }
                if (broken) {
                    continue;
                }
                try {
                    if ((head & FLAG_CONFIG) != 0) {
                        decoder.configure(packet);
                    } else if (!audioMuted && playback) {
                        decoder.decode(packet, pts);
                    }
                } catch (IOException | RuntimeException e) {
                    Log.e("Scrcpy", "[" + id + "] audio playback failed: " + e);
                    broken = true;
                    decoder.release();
                }
            }
        } catch (IOException e) {
            if (running.get()) {
                Log.w("Scrcpy", "[" + id + "] audio stream closed: " + e);
            }
        } finally {
            decoder.release();
        }
    }

    private Socket open(String host, int port, String token) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), 5000);
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSoTimeout(6000);
            socket.getOutputStream().write(token.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return socket;
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    /** server 可能还没开始监听，读到它发来的占位字节才算连上。 */
    private DataInputStream connectVideo(String host, int port, String token)
            throws IOException, InterruptedException {
        IOException last = null;
        long deadline = System.currentTimeMillis() + 10000;
        while (running.get() && System.currentTimeMillis() < deadline) {
            Socket socket = null;
            try {
                socket = open(host, port, token);
                videoSocket = socket;
                DataInputStream in = new DataInputStream(socket.getInputStream());
                in.readByte();
                return in;
            } catch (IOException e) {
                last = e;
                if (socket != null) {
                    socket.close();
                }
                Thread.sleep(100);
            }
        }
        if (running.get()) {
            throw last != null ? last : new IOException("connect timeout");
        }
        return null;
    }

    private void readVideo(DataInputStream in) throws IOException {
        VideoPacket.StreamSettings settings = null;
        boolean pendingConfigure = false;
        boolean waitKeyFrame = false;
        long lastReset = 0;
        while (running.get()) {
            long head = in.readLong();
            if (head < 0) {
                // 画面尺寸包（最高位为 1）：低 32 位是宽，后面 4 字节是高
                onVideoSize((int) head, in.readInt());
                settings = null;
                continue;
            }
            int size = in.readInt();
            if (size <= 0 || size > MAX_PACKET) {
                throw new IOException("bad packet size " + size);
            }
            byte[] packet = new byte[size];
            in.readFully(packet);
            boolean config = (head & FLAG_CONFIG) != 0;
            synchronized (recordLock) {
                if (config) {
                    videoConfig = packet;
                    if (recorder != null) recorder.onVideoConfig(packet);
                } else if (recorder != null) {
                    recorder.onVideo(packet, head & (FLAG_KEY_FRAME - 1), (head & FLAG_KEY_FRAME) != 0);
                }
            }
            if (config) {
                settings = VideoPacket.getStreamSettings(packet, "video/hevc".equals(videoMimeType));
                pendingConfigure = true;
            }
            if (updateAvailable.getAndSet(false)) {
                pendingConfigure = true;
            }
            if (pendingConfigure && configure(settings)) {
                pendingConfigure = false;
                waitKeyFrame = true;
            }
            // 后台不解码，也不能反复要求关键帧（会让被控端不停重启编码器）
            if (config || pendingConfigure || paused) {
                continue;
            }
            boolean keyFrame = (head & FLAG_KEY_FRAME) != 0;
            if (waitKeyFrame && !keyFrame) {
                // 重置编码器代价较大，限制请求频率
                long now = System.currentTimeMillis();
                if (now - lastReset > 1500) {
                    lastReset = now;
                    requestNewKeyFrame();
                }
                continue;
            }
            waitKeyFrame = !videoDecoder.decodeSample(packet, 0, packet.length, 0,
                    keyFrame ? VideoPacket.Flag.KEY_FRAME.getFlag() : VideoPacket.Flag.FRAME.getFlag());
        }
    }

    private void onVideoSize(int width, int height) {
        int oldW = remote_dev_resolution[0];
        int oldH = remote_dev_resolution[1];
        remote_dev_resolution[0] = width;
        remote_dev_resolution[1] = height;
        socket_status = true;
        synchronized (recordLock) {
            if (recorder != null) recorder.onVideoSize(width, height);
        }
        if (oldW == 0 && !startApp.isEmpty()) {
            send(ControlMessages.startApp(startApp));
        }
        Log.i("Scrcpy", "[" + id + "] video size " + width + "x" + height);
        // 只在横竖方向改变时通知界面
        if (oldW > 0 && (oldW > oldH) != (width > height) && callbacks != null) {
            callbacks.loadNewRotation();
        }
    }

    private boolean configure(VideoPacket.StreamSettings settings) {
        Surface target = surface;
        VideoDecoder decoder = videoDecoder;
        if (settings == null || decoder == null || target == null || !target.isValid()) {
            return false;
        }
        // 缓冲区可能已被上一次配置读过
        settings.sps.rewind();
        if (settings.pps != null) {
            settings.pps.rewind();
        }
        try {
            decoder.configure(target, remote_dev_resolution[0], remote_dev_resolution[1],
                    settings.sps, settings.pps, videoMimeType);
        } catch (RuntimeException e) {
            // 界面正在切换时 Surface 可能已失效，下一帧再试
            Log.w("Scrcpy", "[" + id + "] configure failed: " + e);
            return false;
        }
        return true;
    }

    private void readDeviceMessages(DataInputStream in) {
        try {
            while (running.get()) {
                int type = in.readUnsignedByte();
                if (type == 0) { // 剪贴板内容
                    int length = in.readInt();
                    if (length < 0 || length > MAX_PACKET) {
                        throw new IOException("bad clipboard length " + length);
                    }
                    byte[] data = new byte[length];
                    in.readFully(data);
                    ClipboardCallback callback = pendingClipboardGet;
                    pendingClipboardGet = null;
                    if (callback != null) {
                        callback.onResult(true, new String(data, StandardCharsets.UTF_8));
                    }
                } else if (type == 1) { // 剪贴板写入确认
                    in.readLong();
                    ClipboardCallback callback = pendingClipboardSet;
                    pendingClipboardSet = null;
                    if (callback != null) {
                        callback.onResult(true, "");
                    }
                } else {
                    throw new IOException("unknown device message " + type);
                }
            }
        } catch (IOException e) {
            if (running.get()) {
                Log.w("Scrcpy", "[" + id + "] control closed: " + e);
                closeSockets();
            }
        }
    }

    private void closeSockets() {
        for (Socket socket : new Socket[]{videoSocket, audioSocket, controlSocket}) {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignore) {
                }
            }
        }
    }
}
