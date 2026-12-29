package org.client.scrcpy.usb;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;

/**
 * High level entry point for driving a device over USB using a pure-Java ADB
 * implementation (no root, no native adb binary).
 * <p>
 * The lifecycle mirrors the WiFi flow in {@code SendCommands}: connect, push
 * {@code scrcpy-server.jar}, forward a local TCP port and finally launch the
 * server via a shell command. Once {@link #startServerAndForward} returns
 * successfully, the existing Scrcpy service can connect to
 * {@code 127.0.0.1:localForwardPort} exactly as it does over WiFi.
 */
public class UsbAdb {

    private static final String TAG = "Scrcpy";

    private static final long CONNECT_TIMEOUT_MS = 30_000;
    private static final long STREAM_TIMEOUT_MS = 10_000;
    private static final int SYNC_DATA_MAX = 64 * 1024;
    private static final String REMOTE_JAR_PATH = "/data/local/tmp/scrcpy-server.jar";
    /** Device-side port the scrcpy server listens on (see WiFi flow). */
    private static final int REMOTE_SERVER_PORT = 7007;

    private final AdbConnection connection;
    private AdbStream serverStream;
    private AdbForwardBridge bridge;

    private UsbAdb(AdbConnection connection) {
        this.connection = connection;
    }

    /** The first attached USB device exposing an ADB interface, or null. */
    public static UsbDevice findAdbDevice(UsbManager usbManager) {
        Map<String, UsbDevice> devices = usbManager.getDeviceList();
        for (UsbDevice device : devices.values()) {
            if (AdbConnection.findAdbInterface(device) != null) {
                return device;
            }
        }
        // Fall back to the first device so we can surface a clearer error if a
        // device is attached but not in ADB mode yet.
        for (UsbDevice device : devices.values()) {
            return device;
        }
        return null;
    }

    /**
     * Open and authenticate a USB ADB connection. The device may show an
     * "Allow USB debugging?" dialog the first time.
     */
    public static UsbAdb connect(Context context, UsbManager usbManager, UsbDevice device)
            throws IOException, InterruptedException {
        UsbDeviceConnection deviceConnection = usbManager.openDevice(device);
        if (deviceConnection == null) {
            throw new IOException("Unable to open the USB device");
        }
        AdbCrypto crypto;
        try {
            File keyDir = new File(context.getFilesDir(), ".android");
            crypto = AdbCrypto.loadOrGenerate(keyDir);
        } catch (Exception e) {
            deviceConnection.close();
            throw new IOException("Failed to prepare ADB key", e);
        }

        AdbConnection connection;
        try {
            connection = AdbConnection.create(deviceConnection, device, crypto);
        } catch (IOException e) {
            deviceConnection.close();
            throw e;
        }
        try {
            connection.connect(CONNECT_TIMEOUT_MS);
        } catch (IOException | InterruptedException e) {
            connection.close();
            throw e;
        }
        Log.i(TAG, "USB ADB connected to " + device.getDeviceName());
        return new UsbAdb(connection);
    }

    boolean isAlive() {
        return connection.isAlive();
    }

    AdbStream open(String service) throws IOException, InterruptedException {
        return connection.open(service, STREAM_TIMEOUT_MS);
    }

