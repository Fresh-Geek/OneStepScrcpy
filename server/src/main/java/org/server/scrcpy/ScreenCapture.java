package org.server.scrcpy;

import android.graphics.Rect;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.IBinder;
import android.view.Surface;

import org.server.scrcpy.wrappers.ServiceManager;
import org.server.scrcpy.wrappers.SurfaceControl;


public class ScreenCapture {

    private final Device device;
    private IBinder display;
    private VirtualDisplay virtualDisplay;

    public ScreenCapture(Device device) {
        this.device = device;
    }

    // VirtualDisplay 的标志位（DisplayManager.VIRTUAL_DISPLAY_FLAG_*）
    private static final int FLAG_PUBLIC = 1;
    private static final int FLAG_PRESENTATION = 1 << 1;
    private static final int FLAG_OWN_CONTENT_ONLY = 1 << 3;
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    private static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int FLAG_TRUSTED = 1 << 10;
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
    private static final int FLAG_OWN_FOCUS = 1 << 14;
    private static final int FLAG_DEVICE_DISPLAY_GROUP = 1 << 15;

    /** 新建一块独立的虚拟屏幕（不是镜像主屏幕），再把应用启动到上面。 */
    private void startNewVirtualDisplay(Surface surface) {
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        Size size = device.getScreenInfo().getVideoSize();
        int dpi = device.getDensityDpi();

        int basic = FLAG_PUBLIC | FLAG_PRESENTATION | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH
                | FLAG_ROTATES_WITH_CONTENT | FLAG_DESTROY_CONTENT_ON_REMOVAL;
        int full = basic;
        if (Build.VERSION.SDK_INT >= 33) {
            full |= FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED | FLAG_TOUCH_FEEDBACK_DISABLED;
        }
        if (Build.VERSION.SDK_INT >= 34) {
            full |= FLAG_OWN_FOCUS | FLAG_DEVICE_DISPLAY_GROUP;
        }

        VirtualDisplay vd = null;
        Exception last = null;
        int[] attempts = full == basic ? new int[]{basic} : new int[]{full, basic};
        for (int flags : attempts) {
            try {
                vd = ServiceManager.getDisplayManager().createNewVirtualDisplay(
                        "MultiDeck-app", size.getWidth(), size.getHeight(), dpi, surface, flags);
                if (vd != null) {
                    Ln.i("Virtual display created flags=0x" + Integer.toHexString(flags));
                    break;
                }
            } catch (Exception e) {
                last = e;
                Ln.e("createNewVirtualDisplay failed flags=0x" + Integer.toHexString(flags), e);
            }
        }
        if (vd == null || vd.getDisplay() == null) {
            throw new AssertionError("Could not create virtual display", last);
        }
        virtualDisplay = vd;
        int id = vd.getDisplay().getDisplayId();
        device.setDisplayId(id);
        Ln.i("Virtual display id=" + id + " " + size.getWidth() + "x" + size.getHeight() + " dpi=" + dpi);
        device.startAppOnDisplay(id);
    }

    public void start(Surface surface) {
        if (device.isVirtualDisplay()) {
            startNewVirtualDisplay(surface);
            return;
        }
        Rect deviceRect = device.getScreenInfo().getDeviceSize().toRect();
        Rect videoRect = device.getScreenInfo().getVideoSize().toRect();
        int layerStack = device.getLayerStack();

        if (display != null) {
            SurfaceControl.destroyDisplay(display);
            display = null;
        }
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }

        // Come scrcpy ufficiale: su Android 14+ createDisplay non esiste più.
        // Prima l'API nascosta DisplayManager.createVirtualDisplay(displayId),
        // poi SurfaceControl, infine AUTO_MIRROR.
        try {
            virtualDisplay = ServiceManager.getDisplayManager()
                    .createVirtualDisplay("scrcpy", videoRect.width(), videoRect.height(),
                            device.getDisplayId(), surface);
            Ln.i("Display: using DisplayManager API (mirror displayId=" + device.getDisplayId()
                    + " " + videoRect.width() + "x" + videoRect.height() + ")");
            return;
        } catch (Exception displayManagerException) {
            Ln.e("DisplayManager capture failed, trying SurfaceControl", displayManagerException);
            try {
                display = createDisplay();
                setDisplaySurface(display, surface, deviceRect, videoRect, layerStack);
                Ln.i("Display: using SurfaceControl API (layerStack=" + layerStack + ")");
                return;
            } catch (Exception surfaceControlException) {
                Ln.e("SurfaceControl capture failed, trying AUTO_MIRROR VirtualDisplay", surfaceControlException);
                try {
                    virtualDisplay = ServiceManager.getDisplayManager()
                            .createMirrorVirtualDisplay("scrcpy", videoRect.width(), videoRect.height(),
                                    device.getDensityDpi(), surface);
                    Ln.i("Display: using AUTO_MIRROR VirtualDisplay dpi=" + device.getDensityDpi());
                } catch (Exception mirrorException) {
                    Ln.e("AUTO_MIRROR failed", mirrorException);
                    throw new AssertionError("Could not create display");
                }
            }
        }
    }

    public void release() {
        device.setRotationListener(null);
        if (display != null) {
            SurfaceControl.destroyDisplay(display);
            display = null;
        }
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
    }

    private static IBinder createDisplay() throws Exception {
        // Since Android 12 (preview), secure displays could not be created with shell permissions anymore.
        // On Android 12 preview, SDK_INT is still R (not S), but CODENAME is "S".
        boolean secure = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || (Build.VERSION.SDK_INT == Build.VERSION_CODES.R && !"S".equals(
                Build.VERSION.CODENAME));
        return SurfaceControl.createDisplay("scrcpy", secure);
    }

    private static void setDisplaySurface(IBinder display, Surface surface, Rect deviceRect, Rect displayRect, int layerStack) {
        SurfaceControl.openTransaction();
        try {
            SurfaceControl.setDisplaySurface(display, surface);
            SurfaceControl.setDisplayProjection(display, 0, deviceRect, displayRect);
            SurfaceControl.setDisplayLayerStack(display, layerStack);
        } finally {
            SurfaceControl.closeTransaction();
        }
    }
}
