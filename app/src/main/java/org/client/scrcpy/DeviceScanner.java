package org.client.scrcpy;

import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import org.client.scrcpy.utils.AdbHelper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Enumeration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 局域网和 Tailscale 的设备扫描（只做网络操作，不涉及界面）。 */
final class DeviceScanner {

    private static final String TAG = "Scrcpy";
    private static final int ADB_PORT = 5555;
    private static final String TS_DEVICES_URL = "https://api.tailscale.com/api/v2/tailnet/-/devices";

    private DeviceScanner() {
    }

    static class TsPeer {
        final String name;
        final String ip;
        final String os;
        volatile boolean open = false;

        TsPeer(String name, String ip, String os) {
            this.name = name;
            this.ip = ip;
            this.os = os;
        }
    }

    /** Tailscale 分配的地址都在 100.64.0.0/10（100.64.x.x ~ 100.127.x.x）。 */
    static boolean isTailscaleIp(String ip) {
        if (ip == null) return false;
        String[] parts = ip.trim().split("\\.");
        if (parts.length != 4) return false;
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            return a == 100 && b >= 64 && b <= 127;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** 本机上 Tailscale 网卡的 IPv4 地址；为空说明 Tailscale 没连上。 */
    static List<String> tailscaleLocalIps() {
        List<String> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                try {
                    if (!network.isUp()) continue;
                } catch (Exception ignored) {
                    continue;
                }
                Enumeration<InetAddress> addresses = network.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress inet = addresses.nextElement();
                    if (inet instanceof Inet4Address && isTailscaleIp(inet.getHostAddress())) {
                        result.add(inet.getHostAddress());
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Cannot enumerate network interfaces", e);
        }
        return result;
    }

    /** 用 Tailscale API 读取整个 tailnet 的设备列表（需要用户提供 API 密钥）。 */
    static List<TsPeer> fetchTailnetDevices(String apiKey) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(TS_DEVICES_URL).openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            String basic = Base64.encodeToString((apiKey + ":").getBytes("UTF-8"), Base64.NO_WRAP);
            conn.setRequestProperty("Authorization", "Basic " + basic);
            int code = conn.getResponseCode();
            if (code == 401 || code == 403) {
                throw new IOException("密钥无效或已过期（HTTP " + code + "）");
            }
            if (code != 200) {
                throw new IOException("服务器返回 HTTP " + code);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            }
            List<TsPeer> list = new ArrayList<>();
            JSONArray arr = new JSONObject(bos.toString("UTF-8")).optJSONArray("devices");
            if (arr == null) return list;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String name = o.optString("hostname", "");
                if (name.isEmpty()) name = o.optString("name", "");
                JSONArray addrs = o.optJSONArray("addresses");
                String ip = null;
                if (addrs != null) {
                    for (int j = 0; j < addrs.length(); j++) {
                        String a = addrs.optString(j);
                        if (isTailscaleIp(a)) {
                            ip = a;
                            break;
                        }
                    }
                }
                if (ip != null) list.add(new TsPeer(name, ip, o.optString("os", "")));
            }
            return list;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage() == null ? e.toString() : e.getMessage());
        } finally {
            conn.disconnect();
        }
    }

    /** 并发探测每台设备的 5555 端口是否开放（Tailscale 网络延迟比局域网高，超时放宽到 2 秒）。 */
    static void probePeers(List<TsPeer> peers) {
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<?>> tasks = new ArrayList<>();
            for (final TsPeer peer : peers) {
                tasks.add(pool.submit(() -> {
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress(peer.ip, ADB_PORT), 2000);
                        peer.open = true;
                    } catch (Exception ignored) {
                        peer.open = false;
                    }
                }));
            }
            for (Future<?> task : tasks) {
                try {
                    task.get(15, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    task.cancel(true);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    static class LanDevice {
        final String address;
        final String name;

        LanDevice(String address, String name) {
            this.address = address;
            this.name = name;
        }
    }

    /**
     * 扫描当前设备所在的 IPv4 局域网，查找开放 ADB TCP 端口 5555 的设备。
     * 先并发探测端口，再逐个通过 adb connect 读取设备型号，避免同时启动大量 adb 命令。
     */
    static List<LanDevice> scanLan() {
        final List<String> candidates = findAdbHosts();
        final List<LanDevice> found = new ArrayList<>();
        for (String host : candidates) {
            try {
                String endpoint = host + ":5555";
                String connect = AdbHelper.adbCmd(App.mContext, "connect", endpoint);
                if (connect == null || !(connect.contains("connected to")
                        || connect.contains("already connected"))) {
                    continue;
                }
                String model = MultiActivity.firstLine(AdbHelper.adbCmd(App.mContext, "-s", endpoint,
                        "shell", "getprop", "ro.product.model"));
                String deviceName = MultiActivity.firstLine(AdbHelper.adbCmd(App.mContext, "-s", endpoint,
                        "shell", "settings", "get", "global", "device_name"));
                if (TextUtils.isEmpty(deviceName) || "null".equalsIgnoreCase(deviceName)) {
                    deviceName = model;
                }
                if (TextUtils.isEmpty(deviceName)) deviceName = "Android 设备";
                found.add(new LanDevice(endpoint, deviceName));
            } catch (Exception e) {
                Log.d(TAG, "LAN ADB probe failed for " + host + ": " + e.getMessage());
            }
        }
        return found;
    }

    /** 返回当前设备所在子网中开放 TCP/5555 的 IPv4 地址。 */
    static List<String> findAdbHosts() {
        final Set<String> hosts = new LinkedHashSet<>();
        final List<String> addresses = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                try {
                    if (!network.isUp() || network.isLoopback()) continue;
                } catch (Exception ignored) {
                    continue;
                }
                for (InterfaceAddress item : network.getInterfaceAddresses()) {
                    InetAddress inet = item.getAddress();
                    if (!(inet instanceof Inet4Address) || inet.isLoopbackAddress()
                            || inet.isLinkLocalAddress()) continue;
                    int prefix = item.getNetworkPrefixLength();
                    if (prefix < 16 || prefix > 30) continue;
                    byte[] raw = inet.getAddress();
                    int ip = ((raw[0] & 0xff) << 24) | ((raw[1] & 0xff) << 16)
                            | ((raw[2] & 0xff) << 8) | (raw[3] & 0xff);
                    int mask = (int) (0xffffffffL << (32 - prefix));
                    int networkAddress = ip & mask;
                    int broadcast = networkAddress | ~mask;
                    long count = (broadcast & 0xffffffffL) - (networkAddress & 0xffffffffL) - 1L;
                    // 避免误扫过大的企业网段；常见 /24 Wi-Fi 网段会完整扫描。
                    if (count > 2046) continue;
                    for (int offset = 1; offset <= count; offset++) {
                        int value = networkAddress + offset;
                        String host = ((value >>> 24) & 0xff) + "." + ((value >>> 16) & 0xff)
                                + "." + ((value >>> 8) & 0xff) + "." + (value & 0xff);
                        if (!host.equals(inet.getHostAddress())) addresses.add(host);
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Cannot enumerate LAN interfaces", e);
        }

        ExecutorService pool = Executors.newFixedThreadPool(32);
        try {
            List<Future<String>> tasks = new ArrayList<>();
            for (String host : addresses) {
                tasks.add(pool.submit(() -> {
                    if (Thread.currentThread().isInterrupted()) return null;
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress(host, 5555), 300);
                        return host;
                    } catch (Exception ignored) {
                        return null;
                    }
                }));
            }
            for (Future<String> task : tasks) {
                if (Thread.currentThread().isInterrupted()) break;
                try {
                    String host = task.get(10, TimeUnit.SECONDS);
                    if (!TextUtils.isEmpty(host)) hosts.add(host);
                } catch (Exception ignored) {
                    task.cancel(true);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return new ArrayList<>(hosts);
    }
}
