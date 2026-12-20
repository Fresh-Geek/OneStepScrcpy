package org.server.scrcpy;

import org.server.scrcpy.device.Point;
import android.os.Build;
import android.os.RemoteException;
import android.view.IRotationWatcher;
import android.view.InputEvent;

import org.server.scrcpy.wrappers.ServiceManager;

public final class Device {

    private static final int DISPLAY_ID_DEFAULT = 0;

    // private final ServiceManager serviceManager = new ServiceManager();
    private ScreenInfo screenInfo;
    private RotationListener rotationListener;
    private int displayId = DISPLAY_ID_DEFAULT;
    private int layerStack;
    private int densityDpi = 160;
    // 虚拟屏幕模式：画面来自新建的虚拟屏幕，而不是手机主屏幕
    private final boolean virtualDisplay;
    private final String startApp;

    public Device(Options options) {
        virtualDisplay = options.isVirtualDisplay();
        startApp = options.getStartApp();
        if (virtualDisplay) {
            // 虚拟屏幕固定为竖屏，大小按主屏幕比例缩放到 maxSize，不监听手机主屏幕的旋转
            screenInfo = computeVirtualScreenInfo(options.getMaxSize());
            return;
        }
        screenInfo = computeScreenInfo(options.getMaxSize());
        registerRotationWatcher(new IRotationWatcher.Stub() {
            @Override
            public void onRotationChanged(int rotation) throws RemoteException {
                synchronized (Device.this) {
                    screenInfo = screenInfo.withRotation(rotation);

                    // notify
                    if (rotationListener != null) {
                        rotationListener.onRotationChanged(rotation);
                    }
                }
            }
        });
    }

    public static String getDeviceName() {
        return Build.MODEL;
    }

    public int getDisplayId() {
        return displayId;
    }

    public boolean isVirtualDisplay() {
        return virtualDisplay;
    }

    public String getStartApp() {
        return startApp;
    }

    /** 虚拟屏幕创建好之后，把输入事件的目标屏幕改成它。 */
    public synchronized void setDisplayId(int newDisplayId) {
        displayId = newDisplayId;
    }

    /**
     * 虚拟屏幕的大小：取手机主屏幕的竖屏尺寸，缩放到 maxSize；
     * 屏幕密度按缩放比例同比缩小，这样应用看到的"逻辑屏幕宽度（dp）"和在手机上一样，界面布局不会变。
     */
    private ScreenInfo computeVirtualScreenInfo(int maxSize) {
        DisplayInfo real;
        try {
            real = ServiceManager.getDisplayManager().getDisplayInfo(DISPLAY_ID_DEFAULT);
        } catch (Exception e) {
            real = ServiceManager.getDisplayManager().getDisplayInfo();
        }
        Size portrait = real.getSize();
        if (portrait.getWidth() > portrait.getHeight()) {
            portrait = portrait.rotate();
        }
        Size videoSize = portrait.scaleTo(maxSize);
        int realDpi = real.getDensityDpi() > 0 ? real.getDensityDpi() : 320;
        densityDpi = Math.max(120, realDpi * videoSize.getWidth() / portrait.getWidth());
        Ln.i("Virtual display size=" + videoSize.getWidth() + "x" + videoSize.getHeight()
                + " dpi=" + densityDpi + " (real " + portrait.getWidth() + "x" + portrait.getHeight()
                + " dpi=" + realDpi + ")");
        return new ScreenInfo(videoSize, videoSize, false);
    }

