package org.client.scrcpy;


import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import org.client.scrcpy.usb.UsbTransport;
import org.client.scrcpy.utils.AdbHelper;
import org.client.scrcpy.utils.ThreadUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

public class SendCommands {

    public final static int WAIT_TIME = 45000;

    public enum CmdStatus {
        SUCCESS,
        RUNNING,
        ERROR
    }

    // 同一台手机上，启动 server 的过程（推送 jar、启动、等待 jar 被 server 删除）必须一个一个来，
    // 否则两个窗口同时启动时，后一次推送会覆盖前一次还没加载完的 jar。
    private static final Map<String, Object> DEVICE_LOCKS = new HashMap<>();

    private static synchronized Object lockFor(String key) {
        Object lock = DEVICE_LOCKS.get(key);
        if (lock == null) {
            lock = new Object();
            DEVICE_LOCKS.put(key, lock);
        }
        return lock;
    }

    public SendCommands() {

    }

    public CmdStatus SendAdbCommands(Context context, final String ip, int port, int forwardport, String localip, int bitrate, int size, boolean enableAudio) {
        Options options = new Options();
        options.setIp(localip);
        options.setMaxSize(size);
        options.setBitRate(bitrate);
        options.setTunnelForward(true);
        options.setEnableAudioForward(enableAudio);
        return SendAdbCommands(context, ip, port, forwardport, options);
    }

    public CmdStatus SendAdbCommands(Context context, final byte[] fileBase64, final String ip, int port, int forwardport, String localip, int bitrate, int size, boolean enableAudio) {
        return SendAdbCommands(context, ip, port, forwardport, localip, bitrate, size, enableAudio);
    }

    public CmdStatus SendAdbCommands(Context context, final String ip, int port, int forwardport, Options options) {
        synchronized (lockFor(ip + ":" + port)) {
            return sendAdbCommandsLocked(context, ip, port, forwardport, options);
        }
    }

