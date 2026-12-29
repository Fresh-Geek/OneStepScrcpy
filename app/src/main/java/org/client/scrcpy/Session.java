package org.client.scrcpy;

import android.util.Log;
import android.view.MotionEvent;
import android.view.Surface;

import org.client.scrcpy.decoder.AudioDecoder;
import org.client.scrcpy.decoder.VideoDecoder;
import org.client.scrcpy.model.AudioPacket;
import org.client.scrcpy.model.ByteUtils;
import org.client.scrcpy.model.CommandPacket;
import org.client.scrcpy.model.ControlPacket;
import org.client.scrcpy.model.MediaPacket;
import org.client.scrcpy.model.VideoPacket;
import org.client.scrcpy.utils.Util;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.charset.StandardCharsets;


/**
 * 一台被控手机的完整连接会话：socket、视频/音频解码器、触控事件队列、握手得到的分辨率。
 *
 * 由原来的 Scrcpy(Service) 抽出，不再依赖 Service/Binder，因此可以同时创建多个实例。
 * 每个实例必须连接到各自不同的本地转发端口（见 start() 的 serverAdr 参数）。
 */
public class Session {

    private static final int DEFAULT_PORT = 5555;

    /** 会话事件回调（与旧的 Scrcpy.ServiceCallbacks 方法完全一致）。 */
    public interface Callbacks {
        void loadNewRotation();

        void errorDisconnect();
    }

    /** 仅用于区分日志，例如 "main"、"phone2"。 */
    private final String id;

    private String serverHost;
    private int serverPort = DEFAULT_PORT;
    private volatile Surface surface;
    private int screenWidth;
    private int screenHeight;

    // 触控/按键事件：UI 线程写入，网络线程读取，必须是线程安全队列
    private final Queue<byte[]> event = new ConcurrentLinkedQueue<byte[]>();
    private volatile VideoDecoder videoDecoder;
    private volatile AudioDecoder audioDecoder;
    private final AtomicBoolean updateAvailable = new AtomicBoolean(false);
    private boolean first_time = true;

    private final AtomicBoolean running = new AtomicBoolean(true);
    private volatile Callbacks callbacks;
    private final int[] remote_dev_resolution = new int[2];
    private final int[] remote_video_resolution = new int[2];
    private volatile boolean socket_status = false;

    private String videoMimeType = "video/avc";

    /** 剪贴板请求结果：ok=false 时 text 是失败原因。回调在网络线程触发。 */
    public interface ClipboardCallback {
        void onResult(boolean ok, String text);
    }

    private volatile ClipboardCallback pendingClipboardGet;
    private volatile ClipboardCallback pendingClipboardSet;

    /** 缩略图请求结果：ok 时 jpeg 是小图字节。回调在网络线程触发。 */
    public interface ThumbnailCallback {
        void onResult(boolean ok, byte[] jpeg);
    }

    private final ConcurrentHashMap<Integer, ThumbnailCallback> pendingThumbnails =
            new ConcurrentHashMap<>();
    private final AtomicInteger nextThumbnailId = new AtomicInteger(1);

    private final ExecutorService commandWriter = Executors.newSingleThreadExecutor();
    private volatile DataInputStream socketInputStream = null;
    private volatile DataOutputStream socketOutputStream = null;

    public Session(String id) {
        this.id = id;
    }

    public String getId() {
        return id;
    }

    public void setCallbacks(Callbacks callbacks) {
        this.callbacks = callbacks;
    }

    public void setParms(Surface NewSurface, int NewWidth, int NewHeight) {
        this.screenWidth = NewWidth;
        this.screenHeight = NewHeight;
        if (NewSurface != null) {
            this.surface = NewSurface;
        }

        if (videoDecoder != null) {
            videoDecoder.start();
        }
        if (audioDecoder != null) {
            audioDecoder.start();
        }

        updateAvailable.set(true);
    }

    private boolean isSurfaceReady(Surface displaySurface) {
        if (displaySurface == null) {
            return false;
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            return displaySurface.isValid();
        }
        return true;
    }

