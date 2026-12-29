package org.client.scrcpy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** 官方 scrcpy 5.2 的控制消息编码（大端）。 */
final class ControlMessages {

    private static final byte TYPE_KEYCODE = 0;
    private static final byte TYPE_TOUCH = 2;
    private static final byte TYPE_GET_CLIPBOARD = 8;
    private static final byte TYPE_SET_CLIPBOARD = 9;
    private static final byte TYPE_START_APP = 16;
    private static final byte TYPE_RESET_VIDEO = 17;

    static byte[] keycode(int action, int keycode) {
        return ByteBuffer.allocate(14).put(TYPE_KEYCODE).put((byte) action)
                .putInt(keycode).putInt(0).putInt(0).array();
    }

    static byte[] touch(int action, long pointerId, int x, int y, int width, int height, float pressure) {
        int fixed = (int) (Math.max(0f, Math.min(1f, pressure)) * 0x10000);
        return ByteBuffer.allocate(32).put(TYPE_TOUCH).put((byte) action).putLong(pointerId)
                .putInt(x).putInt(y).putShort((short) width).putShort((short) height)
                .putShort((short) Math.min(fixed, 0xFFFF))
                .putInt(0).putInt(0).array();
    }

    static byte[] getClipboard() {
        return new byte[]{TYPE_GET_CLIPBOARD, 0};
    }

    static byte[] setClipboard(long sequence, String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(14 + data.length).put(TYPE_SET_CLIPBOARD).putLong(sequence)
                .put((byte) 0).putInt(data.length).put(data).array();
    }

    static byte[] startApp(String packageName) {
        byte[] data = packageName.getBytes(StandardCharsets.UTF_8);
        int length = Math.min(data.length, 255);
        return ByteBuffer.allocate(2 + length).put(TYPE_START_APP).put((byte) length)
                .put(data, 0, length).array();
    }

    static byte[] resetVideo() {
        return new byte[]{TYPE_RESET_VIDEO};
    }
}
