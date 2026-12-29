package org.server.scrcpy;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * TCP 转发器：官方 scrcpy-server 只监听 localabstract，这里把 TCP 连接接过去，
 * 让局域网 / Tailscale 可以继续直连。每个 TCP 连接必须先发送口令。
 *
 * 参数：端口 socket名 口令 连接数
 */
public final class Relay {

    private static final int ACCEPT_TIMEOUT_MS = 20000;

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String name = args[1];
        byte[] token = args[2].getBytes("US-ASCII");
        int count = Integer.parseInt(args[3]);

        List<LocalSocket> locals = new ArrayList<>();
        try (ServerSocket server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(port));
            server.setSoTimeout(ACCEPT_TIMEOUT_MS);
            while (locals.size() < count) {
                Socket tcp = server.accept();
                if (!authenticate(tcp, token)) {
                    tcp.close();
                    continue;
                }
                LocalSocket local = connect(name);
                locals.add(local);
                tcp.setTcpNoDelay(true);
                tcp.setKeepAlive(true);
                pipe(local.getInputStream(), tcp.getOutputStream());
                pipe(tcp.getInputStream(), local.getOutputStream());
            }
        } catch (IOException e) {
            System.out.println("relay failed: " + e);
            // 把 server 还在等待的连接补齐再退出，否则它会一直挂在后台
            for (int i = locals.size(); i < count; i++) {
                try {
                    connect(name).close();
                } catch (IOException ignore) {
                    break;
                }
            }
            System.exit(1);
        }
        // 一直等到某个转发方向断开，由那个线程结束整个进程
        Thread.currentThread().join();
    }

    private static boolean authenticate(Socket tcp, byte[] token) {
        try {
            tcp.setSoTimeout(3000);
            byte[] got = new byte[token.length];
            new DataInputStream(tcp.getInputStream()).readFully(got);
            tcp.setSoTimeout(0);
            return MessageDigest.isEqual(got, token);
        } catch (IOException e) {
            return false;
        }
    }

    /** server 启动需要一点时间，连不上就重试，最多约 5 秒。 */
    private static LocalSocket connect(String name) throws IOException {
        IOException last = null;
        for (int i = 0; i < 100; i++) {
            LocalSocket socket = new LocalSocket();
            try {
                socket.connect(new LocalSocketAddress(name));
                return socket;
            } catch (IOException e) {
                last = e;
                socket.close();
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ignore) {
                }
            }
        }
        throw last;
    }

    private static void pipe(final InputStream in, final OutputStream out) {
        new Thread(() -> {
            byte[] buffer = new byte[64 * 1024];
            try {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                }
            } catch (IOException ignore) {
            }
            System.exit(0);
        }).start();
    }
}
