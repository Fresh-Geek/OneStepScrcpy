package org.client.scrcpy;


import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import org.client.scrcpy.utils.AdbHelper;
import org.client.scrcpy.utils.ThreadUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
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

        // 被控端程序放到后台运行：启动命令马上返回，不长期占用 adb 连接。
        // 它的输出写到被控端的日志文件里，方便排查。
        String serverCommand = "CLASSPATH=/data/local/tmp/scrcpy-server.jar"
                + " nohup app_process / org.server.scrcpy.Server "
                + TextUtils.join(" ", options.optionsToArgs())
                + " >/data/local/tmp/onestep-server-" + options.getDevicePort() + ".log 2>&1 </dev/null &";
        String[] commands = {"-s", ip + ":" + port, "shell", serverCommand};

        ThreadUtils.execute(() -> {
            try {
                boolean serverIsRunning = AdbHelper.checkAdbServer();
                Log.i("Scrcpy", "serverIsRunning: " + serverIsRunning);
                if (!serverIsRunning || !AdbHelper.isRunning()) {
                    AdbHelper.restartAdb();
                    AdbHelper.waitForRunning(5);
                }
                CmdStatus curStatus = startPortForward(context, ip, port, forwardport, options.getDevicePort());
                status.set(curStatus);
                if (curStatus == CmdStatus.SUCCESS) {
                    newAdbServerStart(commands);
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        int count = 0;
        while (status.get() == CmdStatus.RUNNING && count < (WAIT_TIME / 100)) {
            Log.e("ADB", "Connecting...");
            try {
                Thread.sleep(100);
                count++;
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }
        if (count >= (WAIT_TIME / 100)) {
            status.set(CmdStatus.ERROR);
            return status.get();
        }
        if (status.get() == CmdStatus.SUCCESS) {
            count = 0;
            //  检测程序是否已经启动，如果启动了，该文件会被删除
            while (status.get() == CmdStatus.SUCCESS && count < 40) {
                String adbTextCmd = AdbHelper.adbCmd(App.mContext,
                        "-s", ip + ":" + port, "shell", "ls", "-alh", "/data/local/tmp/scrcpy-server.jar");
                if (TextUtils.isEmpty(adbTextCmd)) {
                    break;
                } else {
                    try {
                        Thread.sleep(100);
                        count++;
                    } catch (InterruptedException e) {
                        e.printStackTrace();
                    }
                }
            }
        }
        return status.get();
    }

    private CmdStatus startPortForward(Context context, String ip, int port, int serverport, int devicePort) {
        Log.i("Scrcpy", "try connect to ip: " + ip);
        // 手机已经在线就不再执行 connect（同一台手机开第二个窗口时）
        Log.i("Scrcpy", "step: connect");
        boolean online = AdbHelper.isDeviceOnline(App.mContext, ip, port);
        Log.i("Scrcpy", "step: connect done, online=" + online);
        String serial = ip + ":" + port;
        // 连接假死时先重连，后面的命令才发得出去
        if (online) {
            AdbHelper.ensureAlive(App.mContext, serial);
        }
        // server 启动后会删掉自己的 jar，所以在被控端另存一份母本。
        // 主画面连接时推送母本；小窗直接在被控端复制，不再传输文件。
        boolean appWindow = devicePort != 7007;
        if (!appWindow) {
            pushMaster(context, serial);
        }
        copyMaster(serial);
        if (appWindow && !jarExists(serial)) {
            // 母本不存在（例如被清理过）才重新推送
            pushMaster(context, serial);
            copyMaster(serial);
        }
        if (!jarExists(serial)) {
            return CmdStatus.ERROR;
        }
        // 开启本地端口 forward 转发
        Log.i("Scrcpy", "开启本地端口转发");
        AdbHelper.adbCmd(App.mContext, "-s", ip + ":" + port, "forward", "tcp:" + serverport, "tcp:" + devicePort);
        return CmdStatus.SUCCESS;
    }

    private static final String SERVER_JAR = "/data/local/tmp/scrcpy-server.jar";
    private static final String MASTER_JAR = "/data/local/tmp/onestep-server-master.jar";

    private void pushMaster(Context context, String serial) {
        Log.i("Scrcpy", "step: push");
        String pushRet = AdbHelper.adbCmd(App.mContext, "-s", serial, "push",
                AdbHelper.getServerJarFile(context).getAbsolutePath(), MASTER_JAR);
        Log.i("Scrcpy", "pushRet: " + pushRet);
    }

    private void copyMaster(String serial) {
        Log.i("Scrcpy", "step: copy");
        AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "cp", MASTER_JAR, SERVER_JAR);
        Log.i("Scrcpy", "step: copy done");
    }

    private boolean jarExists(String serial) {
        return !TextUtils.isEmpty(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "ls", SERVER_JAR));
    }

    private void newAdbServerStart(String[] command) {
        // 执行启动命令
        AdbHelper.adbCmd(App.mContext, command);
    }

}
