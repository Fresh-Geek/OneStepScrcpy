package org.client.scrcpy.utils;

import org.client.scrcpy.usb.UsbTransport;
import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import org.client.scrcpy.App;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class AdbHelper {

    private static volatile boolean startAdbRun = false;

    private static volatile boolean running = false;

    private static CountDownLatch latch = new CountDownLatch(1);

    private static final ExecutorService executor = Executors.newCachedThreadPool();

    /**
     * If the mobile device enters a deep sleep state for an extended period,
     * the ADB process will become unresponsive
     * the connection via port 5137 can no longer be re-established,
     * and the process must be terminated.
     * <p>
     * 强杀 adb 进程，长时间休眠后，无法自动唤醒
     */
    public static void killAdbProccess() {
        ExecUtil.execCommend("pkill adb");
    }

    public static void restartAdb() {
        killAdbProccess();
        startAdbServer();
    }

    public static boolean isRunning() {
        return running;
    }

    /**
     * 更新状态的方法。
     * 由监控线程或 .so 状态回调调用。
     */
    private static void setRunning(boolean isRunning) {
        running = isRunning;
        if (isRunning && latch.getCount() > 0) {
            latch.countDown();
        } else if (!isRunning) {
            if (latch.getCount() == 0) {
                latch = new CountDownLatch(1);
            }
        }
    }

    public static boolean waitForRunning(long timeoutSeconds) throws InterruptedException {
        if (running) return true;
        // 等待倒计时归零
        return latch.await(timeoutSeconds, TimeUnit.SECONDS);
    }

    /**
     * Check if the ADB service is running properly.
     * If the process becomes unresponsive, it will block and time out.
     */
    public static boolean checkAdbServer() {
        return executeWithTimeout(() -> {
            // run devices cmd, check server
            String deviceList = AdbHelper.adbCmd(App.mContext, "devices");
            Log.i("Scrcpy", "adb devices: " + deviceList);
        }, 5, TimeUnit.SECONDS);
    }

    public static boolean executeWithTimeout(Runnable task, long timeout, TimeUnit unit) {
        Future<?> future = executor.submit(task);

        try {
            future.get(timeout, unit);
            return true; // 顺利执行完毕
        } catch (TimeoutException e) {
            future.cancel(true);
            System.err.println("任务执行超时");
            return false;
        } catch (InterruptedException e) {
            // 当前等待的线程被别人中断了
            future.cancel(true);
            Thread.currentThread().interrupt(); // 恢复中断标志位
            return false;
        } catch (ExecutionException e) {
            e.printStackTrace();
            return false;
        }
    }

    /**
     * 启动 adb 服务
     */
    public static void startAdbServer() {
        if (startAdbRun) {
            // 当前正在启动过程中，退出
            return;
        }
        setRunning(false);
        startAdbRun = true;
        ThreadUtils.execute(() -> {
            // 启动 adb 服务
            Log.i("Scrcpy", "start adb server ...");
            adbCmd(App.mContext, "kill-server");
            adbCmd(App.mContext, "start-server");
            setRunning(true);
            // 启动完毕，重置为false，使其下次可以被重新调用
            startAdbRun = false;
        });
    }

    /**
     * https://github.com/lzhiyong/android-sdk-tools
     * <p>
     * 尝试自动生成 adb key文件
     */
    private static void genKeyFile(Context mContext) {
        File keyDir = new File(mContext.getFilesDir().getAbsolutePath(), ".android");
        File privateKey = new File(keyDir, "adbkey");
        File publicKey = new File(keyDir, "adbkey.pub");
        if (!keyDir.exists()) {
            keyDir.mkdirs();
        }
        if (!privateKey.exists() || !publicKey.exists()) {
            privateKey.delete();
            publicKey.delete();
            //
            Log.i("Scrcpy", "adbkey not exists, call gen: " + privateKey.getAbsolutePath());
            adbCmd(mContext, false, new String[]{
                    "keygen", privateKey.getAbsolutePath()
            });
        }
    }


    /**
     * True if the wireless ADB target is listed as {@code device} (not offline/unauthorized).
     */
    public static boolean isDeviceOnline(Context mContext, String host, int port) {
        if (mContext == null || TextUtils.isEmpty(host)) {
            return false;
        }
        String serial = host + ":" + port;
        if (listedAsOnline(adbCmd(mContext, "devices"), serial)) {
            return true;
        }
        boolean connectFinished = executeWithTimeout(() -> adbCmd(mContext, "connect", serial),
                4, TimeUnit.SECONDS);
        if (!connectFinished) {
            return false;
        }
        return listedAsOnline(adbCmd(mContext, "devices"), serial);
    }

    private static boolean listedAsOnline(String devicesOutput, String serial) {
        if (TextUtils.isEmpty(devicesOutput) || TextUtils.isEmpty(serial)) {
            return false;
        }
        String[] lines = devicesOutput.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (!trimmed.startsWith(serial)) {
                continue;
            }
            String rest = trimmed.substring(serial.length()).trim();
            if ("device".equals(rest) || rest.startsWith("device ") || rest.startsWith("device\t")) {
                return true;
            }
        }
        return false;
    }

    /** 连接被重置后通知界面重连；参数为 null 表示所有手机。 */
    public interface ResetListener {
        void onReset(String serial);
    }

    private static volatile ResetListener resetListener;

    /** 询问界面：这台手机的画面是否正经由本机 adb 转发（直连的画面不算）。 */
    public interface StreamingCheck {
        boolean isStreaming(String serial);
    }

    private static volatile StreamingCheck streamingCheck;

    public static void setStreamingCheck(StreamingCheck check) {
        streamingCheck = check;
    }
    private static final java.util.Map<String, Long> lastReset = new java.util.HashMap<>();

    public static void setResetListener(ResetListener listener) {
        resetListener = listener;
    }

    /** 0 表示不限时（被控端服务要一直运行）。 */
    private static long timeoutFor(String[] cmd) {
        for (String part : cmd) {
            if ("app_process".equals(part)) {
                return 0;
            }
        }
        String verb = cmd.length > 2 && "-s".equals(cmd[0]) ? cmd[2] : cmd.length > 0 ? cmd[0] : "";
        switch (verb) {
            case "connect":
            case "disconnect":
            case "devices":
                return 5_000;
            case "pair":
                return 15_000;
            case "shell":
            case "forward":
                return 10_000;
            case "push":
                return 600_000; // 跨设备传大文件不能按卡死处理
            case "pull":
                return 600_000;
            default:
                return 0;
        }
    }

    private static synchronized boolean resetDevice(Context context, String serial) {
        // 画面走 adb 转发时，断开 adb 会把画面一起掐掉
        StreamingCheck check = streamingCheck;
        if (check != null && check.isStreaming(serial)) {
            Log.w("Scrcpy", "adb slow but streaming, keep connection " + serial);
            return false;
        }
        Long last = lastReset.get(serial);
        long now = android.os.SystemClock.elapsedRealtime();
        if (last != null && now - last < 10_000) {
            return true; // 刚重置过，避免多个线程反复断开
        }
        Log.w("Scrcpy", "adb reset " + serial);
        String target = serial;
        long start = now;
        adbCmd(context, "disconnect", serial);
        if (android.os.SystemClock.elapsedRealtime() - start >= 5_000) {
            // 连 disconnect 都没返回，说明本机 adb 服务卡住了
            adbCmd(context, "kill-server");
            adbCmd(context, "start-server");
            target = null;
        }
        adbCmd(context, "connect", serial);
        // 刚连上时可能还在验证密钥，等它能执行命令再继续
        for (int i = 0; i < 5 && !responds(context, serial); i++) {
            android.os.SystemClock.sleep(300);
        }
        lastReset.put(serial, android.os.SystemClock.elapsedRealtime());
        ResetListener listener = resetListener;
        if (listener != null) {
            listener.onReset(target);
        }
        return true;
    }

    /** 能否在 3 秒内执行一条最简单的命令。 */
    private static boolean responds(Context context, String serial) {
        String out = adbCmd(context, true, 3_000, "-s", serial, "shell", "echo", "multideck-ok");
        return out != null && out.contains("multideck-ok");
    }

    /**
     * 有些设备组合下，adb 连接放一会儿就假死：列表里显示在线，命令却没有回应。
     * 用之前先试一下，没回应就断开重连。
     */
    public static void ensureAlive(Context context, String serial) {
        if (UsbTransport.isUsb(serial)) {
            return; // USB 断开时下次命令会自动重连
        }
        if (!responds(context, serial)) {
            Log.w("Scrcpy", "adb not responding " + serial);
            resetDevice(context, serial);
        }
    }

    public static String adbCmd(Context mContext, String... cmd) {
        return adbCmd(mContext, true, cmd);
    }

    private static String adbCmd(Context mContext, boolean checkKeyFile, String... cmd) {
        return adbCmd(mContext, checkKeyFile, 0, cmd);
    }

    /** probeMs 大于 0 时只做探测：超时返回 null，不重置也不重试。 */
    private static String adbCmd(Context mContext, boolean checkKeyFile, long probeMs, String... cmd) {
        if (cmd == null) {
            return "";
        }
        // USB 设备不经过 libadb.so
        if (cmd.length > 2 && "-s".equals(cmd[0]) && UsbTransport.isUsb(cmd[1])) {
            return UsbTransport.adbCommand(mContext, cmd, probeMs > 0 ? probeMs : timeoutFor(cmd));
        }
        String[] cmds = new String[cmd.length + 1];
        cmds[0] = mContext.getApplicationInfo().nativeLibraryDir + "/libadb.so";
        System.arraycopy(cmd, 0, cmds, 1, cmd.length);

        HashMap<String, String> env = new HashMap<>();
        env.put("HOME", mContext.getFilesDir().getAbsolutePath());
        env.put("TMPDIR", mContext.getCacheDir().getAbsolutePath());
        env.put("ANDROID_ADB_SERVER_PORT", "5138");
        // 尝试使用可构建的 adb 二进制文件
        // https://github.com/lzhiyong/android-sdk-tools
        // 此工具需要设置 $ADB_VENDOR_KEYS
        File keyDir = new File(mContext.getFilesDir().getAbsolutePath(), ".android");
        env.put("ADB_VENDOR_KEYS", keyDir.getAbsolutePath());

        if (checkKeyFile) {
            genKeyFile(mContext);
        }

        File dir = mContext.getFilesDir();
        String out = ExecUtil.adbCommend(cmds, env, dir, probeMs > 0 ? probeMs : timeoutFor(cmd));
        if (probeMs > 0) {
            return out;
        }
        if (out != null) {
            return out;
        }
        String verb = cmd.length > 2 && "-s".equals(cmd[0]) ? cmd[2] : "";
        Log.w("Scrcpy", "adb timeout: " + String.join(" ", cmd));
        // 只有针对某台手机的短命令超时才重置连接；拉大文件慢不代表卡死
        if (!"shell".equals(verb) && !"push".equals(verb) && !"forward".equals(verb)) {
            return "";
        }
        if (!resetDevice(mContext, cmd[1])) {
            return "";
        }
        // 重启、按键这类命令可能已经执行过，不重复执行
        if (cmd.length > 3 && ("input".equals(cmd[3]) || "reboot".equals(cmd[3]))) {
            return "";
        }
        out = ExecUtil.adbCommend(cmds, env, dir, timeoutFor(cmd));
        Log.i("Scrcpy", "adb retry " + (out == null ? "timeout" : "done"));
        return out == null ? "" : out;
    }

    public static void runCustomAdbCommand(Context mContext, String commandLine, ExecUtil.AdbOutputListener listener) {
        ThreadUtils.execute(() -> {
            if (mContext == null) {
                if (listener != null) {
                    listener.onLine("Context is null", true);
                    listener.onComplete(-1);
                }
                return;
            }
            if (TextUtils.isEmpty(commandLine)) {
                if (listener != null) {
                    listener.onLine("Empty command", true);
                    listener.onComplete(-1);
                }
                return;
            }

            java.util.List<String> tokens = parseCommandArgs(commandLine.trim());
            if (tokens.isEmpty()) {
                if (listener != null) {
                    listener.onLine("Empty command", true);
                    listener.onComplete(-1);
                }
                return;
            }

            // Remove leading "adb" if user typed "adb pair ..." or "./adb pair ..."
            if (tokens.get(0).equalsIgnoreCase("adb") || tokens.get(0).equalsIgnoreCase("./adb")) {
                tokens.remove(0);
            }

            if (tokens.isEmpty()) {
                if (listener != null) {
                    listener.onLine("Please specify an ADB command (e.g. pair, connect, devices)", true);
                    listener.onComplete(-1);
                }
                return;
            }

            String adbBinary = mContext.getApplicationInfo().nativeLibraryDir + "/libadb.so";
            java.util.List<String> fullCmd = new java.util.ArrayList<>();
            fullCmd.add(adbBinary);
            fullCmd.addAll(tokens);

            HashMap<String, String> env = new HashMap<>();
            env.put("HOME", mContext.getFilesDir().getAbsolutePath());
            env.put("TMPDIR", mContext.getCacheDir().getAbsolutePath());
            env.put("ANDROID_ADB_SERVER_PORT", "5138");
            File keyDir = new File(mContext.getFilesDir().getAbsolutePath(), ".android");
            env.put("ADB_VENDOR_KEYS", keyDir.getAbsolutePath());

            genKeyFile(mContext);

            ExecUtil.execAdbWithListener(fullCmd.toArray(new String[0]), env, mContext.getFilesDir(), listener);
        });
    }

    public static java.util.List<String> parseCommandArgs(String cmd) {
        java.util.List<String> args = new java.util.ArrayList<>();
        boolean inQuotes = false;
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < cmd.length(); i++) {
            char c = cmd.charAt(i);
            if (c == '\"' || c == '\'') {
                inQuotes = !inQuotes;
            } else if (Character.isWhitespace(c) && !inQuotes) {
                if (current.length() > 0) {
                    args.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            args.add(current.toString());
        }
        return args;
    }

    /**
     * scrcpy-server.jar is kept in internal storage. External app directories can
     * be missing or unavailable (for example when getExternalFilesDir() returns
     * null because the ROM never sets sys.user.0.ce_available), which previously
     * aborted the whole connect flow.
     */
    public static File getServerJarFile(Context context) {
        return new File(context.getFilesDir(), "scrcpy-server.jar");
    }

    public static void writeAssetsJarServer(Context context) {
        Log.d("Scrcpy", "File scrcpy-server.jar try write");
        File jarFile = getServerJarFile(context);
        try (InputStream inputStream = context.getAssets().open("scrcpy-server.jar");
             FileOutputStream outputStream = new FileOutputStream(jarFile)) {
            byte[] buffer = new byte[8192];
            int length;
            while ((length = inputStream.read(buffer)) != -1) {
                outputStream.write(buffer, 0, length);
            }
            outputStream.flush();
        } catch (IOException e) {
            Log.e("Scrcpy", "File scrcpy-server.jar write failed", e);
        }
    }

}