    /** 在指定屏幕上启动应用（先查出应用的桌面入口，查不到就用隐式启动）。 */
    public boolean startAppOnDisplay(int targetDisplayId) {
        String pkg = startApp;
        if (pkg == null || pkg.isEmpty()) {
            return true;
        }
        String component = null;
        try {
            String out = org.server.scrcpy.util.Command.execReadOutput("cmd", "package", "resolve-activity",
                    "--brief", "-c", "android.intent.category.LAUNCHER", pkg);
            for (String line : out.split("\\r?\\n")) {
                String t = line.trim();
                if (t.contains("/") && !t.contains(" ")) {
                    component = t;
                }
            }
        } catch (Exception e) {
            Ln.w("resolve-activity failed for " + pkg + ": " + e);
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                if (component != null) {
                    org.server.scrcpy.util.Command.exec("am", "start", "--display",
                            String.valueOf(targetDisplayId), "-n", component);
                } else {
                    org.server.scrcpy.util.Command.exec("am", "start", "--display",
                            String.valueOf(targetDisplayId), "-a", "android.intent.action.MAIN",
                            "-c", "android.intent.category.LAUNCHER", "-p", pkg);
                }
                Ln.i("Started " + (component != null ? component : pkg) + " on display " + targetDisplayId);
                return true;
            } catch (Exception e) {
                Ln.w("am start failed (attempt " + (attempt + 1) + "): " + e);
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    public int getLayerStack() {
        return layerStack;
    }

    public int getDensityDpi() {
        return densityDpi;
    }

    public synchronized ScreenInfo getScreenInfo() {
        return screenInfo;
    }

    @SuppressWarnings("checkstyle:MagicNumber")
    private ScreenInfo computeScreenInfo(int maxSize) {
        // Compute the video size and the padding of the content inside this video.
        // Principle:
        // - scale down the great side of the screen to maxSize (if necessary);
        // - scale down the other side so that the aspect ratio is preserved;
        // - round this value to the nearest multiple of 8 (H.264 only accepts multiples of 8)
        DisplayInfo displayInfo;
        try {
            displayInfo = ServiceManager.getDisplayManager().getDisplayInfo(DISPLAY_ID_DEFAULT);
        } catch (Exception e) {
            displayInfo = ServiceManager.getDisplayManager().getDisplayInfo();
        }
        displayId = displayInfo.getDisplayId();
        layerStack = displayInfo.getLayerStack();
        densityDpi = displayInfo.getDensityDpi();
        boolean rotated = (displayInfo.getRotation() & 1) != 0;
        Size deviceSize = displayInfo.getSize();
        Size videoSize = deviceSize.scaleTo(maxSize);
        Ln.i("Screen size device=" + deviceSize.getWidth() + "x" + deviceSize.getHeight()
                + " video=" + videoSize.getWidth() + "x" + videoSize.getHeight());
        return new ScreenInfo(deviceSize, videoSize, rotated);
    }

    public Point getPhysicalPoint(Position position) {
        @SuppressWarnings("checkstyle:HiddenField") // it hides the field on purpose, to read it with a lock
                ScreenInfo screenInfo = getScreenInfo(); // read with synchronization
        Size videoSize = screenInfo.getVideoSize();
        Size clientVideoSize = position.getScreenSize();
        if (!videoSize.equals(clientVideoSize)) {
            // The client sends a click relative to a video with wrong dimensions,
            // the device may have been rotated since the event was generated, so ignore the event
            return null;
        }
        Size deviceSize = screenInfo.getDeviceSize();
        Point point = position.getPoint();
        int scaledX = point.getX() * deviceSize.getWidth() / videoSize.getWidth();
        int scaledY = point.getY() * deviceSize.getHeight() / videoSize.getHeight();
        return new Point(scaledX, scaledY);
    }

    public boolean injectInputEvent(InputEvent inputEvent, int mode) {
        if (virtualDisplay && displayId <= 0) {
            // 虚拟屏幕还没创建好：丢弃这次输入，绝不能误发到手机自己的主屏幕上
            return false;
        }
        if (!org.server.scrcpy.wrappers.InputManager.setDisplayId(inputEvent, displayId)) {
            Ln.w("Could not set displayId=" + displayId + " on input event");
        }
        boolean ok = ServiceManager.getInputManager().injectInputEvent(inputEvent, mode);
        if (!ok) {
            Ln.w("injectInputEvent failed displayId=" + displayId);
        }
        return ok;
    }

    public boolean isScreenOn() {
        // 虚拟屏幕不依赖手机主屏幕是否亮着
        return virtualDisplay || ServiceManager.getPowerManager().isScreenOn();
    }

    public void registerRotationWatcher(IRotationWatcher rotationWatcher) {
        ServiceManager.getWindowManager().registerRotationWatcher(rotationWatcher);
    }

    public synchronized void setRotationListener(RotationListener rotationListener) {
        this.rotationListener = rotationListener;
    }

    public Point NewgetPhysicalPoint(Point point) {
        // Il client mappa già i tocchi in pixel del device remoto.
        return point;
    }


    public interface RotationListener {
        void onRotationChanged(int rotation);
    }

}
