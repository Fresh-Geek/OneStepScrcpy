package org.server.scrcpy.wrappers;

import android.content.ClipData;
import android.os.IInterface;

import java.lang.reflect.Method;

/**
 * 被控端剪贴板读写：server 以 shell 身份经 app_process 运行，
 * 直接调系统 IClipboard 服务，不需要在被控手机上安装任何应用。
 *
 * IClipboard 的方法签名随 Android 版本变化（attributionTag 在 12 加入，
 * deviceId 在 14 加入），所以按参数类型拼参数，不写死签名：
 * ClipData 原样传入，第一个 String 是调用包名，第二个 String（attributionTag）
 * 传 null，第一个 int 是 userId，第二个 int（deviceId）传 0（默认设备）。
 */
public final class ClipboardManager {

    private static final String PACKAGE_NAME = "com.android.shell";

    private final IInterface manager;
    // attributionTag 依次尝试 null 与包名：部分 ROM 对其校验较严
    private String attributionTag;

    ClipboardManager(IInterface manager) {
        this.manager = manager;
    }

    public String getText() throws Exception {
        try {
            attributionTag = null;
            return getTextOnce();
        } catch (Exception first) {
            attributionTag = PACKAGE_NAME;
            return getTextOnce();
        }
    }

    private String getTextOnce() throws Exception {
        Object clip = invoke("getPrimaryClip", null);
        if (clip == null) {
            // 系统静默返回空可能是身份被拒，抛错让客户端走 ADB 兜底并提示环节
            throw new IllegalStateException("getPrimaryClip 返回空（剪贴板无文字或被系统拒绝）");
        }
        ClipData clipData = (ClipData) clip;
        if (clipData.getItemCount() == 0) {
            throw new IllegalStateException("剪贴板里没有文字");
        }
        CharSequence text = clipData.getItemAt(0).getText();
        if (text == null) text = clipData.getItemAt(0).getHtmlText();
        return text == null || text.length() == 0 ? null : text.toString();
    }

    public void setText(String text) throws Exception {
        try {
            attributionTag = null;
            setTextOnce(text);
        } catch (Exception first) {
            attributionTag = PACKAGE_NAME;
            setTextOnce(text);
        }
    }

    private void setTextOnce(String text) throws Exception {
        invoke("setPrimaryClip", ClipData.newPlainText("MultiDeck", text));
        // 回读校验：写入被系统静默丢弃时在这里发现，而不是提示假成功
        String back;
        try {
            back = getTextOnce();
        } catch (Exception e) {
            throw new IllegalStateException("写入后回读失败：" + e.getMessage());
        }
        if (!text.equals(back)) {
            throw new IllegalStateException("写入后回读不一致，系统可能丢弃了写入");
        }
    }

    private Object invoke(String name, ClipData clip) throws Exception {
        Method method = null;
        for (Method m : manager.getClass().getMethods()) {
            if (name.equals(m.getName())) {
                method = m;
                break;
            }
        }
        if (method == null) {
            throw new NoSuchMethodException(name);
        }
        Class<?>[] types = method.getParameterTypes();
        Object[] args = new Object[types.length];
        boolean stringSeen = false;
        boolean intSeen = false;
        for (int i = 0; i < types.length; i++) {
            if (types[i] == ClipData.class) {
                args[i] = clip;
            } else if (types[i] == String.class) {
                args[i] = stringSeen ? attributionTag : PACKAGE_NAME;
                stringSeen = true;
            } else if (types[i] == int.class) {
                args[i] = intSeen ? 0 : currentUserId();
                intSeen = true;
            } else {
                args[i] = null;
            }
        }
        return method.invoke(manager, args);
    }

    /** 前台用户 id（双开/第二空间时剪贴板属于那个用户）；拿不到时回退 0。 */
    private static int currentUserId() {
        try {
            Method m = Class.forName("android.app.ActivityManager")
                    .getDeclaredMethod("getCurrentUser");
            m.setAccessible(true);
            Object v = m.invoke(null);
            if (v instanceof Integer) {
                return (Integer) v;
            }
        } catch (Exception ignored) {
        }
        return 0;
    }
}