    private boolean tryConfigureVideoDecoder(VideoPacket.StreamSettings streamSettings) {
        if (streamSettings == null || videoDecoder == null) {
            return false;
        }
        int decodeW = remote_video_resolution[0] > 0
                ? remote_video_resolution[0]
                : (remote_dev_resolution[0] > 0 ? remote_dev_resolution[0] : screenWidth);
        int decodeH = remote_video_resolution[1] > 0
                ? remote_video_resolution[1]
                : (remote_dev_resolution[1] > 0 ? remote_dev_resolution[1] : screenHeight);
        if (!isSurfaceReady(surface)) {
            Log.e("Scrcpy", "Skipping video configure: surface not ready");
            return false;
        }
        Log.i("Scrcpy", "Decoder configure " + decodeW + "x" + decodeH);
        videoDecoder.configure(surface, decodeW, decodeH, streamSettings.sps, streamSettings.pps, videoMimeType);
        return true;
    }

    public void start(Surface surface, String serverAdr, int screenHeight, int screenWidth, int delay, boolean enableAudio) {
        start(surface, serverAdr, screenHeight, screenWidth, delay, enableAudio, Options.CODEC_H264);
    }

    public void start(Surface surface, String serverAdr, int screenHeight, int screenWidth, int delay, boolean enableAudio, String videoCodec) {
        String[] serverInfo = Util.getServerHostAndPort(serverAdr);
        this.serverHost = serverInfo[0];
        this.serverPort = Integer.parseInt(serverInfo[1]);

        this.screenHeight = screenHeight;
        this.screenWidth = screenWidth;
        this.surface = surface;
        this.videoMimeType = Options.CODEC_H265.equalsIgnoreCase(videoCodec) ? "video/hevc" : "video/avc";
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                startConnection(serverHost, serverPort, delay, enableAudio);
            }
        });
        thread.start();
    }

    public void pause() {
        if (videoDecoder != null) {
            videoDecoder.stop();
        }

        if (audioDecoder != null) {
            audioDecoder.stop();
        }
    }

    public void resume() {
        if (videoDecoder != null) {
            videoDecoder.start();
        }
        if (audioDecoder != null) {
            audioDecoder.start();
        }
        updateAvailable.set(true);

        try {  // 请求关键帧, 避免花屏
            requestNewKeyFrame();
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    public void stop() {
        running.set(false);
        commandWriter.shutdown();
        if (videoDecoder != null) {
            videoDecoder.stop();
        }
        if (audioDecoder != null) {
            audioDecoder.stop();
        }
    }

    public boolean isRunning() {
        return running.get();
    }


    /** 画面是否铺满裁切，触摸坐标要按同样的方式换算。 */
    public volatile boolean fillScreen = false;

    public boolean touchevent(MotionEvent touch_event, boolean landscape, int displayW, int displayH) {
        if (displayW <= 0 || displayH <= 0) {
            return true;
        }

        int[] remote = getOrientedRemoteSize(landscape);
        float remoteW = remote[0];
        float remoteH = remote[1];
        if (remoteW <= 0 || remoteH <= 0) {
            return true;
        }

        int actionMasked = touch_event.getActionMasked();
        int actionIndex = touch_event.getActionIndex();
        int pointerId = touch_event.getPointerId(actionIndex);

        if (actionMasked == MotionEvent.ACTION_MOVE) {
            for (int i = 0; i < touch_event.getPointerCount(); i++) {
                int currentPointerId = touch_event.getPointerId(i);
                int[] mapped = mapTouchToRemote(touch_event.getX(i), touch_event.getY(i),
                        displayW, displayH, remoteW, remoteH);
                sendTouchEvent(touch_event.getAction(), touch_event.getButtonState(),
                        mapped[0], mapped[1], currentPointerId);
            }
        } else {
            int[] mapped = mapTouchToRemote(touch_event.getX(), touch_event.getY(),
                    displayW, displayH, remoteW, remoteH);
            if (actionMasked == MotionEvent.ACTION_DOWN) {
                Log.i("Scrcpy", "touch DOWN " + mapped[0] + "," + mapped[1]
                        + " surface=" + displayW + "x" + displayH
                        + " remote=" + (int) remoteW + "x" + (int) remoteH
                        + " video=" + remote_video_resolution[0] + "x" + remote_video_resolution[1]);
            }
            sendTouchEvent(touch_event.getAction(), touch_event.getButtonState(),
                    mapped[0], mapped[1], pointerId);
        }
        return true;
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

    private void sendTouchEvent(int action, int buttonState, int x, int y, int pointerId) {
        // 为支持多点触控，将 pointid 添加到最末尾
        // TODO : 后续需要改造 event 传输方式
        int[] buf = new int[]{action, buttonState, x, y, pointerId};
        final byte[] array = new byte[buf.length * 4]; // https://stackoverflow.com/questions/2183240/java-integer-to-byte-array
        for (int j = 0; j < buf.length; j++) {
            final int c = buf[j];
            array[j * 4] = (byte) ((c & 0xFF000000) >> 24);
            array[j * 4 + 1] = (byte) ((c & 0xFF0000) >> 16);
            array[j * 4 + 2] = (byte) ((c & 0xFF00) >> 8);
            array[j * 4 + 3] = (byte) (c & 0xFF);
        }
        if (running.get()) {
            event.offer(array);
        }
        // event = array;
    }

    public int[] get_remote_device_resolution() {
        return remote_dev_resolution;
    }

    public int[] getOrientedRemoteSize(boolean landscape) {
        int w = remote_dev_resolution[0];
        int h = remote_dev_resolution[1];
        if (w > 0 && h > 0) {
            return new int[]{w, h};
        }
        if (landscape) {
            return new int[]{Math.max(w, h), Math.min(w, h)};
        }
        return new int[]{Math.min(w, h), Math.max(w, h)};
    }

    public void applyRemoteRotation() {
        swapPair(remote_dev_resolution);
        swapPair(remote_video_resolution);
        Log.i("Scrcpy", "Remote rotation device=" + remote_dev_resolution[0] + "x" + remote_dev_resolution[1]
                + " video=" + remote_video_resolution[0] + "x" + remote_video_resolution[1]);
    }

    private static void swapPair(int[] values) {
        int tmp = values[0];
        values[0] = values[1];
        values[1] = tmp;
    }

    public boolean check_socket_connection() {
        return socket_status;
    }

    public void sendKeyevent(int keycode) {
        int[] buf = new int[]{keycode};

        final byte[] array = new byte[buf.length * 4];   // https://stackoverflow.com/questions/2183240/java-integer-to-byte-array
        for (int j = 0; j < buf.length; j++) {
            final int c = buf[j];
            array[j * 4] = (byte) ((c & 0xFF000000) >> 24);
            array[j * 4 + 1] = (byte) ((c & 0xFF0000) >> 16);
            array[j * 4 + 2] = (byte) ((c & 0xFF00) >> 8);
            array[j * 4 + 3] = (byte) (c & 0xFF);
        }
        if (running.get()) {
            event.offer(array);
            // event = array;
        }
    }

    private void startConnection(String ip, int port, int delay, boolean enableAudio) {

        videoDecoder = new VideoDecoder();
        videoDecoder.start();

        if (enableAudio){
            audioDecoder = new AudioDecoder();
            audioDecoder.start();
        }

        DataInputStream dataInputStream = null;
        DataOutputStream dataOutputStream = null;
        Socket socket = null;
        boolean firstConnect = true;
        int attempts = 50;
        while (attempts > 0 && running.get()) {
            try {
                Log.e("Scrcpy", "[" + id + "] Connecting to " + ip + ":" + port);
                // socket = new Socket(ip, port);
                socket = new Socket();
                socket.connect(new InetSocketAddress(ip, port), 5000); //设置超时5000毫秒
                if (!running.get()) {
                    return;
                }

                Log.e("Scrcpy", "[" + id + "] Connecting to " + ip + ":" + port + " success");

                // Il server accetta una sola connessione: non chiudere il primo socket troppo presto.
                // ADB forward può risultare "connected" prima che app_process sia in listen.
                int waitResolutionCount;
                if (firstConnect) {
                    firstConnect = false;
                    attempts = 8;
                    waitResolutionCount = 50; // 5s sul primo tentativo
                } else {
                    waitResolutionCount = 20; // 2s sui retry
                }
                dataInputStream = new DataInputStream(socket.getInputStream());
                while (dataInputStream.available() <= 0 && waitResolutionCount > 0) {
                    waitResolutionCount--;
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignore) {
                    }
                }
                if (dataInputStream.available() <= 0) {
                    throw new IOException("can't read socket Resolution : " + attempts);
                }


                dataOutputStream = new DataOutputStream(socket.getOutputStream());
                attempts = 0;
                byte[] buf = new byte[16];
                dataInputStream.readFully(buf, 0, 16);
                int[] handshake = new int[4];
                for (int i = 0; i < handshake.length; i++) {
                    handshake[i] = (((int) (buf[i * 4]) << 24) & 0xFF000000) |
                            (((int) (buf[i * 4 + 1]) << 16) & 0xFF0000) |
                            (((int) (buf[i * 4 + 2]) << 8) & 0xFF00) |
                            ((int) (buf[i * 4 + 3]) & 0xFF);
                }
                remote_dev_resolution[0] = handshake[0];
                remote_dev_resolution[1] = handshake[1];
                remote_video_resolution[0] = handshake[2];
                remote_video_resolution[1] = handshake[3];
                Log.i("Scrcpy", "Handshake device=" + handshake[0] + "x" + handshake[1]
                        + " video=" + handshake[2] + "x" + handshake[3]);

                socketInputStream = dataInputStream;
                socketOutputStream = dataOutputStream;

                socket_status = true;

                loop(dataInputStream, dataOutputStream, delay);

            } catch (Exception e) {
                e.printStackTrace();
                if (running.get()) {
                    attempts--;
                    if (attempts < 0) {
                        socket_status = false;

                        if (callbacks != null) {
                            callbacks.errorDisconnect();
                        }
                        return;
                    }
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignore) {
                    }
                }
                Log.e("Scrcpy", e.getMessage());
                Log.e("Scrcpy", "attempts--");
            } finally {
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (IOException e) {
                        e.printStackTrace();
                    }
                }
                if (dataOutputStream != null) {
                    try {
                        dataOutputStream.close();
                    } catch (IOException e) {
                        e.printStackTrace();
                    }
                }
                if (dataInputStream != null) {
                    try {
                        dataInputStream.close();
                    } catch (IOException e) {
                        e.printStackTrace();
                    }
                }
                socketInputStream = null;
                socketOutputStream = null;
                // 清除事件队列
                event.clear();

            }

        }

    }

    /**
     * Request Keyframe
     * 请求关键帧
     */
    public boolean requestNewKeyFrame() throws IOException {
        return sendCommand(CommandPacket.CmdType.VIDEO_NEW_KEY_FRAME, new byte[0]);
    }

    /** 命令包整包加锁写，和触控事件队列的写入不交错。 */
    private boolean sendCommand(CommandPacket.CmdType type, byte[] data) {
        DataOutputStream out = socketOutputStream;
        if (!running.get() || out == null) {
            return false;
        }
        try {
            // 调用方可能在主线程（例如缩略图列表），写 socket 统一放到后台线程
            commandWriter.execute(() -> {
                try {
                    synchronized (out) {
                        out.write(CommandPacket.toArray(MediaPacket.Type.COMMAND, type, data));
                        out.flush();
                    }
                } catch (IOException e) {
                    Log.w("Scrcpy", "send command failed: " + e);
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
        if (!sendCommand(CommandPacket.CmdType.GET_CLIPBOARD, new byte[0])) {
            pendingClipboardGet = null;
            return false;
        }
        return true;
    }

    /** 把文字写进被控手机剪贴板，结果经 callback 返回（网络线程）。 */
    public boolean sendClipboard(String text, ClipboardCallback callback) {
        pendingClipboardSet = callback;
        if (!sendCommand(CommandPacket.CmdType.SET_CLIPBOARD,
                text.getBytes(StandardCharsets.UTF_8))) {
            pendingClipboardSet = null;
            return false;
        }
        return true;
    }

    /**
     * 请求被控手机上某个文件的缩略图（server 端采样解码后回传 JPEG 小图，
     * 不拉原图）。返回请求 id，-1 表示命令没发出去；旧 server 不认识该命令时
     * 不会回复，调用方需自己做超时并 cancelThumbnail。
     */
    public int requestThumbnail(String path, int maxEdge, ThumbnailCallback callback) {
        int id = nextThumbnailId.getAndIncrement();
        byte[] pathBytes = path.getBytes(StandardCharsets.UTF_8);
        byte[] data = new byte[6 + pathBytes.length];
        data[0] = (byte) (id >>> 24);
        data[1] = (byte) (id >>> 16);
        data[2] = (byte) (id >>> 8);
        data[3] = (byte) id;
        data[4] = (byte) (maxEdge >>> 8);
        data[5] = (byte) maxEdge;
        System.arraycopy(pathBytes, 0, data, 6, pathBytes.length);
        pendingThumbnails.put(id, callback);
        if (!sendCommand(CommandPacket.CmdType.GET_THUMBNAIL, data)) {
            pendingThumbnails.remove(id);
            return -1;
        }
        return id;
    }

    public void cancelThumbnail(int id) {
        pendingThumbnails.remove(id);
    }

    private void onThumbnailReply(byte[] packet) {
        CommandPacket cmd = new CommandPacket().fromArray(packet);
        byte[] data = cmd.data;
        if (data.length < 5) return;
        int id = ((data[0] & 0xFF) << 24) | ((data[1] & 0xFF) << 16)
                | ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
        boolean ok = data[4] == 0;
        byte[] jpeg = null;
        if (ok && data.length > 5) {
            jpeg = new byte[data.length - 5];
            System.arraycopy(data, 5, jpeg, 0, jpeg.length);
        }
        ThumbnailCallback callback = pendingThumbnails.remove(id);
        if (callback != null) {
            callback.onResult(ok && jpeg != null, jpeg);
        }
    }

    private void onClipboardReply(byte cmdType, byte[] packet) {
        CommandPacket cmd = new CommandPacket().fromArray(packet);
        byte[] data = cmd.data;
        boolean ok = data.length > 0 && data[0] == 0;
        String text = data.length > 1
                ? new String(data, 1, data.length - 1, StandardCharsets.UTF_8) : "";
        ClipboardCallback callback;
        if (cmdType == CommandPacket.CmdType.CLIPBOARD_TEXT.getFlag()) {
            callback = pendingClipboardGet;
            pendingClipboardGet = null;
        } else {
            callback = pendingClipboardSet;
            pendingClipboardSet = null;
        }
        if (callback != null) {
            callback.onResult(ok, text);
        }
    }

    private void loop(DataInputStream dataInputStream, DataOutputStream dataOutputStream, int delay) throws InterruptedException {
        VideoPacket.StreamSettings streamSettings = null;
        byte[] packetSize = new byte[4];

        // 由于网络传输存在延迟，丢弃数据包计数
        long lastVideoOffset = 0;
        long lastAudioOffset = 0;

        boolean waitKeyFrame = false;
        boolean pendingConfigure = false;
        long lastKeyframeRequest = 0;


        while (running.get()) {
            boolean waitEvent = true;
            try {
                if (pendingConfigure && tryConfigureVideoDecoder(streamSettings)) {
                    pendingConfigure = false;
                    updateAvailable.set(false);
                }
                byte[] sendevent;
                int drained = 0;
                while ((sendevent = event.poll()) != null) {
                    waitEvent = false;
                    try {
                        byte[] data = ControlPacket.toArray(MediaPacket.Type.CONTROL, sendevent);
                        synchronized (dataOutputStream) {
                            dataOutputStream.write(data);
                        }
                    } catch (IOException e) {
                        e.printStackTrace();
                        if (callbacks != null) {
                            callbacks.errorDisconnect();
                        }
                        running.set(false);
                        break;
                    }
                    drained++;
                    if (drained >= 64) {
                        break;
                    }
                }
                if (drained > 0) {
                    dataOutputStream.flush();
                }

                if (dataInputStream.available() > 0) {
                    waitEvent = false;
                    dataInputStream.readFully(packetSize, 0, 4);
                    int size = ByteUtils.bytesToInt(packetSize);
                    if (size > 4 * 1024 * 1024) {  // 如果单个数据包大于 4m ，直接断开连接
                        if (callbacks != null) {
                            callbacks.errorDisconnect();
                        }
                        running.set(false);
                        return;
                    }
                    byte[] packet = new byte[size];
                    dataInputStream.readFully(packet, 0, size);
                    if (MediaPacket.Type.getType(packet[0]) == MediaPacket.Type.VIDEO) {
                        VideoPacket videoPacket = VideoPacket.readHead(packet);
                        if (videoPacket.flag == VideoPacket.Flag.CONFIG) {
                            // Sempre parsare SPS/PPS: setParms/rotazione possono alzare
                            // updateAvailable prima del primo CONFIG e, se lo saltiamo, lo
                            // schermo resta nero per sempre (decoder mai configurato).
                            int dataLength = packet.length - videoPacket.headLength();
                            byte[] data = new byte[dataLength];
                            System.arraycopy(packet, videoPacket.headLength(), data, 0, dataLength);
                            streamSettings = VideoPacket.getStreamSettings(data, "video/hevc".equals(videoMimeType));
                            pendingConfigure = true;
                            if (!first_time) {
                                applyRemoteRotation();
                                if (callbacks != null) {
                                    callbacks.loadNewRotation();
                                }
                                int waitSurface = 40;
                                while (!updateAvailable.get() && running.get() && waitSurface-- > 0) {
                                    try {
                                        Thread.sleep(50);
                                    } catch (InterruptedException e) {
                                        e.printStackTrace();
                                    }
                                }
                            }
                        }
                        if (pendingConfigure || updateAvailable.get()) {
                            updateAvailable.set(false);
                            if (tryConfigureVideoDecoder(streamSettings)) {
                                pendingConfigure = false;
                            }
                        }
                        if (videoPacket.flag == VideoPacket.Flag.END) {
                            // need close stream
                            Log.e("Scrcpy", "END ... ");
                        } else if (videoPacket.flag != VideoPacket.Flag.CONFIG) {
                            // Log.e("Scrcpy", "videoPacket presentationTimeStamp ... " + videoPacket.presentationTimeStamp);
                            if (lastVideoOffset == 0) {
                                lastVideoOffset = System.currentTimeMillis() - (videoPacket.presentationTimeStamp / 1000);
                            }
                            long latencyMs = System.currentTimeMillis() - (lastVideoOffset + (videoPacket.presentationTimeStamp / 1000));
                            // Software encoder: non scartare i P-frame sotto ~1s, altrimenti
                            // si attende un keyframe e lo specchio sembra lento/a scatti.
                            if (videoPacket.flag == VideoPacket.Flag.KEY_FRAME) {
                                waitKeyFrame = false;
                                if (latencyMs > 1500) {
                                    lastVideoOffset = System.currentTimeMillis() - (videoPacket.presentationTimeStamp / 1000);
                                }
                                if (!videoDecoder.decodeSample(packet, videoPacket.headLength(), packet.length - videoPacket.headLength(),
                                        0, videoPacket.flag.getFlag())) {
                                    waitKeyFrame = true;
                                }
                            } else if (waitKeyFrame) {
                                long now = System.currentTimeMillis();
                                if (now - lastKeyframeRequest > 400) {
                                    lastKeyframeRequest = now;
                                    requestNewKeyFrame();
                                }
                            } else if (latencyMs <= 1500) {
                                if (!videoDecoder.decodeSample(packet, videoPacket.headLength(), packet.length - videoPacket.headLength(),
                                        0, videoPacket.flag.getFlag())) {
                                    waitKeyFrame = true;
                                }
                            } else {
                                waitKeyFrame = true;
                                lastKeyframeRequest = System.currentTimeMillis();
                                requestNewKeyFrame();
                            }
                        }
                        first_time = false;
                    } else if (MediaPacket.Type.getType(packet[0]) == MediaPacket.Type.COMMAND) {
                        if (packet.length >= 2) {
                            if (packet[1] == CommandPacket.CmdType.THUMBNAIL.getFlag()) {
                                onThumbnailReply(packet);
                            } else {
                                onClipboardReply(packet[1], packet);
                            }
                        }
                    } else if (MediaPacket.Type.getType(packet[0]) == MediaPacket.Type.AUDIO) {
                        AudioPacket audioPacket = AudioPacket.readHead(packet);
                        // byte[] data = audioPacket.data;
                        if (audioPacket.flag == AudioPacket.Flag.CONFIG) {
                            int dataLength = packet.length - audioPacket.headLength();
                            byte[] data = new byte[dataLength];
                            System.arraycopy(packet, audioPacket.headLength(), data, 0, dataLength);
                            if(audioDecoder != null){
                                audioDecoder.configure(data);
                            }
                        } else if (audioPacket.flag == AudioPacket.Flag.END) {
                            // need close stream
                            Log.e("Scrcpy", "Audio END ... ");
                        } else {
                            if (lastAudioOffset == 0) {
                                lastAudioOffset = System.currentTimeMillis() - (audioPacket.presentationTimeStamp / 1000);
                            }
                            if (System.currentTimeMillis() - (lastAudioOffset + (audioPacket.presentationTimeStamp / 1000)) < delay) {
                                if(audioDecoder != null){
                                    audioDecoder.decodeSample(packet, audioPacket.headLength(), packet.length - audioPacket.headLength(),
                                            0, audioPacket.flag.getFlag());
                                }
                            }
                        }
                    }

                }
            } catch (IOException e) {
                Log.e("Scrcpy", "IOException: " + e.getMessage());
                e.printStackTrace();
            } finally {
                if (waitEvent) {
                    Thread.sleep(5);
                }
            }
        }
    }


}