    /** Run a command and return its output. Uses exec: (no pty), so background jobs survive. */
    String shell(String command, long timeoutMs) throws IOException, InterruptedException {
        AdbStream stream = open("exec:" + command);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                byte[] data = remaining > 0 ? stream.read(remaining) : null;
                if (data == null) {
                    if (!stream.isClosed()) {
                        throw new IOException("shell timeout: " + command);
                    }
                    return out.toString("UTF-8");
                }
                out.write(data);
            }
        } finally {
            stream.close();
        }
    }

    /** Pull a remote file using the ADB sync protocol. */
    void pullFile(String remotePath, File localFile) throws IOException, InterruptedException {
        AdbStream sync = open("sync:");
        boolean complete = false;
        try (java.io.OutputStream out = new java.io.FileOutputStream(localFile)) {
            byte[] path = remotePath.getBytes("UTF-8");
            sync.write(syncRequest("RECV", path.length, path));
            byte[] pending = new byte[0];
            int offset = 0;
            byte[] header = new byte[8];
            int headerLength = 0;
            int remaining = 0; // bytes left in the current DATA block
            while (!complete) {
                if (offset == pending.length) {
                    pending = sync.read(STREAM_TIMEOUT_MS);
                    offset = 0;
                    if (pending == null) {
                        throw new IOException("Pull interrupted");
                    }
                }
                if (remaining > 0) {
                    int n = Math.min(remaining, pending.length - offset);
                    out.write(pending, offset, n);
                    offset += n;
                    remaining -= n;
                    continue;
                }
                int n = Math.min(8 - headerLength, pending.length - offset);
                System.arraycopy(pending, offset, header, headerLength, n);
                offset += n;
                headerLength += n;
                if (headerLength < 8) {
                    continue;
                }
                headerLength = 0;
                String id = new String(header, 0, 4, "UTF-8");
                if ("DATA".equals(id)) {
                    remaining = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                } else if ("DONE".equals(id)) {
                    complete = true;
                } else {
                    throw new IOException("Pull failed: " + id);
                }
            }
        } finally {
            sync.close();
            if (!complete) {
                localFile.delete();
            }
        }
    }

    /** Push a local file to the device using the ADB sync protocol. */
    public void pushFile(File localFile, String remotePath) throws IOException, InterruptedException {
        AdbStream sync = connection.open("sync:", STREAM_TIMEOUT_MS);
        try {
            String pathAndMode = remotePath + ",33188"; // regular file, 0644
            byte[] pathBytes = pathAndMode.getBytes("UTF-8");
            sync.write(syncRequest("SEND", pathBytes.length, pathBytes));

            byte[] fileBuffer = new byte[SYNC_DATA_MAX];
            FileInputStream in = new FileInputStream(localFile);
            try {
                int read;
                while ((read = in.read(fileBuffer)) != -1) {
                    byte[] header = syncHeader("DATA", read);
                    byte[] packet = new byte[header.length + read];
                    System.arraycopy(header, 0, packet, 0, header.length);
                    System.arraycopy(fileBuffer, 0, packet, header.length, read);
                    sync.write(packet);
                }
            } finally {
                in.close();
            }

            int mtime = (int) (System.currentTimeMillis() / 1000L);
            sync.write(syncHeader("DONE", mtime));

            byte[] response = readSyncResponse(sync);
            String status = new String(response, 0, 4, "UTF-8");
            if (!"OKAY".equals(status)) {
                throw new IOException("Push failed: " + describeSyncFailure(response));
            }
            try {
                sync.write(syncHeader("QUIT", 0));
            } catch (Exception ignore) {
                // Best effort.
            }
        } finally {
            sync.close();
        }
    }

    /**
     * Push the server jar, set up port forwarding and launch the scrcpy server.
     *
     * @param localFile        the local scrcpy-server.jar
     * @param localForwardPort local port the Scrcpy service will connect to
     * @param serverIp         value passed to the server (loopback, as WiFi)
     * @param bitrate          video bitrate
     * @param size             max screen dimension
     * @param enableAudio      whether to forward audio
     */
    public void startServerAndForward(File localFile, int localForwardPort, String serverIp,
                                      int bitrate, int size, boolean enableAudio)
            throws IOException, InterruptedException {
        pushFile(localFile, REMOTE_JAR_PATH);

        // Start forwarding before launching so the accept loop is ready.
        bridge = new AdbForwardBridge(connection, localForwardPort, REMOTE_SERVER_PORT);
        bridge.start();

        String command = "shell:CLASSPATH=" + REMOTE_JAR_PATH
                + " app_process / org.server.scrcpy.Server"
                + " " + serverIp
                + " " + size
                + " " + bitrate
                + " " + true
                + " " + enableAudio;
        serverStream = connection.open(command, STREAM_TIMEOUT_MS);
        Log.i(TAG, "USB scrcpy server launched: " + command);
    }

    public void close() {
        if (bridge != null) {
            bridge.stop();
        }
        if (serverStream != null) {
            serverStream.close();
        }
        connection.close();
    }

    private static byte[] syncRequest(String id, int length, byte[] payload) {
        byte[] header = syncHeader(id, length);
        byte[] request = new byte[header.length + payload.length];
        System.arraycopy(header, 0, request, 0, header.length);
        System.arraycopy(payload, 0, request, header.length, payload.length);
        return request;
    }

    private static byte[] syncHeader(String id, int value) {
        ByteBuffer buffer = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put(id.getBytes());
        buffer.putInt(value);
        return buffer.array();
    }

    private static byte[] readSyncResponse(AdbStream sync) throws IOException, InterruptedException {
        // The OKAY/FAIL reply may arrive in more than one payload; collect at
        // least the 8 byte header.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (out.size() < 8) {
            byte[] data = sync.read();
            if (data == null) {
                break;
            }
            out.write(data);
        }
        byte[] response = out.toByteArray();
        if (response.length < 4) {
            throw new IOException("Truncated sync response");
        }
        return response;
    }

    private static String describeSyncFailure(byte[] response) {
        if (response.length >= 8) {
            ByteBuffer buffer = ByteBuffer.wrap(response, 4, 4).order(ByteOrder.LITTLE_ENDIAN);
            int len = buffer.getInt();
            int available = response.length - 8;
            int msgLen = Math.min(len, available);
            if (msgLen > 0) {
                return new String(response, 8, msgLen);
            }
        }
        return "unknown error";
    }
}
