package org.client.scrcpy.usb;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * USB 直连：把发给 "usb:0" 的 adb 命令交给纯 Java 的 ADB 实现（libadb.so 在没有 root 时
 * 打不开 USB 设备），并把本地端口桥接到被控手机上的 scrcpy server。
 *
 * 只支持一台 USB 设备。
 */
public final class UsbTransport {

    public static final String SERIAL = "usb:0";
    private static final String TAG = "Scrcpy";
    private static final long PERMISSION_TIMEOUT_MS = 30_000;

    private static final Object LOCK = new Object();
    private static UsbAdb adb;
    /** 最近一次 USB 命令失败的原因，用于在界面上显示。 */
    public static volatile String lastError = "";
    private static final Map<Integer, ServerSocket> bridges = new HashMap<>();

    private static final Map<Integer, AdbStream> servers = new HashMap<>();

    private UsbTransport() {
    }

    public static boolean isUsb(String serial) {
        return serial != null && serial.startsWith("usb:");
    }

    /**
     * 连接 USB 设备（已连接则直接返回）。
     *
     * @param askPermission 只有用户主动连接时才弹授权框；后台的信息查询直接失败
     */
    public static UsbAdb connect(Context context, boolean askPermission) throws IOException, InterruptedException {
        synchronized (LOCK) {
            if (adb != null && adb.isAlive()) {
                return adb;
            }
            if (context == null) {
                throw new IOException("USB 连接已断开");
            }
            if (adb != null) {
                adb.close();
                adb = null;
            }
            UsbManager manager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
            UsbDevice device = manager == null ? null : UsbAdb.findAdbDevice(manager);
            if (device == null || AdbConnection.findAdbInterface(device) == null) {
                throw new IOException("没有发现开启了 USB 调试的设备");
            }
            if (!manager.hasPermission(device)) {
                if (!askPermission) {
                    throw new IOException("尚未获得 USB 访问权限");
                }
                Intent intent = new Intent(context.getPackageName() + ".USB_PERMISSION")
                        .setPackage(context.getPackageName());
                int flags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
                manager.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, flags));
                long deadline = System.currentTimeMillis() + PERMISSION_TIMEOUT_MS;
                while (!manager.hasPermission(device)) {
                    if (System.currentTimeMillis() > deadline) {
                        throw new IOException("USB 授权超时");
                    }
                    Thread.sleep(200);
                }
            }
            adb = UsbAdb.connect(context, manager, device);
            return adb;
        }
    }

    /** 处理形如 -s usb:0 verb ... 的命令，返回值尽量和 adb 的输出一致。 */
    public static String adbCommand(Context context, String[] cmd, long timeoutMs) {
        try {
            String verb = cmd[2];
            if ("forward".equals(verb)) {
                if (cmd.length > 4 && "--remove".equals(cmd[3])) {
                    stopBridge(Integer.parseInt(cmd[4].substring("tcp:".length())));
                }
                return "";
            }
            UsbAdb device = connect(context, false);
            if ("shell".equals(verb)) {
                String command = String.join(" ", Arrays.copyOfRange(cmd, 3, cmd.length));
                return device.shell(command, timeoutMs > 0 ? timeoutMs : 30_000);
            }
            if ("push".equals(verb)) {
                device.pushFile(new File(cmd[3]), cmd[4]);
                return cmd[3] + ": 1 file pushed";
            }
            if ("pull".equals(verb)) {
                device.pullFile(cmd[3], new File(cmd[4]));
                return cmd[3] + ": 1 file pulled";
            }
            Log.w(TAG, "USB: unsupported adb command " + verb);
        } catch (IOException e) {
            lastError = e.getMessage();
            Log.w(TAG, "USB adb failed: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            lastError = e.toString();
            Log.w(TAG, "USB adb failed: " + e);
        }
        return "";
    }

    /**
     * 监听 127.0.0.1:localPort，把每个连接接到被控端的 localabstract socket。
     * 连接必须先发送口令，避免本机其他应用接入。
     */
    public static void startBridge(int localPort, String socketName, String token) throws IOException {
        stopBridge(localPort);
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress("127.0.0.1", localPort));
        synchronized (bridges) {
            bridges.put(localPort, server);
        }
        byte[] expected = token.getBytes(StandardCharsets.US_ASCII);
        new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    // 在本线程里依次打开，保证被控端 accept 的顺序和客户端连接顺序一致
                    bridge(server.accept(), socketName, expected);
                } catch (IOException e) {
                    if (!server.isClosed()) {
                        Log.w(TAG, "USB bridge: " + e);
                    }
                }
            }
        }, "usb-bridge-" + localPort).start();
    }

    private static void bridge(Socket socket, String socketName, byte[] token) throws IOException {
        AdbStream stream = null;
        try {
            socket.setSoTimeout(3000);
            byte[] got = new byte[token.length];
            int read = 0;
            InputStream in = socket.getInputStream();
            while (read < got.length) {
                int n = in.read(got, read, got.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            if (read == got.length && MessageDigest.isEqual(got, token)) {
                socket.setSoTimeout(0);
                stream = openWithRetry("localabstract:" + socketName);
            }
        } finally {
            if (stream == null) {
                socket.close();
            }
        }
        if (stream != null) {
            pipe(socket, stream);
        }
    }

    /**
     * 启动被控端 server。命令通道一直开着：用后台方式启动时，通道一关进程可能就被结束。
     * server 的输出写进本机日志。
     */
    public static void startServer(int localPort, String command) throws IOException, InterruptedException {
        AdbStream stream = connect(null, false).open("exec:" + command + " 2>&1");
        synchronized (bridges) {
            servers.put(localPort, stream);
        }
        new Thread(() -> {
            try {
                byte[] data;
                while ((data = stream.read()) != null) {
                    Log.i(TAG, "USB server: " + new String(data, StandardCharsets.UTF_8).trim());
                }
                Log.i(TAG, "USB server exited");
            } catch (IOException | InterruptedException e) {
                Log.w(TAG, "USB server output: " + e);
            }
        }, "usb-server-" + localPort).start();
    }

    /** server 启动需要一点时间，连不上就重试，最多约 5 秒。 */
    private static AdbStream openWithRetry(String service) throws IOException {
        UsbAdb device;
        synchronized (LOCK) {
            device = adb;
        }
        IOException last = new IOException("USB not connected");
        for (int i = 0; device != null && i < 50; i++) {
            try {
                return device.open(service);
            } catch (IOException e) {
                last = e;
            } catch (InterruptedException e) {
                break;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                break;
            }
        }
        throw last;
    }

    private static void pipe(Socket socket, AdbStream stream) {
        new Thread(() -> {
            try {
                InputStream in = socket.getInputStream();
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    stream.write(Arrays.copyOf(buffer, n));
                }
            } catch (IOException | InterruptedException ignore) {
            } finally {
                stream.close();
                close(socket);
            }
        }, "usb-up").start();
        new Thread(() -> {
            try {
                OutputStream out = socket.getOutputStream();
                byte[] data;
                while ((data = stream.read()) != null) {
                    out.write(data);
                }
            } catch (IOException | InterruptedException ignore) {
            } finally {
                stream.close();
                close(socket);
            }
        }, "usb-down").start();
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignore) {
        }
    }

    public static void stopBridge(int localPort) {
        ServerSocket server;
        AdbStream running;
        synchronized (bridges) {
            server = bridges.remove(localPort);
            running = servers.remove(localPort);
        }
        if (running != null) {
            running.close();
        }
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignore) {
            }
        }
    }

    /** 界面退出时释放 USB 设备。 */
    public static void closeAll() {
        synchronized (bridges) {
            for (ServerSocket server : bridges.values()) {
                try {
                    server.close();
                } catch (IOException ignore) {
                }
            }
            bridges.clear();
            servers.clear(); // 下面关闭 USB 连接时通道一起关闭
        }
        synchronized (LOCK) {
            if (adb != null) {
                adb.close();
                adb = null;
            }
        }
    }
}