    private CmdStatus sendAdbCommandsLocked(Context context, final String ip, int port, int forwardport, Options options) {
        AtomicReference<CmdStatus> status = new AtomicReference<>(CmdStatus.RUNNING);

        ThreadUtils.execute(() -> {
            try {
                if (UsbTransport.isUsb(ip + ":" + port)) {
                    status.set(startUsbServer(context, forwardport, options));
                    return;
                }
                boolean serverIsRunning = AdbHelper.checkAdbServer();
                Log.i("Scrcpy", "serverIsRunning: " + serverIsRunning);
                if (!serverIsRunning || !AdbHelper.isRunning()) {
                    AdbHelper.restartAdb();
                    AdbHelper.waitForRunning(5);
                }
                status.set(startServer(context, ip, port, forwardport, options));
            } catch (Exception e) {
                Log.e("Scrcpy", "start server failed", e);
                if (UsbTransport.isUsb(ip + ":" + port)) {
                    String reason = "USB 连接失败：" + e.getMessage();
                    new Handler(Looper.getMainLooper()).post(() ->
                            Toast.makeText(App.mContext, reason, Toast.LENGTH_LONG).show());
                }
                status.set(CmdStatus.ERROR);
            }
        });
        int count = 0;
        while (status.get() == CmdStatus.RUNNING && count < (WAIT_TIME / 100)) {
            try {
                Thread.sleep(100);
                count++;
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }
        return status.get() == CmdStatus.RUNNING ? CmdStatus.ERROR : status.get();
    }

    private CmdStatus startServer(Context context, String ip, int port, int forwardport, Options options) {
        String serial = ip + ":" + port;
        boolean online = AdbHelper.isDeviceOnline(App.mContext, ip, port);
        Log.i("Scrcpy", "connect done, online=" + online);
        // 连接假死时先重连，后面的命令才发得出去
        if (online) {
            AdbHelper.ensureAlive(App.mContext, serial);
        }
        checkCameraSupport(serial, options);
        int relayPort = relayPort(options.getDevicePort());

        // 结束这个端口上残留的转发器（它退出后对应的 server 也会退出）。
        // [.] 让这条命令本身的命令行不会匹配到自己。
        AdbHelper.adbCmd(App.mContext, "-s", serial, "shell",
                "pkill -f 'org.server.scrcpy[.]Relay " + relayPort + " '");

        // 每个端口用自己的 jar：同一台手机连开两个窗口时，不能覆盖还在加载中的文件
        String serverJar = "/data/local/tmp/onestep52-server-" + relayPort + ".jar";
        String relayJar = "/data/local/tmp/onestep52-relay-" + relayPort + ".jar";

        String push = AdbHelper.adbCmd(App.mContext, "-s", serial, "push",
                officialServer(context).getAbsolutePath(), serverJar);
        String pushRelay = AdbHelper.adbCmd(App.mContext, "-s", serial, "push",
                AdbHelper.getServerJarFile(context).getAbsolutePath(), relayJar);
        if (!isPushed(push) || !isPushed(pushRelay)) {
            Log.e("Scrcpy", "push failed: " + push + " / " + pushRelay);
            return CmdStatus.ERROR;
        }

        AdbHelper.adbCmd(App.mContext, "-s", serial, "forward", "tcp:" + forwardport, "tcp:" + relayPort);

        // 每次启动用不同的 socket 名，避免和残留进程冲突
        String scid = String.format(Locale.US, "%08x", new SecureRandom().nextInt(Integer.MAX_VALUE));
        String server = "CLASSPATH=" + serverJar
                + " nohup app_process / com.genymobile.scrcpy.Server " + SERVER_VERSION
                + " " + TextUtils.join(" ", serverArgs(scid, options))
                + " >/data/local/tmp/onestep52-server-" + relayPort + ".log 2>&1 </dev/null &";
        String relay = "CLASSPATH=" + relayJar
                + " nohup app_process / org.server.scrcpy.Relay " + relayPort
                + " scrcpy_" + scid + " " + relayToken(context)
                + " " + (options.isEnableAudioForward() ? 3 : 2)
                + " >/data/local/tmp/onestep52-relay-" + relayPort + ".log 2>&1 </dev/null &";
        AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", server + " " + relay);
        return CmdStatus.SUCCESS;
    }

    /** USB：不需要转发器，本地端口直接桥接到官方 server 的 socket。 */
    private CmdStatus startUsbServer(Context context, int forwardport, Options options)
            throws IOException, InterruptedException {
        UsbTransport.connect(context, true);
        String serial = UsbTransport.SERIAL;
        checkCameraSupport(serial, options);
        int relayPort = relayPort(options.getDevicePort());
        String serverJar = "/data/local/tmp/onestep52-server-" + relayPort + ".jar";
        // 缩略图小程序在这个 jar 里，路径与网络连接时相同
        String helperJar = "/data/local/tmp/onestep52-relay-" + relayPort + ".jar";
        String push = AdbHelper.adbCmd(context, "-s", serial, "push",
                officialServer(context).getAbsolutePath(), serverJar);
        String pushHelper = AdbHelper.adbCmd(context, "-s", serial, "push",
                AdbHelper.getServerJarFile(context).getAbsolutePath(), helperJar);
        if (!isPushed(push) || !isPushed(pushHelper)) {
            throw new IOException("推送文件失败 " + UsbTransport.lastError);
        }
        String scid = String.format(Locale.US, "%08x", new SecureRandom().nextInt(Integer.MAX_VALUE));
        UsbTransport.startBridge(forwardport, "scrcpy_" + scid, relayToken(context));
        String server = "CLASSPATH=" + serverJar
                + " app_process / com.genymobile.scrcpy.Server " + SERVER_VERSION
                + " " + TextUtils.join(" ", serverArgs(scid, options));
        UsbTransport.startServer(forwardport, server);
        return CmdStatus.SUCCESS;
    }

    /** 官方 server 从 Android 12 起才能采集摄像头；更旧的手机继续镜像屏幕。 */
    private static void checkCameraSupport(String serial, Options options) {
        if (options.getCameraFacing() == null) return;
        String out = AdbHelper.adbCmd(App.mContext, "-s", serial, "shell",
                "getprop", "ro.build.version.sdk");
        try {
            if (Integer.parseInt(out.trim()) < 31) options.cancelCamera();
        } catch (RuntimeException e) {
            Log.w("Scrcpy", "unknown sdk version: " + out);
        }
    }

    private static List<String> serverArgs(String scid, Options options) {
        boolean camera = options.getCameraFacing() != null;
        // 监控画面固定 720p、15fps，码率封顶 4Mbps，长时间开着少发热
        List<String> args = new ArrayList<>();
        Collections.addAll(args,
                "scid=" + scid,
                "log_level=info",
                "tunnel_forward=true",
                "audio=" + options.isEnableAudioForward(),
                "audio_codec=aac",
                "clipboard_autosync=false",
                "cleanup=false",
                "power_on=false", // 连接时不按电源键：锁屏/亮屏保持原样，双击画面才唤醒
                "video_codec=" + options.getVideoCodec(),
                "video_bit_rate=" + (camera ? Math.min(options.getBitRate(), 4_000_000) : options.getBitRate()),
                "max_size=" + (camera ? 1280 : options.getMaxSize()),
                "max_fps=" + (camera ? 15 : options.getFrameRate()));
        if (camera) {
            args.add("video_source=camera");
            args.add("camera_facing=" + options.getCameraFacing());
            args.add("camera_ar=16:9");
            if (options.isEnableAudioForward()) args.add("audio_source=mic");
        }
        if (options.isVirtualDisplay()) {
            // 不带参数表示沿用手机主屏幕的分辨率和 DPI；不显示系统导航栏
            args.add("new_display=");
            args.add("vd_system_decorations=false");
        }
        // 编码器名会拼进 shell 命令，只接受正常的名字
        if (options.hasCustomEncoder() && options.getVideoEncoder().matches("[A-Za-z0-9._-]+")) {
            args.add("video_encoder=" + options.getVideoEncoder());
        }
        return args;
    }

    /** 与旧版 server 的端口错开，新旧两个 App 可以控制同一台手机。 */
    public static int relayPort(int devicePort) {
        return devicePort + 100;
    }

    /** 本机随机生成一次并保存；被控端的转发器只接受带这个口令的连接。 */
    public static synchronized String relayToken(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("relay", Context.MODE_PRIVATE);
        String token = prefs.getString("token", null);
        if (token == null) {
            byte[] bytes = new byte[16];
            new SecureRandom().nextBytes(bytes);
            StringBuilder hex = new StringBuilder();
            for (byte b : bytes) {
                hex.append(String.format(Locale.US, "%02x", b & 0xFF));
            }
            token = hex.toString();
            prefs.edit().putString("token", token).commit();
        }
        return token;
    }

    private static boolean isPushed(String out) {
        return out != null && out.contains("file pushed");
    }

    private static synchronized File officialServer(Context context) {
        File file = new File(context.getFilesDir(), "scrcpy-server-v" + SERVER_VERSION);
        try (InputStream in = context.getAssets().open("scrcpy-server-v" + SERVER_VERSION);
             OutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
            }
        } catch (IOException e) {
            Log.e("Scrcpy", "write official server failed", e);
        }
        return file;
    }

    private static final String SERVER_VERSION = "5.2";

}
