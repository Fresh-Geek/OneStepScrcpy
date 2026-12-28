package org.client.scrcpy;

import android.app.Activity;
import android.app.AlertDialog;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.ContentValues;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.location.Address;
import android.location.Geocoder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.client.scrcpy.utils.AdbHelper;
import org.client.scrcpy.utils.Util;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 多手机控制，OneStep 风格界面。
 *
 * 屏幕从上到下：
 *  1. 主窗口手机的信息卡片（名称、状态、电量、系统版本、分辨率）；
 *  2. 工具栏：返回 / 主页 / 最近任务（发给主窗口手机），中间是标题，右边是设置；
 *  3. 主窗口手机的常用应用（点一下就在那台手机上打开）；
 *  4. 舞台：永远是 4 个窗口——1 个主窗口 + 一列 3 个小窗口。还没连接手机的窗口显示"+"，点一下添加手机。
 *
 * 其他交互：小窗口点击/滑动直接操作对应手机；将小窗口按住拖入主窗口区域并松手 -> 切换主窗口；
 * 长按左上角设备名称可修改名称、重新连接或移除设备；主窗口顶部拖动条可换边。
 *
 * 不依赖 MainActivity，直接使用 SendCommands（推送并启动 server）+ Session（画面和触控）。
 * 每台手机使用不同的本地转发端口（7108、7109…），不会和单机界面（7008）冲突。
 */
public class MultiActivity extends Activity {

    private static final String TAG = "Scrcpy";
    // 最多同时放多少台手机。主窗口 1 个，其余在侧边列里，超过 3 个时侧边列可以上下滚动。
    private static final int SLOT_COUNT = 12;
    private static final int BASE_LOCAL_PORT = 7108;

    // 为了同时跑多路，画质先压低一点
    private static final int MAX_SIZE = 1280;
    private static final int BIT_RATE = 2 * 1024 * 1024;
    private static final int FRAME_RATE = 30;

    // 还没拿到被控手机分辨率时，用常见的竖屏比例占位
    private static final int[] DEFAULT_REMOTE_SIZE = {1080, 2340};

    // 窗口格子的大小是固定的，只按这个竖屏比例算，和被控手机当前横竖屏无关
    private static final double CELL_ASPECT = 9.0 / 20.0; // 画面宽:高，即 20:9 竖屏
    // 历史记录里最多保存多少台连接过的手机
    private static final int HISTORY_MAX = 50;
    // 拖动大窗口超过舞台宽度的这个比例，松手后就换边
    private static final float DRAG_SWAP_RATIO = 0.2f;
    private static final int HANDLE_HEIGHT_DP = 20;
    // 上半部分三行（信息卡片 / 工具栏 / 常用应用）的最小高度，单位 dp。
    // 屏幕上剩下的高度会按比例再加给这三行。想让上半部分更高就调大，想让窗口更大就调小。
    private static final int TOP_CARD_MIN_DP = 56;
    private static final int TOP_APPS_MIN_DP = 60;
    private static final long LONG_PRESS_MS = 600;
    private static final long INFO_REFRESH_MS = 30_000;

    // Smartisan-inspired warm material palette: ivory, graphite, stone and signature red.
    private static final int COLOR_BG = 0xFF0E1511;
    private static final int COLOR_CARD = 0xFF1A211D;
    private static final int COLOR_BUTTON = 0xFF242C27;
    private static final int COLOR_FOCUS = 0xFF4EDEA3;
    private static final int COLOR_THUMB = 0xFF3C4A42;
    private static final int COLOR_EMPTY = 0xFF09100C;
    private static final int COLOR_INK = 0xFFDDE4DD;
    private static final int COLOR_MUTED = 0xFFBBCABF;
    private static final int COLOR_LINE = 0xFF3C4A42;

    private static final String PREFS = "multi_prefs";
    // 屏幕又高又窄、比例接近手机时，用"窗口严格按手机比例排"的布局；
    // 如果这样排下来左右空出的边超过屏幕宽度的这个比例，就改用"窗口横向铺满"的布局
    private static final float RATIO_LAYOUT_MAX_SIDE_MARGIN = 0.075f;
    // 超过这个时间还没连上，就显示“已断开或失败”，不再一直转圈
    private static final long CONNECT_TIMEOUT_MS = 60_000;
    // 应用独立窗口：被控手机上每个窗口的 server 监听端口 = 这个值 + 窗口编号
    private static final int APP_WINDOW_BASE_PORT = 7200;
    // 定位信息读取比较慢，间隔拉长一些
    private static final long LOCATION_REFRESH_MS = 90_000;

    // 应用图标：失败后至少隔这么久才会重试；太大的安装包不拉（流量和时间都不划算）
    // ADB TCP 默认端口，局域网和 Tailscale 扫描都探测这个端口
    private static final int ADB_PORT = 5555;

    private static final int KEY_BACK = 4;
    private static final int KEY_HOME = 3;
    private static final int KEY_APP_SWITCH = 187;

    // 常见应用的中文名，没有收录的就显示包名最后一段
    private static final String[][] KNOWN_APPS = {
            {"com.ss.android.ugc.aweme", "抖音"},
            {"tv.danmaku.bili", "哔哩哔哩"},
            {"com.tencent.mm", "微信"},
            {"com.tencent.mobileqq", "QQ"},
            {"com.twitter.android", "X"},
            {"com.autonavi.minimap", "高德地图"},
            {"com.baidu.BaiduMap", "百度地图"},
            {"com.qiyi.video", "爱奇艺"},
            {"com.taobao.taobao", "淘宝"},
            {"com.jingdong.app.mall", "京东"},
            {"com.eg.android.AlipayGphone", "支付宝"},
            {"com.xingin.xhs", "小红书"},
            {"com.sina.weibo", "微博"},
            {"com.netease.cloudmusic", "网易云音乐"},
            {"com.tencent.qqmusic", "QQ音乐"},
            {"com.zhihu.android", "知乎"},
            {"com.smile.gifmaker", "快手"},
            {"com.sankuai.meituan", "美团"},
            {"com.google.android.youtube", "YouTube"},
            {"org.telegram.messenger", "Telegram"},
            {"com.android.chrome", "Chrome"},
            {"com.android.settings", "设置"},
            {"com.android.camera", "相机"},
            {"com.sec.android.app.camera", "相机"},
            {"com.google.android.GoogleCamera", "相机"},
            {"com.android.contacts", "通讯录"},
            {"com.samsung.android.dialer", "电话"},
            {"com.google.android.dialer", "电话"},
            {"com.android.dialer", "电话"},
            {"com.samsung.android.messaging", "信息"},
            {"com.google.android.apps.messaging", "信息"},
            {"com.sec.android.app.clockpackage", "时钟"},
            {"com.google.android.deskclock", "时钟"},
            {"com.android.deskclock", "时钟"},
            {"com.sec.android.gallery3d", "相册"},
            {"com.google.android.apps.photos", "Google 相册"},
            {"com.android.vending", "Play 商店"},
            {"com.google.android.gm", "Gmail"},
            {"com.google.android.apps.maps", "谷歌地图"},
            {"com.sec.android.app.popupcalculator", "计算器"},
            {"com.google.android.calculator", "计算器"},
            {"com.android.calculator2", "计算器"},
            {"com.samsung.android.calendar", "日历"},
            {"com.google.android.calendar", "日历"},
            {"com.samsung.android.app.notes", "三星笔记"},
            {"com.sec.android.app.myfiles", "我的文件"},
            {"com.google.android.apps.nbu.files", "文件"},
            {"com.sec.android.app.sbrowser", "三星浏览器"},
            {"com.microsoft.emmx", "Edge"},
            {"org.mozilla.firefox", "Firefox"},
            {"com.tencent.wework", "企业微信"},
            {"com.alibaba.android.rimet", "钉钉"},
            {"com.ss.android.lark", "飞书"},
            {"com.tencent.qqlive", "腾讯视频"},
            {"com.youku.phone", "优酷"},
            {"com.baidu.netdisk", "百度网盘"},
            {"com.tencent.tmgp.sgame", "王者荣耀"},
            {"com.miHoYo.Yuanshen", "原神"},
    };


    /** 工具栏图标：全部用代码画出来，比文字符号更清晰，大小颜色统一。 */
    private static class IconButton extends View {
        static final int BACK = 0;
        static final int HOME = 1;
        static final int RECENTS = 2;
        static final int VOL_UP = 3;
        static final int VOL_DOWN = 4;
        static final int ROTATE = 5;
        static final int SHOT = 6;
        static final int REBOOT = 7;
        static final int SETTINGS = 8;
        static final int APP_PHONE = 9;
        static final int APP_WINDOW = 10;
        static final int RESTORE = 11;
        static final int TOOLS = 12;
        static final int APPS = 13;

        private int type;
        private final int color;
        private final float density;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();
        private String badge = "";
        private String label = "";
        private boolean active = false;
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        IconButton(Context context, int type, int color) {
            super(context);
            this.type = type;
            this.color = color;
            this.density = context.getResources().getDisplayMetrics().density;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);
            labelPaint.setTextAlign(Paint.Align.CENTER);
        }

        void setLabel(String text) {
            if (!text.equals(label)) {
                label = text;
                invalidate();
            }
        }

        boolean isActive() {
            return active;
        }

        void setActive(boolean on) {
            if (on != active) {
                active = on;
                invalidate();
            }
        }

        void setType(int newType) {
            if (newType != type) {
                type = newType;
                invalidate();
            }
        }

        void setBadge(String text) {
            if (!text.equals(badge)) {
                badge = text;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            boolean hasLabel = !label.isEmpty();
            float cx = w / 2f;
            float cy = hasLabel ? h * 0.38f : h / 2f;
            float s = hasLabel ? Math.min(w, h * 0.78f) * 0.235f : Math.min(w, h) * 0.27f;
            int ink = active ? COLOR_FOCUS : color;
            paint.setStrokeWidth(Math.max(2f, density * 2.1f));
            paint.setColor(ink);
            if (hasLabel) {
                labelPaint.setColor(active ? COLOR_FOCUS : COLOR_INK);
                labelPaint.setTextSize(density * 11f);
                canvas.drawText(label, cx, h - h * 0.12f, labelPaint);
            }
            switch (type) {
                case BACK:
                    path.reset();
                    path.moveTo(cx + s * 0.7f, cy - s);
                    path.lineTo(cx - s * 0.8f, cy);
                    path.lineTo(cx + s * 0.7f, cy + s);
                    path.close();
                    canvas.drawPath(path, paint);
                    break;
                case HOME:
                    canvas.drawCircle(cx, cy, s, paint);
                    break;
                case RECENTS:
                    rect.set(cx - s, cy - s, cx + s, cy + s);
                    canvas.drawRoundRect(rect, s * 0.35f, s * 0.35f, paint);
                    break;
                case VOL_UP:
                case VOL_DOWN:
                    path.reset();
                    path.moveTo(cx - s, cy - s * 0.4f);
                    path.lineTo(cx - s * 0.5f, cy - s * 0.4f);
                    path.lineTo(cx + s * 0.05f, cy - s * 0.9f);
                    path.lineTo(cx + s * 0.05f, cy + s * 0.9f);
                    path.lineTo(cx - s * 0.5f, cy + s * 0.4f);
                    path.lineTo(cx - s, cy + s * 0.4f);
                    path.close();
                    canvas.drawPath(path, paint);
                    rect.set(cx - s * 0.35f, cy - s * 0.55f, cx + s * 0.75f, cy + s * 0.55f);
                    canvas.drawArc(rect, -45, 90, false, paint);
                    if (type == VOL_UP) {
                        rect.set(cx - s * 0.55f, cy - s * 0.95f, cx + s * 1.15f, cy + s * 0.95f);
                        canvas.drawArc(rect, -45, 90, false, paint);
                    }
                    break;
                case ROTATE: {
                    rect.set(cx - s, cy - s, cx + s, cy + s);
                    canvas.drawArc(rect, -50, 280, false, paint);
                    double end = Math.toRadians(230);
                    float ex = cx + s * (float) Math.cos(end);
                    float ey = cy + s * (float) Math.sin(end);
                    float tx = (float) -Math.sin(end);
                    float ty = (float) Math.cos(end);
                    float nx = (float) Math.cos(end);
                    float ny = (float) Math.sin(end);
                    float a = s * 0.6f;
                    canvas.drawLine(ex, ey, ex - tx * a + nx * a * 0.8f, ey - ty * a + ny * a * 0.8f, paint);
                    canvas.drawLine(ex, ey, ex - tx * a - nx * a * 0.8f, ey - ty * a - ny * a * 0.8f, paint);
                    if (!badge.isEmpty()) {
                        textPaint.setColor(ink);
                        textPaint.setTextSize(s * 0.95f);
                        canvas.drawText(badge, cx, cy + textPaint.getTextSize() * 0.35f, textPaint);
                    }
                    break;
                }
                case SHOT: {
                    float c = s * 0.55f;
                    canvas.drawLine(cx - s, cy - s, cx - s + c, cy - s, paint);
                    canvas.drawLine(cx - s, cy - s, cx - s, cy - s + c, paint);
                    canvas.drawLine(cx + s, cy - s, cx + s - c, cy - s, paint);
                    canvas.drawLine(cx + s, cy - s, cx + s, cy - s + c, paint);
                    canvas.drawLine(cx - s, cy + s, cx - s + c, cy + s, paint);
                    canvas.drawLine(cx - s, cy + s, cx - s, cy + s - c, paint);
                    canvas.drawLine(cx + s, cy + s, cx + s - c, cy + s, paint);
                    canvas.drawLine(cx + s, cy + s, cx + s, cy + s - c, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx, cy, s * 0.28f, paint);
                    paint.setStyle(Paint.Style.STROKE);
                    break;
                }
                case REBOOT:
                    rect.set(cx - s, cy - s * 0.9f, cx + s, cy + s * 1.1f);
                    canvas.drawArc(rect, -60, 300, false, paint);
                    canvas.drawLine(cx, cy - s * 1.15f, cx, cy - s * 0.1f, paint);
                    break;
                case APP_PHONE: {
                    // 手机轮廓里有一个应用方块：应用直接在被控手机上打开
                    rect.set(cx - s * 0.7f, cy - s * 1.1f, cx + s * 0.7f, cy + s * 1.1f);
                    canvas.drawRoundRect(rect, s * 0.3f, s * 0.3f, paint);
                    rect.set(cx - s * 0.32f, cy - s * 0.55f, cx + s * 0.32f, cy + s * 0.09f);
                    canvas.drawRoundRect(rect, s * 0.14f, s * 0.14f, paint);
                    canvas.drawLine(cx - s * 0.2f, cy + s * 0.78f, cx + s * 0.2f, cy + s * 0.78f, paint);
                    break;
                }
                case APP_WINDOW: {
                    // 两个叠在一起的窗口：应用在独立的小窗口里打开
                    rect.set(cx - s * 1.0f, cy - s * 1.0f, cx + s * 0.35f, cy + s * 0.3f);
                    canvas.drawRoundRect(rect, s * 0.25f, s * 0.25f, paint);
                    rect.set(cx - s * 0.35f, cy - s * 0.3f, cx + s * 1.0f, cy + s * 1.0f);
                    canvas.drawRoundRect(rect, s * 0.25f, s * 0.25f, paint);
                    canvas.drawLine(cx - s * 0.35f, cy + s * 0.12f, cx + s * 1.0f, cy + s * 0.12f, paint);
                    break;
                }
                case TOOLS:
                    for (int i = -1; i <= 1; i++) {
                        float ly = cy + i * s * 0.75f;
                        float knob = cx + (i == 0 ? -s * 0.45f : s * 0.45f);
                        canvas.drawLine(cx - s, ly, cx + s, ly, paint);
                        canvas.drawLine(knob, ly - s * 0.28f, knob, ly + s * 0.28f, paint);
                    }
                    break;
                case APPS:
                    paint.setStyle(Paint.Style.FILL);
                    for (int i = -1; i <= 1; i++) {
                        for (int j = -1; j <= 1; j++) {
                            canvas.drawCircle(cx + i * s * 0.75f, cy + j * s * 0.75f, s * 0.22f, paint);
                        }
                    }
                    paint.setStyle(Paint.Style.STROKE);
                    break;
                case RESTORE: {
                    // 四个向内收的直角：退出全屏
                    float in = s * 0.3f;
                    for (int dx = -1; dx <= 1; dx += 2) {
                        for (int dy = -1; dy <= 1; dy += 2) {
                            canvas.drawLine(cx + dx * in, cy + dy * in, cx + dx * s, cy + dy * in, paint);
                            canvas.drawLine(cx + dx * in, cy + dy * in, cx + dx * in, cy + dy * s, paint);
                        }
                    }
                    break;
                }
                case SETTINGS:
                    canvas.drawCircle(cx, cy, s * 0.78f, paint);
                    canvas.drawCircle(cx, cy, s * 0.3f, paint);
                    for (int i = 0; i < 8; i++) {
                        canvas.save();
                        canvas.rotate(i * 45f, cx, cy);
                        canvas.drawLine(cx, cy - s * 0.78f, cx, cy - s * 1.1f, paint);
                        canvas.restore();
                    }
                    break;
                default:
                    break;
            }
        }
    }

    /** 信息栏里的小图标：电池（按电量填充）、芯片、存储、定位。 */
    private static class StatIcon extends View {
        static final int BATTERY = 0;
        static final int CHIP = 1;
        static final int STORAGE = 2;
        static final int PIN = 3;

        private final int type;
        private final float density;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float level = 1f;
        private int levelColor = 0xFF34C759;

        StatIcon(Context context, int type) {
            super(context);
            this.type = type;
            this.density = context.getResources().getDisplayMetrics().density;
        }

        void setLevel(float newLevel, int color) {
            level = Math.max(0f, Math.min(1f, newLevel));
            levelColor = color;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float stroke = Math.max(1.6f, density * 1.7f);
            int line = 0xFFBBCABF;
            paint.setStrokeWidth(stroke);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(line);
            switch (type) {
                case BATTERY: {
                    rect.set(w * 0.10f, h * 0.24f, w * 0.82f, h * 0.76f);
                    canvas.drawRoundRect(rect, w * 0.12f, w * 0.12f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    rect.set(w * 0.82f, h * 0.40f, w * 0.92f, h * 0.60f);
                    canvas.drawRoundRect(rect, w * 0.04f, w * 0.04f, paint);
                    paint.setColor(levelColor);
                    float left = w * 0.16f;
                    float right = left + (w * 0.60f) * level;
                    rect.set(left, h * 0.31f, Math.max(left + stroke, right), h * 0.69f);
                    canvas.drawRoundRect(rect, w * 0.06f, w * 0.06f, paint);
                    break;
                }
                case CHIP: {
                    rect.set(w * 0.26f, h * 0.26f, w * 0.74f, h * 0.74f);
                    canvas.drawRoundRect(rect, w * 0.08f, w * 0.08f, paint);
                    rect.set(w * 0.40f, h * 0.40f, w * 0.60f, h * 0.60f);
                    canvas.drawRect(rect, paint);
                    for (int i = 0; i < 3; i++) {
                        float p = w * (0.36f + i * 0.14f);
                        canvas.drawLine(p, h * 0.12f, p, h * 0.26f, paint);
                        canvas.drawLine(p, h * 0.74f, p, h * 0.88f, paint);
                        canvas.drawLine(w * 0.12f, p, w * 0.26f, p, paint);
                        canvas.drawLine(w * 0.74f, p, w * 0.88f, p, paint);
                    }
                    break;
                }
                case STORAGE: {
                    rect.set(w * 0.14f, h * 0.16f, w * 0.86f, h * 0.44f);
                    canvas.drawRoundRect(rect, w * 0.1f, w * 0.1f, paint);
                    rect.set(w * 0.14f, h * 0.56f, w * 0.86f, h * 0.84f);
                    canvas.drawRoundRect(rect, w * 0.1f, w * 0.1f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(w * 0.70f, h * 0.30f, w * 0.045f, paint);
                    canvas.drawCircle(w * 0.70f, h * 0.70f, w * 0.045f, paint);
                    break;
                }
                case PIN: {
                    paint.setColor(COLOR_FOCUS);
                    float r = w * 0.24f;
                    float cx = w / 2f;
                    float cy = h * 0.38f;
                    canvas.drawCircle(cx, cy, r, paint);
                    canvas.drawLine(cx - r * 0.86f, cy + r * 0.5f, cx, h * 0.90f, paint);
                    canvas.drawLine(cx + r * 0.86f, cy + r * 0.5f, cx, h * 0.90f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx, cy, r * 0.38f, paint);
                    break;
                }
                default:
                    break;
            }
        }
    }

    /** 空窗口里的虚线框和加号。 */
    private static class PlusView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dash = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint plus = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final float density;

        PlusView(Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;
            fill.setColor(COLOR_EMPTY);
            dash.setStyle(Paint.Style.STROKE);
            dash.setColor(0xFF3C4A42);
            dash.setStrokeWidth(density * 1.5f);
            dash.setPathEffect(new DashPathEffect(new float[]{density * 4f, density * 4f}, 0f));
            plus.setStyle(Paint.Style.STROKE);
            plus.setColor(0xFF86948A);
            plus.setStrokeCap(Paint.Cap.ROUND);
            plus.setStrokeWidth(density * 2.6f);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float inset = density * 3f;
            box.set(inset, inset, w - inset, h - inset);
            canvas.drawRoundRect(box, density * 12f, density * 12f, fill);
            canvas.drawRoundRect(box, density * 12f, density * 12f, dash);
            float arm = Math.max(density * 8f, Math.min(density * 22f, Math.min(w, h) * 0.13f));
            canvas.drawLine(w / 2f - arm, h / 2f, w / 2f + arm, h / 2f, plus);
            canvas.drawLine(w / 2f, h / 2f - arm, w / 2f, h / 2f + arm, plus);
        }
    }

    /** 侧边小窗口列的滚动条：窗口超过 3 个时出现，按住上下拖动来滚动列表。 */
    private static class ThumbScrollBar extends View {
        interface Listener {
            void onScroll(float scrollY);
        }

        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumb = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final float density;
        private float viewH = 1f;
        private float contentH = 1f;
        private float scrollY = 0f;
        private Listener listener;

        ThumbScrollBar(Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;
            track.setColor(0x33000000);
            thumb.setColor(0xE6FFFFFF);
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(density);
            edge.setColor(0x66000000);
        }

        void setListener(Listener l) {
            listener = l;
        }

        void setMetrics(float viewH, float contentH, float scrollY) {
            this.viewH = Math.max(1f, viewH);
            this.contentH = Math.max(1f, contentH);
            this.scrollY = scrollY;
            invalidate();
        }

        private float thumbLength() {
            float len = getHeight() * viewH / contentH;
            return Math.min(getHeight(), Math.max(density * 36f, len));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float r = w / 2f;
            box.set(w * 0.3f, 0, w * 0.7f, h);
            canvas.drawRoundRect(box, r, r, track);
            float maxScroll = Math.max(1f, contentH - viewH);
            float len = thumbLength();
            float top = (scrollY / maxScroll) * (h - len);
            box.set(w * 0.12f, top, w * 0.88f, top + len);
            canvas.drawRoundRect(box, r, r, thumb);
            canvas.drawRoundRect(box, r, r, edge);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            // 只显示当前滚动到哪里，不拦截触摸：直接按住小窗口上下拖动就能滚动
            return false;
        }
    }

    private static class Slot {
        final int index;
        final int localPort;
        FrameLayout frame;
        TextView handle;
        View plus;
        TextureView view;
        TextView statusView;
        volatile Surface surface;
        volatile int surfaceW;
        volatile int surfaceH;
        volatile Session session;
        // 0=未连接 1=连接中 2=已断开/失败
        volatile int state = 0;
        volatile boolean focused = false;
        // 画面四周的黑色衬底（画面比窗口小时显示为黑边）
        View letterbox;
        // 画面在窗口里的旋转角度（0/90/180/270），由用户用按钮选择，按手机记住
        int rotation = 0;
        // 这个窗口里是否放着一台手机
        boolean active = false;
        String addr = "";
        String displayName = "";
        String serial = null;
        // 等待 Surface 就绪时的重试次数
        int retries = 0;
        // 最近一次得到的被控手机分辨率，以及当前布局所依据的分辨率
        int[] lastSize = null;
        int laidW = 0;
        int laidH = 0;
        // 手机信息（名称、电量等），由后台线程读取
        volatile String infoTitle = "";
        volatile String infoSub = "";
        volatile String infoDetail = "";
        volatile String[][] infoItems = new String[0][0];
        float[] thumbnailGesture;
        volatile long infoTime = 0;
        /** 到被控端的网络往返时间，例如 "18ms"。 */
        volatile String latency = "";
        volatile boolean infoLoading = false;
        // 状态栏摘要：运存、内存（存储）、定位等，由后台线程读取
        volatile String statRam = "";
        volatile String statStorage = "";
        volatile String statUptime = "";
        volatile String statIp = "";
        volatile String statCpu = "";
        volatile String statBattery = "";
        volatile String statLocation = "";
        volatile String statCoords = "";
        volatile long locTime = 0;
        volatile long connectStart = 0;
        // Android 版本（API 级别），0 表示还不知道；以及这台手机是否已确认不能用小窗打开应用
        volatile int sdkInt = 0;
        volatile boolean noAppWindow = false;
        int appRetries = 0;
        volatile boolean locLoading = false;
        // 应用窗口：在被控手机的虚拟屏幕上运行某个应用，作为独立的小窗口显示（不占用手机本身的屏幕）
        boolean isApp = false;
        Slot parent = null;
        String appPkg = null;
        // 小窗口列可滚动时，先压住 DOWN 事件，等判断出是点击、滚动还是拖动后再决定是否转发
        MotionEvent pendingDown = null;

        Slot(int index) {
            this.index = index;
            this.localPort = BASE_LOCAL_PORT + index;
        }
    }

    private final Slot[] slots = new Slot[SLOT_COUNT];
    private int focusIndex = 0;
    // 小窗口那一列是否在右边
    private boolean thumbOnRight = true;
    private boolean dragging = false;
    // 侧边小窗口列：当前列里的窗口、每格高度、滚动位置（超过 3 个窗口时可上下滚动）
    private final List<Slot> columnSlots = new ArrayList<>();
    private int thumbCellH = 0;
    private int thumbViewH = 0;
    private int thumbContentH = 0;
    private float thumbScrollY = 0f;
    private ThumbScrollBar thumbBar;
    private boolean autoStarted = false;
    private boolean jarReady = false;

    private LinearLayout rootView;
    private FrameLayout topPanel;
    /** 包住上半部分：屏幕偏矮时里面按设计高度排版，再整体等比缩小。 */
    private FrameLayout topWrap;
    private static final int TOP_DESIGN_DP = 160;
    private static final int BAR_GAP_DP = 4;
    private static final int BAR_HEIGHT_DP = 56;
    private static final float TOP_MIN_SCALE = 0.6f;
    /** 屏幕长宽比小于这个值算“矮屏”（小米 8 SE 是 2.08，K40S 是 2.22，S26U 是 2.17）。 */
    private static final float COMPACT_MAX_RATIO = 2.12f;
    /** 屏幕长边达到这个 dp 值时三个栏按原尺寸显示，更小的屏幕按比例缩小。调大它，栏会更小。 */
    private static final int UI_REF_DP = 900;
    private static final float UI_MIN_SCALE = 0.75f;
    /** 矮屏上三个栏的整体大小：1 是原尺寸，0.7 是缩小 30%。 */
    private static final float UI_BAR_SIZE = 0.7f;
    private FrameLayout barWrap;
    private android.widget.PopupWindow toolDrawer;
    /** 常用应用行是否被收起。 */
    private boolean appsHidden = false;
    private LinearLayout topFront;
    private FrameLayout infoCard;
    private LinearLayout infoFront;
    private LinearLayout infoBack;
    private LinearLayout infoGrid;
    private boolean infoFlipped = false;
    private final AppIconLoader iconLoader = new AppIconLoader(this);
    private String iconCheckedSerial = null;
    private LinearLayout toolBar;
    private HorizontalScrollView appsScroll;
    private int appIconPx = 0;
    private int lastInnerH = 0;

    private FrameLayout stage;
    /** 主窗口是否最大化（铺满整个屏幕）。 */
    private boolean maximized = false;
    private TextView maximizeButton;
    /** 全屏时浮在画面上的控件。 */
    private TextView fsInfo;
    private TextView fsSwitch;
    private IconButton fsExit;
    private LinearLayout fsDock;
    private LinearLayout fsKeys;
    private LinearLayout fsModes;
    private TextView fsFit;
    private TextView fsCrop;
    private TextView fsLock;
    private boolean cropFill = false;
    private android.app.Dialog managerPage;
    private boolean landscapeLocked = false;
    private final int[] systemPadding = new int[4];
    private TextView topTitle;
    private TextView topSub;
    private IconButton orientBtn;
    private IconButton modeBtn;
    private TextView pageDots;
    private LinearLayout statsRow;
    private StatIcon statBatteryIcon;
    private TextView statBatteryTv;
    private TextView statRamTv;
    private TextView statStorageTv;
    private TextView statLocTv;
    // true：点常用应用时，在独立小窗口里打开（被控手机屏幕不受影响）；false：直接在被控手机上打开
    private boolean appInWindow = false;
    private VelocityTracker thumbVelocity;
    private ValueAnimator thumbFling;
    private HorizontalScrollView toolScroll;
    private int infoCellIndex = 0;
    private LinearLayout appRow;
    private SharedPreferences prefs;

    private final Runnable statusTicker = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            if (!isFinishing()) {
                getWindow().getDecorView().postDelayed(this, 1000);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // adb 重置会结束被控端服务，已经连上的窗口需要重新连接
        AdbHelper.setResetListener(serial -> runOnUiThread(() -> {
            for (Slot slot : slots) {
                if (slot != null && slot.active && isConnected(slot) && usesAdbForward(slot)
                        && (serial == null || serial.equals(slot.serial))) {
                    reconnect(slot);
                }
            }
        }));
        AdbHelper.setStreamingCheck(serial -> {
            for (Slot slot : slots) {
                if (slot != null && slot.active && serial.equals(slot.serial) && isConnected(slot)
                        && usesAdbForward(slot)) {
                    return true;
                }
            }
            return false;
        });
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        for (int i = 0; i < SLOT_COUNT; i++) {
            slots[i] = new Slot(i);
            String saved = prefs.getString("addr" + i, "").trim();
            if (!TextUtils.isEmpty(saved)) {
                String serial = computeSerial(saved);
                if (serial != null) {
                    slots[i].addr = saved;
                    slots[i].serial = serial;
                    slots[i].displayName = prefs.getString("display_name_" + serial, "");
                    slots[i].active = true;
                    slots[i].rotation = prefs.getInt("rot_" + serial, 0);
                    slots[i].state = 1;
                    ensureInHistory(saved);
                }
            }
        }
        ensureInHistory(prefs.getString("last_addr", "").trim());
        appInWindow = prefs.getBoolean("app_in_window", false);
        focusIndex = firstActiveIndex();
        setupSystemBars();
        setContentView(buildUi());
        updateModeButton();
        refreshTopBar();
        refreshApps();
        getWindow().getDecorView().postDelayed(statusTicker, 1000);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (toolDrawer != null) toolDrawer.dismiss();
        AdbHelper.setResetListener(null);
        AdbHelper.setStreamingCheck(null);
        getWindow().getDecorView().removeCallbacks(statusTicker);
        iconLoader.shutdown();
        stopAll();
    }

    // ------------------------------------------------------------------ UI

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        rootView = root;
        root.setOrientation(LinearLayout.VERTICAL);
        // 整体背景：浅蓝渐变，卡片是半透明的白色玻璃质感
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF12241A, 0xFF0D1913}));
        root.setPadding(0, 0, 0, 0);
        // 自己处理系统栏留白：手势导航时底部只有一条很细的横条，让窗口往下多伸一点，不浪费这块空间
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int left = insets.getSystemWindowInsetLeft();
            int topInset = insets.getSystemWindowInsetTop();
            int right = insets.getSystemWindowInsetRight();
            int bottom = insets.getSystemWindowInsetBottom();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && insets.getDisplayCutout() != null) {
                left = Math.max(left, insets.getDisplayCutout().getSafeInsetLeft());
                right = Math.max(right, insets.getDisplayCutout().getSafeInsetRight());
                topInset = Math.max(topInset, insets.getDisplayCutout().getSafeInsetTop());
            }
            if (bottom > 0 && bottom <= dp(32)) {
                bottom = Math.max(0, bottom - dp(10));
            }
            // 状态栏下面的留白收窄一些
            if (topInset > dp(32)) topInset -= dp(10);
            systemPadding[0] = left;
            systemPadding[1] = topInset;
            systemPadding[2] = right;
            systemPadding[3] = bottom;
            if (!maximized) v.setPadding(left, topInset, right, bottom);
            // 进入、退出全屏时只有留白变化，需要重新排版
            v.post(this::layoutStage);
            return insets;
        });

        // 顶部三行作为一个整体翻转：正面是信息栏、工具栏和常用应用，背面是完整设备信息。
        FrameLayout top = new FrameLayout(this) {
            private float downX, downY;
            private boolean trackingSwipe;

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    downX = ev.getX();
                    downY = ev.getY();
                    // 从按键栏（或放不下的常用应用行）上开始的左右滑动，留给它们自己滚动，不翻页
                    trackingSwipe = !startsOnHorizontalScroller(ev);
                    return false;
                }
                if (ev.getActionMasked() == MotionEvent.ACTION_MOVE && trackingSwipe) {
                    float dx = ev.getX() - downX;
                    float dy = ev.getY() - downY;
                    int slop = ViewConfiguration.get(MultiActivity.this).getScaledTouchSlop();
                    if (Math.abs(dx) > slop * 1.4f && Math.abs(dx) > Math.abs(dy) * 1.25f) {
                        return true;
                    }
                }
                if (ev.getActionMasked() == MotionEvent.ACTION_CANCEL
                        || ev.getActionMasked() == MotionEvent.ACTION_UP) trackingSwipe = false;
                return false;
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                    float dx = ev.getX() - downX;
                    if (Math.abs(dx) > dp(36)) showInfoPage(dx < 0);
                    trackingSwipe = false;
                    return true;
                }
                return true;
            }
        };
        top.setClickable(true);
        topPanel = top;
        top.setPadding(0, dp(3), 0, dp(3));
        top.setBackgroundColor(Color.TRANSPARENT);
        top.setCameraDistance(dp(10000));

        LinearLayout front = new LinearLayout(this);
        topFront = front;
        front.setOrientation(LinearLayout.VERTICAL);
        top.addView(front, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 1. 主手机摘要栏。点击这里会翻转整个顶部三行，而不是只翻转这一张卡片。
        FrameLayout card = new FrameLayout(this);
        infoCard = card;
        card.setBackground(glassBg(16));
        card.setForeground(glow(16, SOFT_GLOW));
        card.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        card.setClipToOutline(true);
        card.setElevation(0);
        infoFront = new LinearLayout(this);
        infoFront.setOrientation(LinearLayout.VERTICAL);
        infoFront.setGravity(Gravity.CENTER_VERTICAL);
        infoFront.setPadding(dp(14), dp(3), dp(14), dp(3));
        topTitle = new TextView(this);
        topTitle.setTextColor(COLOR_INK);
        topTitle.setTextSize(barTextUnit(), 18);
        topTitle.setSingleLine(true);
        topTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        topTitle.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        topSub = new TextView(this);
        topSub.setTextColor(COLOR_MUTED);
        topSub.setTextSize(barTextUnit(), 12);
        topSub.setTypeface(Typeface.MONOSPACE);
        topSub.setSingleLine(true);
        topSub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        // 标题右边的两个小圆点：当前在第几页（左右滑动可以翻页）
        pageDots = new TextView(this);
        pageDots.setTextSize(barTextUnit(), 9);
        pageDots.setPadding(dp(8), 0, 0, 0);
        updatePageDots(false);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(topTitle, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        pageDots.setVisibility(View.GONE);
        IconButton appsToggle = new IconButton(this, IconButton.APPS, COLOR_FOCUS);
        appsToggle.setContentDescription("收起或展开常用应用");
        appsToggle.setOnClickListener(v -> {
            appsHidden = !appsHidden;
            layoutStage();
        });
        IconButton headSettings = new IconButton(this, IconButton.SETTINGS, COLOR_INK);
        headSettings.setContentDescription("设置");
        headSettings.setOnClickListener(v -> showMainMenu());
        for (IconButton round : new IconButton[]{appsToggle, headSettings}) {
            GradientDrawable circle = outlinedBg(COLOR_BUTTON, COLOR_LINE);
            circle.setShape(GradientDrawable.OVAL);
            round.setBackground(circle);
            pressable(round);
            LinearLayout.LayoutParams roundLp = new LinearLayout.LayoutParams(dp(36), dp(36));
            roundLp.leftMargin = dp(6);
            titleRow.addView(round, roundLp);
        }
        infoFront.addView(titleRow);
        // 没有连接手机时显示一行提示；连接后改显示带图标的统计栏
        topSub.setVisibility(View.GONE);
        infoFront.addView(topSub);
        statsRow = buildStatsRow();
        LinearLayout.LayoutParams statsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        statsLp.topMargin = dp(2);
        infoFront.addView(statsRow, statsLp);
        card.addView(infoFront, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        card.setContentDescription("向左滑动查看主手机详细信息，向右滑动返回");
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(76));
        cardLp.bottomMargin = dp(4);
        front.addView(card, cardLp);

        // 2. 实体按键栏：功能键可以左右滑动（放不下的藏在右边），设置键固定在最右侧。
        LinearLayout bar = new LinearLayout(this);
        toolBar = bar;
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), dp(3), dp(4), dp(3));
        bar.setBackground(glassBg(16));
        bar.setForeground(glow(16, SOFT_GLOW));
        bar.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        bar.setElevation(0);
        HorizontalScrollView keyScroll = new HorizontalScrollView(this);
        toolScroll = keyScroll;
        keyScroll.setHorizontalScrollBarEnabled(false);
        keyScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        keyScroll.setFillViewport(true);
        LinearLayout keyRow = new LinearLayout(this);
        keyRow.setOrientation(LinearLayout.HORIZONTAL);
        keyRow.setGravity(Gravity.CENTER_VERTICAL);
        keyRow.addView(iconButton(IconButton.BACK, v -> sendKeyToFocus(KEY_BACK)), keyLp());
        keyRow.addView(iconButton(IconButton.HOME, v -> sendKeyToFocus(KEY_HOME)), keyLp());
        keyRow.addView(iconButton(IconButton.RECENTS, v -> sendKeyToFocus(KEY_APP_SWITCH)), keyLp());
        modeBtn = iconButton(IconButton.APP_PHONE, v -> toggleAppMode());
        keyRow.addView(modeBtn, keyLp());
        IconButton toolsButton = iconButton(IconButton.TOOLS, v -> showToolDrawer());
        toolsButton.setActive(true);
        toolsButton.setBackground(outlinedBg(COLOR_BUTTON, COLOR_LINE));
        keyRow.addView(toolsButton, keyLp());
        keyScroll.addView(keyRow, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        bar.addView(keyScroll, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        buildToolDrawer();

        // 3. 常用应用
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        appsScroll = scroll;
        scroll.setHorizontalScrollBarEnabled(false);
        appRow = new LinearLayout(this);
        appRow.setOrientation(LinearLayout.HORIZONTAL);
        appRow.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(appRow, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT));
        appRow.setPadding(dp(8), 0, dp(8), 0);
        scroll.setBackground(glassBg(16));
        scroll.setForeground(glow(16, SOFT_GLOW));
        scroll.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        scroll.setClipToOutline(true);
        scroll.setElevation(0);
        front.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(84)));

        // 第二页：设备参数采用 2 列卡片网格，每项独立显示，便于快速阅读。
        infoBack = new LinearLayout(this);
        infoBack.setOrientation(LinearLayout.VERTICAL);
        infoBack.setGravity(Gravity.TOP);
        infoBack.setPadding(dp(10), dp(8), dp(10), dp(7));
        infoBack.setBackground(glassBg(16));
        infoBack.setForeground(glow(16, SOFT_GLOW));
        infoBack.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        infoBack.setElevation(0);
        infoBack.setTranslationX(0);
        infoBack.setAlpha(1f);
        infoBack.setVisibility(View.GONE);
        TextView detailTitle = new TextView(this);
        detailTitle.setText("设备参数    ·    右滑返回");
        detailTitle.setTextColor(COLOR_FOCUS);
        detailTitle.setTextSize(barTextUnit(), 13);
        detailTitle.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        detailTitle.setGravity(Gravity.CENTER_VERTICAL);
        infoBack.addView(detailTitle, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(25)));
        infoGrid = new LinearLayout(this);
        infoGrid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = dp(4);
        ScrollView infoScroll = new ScrollView(this);
        infoScroll.setVerticalScrollBarEnabled(false);
        infoScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        infoScroll.addView(infoGrid, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        infoBack.addView(infoScroll, gridLp);
        top.addView(infoBack, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        topWrap = new FrameLayout(this);
        topWrap.setClipChildren(false);
        topWrap.addView(top, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(220)));
        root.addView(topWrap, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(220)));

        // 4. 舞台
        stage = new FrameLayout(this);
        // 小窗口列滚动时，滚出舞台范围的窗口要被裁掉，所以必须裁剪子视图
        stage.setClipChildren(true);
        stage.setClipToPadding(true);
        for (int i = 0; i < SLOT_COUNT; i++) stage.addView(buildSlotView(slots[i]));
        thumbBar = new ThumbScrollBar(this);
        thumbBar.setElevation(dp(12));
        thumbBar.setVisibility(View.GONE);
        thumbBar.setListener(this::onThumbScroll);
        stage.addView(thumbBar, new FrameLayout.LayoutParams(dp(12), dp(100)));
        maximizeButton = new TextView(this);
        maximizeButton.setGravity(Gravity.CENTER);
        maximizeButton.setTextColor(Color.WHITE);
        GradientDrawable maxBg = outlinedBg(0xCC09100C, COLOR_LINE);
        maxBg.setShape(GradientDrawable.OVAL);
        maximizeButton.setBackground(maxBg);
        maximizeButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        maximizeButton.setElevation(dp(13));
        maximizeButton.setVisibility(View.GONE);
        maximizeButton.setOnClickListener(v -> setMaximized(!maximized));
        stage.addView(maximizeButton, new FrameLayout.LayoutParams(dp(44), dp(44)));
        root.addView(stage, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(300)));

        // 按键栏固定在屏幕最下方，和画面之间留一点间距，减少误触
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(BAR_HEIGHT_DP));
        barLp.topMargin = dp(BAR_GAP_DP);
        barWrap = new FrameLayout(this);
        barWrap.setClipChildren(false);
        barWrap.addView(toolBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(BAR_HEIGHT_DP)));
        root.addView(barWrap, barLp);

        buildFullscreenControls();

        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                root.post(() -> {
                    layoutStage();
                    if (!autoStarted) {
                        autoStarted = true;
                        autoStart();
                    }
                });
            }
        });
        return root;
    }

    private LinearLayout.LayoutParams weightLp(float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, weight);
        lp.setMargins(dp(3), dp(3), dp(3), dp(3));
        return lp;
    }

    /** 纯白分组卡片：靠与浅灰背景的色差分层，不加描边。 */
    private GradientDrawable glassBg(int radiusDp) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF1A211D, 0xFF1A211D});
        g.setCornerRadius(dp(radiusDp));
        g.setStroke(dp(1), COLOR_LINE);
        return g;
    }

    private void pressable(View v) {
        android.animation.StateListAnimator a = new android.animation.StateListAnimator();
        a.addState(new int[]{android.R.attr.state_pressed}, scaleTo(v, 0.94f));
        a.addState(new int[]{}, scaleTo(v, 1f));
        v.setStateListAnimator(a);
    }

    private android.animation.Animator scaleTo(View v, float scale) {
        return android.animation.ObjectAnimator.ofPropertyValuesHolder(v,
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, scale),
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, scale)).setDuration(110);
    }

    /** 工具栏按钮：平时透明，按下或处于开启状态时显示淡蓝色底。 */
    private StateListDrawable toolButtonBg(boolean active) {
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_pressed}, roundedBg(0xFF3C4A42));
        bg.addState(new int[]{}, roundedBg(active ? 0xFF242C27 : 0x00FFFFFF));
        return bg;
    }

    private void setToolActive(IconButton b, boolean active) {
        if (b == null || b.isActive() == active) return;
        b.setActive(active);
        b.setBackground(toolButtonBg(active));
    }

    private GradientDrawable roundedBg(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(16));
        return g;
    }

    private GradientDrawable outlinedBg(int color, int strokeColor) {
        GradientDrawable g = roundedBg(color);
        g.setStroke(dp(1), strokeColor);
        return g;
    }

    private LinearLayout.LayoutParams fixedKeyLp(float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48),
                LinearLayout.LayoutParams.MATCH_PARENT);
        lp.setMargins(dp(2), dp(1), dp(2), dp(2));
        return lp;
    }

    private StateListDrawable buttonBackground() {
        StateListDrawable bg = new StateListDrawable();
        GradientDrawable pressed = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF3C4A42, 0xFF3C4A42});
        pressed.setCornerRadius(dp(16));
        pressed.setStroke(dp(1), 0xFF3C4A42);
        GradientDrawable normal = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF1A211D, 0xFF1A211D});
        normal.setCornerRadius(dp(16));
        normal.setStroke(dp(1), 0xFF3C4A42);
        bg.addState(new int[]{android.R.attr.state_pressed}, pressed);
        bg.addState(new int[]{}, normal);
        return bg;
    }

    private IconButton iconButton(int type, View.OnClickListener listener) {
        IconButton b = new IconButton(this, type, COLOR_INK);
        pressable(b);
        b.setLabel(defaultLabel(type));
        b.setBackground(toolButtonBg(false));
        b.setOnClickListener(listener);
        return b;
    }

    private static String defaultLabel(int type) {
        switch (type) {
            case IconButton.BACK: return "返回";
            case IconButton.RESTORE: return "恢复";
            case IconButton.TOOLS: return "工具";
            case IconButton.HOME: return "首页";
            case IconButton.RECENTS: return "最近";
            case IconButton.VOL_UP: return "音量+";
            case IconButton.VOL_DOWN: return "音量-";
            case IconButton.ROTATE: return "旋转";
            case IconButton.SHOT: return "截图";
            case IconButton.REBOOT: return "重启";
            case IconButton.SETTINGS: return "设置";
            case IconButton.APP_PHONE: return "手机打开";
            case IconButton.APP_WINDOW: return "小窗打开";
            default: return "";
        }
    }

    private LinearLayout.LayoutParams keyLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        lp.setMargins(dp(3), dp(3), dp(3), dp(4));
        return lp;
    }

    /** “工具”抽屉：不常用的按键收在这里。 */
    private void buildToolDrawer() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(4), dp(3), dp(4), dp(3));
        row.setBackground(glassBg(20));
        row.addView(drawerButton(IconButton.VOL_UP, v -> sendKeyToFocus(24)), keyLp());
        row.addView(drawerButton(IconButton.VOL_DOWN, v -> sendKeyToFocus(25)), keyLp());
        orientBtn = drawerButton(IconButton.ROTATE, v -> rotateMainContent());
        row.addView(orientBtn, keyLp());
        row.addView(drawerButton(IconButton.SHOT, v -> screenshotFocus()), keyLp());
        row.addView(drawerButton(IconButton.REBOOT, v -> {
            toolDrawer.dismiss();
            rebootFocusDevice();
        }), keyLp());
        row.addView(drawerButton(IconButton.SETTINGS, v -> {
            toolDrawer.dismiss();
            showMainMenu();
        }), keyLp());
        toolDrawer = new android.widget.PopupWindow(row, 0, dp(64), false);
        toolDrawer.setOutsideTouchable(true);
        toolDrawer.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
    }

    private IconButton drawerButton(int type, View.OnClickListener listener) {
        return iconButton(type, listener);
    }

    private void showToolDrawer() {
        if (toolDrawer.isShowing()) {
            toolDrawer.dismiss();
            return;
        }
        int[] loc = new int[2];
        barWrap.getLocationOnScreen(loc);
        toolDrawer.setWidth(barWrap.getWidth());
        toolDrawer.showAtLocation(barWrap, Gravity.TOP | Gravity.START, loc[0], loc[1] - dp(68));
    }

    private TextView toolButton(String text, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COLOR_INK);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        tv.setGravity(Gravity.CENTER);
        tv.setElevation(dp(2));
        tv.setTranslationZ(dp(1));
        tv.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        tv.setPadding(dp(2), dp(1), dp(2), dp(3));
        StateListDrawable bg = new StateListDrawable();
        GradientDrawable pressed = new GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF3C4A42, 0xFF3C4A42});
        pressed.setCornerRadius(dp(14));
        pressed.setStroke(dp(1), 0xFF3C4A42);
        GradientDrawable normal = new GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF1A211D, 0xFF1A211D});
        normal.setCornerRadius(dp(14));
        normal.setStroke(dp(1), 0xFF3C4A42);
        bg.addState(new int[]{android.R.attr.state_pressed}, pressed);
        bg.addState(new int[]{}, normal);
        tv.setBackground(bg);
        tv.setOnClickListener(listener);
        return tv;
    }

    private View buildSlotView(final Slot slot) {
        FrameLayout frame = new FrameLayout(this);
        frame.setPadding(dp(2), dp(2), dp(2), dp(2));
        frame.setBackground(roundedBg(COLOR_THUMB));
        frame.setElevation(dp(1));
        // 圆角裁切：画面和黑边都跟着窗口的圆角走，不会从圆角里露出直角
        roundClip(frame, dp(16));
        slot.frame = frame;
        // 窗口里还没有手机时，点一下就是添加手机
        frame.setOnClickListener(v -> {
            if (!slot.active) {
                showAddDialog(slot);
            }
        });

        // 黑色衬底放在最底下：窗口大小固定，画面按手机比例缩放居中，多出来的部分就是黑边
        View letterbox = new View(this);
        letterbox.setBackgroundColor(0xFF09100C);
        slot.letterbox = letterbox;
        frame.addView(letterbox, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        TextureView sv = new TextureView(this);
        slot.view = sv;
        frame.addView(sv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 空窗口：虚线框加号，点一下添加手机
        PlusView plus = new PlusView(this);
        slot.plus = plus;
        frame.addView(plus, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 拖动条：只在主窗口上显示，用来拖动换边
        TextView handle = new TextView(this);
        handle.setText("━━");
        handle.setContentDescription("拖动换边");
        handle.setTextColor(Color.WHITE);
        handle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        handle.setGravity(Gravity.CENTER);
        handle.setVisibility(View.GONE);
        slot.handle = handle;
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(HANDLE_HEIGHT_DP));
        hlp.gravity = Gravity.TOP | Gravity.START;
        frame.addView(handle, hlp);
        handle.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;
            @Override public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = ev.getRawX(); downY = ev.getRawY();
                        dragging = true;
                        slot.frame.animate().cancel();
                        slot.frame.bringToFront();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = ev.getRawX() - downX;
                        float dy = ev.getRawY() - downY;
                        float minX = -slot.frame.getLeft();
                        float maxX = stage.getWidth() - slot.frame.getRight();
                        float minY = -slot.frame.getTop();
                        float maxY = stage.getHeight() - slot.frame.getBottom();
                        slot.frame.setTranslationX(Math.max(minX, Math.min(maxX, dx)));
                        slot.frame.setTranslationY(Math.max(minY, Math.min(maxY, dy)));
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: {
                        float dx = ev.getRawX() - downX;
                        float dy = ev.getRawY() - downY;
                        int target = ev.getActionMasked() == MotionEvent.ACTION_UP
                                ? findThumbnailAt(ev.getRawX(), ev.getRawY(), focusIndex) : -1;
                        dragging = false;
                        slot.frame.setTranslationY(0);
                        // 松手在小窗口列最上面那格的上三分之一：切换左右布局，不对换
                        boolean toSide = false;
                        if (target >= 0) {
                            int[] stageLoc = new int[2];
                            stage.getLocationOnScreen(stageLoc);
                            toSide = ev.getRawY() < stageLoc[1] + thumbCellH / 3f;
                        }
                        if (toSide) {
                            thumbOnRight = !thumbOnRight;
                            slot.frame.setTranslationX(0);
                            layoutStage();
                        } else if (target >= 0) {
                            slot.frame.animate().translationX(0).setDuration(100)
                                    .withEndAction(() -> setFocus(target)).start();
                        } else {
                            finishDrag(slot, dx);
                        }
                        return true;
                    }
                    default: return true;
                }
            }
        });

        TextView status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        status.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        // 设备名称区域只响应长按，避免单击与窗口正常操控产生冲突。
        status.setClickable(false);
        status.setFocusable(false);
        status.setLongClickable(true);
        status.setOnLongClickListener(v -> { showSlotMenu(slot); return true; });
        status.setContentDescription("长按打开设备管理菜单");
        status.setSingleLine(true);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        // 半透明浅色底，减少对主窗口画面和系统通知的遮挡。
        status.setBackground(roundedBg(0xCC09100C));
        status.setPadding(dp(8), 0, dp(8), 0);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setElevation(dp(1));
        slot.statusView = status;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        frame.addView(status, lp);

        sv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
                Surface sf = new Surface(st);
                slot.surface = sf;
                slot.surfaceW = width;
                slot.surfaceH = height;
                final Session s = slot.session;
                if (s != null) {
                    s.setParms(sf, width, height);
                    // resume() 会请求关键帧，放到后台线程，避免在主线程写 socket
                    new Thread(s::resume).start();
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
                slot.surfaceW = width;
                slot.surfaceH = height;
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                slot.surface = null;
                Session s = slot.session;
                if (s != null) {
                    s.pause();
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
                // 每一帧都会回调，不需要处理
            }
        });

        // 主窗口触摸直接控制手机；小窗口支持“点按操作、拖入主窗口切换”。
        View.OnTouchListener touch = (v, event) -> {
            if (!slot.focused) return handleThumbnailTouch(slot, v, event);
            if (!slot.active) return false;
            if (v != slot.view) return false;
            return forwardTouchToPhone(slot, v, event);
        };
        sv.setOnTouchListener(touch);
        frame.setOnTouchListener(touch);
        plus.setOnTouchListener((v, event) -> {
            if (slot.focused) return false;
            return handleThumbnailTouch(slot, v, event);
        });
        return frame;
    }

    private boolean enteringMainArea(float rawX, float rawY) {
        FrameLayout mainFrame = slots[focusIndex].frame;
        int[] loc = new int[2];
        mainFrame.getLocationOnScreen(loc);
        return rawX >= loc[0] && rawX <= loc[0] + mainFrame.getWidth()
                && rawY >= loc[1] && rawY <= loc[1] + mainFrame.getHeight();
    }

    private void discardPendingDown(Slot slot) {
        if (slot.pendingDown != null) {
            slot.pendingDown.recycle();
            slot.pendingDown = null;
        }
    }

    private void finishThumbGesture(Slot slot) {
        slot.thumbnailGesture = null;
        discardPendingDown(slot);
        if (thumbVelocity != null) {
            thumbVelocity.recycle();
            thumbVelocity = null;
        }
    }

    /**
     * 小窗口的触摸手势：
     *  - 小窗口列里的窗口超过 3 个时：按住任意一个小窗口上下拖动，就能滚动查看被隐藏的窗口，松手带惯性；
     *  - 点一下：转发给对应的手机；横向滑动：转发给对应的手机；
     *  - 拖进主窗口区域再松手：和主窗口交换。
     * 手势 gesture = {按下 X, 按下 Y, 模式, 按下时的滚动位置, 是否已把 DOWN 发给手机}，
     * 模式 0 = 还没判断出来，1 = 拖入主窗口，2 = 滚动小窗口列，3 = 转发给手机。
     */
    private boolean handleThumbnailTouch(Slot slot, View source, MotionEvent event) {
        final int action = event.getActionMasked();
        final float rawX = event.getRawX();
        final float rawY = event.getRawY();
        final float slop = ViewConfiguration.get(this).getScaledTouchSlop() * 1.35f;
        final boolean scrollable = thumbContentH > thumbViewH + 1 && columnSlots.contains(slot);

        if (action == MotionEvent.ACTION_DOWN) {
            stopThumbFling();
            discardPendingDown(slot);
            slot.thumbnailGesture = new float[]{rawX, rawY, 0f, thumbScrollY, 0f};
            if (thumbVelocity != null) thumbVelocity.recycle();
            thumbVelocity = VelocityTracker.obtain();
            thumbVelocity.addMovement(event);
            if (scrollable) {
                // 列可以滚动：先不转发，等判断出是点击、滚动还是别的手势后再决定
                slot.pendingDown = MotionEvent.obtain(event);
            } else if (slot.active) {
                forwardTouchToPhone(slot, source, event);
                slot.thumbnailGesture[4] = 1f;
            }
            return true;
        }

        float[] gesture = slot.thumbnailGesture;
        if (gesture == null) return true;
        if (thumbVelocity != null) thumbVelocity.addMovement(event);
        float dx = rawX - gesture[0];
        float dy = rawY - gesture[1];
        int mode = (int) gesture[2];
        boolean movedEnough = Math.abs(dx) > slop || Math.abs(dy) > slop;

        if (action == MotionEvent.ACTION_MOVE && movedEnough) {
            if (mode == 0 && scrollable && Math.abs(dy) > Math.abs(dx)) {
                mode = 2;
                discardPendingDown(slot);
            } else if ((mode == 0 || mode == 3) && enteringMainArea(rawX, rawY)) {
                mode = 1;
                if (gesture[4] == 1f && slot.active) {
                    MotionEvent cancel = MotionEvent.obtain(event);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    forwardTouchToPhone(slot, source, cancel);
                    cancel.recycle();
                    gesture[4] = 0f;
                }
                discardPendingDown(slot);
                slot.frame.animate().cancel();
                slot.frame.bringToFront();
                slot.frame.setElevation(dp(16));
                slot.frame.animate().scaleX(1.05f).scaleY(1.05f).alpha(0.94f).setDuration(150).start();
            } else if (mode == 0) {
                mode = 3;
                if (slot.pendingDown != null && slot.active) {
                    forwardTouchToPhone(slot, source, slot.pendingDown);
                    gesture[4] = 1f;
                }
                discardPendingDown(slot);
            }
            gesture[2] = mode;
        }

        if (mode == 1) {
            if (action == MotionEvent.ACTION_MOVE) {
                slot.frame.setTranslationX(dx);
                slot.frame.setTranslationY(dy);
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                FrameLayout mainFrame = slots[focusIndex].frame;
                int[] loc = new int[2];
                mainFrame.getLocationOnScreen(loc);
                boolean droppedOnMain = action == MotionEvent.ACTION_UP
                        && rawX >= loc[0] && rawX <= loc[0] + mainFrame.getWidth()
                        && rawY >= loc[1] && rawY <= loc[1] + mainFrame.getHeight();
                finishThumbGesture(slot);
                slot.frame.animate().cancel();
                slot.frame.setScaleX(1f);
                slot.frame.setScaleY(1f);
                slot.frame.setAlpha(1f);
                slot.frame.setElevation(dp(1));
                if (droppedOnMain) {
                    slot.frame.animate().translationX(0).translationY(0).setDuration(100)
                            .withEndAction(() -> setFocus(slot.index)).start();
                } else {
                    slot.frame.animate().translationX(0).translationY(0).setDuration(180).start();
                }
            }
            return true;
        }

        if (mode == 2) {
            if (action == MotionEvent.ACTION_MOVE) {
                onThumbScroll(gesture[3] - dy);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                float vy = 0f;
                if (thumbVelocity != null) {
                    thumbVelocity.computeCurrentVelocity(1000);
                    vy = thumbVelocity.getYVelocity();
                }
                finishThumbGesture(slot);
                if (action == MotionEvent.ACTION_UP) flingThumbs(-vy);
            }
            return true;
        }

        // 模式 0 / 3：还没判断出来，或已确定要转发给手机
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            boolean handled = true;
            if (slot.active) {
                if (gesture[4] != 1f && slot.pendingDown != null) {
                    // 点一下：先补发 DOWN，再发 UP，手机上就是一次完整的点击
                    forwardTouchToPhone(slot, source, slot.pendingDown);
                    gesture[4] = 1f;
                }
                if (gesture[4] == 1f) handled = forwardTouchToPhone(slot, source, event);
            }
            boolean tapOnEmpty = !slot.active && action == MotionEvent.ACTION_UP && mode == 0;
            finishThumbGesture(slot);
            if (tapOnEmpty) showAddDialog(slot);
            return handled;
        }
        if (mode == 3 || !scrollable) {
            return slot.active ? forwardTouchToPhone(slot, source, event) : true;
        }
        return true;
    }

    /** 将控制器坐标按窗口旋转角度反变换后，交给 Scrcpy Session。 */
    private boolean forwardTouchToPhone(Slot slot, View v, MotionEvent event) {
        Session session = slot.session;
        if (session == null) return false;
        if (deviceSetting(slot.addr, 3) == 1) return true; // 仅观看
        session.fillScreen = maximized && cropFill && slot.focused;
        boolean controllerLandscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        int rot = slot.rotation;
        if (rot == 0) {
            return session.touchevent(event, controllerLandscape, v.getWidth(), v.getHeight());
        }
        int w = v.getWidth();
        int h = v.getHeight();
        boolean odd = (rot % 180) != 0;
        int vw = odd ? h : w;
        int vh = odd ? w : h;
        Matrix inv = new Matrix();
        inv.postTranslate(-w / 2f, -h / 2f);
        inv.postRotate(-rot);
        inv.postTranslate(vw / 2f, vh / 2f);
        MotionEvent copy = MotionEvent.obtain(event);
        copy.transform(inv);
        boolean handled = session.touchevent(copy, controllerLandscape, vw, vh);
        copy.recycle();
        return handled;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /**
     * 把本应用最近的运行日志（含被控端程序传回来的信息）复制到剪贴板，
     * 在主控手机上出现连接、黑屏等问题时，不用接电脑也能把日志发给我。
     */
    private void copyRuntimeLog() {
        toast("正在整理运行日志…");
        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            sb.append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                    .append("  Android ").append(Build.VERSION.RELEASE)
                    .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
            for (Slot slot : slots) {
                if (slot.active) {
                    sb.append("窗口").append(slot.index + 1).append(": ").append(slot.addr)
                            .append(slot.isApp ? " [应用 " + slot.appPkg + "]" : "")
                            .append(" state=").append(slot.state)
                            .append(" android=").append(slot.sdkInt).append('\n');
                }
            }
            sb.append("----\n");
            int lines = 0;
            Process p = null;
            try {
                p = Runtime.getRuntime().exec(new String[]{"logcat", "-d", "-t", "4000"});
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        boolean wanted = line.contains("Scrcpy") || line.contains("AndroidRuntime")
                                || line.contains("System.err") || line.contains("MediaCodec")
                                || line.contains("ACodec") || line.contains("CCodec");
                        if (wanted && !line.contains("avc:")) {
                            sb.append(line).append('\n');
                            lines++;
                        }
                    }
                }
            } catch (Exception e) {
                sb.append("读取日志失败: ").append(e).append('\n');
            } finally {
                if (p != null) p.destroy();
            }
            String text = sb.length() > 70000 ? sb.substring(sb.length() - 70000) : sb.toString();
            final int count = lines;
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("OneStep log", text));
                    toast("运行日志已复制（" + count + " 行），可以直接粘贴发送");
                } else {
                    toast("无法访问剪贴板");
                }
            });
        }, "copy-log").start();
    }

    private void toast(String msg) {
        if (managerPage != null && managerPage.isShowing()) {
            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        Sonner.show(this, msg);
    }

    // ------------------------------------------------------------ 焦点和布局

    private int firstActiveIndex() {
        for (Slot slot : slots) {
            if (slot.active) {
                return slot.index;
            }
        }
        return 0;
    }

    private void setFocus(int index) {
        if (index < 0 || index >= SLOT_COUNT || index == focusIndex) {
            return;
        }
        focusIndex = index;
        resetInfoCardFace();
        layoutStage();
        refreshTopBar();
        refreshApps();
    }

    /** 返回手指松开位置命中的小窗口编号；空窗口也参与命中。 */
    private int findThumbnailAt(float rawX, float rawY, int excludeIndex) {
        for (Slot candidate : slots) {
            if (candidate.index == excludeIndex || candidate.frame == null
                    || candidate.frame.getVisibility() != View.VISIBLE) continue;
            int[] loc = new int[2];
            candidate.frame.getLocationOnScreen(loc);
            if (rawX >= loc[0] && rawX <= loc[0] + candidate.frame.getWidth()
                    && rawY >= loc[1] && rawY <= loc[1] + candidate.frame.getHeight()) {
                return candidate.index;
            }
        }
        return -1;
    }

    /** 拖动结束：拖过阈值且方向朝着小窗口那一侧就换边，否则弹回原位。 */
    private void finishDrag(Slot slot, float dx) {
        float threshold = stage.getWidth() * DRAG_SWAP_RATIO;
        boolean swap = (thumbOnRight && dx > threshold) || (!thumbOnRight && dx < -threshold);
        if (swap) {
            thumbOnRight = !thumbOnRight;
            layoutStage();
        } else {
            slot.frame.animate().translationX(0).translationY(0).setDuration(150).start();
        }
    }

    /** 被控手机当前的屏幕分辨率（方向已经考虑旋转）；还没连上时用占位值。 */
    private int[] remoteSize(Slot slot) {
        Session s = slot.session;
        if (s != null) {
            int[] r = s.getOrientedRemoteSize(false);
            if (r[0] > 0 && r[1] > 0) {
                slot.lastSize = r;
                return r;
            }
        }
        return slot.lastSize != null ? slot.lastSize : DEFAULT_REMOTE_SIZE;
    }

    /**
     * 计算画面矩阵。TextureView 默认会把画面拉伸铺满整个 View（w×h），
     * 所以先还原成手机屏幕的比例（vw×vh），再旋转 rot 度，最后等比缩放到刚好放进 w×h 里并居中。
     */
    private Matrix videoMatrix(int w, int h, int rot, int vw, int vh, boolean fill) {
        boolean odd = (rot % 180) != 0;
        float dw = odd ? vh : vw;
        float dh = odd ? vw : vh;
        float scale = fill ? Math.max(w / dw, h / dh) : Math.min(w / dw, h / dh);
        Matrix m = new Matrix();
        m.postTranslate(-w / 2f, -h / 2f);
        m.postScale(vw / (float) w, vh / (float) h);
        m.postRotate(rot);
        m.postScale(scale, scale);
        m.postTranslate(w / 2f, h / 2f);
        return m;
    }

    /**
     * 让界面延伸到状态栏和导航栏后面（沉浸式），背景渐变铺满整个屏幕。
     * Android 15 以下系统默认会把状态栏涂成主题色、导航栏涂成黑色，看起来像被截掉一块，所以要自己处理。
     */
    @SuppressWarnings("deprecation")
    private void setupSystemBars() {
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // 刘海屏：画面延伸到刘海所在的区域
            window.getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setNavigationBarContrastEnforced(false);
            window.setStatusBarContrastEnforced(false);
        }
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        window.getDecorView().setSystemUiVisibility(flags);
    }

    private int innerHeight() {
        return rootView.getHeight() - rootView.getPaddingTop() - rootView.getPaddingBottom();
    }

    private void setHeight(View v, int h) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null && lp.height != h) {
            lp.height = h;
            v.setLayoutParams(lp);
        }
    }

    /**
     * OneStep 布局：1 个主窗口 + 一列 3 个小窗口（左边或右边），紧密排列、不留空隙。
     *
     * 思路：先由主窗口、小窗口的宽高比和屏幕宽度，算出"整块舞台"能有多高（Hc），
     * 小窗口列 3 个格子各占 Hc/3，所以列的总高度正好等于主窗口高度；
     * 屏幕上剩下的高度全部给上半部分的三行，所以底部不会留白，上半部分的三行也会自动变高。
     * 如果屏幕太矮（比如横屏），则舞台高度受限，左右两边会留一点黑边，整块居中。
     */
    private void layoutStage() {
        if (dragging || rootView == null) {
            return;
        }
        // 最大化时不给状态栏、摄像头区域留白
        if (maximized && slots[focusIndex].active) {
            rootView.setPadding(0, 0, 0, 0);
        } else {
            rootView.setPadding(systemPadding[0], systemPadding[1], systemPadding[2], systemPadding[3]);
        }
        int rw = rootView.getWidth() - rootView.getPaddingLeft() - rootView.getPaddingRight();
        int rh = innerHeight();
        if (rw <= 0 || rh <= 0) {
            return;
        }
        lastInnerH = rh;

        Slot focus = slots[focusIndex];
        // 主窗口里的手机被移除后，自动回到原来的布局
        if (maximized && !focus.active) {
            maximized = false;
            if (landscapeLocked) setLandscapeLocked(false);
            applySystemBars();
        }
        boolean compact = isCompact();
        float ui = uiScale();
        int barH = scaleToolBar(rw, ui);
        topWrap.setVisibility(maximized ? View.GONE : View.VISIBLE);
        barWrap.setVisibility(maximized ? View.GONE : View.VISIBLE);
        if (toolDrawer != null && maximized) toolDrawer.dismiss();
        updateFullscreenControls(focus);
        if (maximized) {
            layoutMaximized(focus, rw, rh);
            return;
        }
        // 底部按键栏占用的高度
        rh -= barH + dp(BAR_GAP_DP);
        int handleH = dp(HANDLE_HEIGHT_DP);
        int overhead = dp(12); // 上下内边距 8dp + 行间距 8dp

        // ---- 布局 A：窗口严格按手机竖屏比例排，整块左右居中（K40S、S26U 这类又高又窄的屏幕）
        int padFA = dp(2);
        int padTA = dp(1);
        int gapA = 0; // 两个窗口只靠各自的边框内边距分开
        float fA = rw > rh ? 0.62f : 1f;
        int minTopA;
        int hcA;
        if (compact) {
            // 矮屏：两个栏用缩小后的高度，舞台占用剩下的全部高度
            minTopA = Math.round(dp(TOP_DESIGN_DP) * ui);
            hcA = rh - minTopA;
        } else {
            // 上面两行按原尺寸显示；屏幕较矮时最多占 20% 高度，整体缩小
            minTopA = Math.max(Math.round(dp(TOP_DESIGN_DP) * TOP_MIN_SCALE),
                    Math.min(dp(TOP_DESIGN_DP), Math.round(rh * 0.2f)));
            double aCoef = CELL_ASPECT + CELL_ASPECT / 3.0;
            double bCoef = -CELL_ASPECT * (handleH + 2 * padFA) + 2 * padFA + gapA
                    - CELL_ASPECT * 2 * padTA + 2 * padTA;
            // 名称栏单独占高度（主窗口 24dp，小窗口 20dp），画面区域仍保持 20:9
            bCoef -= CELL_ASPECT * (dp(24) + dp(20));
            hcA = Math.min((int) Math.floor((rw - bCoef) / aCoef), rh - minTopA);
        }
        hcA = Math.max(dp(180), (hcA / 3) * 3);
        int mainWA = (int) Math.round(CELL_ASPECT * (hcA - handleH - 2 * padFA) + 2 * padFA);
        int colWA = (int) Math.round(CELL_ASPECT * (hcA / 3.0 - 2 * padTA) + 2 * padTA);
        // 横屏用布局 B；竖屏时窗口左右铺满，和上下栏等宽
        boolean portrait = rw <= rh;
        boolean ratioLayout = portrait;

        int cardMin;
        int appsMin;
        int minTop;
        int top;
        int hc;
        int mainCellW;
        int colW;
        int mx;
        int tx;
        if (ratioLayout) {
            cardMin = dp(56);
            appsMin = dp(60);
            minTop = minTopA;
            hc = hcA;
            top = Math.max(minTop, rh - hc);
            mainCellW = mainWA;
            colW = colWA;
            // 矮屏，或本来就几乎铺满：按比例分配左右两列，合起来等于屏幕宽度；否则居中
            if (compact || mainWA + gapA + colWA >= rw * 0.9f) {
                mainCellW = Math.round((rw - gapA) * (mainWA / (float) (mainWA + colWA)));
                colW = rw - gapA - mainCellW;
            }
            int x0 = Math.max(0, (rw - mainCellW - gapA - colW) / 2);
            if (thumbOnRight) {
                mx = x0;
                tx = x0 + mainCellW + gapA;
            } else {
                tx = x0;
                mx = x0 + colW + gapA;
            }
        } else {
            // ---- 布局 B：窗口横向铺满整个屏幕宽度，手机画面在窗口里按比例缩放，多出来的部分是黑边
            float heightScale = Math.max(0.74f, Math.min(1f, rh / (float) dp(840)));
            float f = (rw > rh ? 0.62f : 1f) * heightScale;
            cardMin = dp(Math.round(TOP_CARD_MIN_DP * f));
            appsMin = dp(Math.round(TOP_APPS_MIN_DP * f));
            minTop = cardMin + appsMin + overhead;
            int margin = dp(8); // 和上半部分卡片的左右边距一致
            int gap = dp(4);
            // 上半部分占屏幕高度的约 20%（不少于最小高度），舞台占剩下的全部高度，底部不留白
            top = Math.max(minTop, Math.round(rh * 0.20f));
            top = Math.min(top, Math.max(minTop, rh - dp(200)));
            hc = Math.max(dp(180), ((rh - top) / 3) * 3); // 3 个小窗口正好均分
            top = Math.max(minTop, rh - hc);
            // 小窗口列的宽度让每个小格子的宽高比接近手机竖屏，剩下的宽度全部给主窗口
            int cellForWidth = hc / 3;
            int availW = rw - 2 * margin - gap;
            colW = Math.round(cellForWidth * 0.55f);
            colW = Math.max(Math.round(availW * 0.20f), Math.min(Math.round(availW * 0.34f), colW));
            mainCellW = availW - colW;
            if (thumbOnRight) {
                mx = margin;
                tx = margin + mainCellW + gap;
            } else {
                tx = margin;
                mx = margin + colW + gap;
            }
        }

        // 上半部分放不下时按比例缩小：先按更大的尺寸排版，再缩到实际大小，左右仍与屏幕同宽
        float scale = 1f;
        if (compact) {
            scale = Math.min(ui, top / (float) dp(TOP_DESIGN_DP));
        } else if (ratioLayout) {
            scale = Math.max(TOP_MIN_SCALE, Math.min(1f, top / (float) dp(TOP_DESIGN_DP)));
        }
        int designH = Math.round(top / scale);
        // 上半部分两行：在最小高度的基础上，按比例分配多出来的高度
        int rowsTotal = designH - overhead;
        int extra = rowsTotal - (cardMin + appsMin);
        int cardH = rowsTotal / 2;
        int appsH = rowsTotal - cardH;
        if (appsHidden) {
            int freed = Math.round(appsH * scale);
            top -= freed;
            designH -= appsH;
            hc += freed / 3 * 3;
            appsH = 0;
        }
        appsScroll.setVisibility(appsHidden ? View.GONE : View.VISIBLE);
        FrameLayout.LayoutParams panelLp = (FrameLayout.LayoutParams) topPanel.getLayoutParams();
        int designW = Math.round(rw / scale);
        if (panelLp.width != designW) {
            panelLp.width = designW;
            topPanel.setLayoutParams(panelLp);
        }
        topPanel.setPivotX(0);
        topPanel.setPivotY(0);
        topPanel.setScaleX(scale);
        topPanel.setScaleY(scale);
        setHeight(topWrap, top);
        setHeight(topPanel, designH);
        setHeight(infoCard, cardH);
        setHeight(appsScroll, appsH);
        setHeight(stage, hc);

        int newIcon = Math.max(dp(30), Math.min(dp(40), appsH - dp(24)));
        if (!appsHidden && newIcon != appIconPx) {
            appIconPx = newIcon;
            refreshApps();
        }

        int cellH = hc / 3;
        place(focus, mx, 0, mainCellW, hc, true);

        // 侧边小窗口列：先放已经连接的手机，再放空窗口（点"+"添加）。
        // 一屏固定显示 3 个格子；超过 3 个时，用旁边的滚动条上下滚动，还能继续添加。
        columnSlots.clear();
        for (Slot other : slots) {
            if (other != focus && other.active && !other.isApp) columnSlots.add(other);
        }
        for (Slot other : slots) {
            if (other != focus && other.active && other.isApp) columnSlots.add(other);
        }
        int wanted = Math.max(3, columnSlots.size() + 1);
        for (Slot other : slots) {
            if (columnSlots.size() >= wanted) break;
            if (other != focus && !other.active) columnSlots.add(other);
        }
        thumbCellH = cellH;
        thumbViewH = hc;
        thumbContentH = columnSlots.size() * cellH;
        float maxScroll = Math.max(0, thumbContentH - thumbViewH);
        thumbScrollY = Math.max(0f, Math.min(maxScroll, thumbScrollY));
        int k = 0;
        for (Slot other : columnSlots) {
            place(other, tx, k * cellH - Math.round(thumbScrollY), colW, cellH, false);
            k++;
        }
        for (Slot other : slots) {
            if (other != focus && !columnSlots.contains(other)) {
                other.frame.setVisibility(View.GONE);
                other.focused = false;
            }
        }
        updateThumbBar(tx, colW, hc);
        // 最大化按钮放在主窗口右上角（拖动条和名称栏这两行，不挡画面）
        updateMaximizeButton(focus, mx + mainCellW - dp(42), dp(4));

        // Android 10+ may interpret a horizontal swipe starting at the screen
        // edge as the system Back gesture before the remote device receives it.
        // Exclude the focused window from that gesture so edge swipes are sent
        // to the connected phone instead. Android still limits exclusions to
        // the system-defined edge area and maximum height.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            focus.frame.setSystemGestureExclusionRects(Collections.singletonList(
                    new Rect(0, 0, mainCellW, hc)));
            for (Slot slot : slots) {
                if (slot != focus) {
                    slot.frame.setSystemGestureExclusionRects(Collections.emptyList());
                }
            }
        }
    }

    /** 最大化：主窗口占满屏幕，其他窗口和顶部三行暂时隐藏（连接不断开）。 */
    private void layoutMaximized(Slot focus, int rw, int rh) {
        int stageH = rh;
        setHeight(stage, stageH);
        for (Slot other : slots) {
            if (other != focus) {
                other.frame.setVisibility(View.GONE);
                other.focused = false;
            }
        }
        thumbBar.setVisibility(View.GONE);
        place(focus, 0, 0, rw, stageH, true);
        maximizeButton.setVisibility(View.GONE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            focus.frame.setSystemGestureExclusionRects(Collections.singletonList(
                    new Rect(0, 0, rw, stageH)));
        }
    }

    private void updateMaximizeButton(Slot focus, int x, int y) {
        maximizeButton.setVisibility(focus.active ? View.VISIBLE : View.GONE);
        maximizeButton.setText("⤢");
        maximizeButton.setContentDescription("窗口最大化");
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(36), dp(36));
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = x;
        lp.topMargin = y;
        maximizeButton.setLayoutParams(lp);
    }

    /** 是否是矮屏。按物理分辨率判断，和状态栏、导航栏无关。 */
    private boolean isCompact() {
        android.util.DisplayMetrics m = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(m);
        int longSide = Math.max(m.widthPixels, m.heightPixels);
        int shortSide = Math.min(m.widthPixels, m.heightPixels);
        return longSide < shortSide * COMPACT_MAX_RATIO;
    }

    /** 矮屏上的文字不跟随系统字号，避免撑破缩小后的栏。 */
    private int barTextUnit() {
        return isCompact() ? TypedValue.COMPLEX_UNIT_DIP : TypedValue.COMPLEX_UNIT_SP;
    }

    /** 三个栏共用的缩放系数，按整个屏幕的长边计算（和状态栏、是否最大化无关）。 */
    private float uiScale() {
        if (!isCompact()) return 1f;
        int longSide = Math.max(rootView.getWidth(), rootView.getHeight());
        return UI_BAR_SIZE * Math.max(UI_MIN_SCALE, Math.min(1f, longSide / (float) dp(UI_REF_DP)));
    }

    /** 把按键栏整体按比例缩放，返回缩放后实际占用的高度。 */
    private int scaleToolBar(int width, float ui) {
        int height = Math.round(dp(BAR_HEIGHT_DP) * ui);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) toolBar.getLayoutParams();
        int designW = Math.round(width / ui);
        if (lp.width != designW) {
            lp.width = designW;
            toolBar.setLayoutParams(lp);
        }
        toolBar.setPivotX(0);
        toolBar.setPivotY(0);
        toolBar.setScaleX(ui);
        toolBar.setScaleY(ui);
        setHeight(barWrap, height);
        return height;
    }

    private void setMaximized(boolean value) {
        maximized = value;
        if (!value && landscapeLocked) setLandscapeLocked(false);
        applySystemBars();
        layoutStage();
    }

    /** 最大化时隐藏状态栏和导航栏（从屏幕边缘滑动可临时呼出）。 */
    private void applySystemBars() {
        View decor = getWindow().getDecorView();
        int hide = View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        int flags = decor.getSystemUiVisibility();
        decor.setSystemUiVisibility(maximized ? flags | hide : flags & ~hide);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 弹窗关闭后系统栏可能重新出现，再隐藏一次
        if (hasFocus && maximized) applySystemBars();
    }

    @Override
    public void onBackPressed() {
        if (maximized) {
            setMaximized(false);
            return;
        }
        super.onBackPressed();
    }

    private void stopThumbFling() {
        if (thumbFling != null) {
            thumbFling.cancel();
            thumbFling = null;
        }
    }

    private void animateThumbScrollTo(float target, long duration) {
        stopThumbFling();
        float max = Math.max(0, thumbContentH - thumbViewH);
        final float to = Math.max(0f, Math.min(max, target));
        final float from = thumbScrollY;
        if (Math.abs(to - from) < dp(4)) {
            onThumbScroll(to);
            return;
        }
        thumbFling = ValueAnimator.ofFloat(from, to);
        thumbFling.setDuration(duration);
        thumbFling.setInterpolator(new DecelerateInterpolator(1.6f));
        thumbFling.addUpdateListener(a -> onThumbScroll((Float) a.getAnimatedValue()));
        thumbFling.start();
    }

    /** 松手后的惯性滑行。 */
    private void flingThumbs(float velocityY) {
        if (Math.abs(velocityY) < ViewConfiguration.get(this).getScaledMinimumFlingVelocity()) return;
        animateThumbScrollTo(thumbScrollY + velocityY * 0.25f, 420);
    }

    /** 滚动小窗口列，让指定的窗口出现在可见区域中间。 */
    private void scrollColumnTo(Slot slot) {
        int k = columnSlots.indexOf(slot);
        if (k < 0 || thumbContentH <= thumbViewH) return;
        animateThumbScrollTo(k * thumbCellH - (thumbViewH - thumbCellH) / 2f, 350);
    }

    /** 滚动条在小窗口列最外侧的边上，只有窗口超过 3 个时才显示。 */
    private void updateThumbBar(int tx, int colW, int hc) {
        boolean needed = thumbContentH > thumbViewH + 1;
        thumbBar.setVisibility(needed ? View.VISIBLE : View.GONE);
        if (!needed) return;
        int barW = dp(6);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(barW, hc);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = thumbOnRight ? tx + colW - barW - dp(3) : tx + dp(3);
        lp.topMargin = 0;
        thumbBar.setLayoutParams(lp);
        thumbBar.setMetrics(thumbViewH, thumbContentH, thumbScrollY);
    }

    /** 拖动滚动条：只移动小窗口列里窗口的位置，不重新计算整个布局，所以很流畅。 */
    private void onThumbScroll(float scrollY) {
        float max = Math.max(0, thumbContentH - thumbViewH);
        thumbScrollY = Math.max(0f, Math.min(max, scrollY));
        int k = 0;
        for (Slot other : columnSlots) {
            ViewGroup.LayoutParams raw = other.frame.getLayoutParams();
            if (raw instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
                lp.topMargin = k * thumbCellH - Math.round(thumbScrollY);
                other.frame.setLayoutParams(lp);
            }
            k++;
        }
        thumbBar.setMetrics(thumbViewH, thumbContentH, thumbScrollY);
    }

    /**
     * 摆放一个窗口。窗口（边框）的大小就是格子的大小，固定不变；
     * 手机画面按它自己的宽高比缩放（不变形）、按用户选的角度旋转后居中，多出来的部分是黑边。
     */
    private void place(Slot slot, int cx, int cy, int cw, int ch, boolean focused) {
        int pad = maximized ? 0 : focused ? dp(2) : dp(1);
        int handleH = focused && !maximized ? dp(HANDLE_HEIGHT_DP) : 0;

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(cw, ch);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = cx;
        lp.topMargin = cy;
        slot.frame.setLayoutParams(lp);
        slot.frame.setPadding(pad, pad, pad, pad);
        slot.frame.setTranslationX(0);
        slot.frame.setVisibility(View.VISIBLE);

        // 窗口内部（去掉边框和拖动条）可用的区域，画面在里面缩放居中
        int availW = Math.max(1, cw - 2 * pad);
        int availH = Math.max(1, ch - 2 * pad - handleH);
        int[] r = remoteSize(slot);

        // 设备名称单独占一行，不盖在手机画面上
        int labelH = slot.active && !maximized ? dp(focused ? 24 : 20) : 0;
        availH = Math.max(1, availH - labelH);

        FrameLayout.LayoutParams lblp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        lblp.topMargin = handleH;
        slot.letterbox.setLayoutParams(lblp);

        // TextureView 铺满窗口内部，画面的缩放、居中、旋转全部由矩阵完成
        FrameLayout.LayoutParams svlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        svlp.topMargin = handleH + labelH;
        slot.view.setLayoutParams(svlp);
        slot.view.setTransform(videoMatrix(availW, availH, slot.rotation, r[0], r[1],
                maximized && focused && cropFill));

        FrameLayout.LayoutParams pllp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        pllp.topMargin = handleH;
        slot.plus.setLayoutParams(pllp);
        FrameLayout.LayoutParams stlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, labelH);
        stlp.gravity = Gravity.TOP | Gravity.START;
        stlp.topMargin = handleH;
        slot.statusView.setLayoutParams(stlp);

        slot.letterbox.setVisibility(slot.active ? View.VISIBLE : View.GONE);
        slot.view.setVisibility(slot.active ? View.VISIBLE : View.GONE);
        slot.plus.setVisibility(slot.active ? View.GONE : View.VISIBLE);
        slot.statusView.setVisibility(slot.active && !maximized ? View.VISIBLE : View.GONE);
        slot.handle.setVisibility(focused && !maximized ? View.VISIBLE : View.GONE);

        slot.focused = focused;
        slot.laidW = r[0];
        slot.laidH = r[1];
        slot.frame.setBackground(roundedBg(focused ? COLOR_FOCUS : COLOR_THUMB));
        slot.frame.setElevation(dp(focused ? 2 : 1));
        slot.frame.setClipToOutline(!maximized);
        if (maximized) slot.frame.setBackgroundColor(Color.BLACK);
        slot.frame.setForeground(focused && !maximized ? glow(16) : null);
        slot.statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, focused ? 12 : 10);
    }

    // ------------------------------------------------------------ 顶部信息和应用

    /** 窗口标题优先使用用户自定义名称，其次使用设备型号；型号尚未读取时暂用窗口编号。 */
    /** 信息栏、常用应用等"属于手机"的内容：应用窗口显示它所属手机的信息。 */
    private Slot infoSlot(Slot f) {
        return f.isApp && f.parent != null ? f.parent : f;
    }

    private String slotTitle(Slot slot) {
        if (slot.isApp) {
            String phone = slot.parent != null ? slotTitle(slot.parent) : "";
            return labelFor(slot.appPkg) + (phone.isEmpty() ? "" : " · " + phone);
        }
        if (!TextUtils.isEmpty(slot.displayName)) return slot.displayName;
        if (!TextUtils.isEmpty(slot.infoTitle)) return slot.infoTitle;
        return "手机" + (slot.index + 1);
    }

    private void refreshStatus() {
        boolean sizeChanged = false;
        for (Slot slot : slots) {
            if (!slot.active) {
                continue;
            }
            if (slot.state == 1 && !isConnected(slot) && slot.connectStart > 0
                    && SystemClock.elapsedRealtime() - slot.connectStart > CONNECT_TIMEOUT_MS) {
                slot.state = 2;
                Session stuck = slot.session;
                slot.session = null;
                if (stuck != null) stuck.stop();
                if (slot.isApp) {
                    // 小窗一直连不上：不留一个黑屏窗口，关掉它并直接在手机上打开应用
                    fallbackAppWindow(slot);
                    continue;
                }
                toast(slotTitle(slot) + " 连接超时");
            }
            String state = stateText(slot);
            String statusLabel = "● " + slotTitle(slot) + (isConnected(slot) ? "" : "  " + state);
            android.text.SpannableString styledStatus = new android.text.SpannableString(statusLabel);
            int dotColor = isConnected(slot) ? 0xFF22C55E
                    : slot.state == 2 || state.startsWith("已断开") ? 0xFFFFB4AB : 0xFFF59E0B;
            styledStatus.setSpan(new android.text.style.ForegroundColorSpan(dotColor),
                    0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            slot.statusView.setText(styledStatus);

            int[] r = remoteSize(slot);
            if (r[0] != slot.laidW || r[1] != slot.laidH) {
                sizeChanged = true;
            }
        }
        // 刚连上拿到真实分辨率、被控手机旋转、或系统栏高度变了，重新摆放
        if (sizeChanged || (rootView != null && innerHeight() != lastInnerH)) {
            layoutStage();
        }

        for (Slot slot : slots) {
            if (slot.active && !slot.isApp && isConnected(slot) && !slot.infoLoading
                    && (slot.infoTime == 0 || SystemClock.elapsedRealtime() - slot.infoTime > INFO_REFRESH_MS)) {
                fetchInfo(slot);
            }
        }

        Slot locSlot = infoSlot(slots[focusIndex]);
        if (locSlot.active && isConnected(locSlot) && !locSlot.locLoading
                && (locSlot.locTime == 0
                || SystemClock.elapsedRealtime() - locSlot.locTime > LOCATION_REFRESH_MS)) {
            fetchLocation(locSlot);
        }

        // 主窗口手机刚连上（或重连）时，重新刷新一次常用应用：本地已有的图标立刻显示，缺的开始后台拉取
        Slot fs = slots[focusIndex];
        if (fs.active && fs.serial != null && isConnected(fs)) {
            if (!fs.serial.equals(iconCheckedSerial)) {
                iconCheckedSerial = fs.serial;
                iconLoader.retryFailed(fs.serial);
                refreshApps();
            }
        } else {
            iconCheckedSerial = null;
        }
        refreshTopBar();
    }

    private boolean isConnected(Slot slot) {
        Session s = slot.session;
        return s != null && s.check_socket_connection();
    }

    private String stateText(Slot slot) {
        if (isConnected(slot)) {
            return "已连接";
        }
        if (slot.state == 2) {
            return "已断开或失败";
        }
        return "连接中…";
    }

    /** 把主窗口手机的画面顺时针旋转 90°（0→90→180→270→0），每台手机各自记住。窗口大小不变。 */
    private void rotateMainContent() {
        Slot f = slots[focusIndex];
        if (!f.active) {
            toast("先点窗口里的 + 添加一台手机");
            return;
        }
        f.rotation = (f.rotation + 90) % 360;
        if (!f.isApp && f.serial != null) {
            prefs.edit().putInt("rot_" + f.serial, f.rotation).apply();
        }
        layoutStage();
        refreshTopBar();
        toast("画面旋转 " + f.rotation + "°");
    }

    /** 顶部区域通过水平滑动切换摘要页和设备参数页。 */
    private boolean isInside(View v, MotionEvent ev) {
        if (v == null || v.getVisibility() != View.VISIBLE) return false;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return ev.getRawX() >= loc[0] && ev.getRawX() <= loc[0] + v.getWidth()
                && ev.getRawY() >= loc[1] && ev.getRawY() <= loc[1] + v.getHeight();
    }

    /** 触摸是否从一个能左右滚动的行里开始：按键栏、或内容超出宽度的常用应用行。 */
    private boolean startsOnHorizontalScroller(MotionEvent ev) {
        if (isInside(toolScroll, ev)
                && (toolScroll.canScrollHorizontally(1) || toolScroll.canScrollHorizontally(-1))) {
            return true;
        }
        return isInside(appsScroll, ev)
                && (appsScroll.canScrollHorizontally(1) || appsScroll.canScrollHorizontally(-1));
    }

    private void showInfoPage(final boolean showDetails) {
        updatePageDots(showDetails);
        if (topPanel == null || !slots[focusIndex].active || showDetails == infoFlipped) return;
        infoFlipped = showDetails;
        final View out = showDetails ? topFront : infoBack;
        final View in = showDetails ? infoBack : topFront;
        float width = Math.max(1, topPanel.getWidth());
        float direction = showDetails ? -1f : 1f;
        out.animate().cancel();
        in.animate().cancel();
        in.setVisibility(View.VISIBLE);
        in.setTranslationX(-direction * width * 0.28f);
        in.setAlpha(0.82f);
        out.animate().translationX(direction * width * 0.28f).alpha(0.82f)
                .setDuration(210).withEndAction(() -> {
                    out.setVisibility(View.GONE);
                    out.setTranslationX(0);
                    out.setAlpha(1f);
                }).start();
        in.animate().translationX(0).alpha(1f).setDuration(230).start();
    }

    private void resetInfoCardFace() {
        infoFlipped = false;
        if (topFront != null) {
            topFront.animate().cancel();
            topFront.setVisibility(View.VISIBLE);
            topFront.setTranslationX(0);
            topFront.setAlpha(1f);
        }
        if (infoBack != null) {
            infoBack.animate().cancel();
            infoBack.setVisibility(View.GONE);
            infoBack.setTranslationX(0);
            infoBack.setAlpha(1f);
        }
    }

    private void refreshTopBar() {
        if (topTitle == null || topSub == null || orientBtn == null) return;
        Slot f = slots[focusIndex];
        orientBtn.setBadge(f.active && f.rotation != 0 ? String.valueOf(f.rotation) : "");
        if (maximized) updateFullscreenControls(f);
        if (!f.active) {
            resetInfoCardFace();
            refreshInfoGrid(f);
            topTitle.setText("还没有连接手机");
            topSub.setText("点击下方窗口里的 + 添加手机");
            topSub.setVisibility(View.VISIBLE);
            statsRow.setVisibility(View.GONE);
            setToolActive(orientBtn, false);
            return;
        }
        Slot info = infoSlot(f);
        android.text.SpannableStringBuilder title =
                new android.text.SpannableStringBuilder(titleWithDot(info));
        if (!TextUtils.isEmpty(info.latency)) {
            int from = title.length();
            title.append("  ").append(info.latency);
            title.setSpan(new android.text.style.ForegroundColorSpan(COLOR_FOCUS), from, title.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            title.setSpan(new android.text.style.RelativeSizeSpan(0.65f), from, title.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        topTitle.setText(title);
        // 一行指标：电量 · 运存 · 存储 · 位置
        List<String> metrics = new ArrayList<>();
        if (!TextUtils.isEmpty(info.statBattery)) metrics.add(info.statBattery);
        if (!TextUtils.isEmpty(info.statRam)) metrics.add(info.statRam);
        if (!TextUtils.isEmpty(info.statStorage)) metrics.add(info.statStorage);
        String loc = info.statLocation;
        if (!TextUtils.isEmpty(loc) && !loc.contains("°") && !loc.contains("已关闭") && !loc.contains("暂无")) {
            metrics.add(loc);
        }
        setTextIfChanged(topSub, metrics.isEmpty() ? "正在读取…" : TextUtils.join(" · ", metrics));
        topSub.setVisibility(View.VISIBLE);
        statsRow.setVisibility(View.GONE);
        setToolActive(orientBtn, f.rotation != 0);
        refreshInfoGrid(info);
    }

    // ---- 信息栏的图标统计行（电量 / 运存 / 内存 / 定位）

    private TextView statText() {
        TextView tv = new TextView(this);
        tv.setTextColor(COLOR_INK);
        tv.setTextSize(barTextUnit(), 11.5f);
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setSingleLine(true);
        tv.setHorizontallyScrolling(true);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.MARQUEE);
        tv.setMarqueeRepeatLimit(-1);
        tv.setSelected(true);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setPadding(dp(4), 0, dp(2), 0);
        return tv;
    }

    private void addStatCell(LinearLayout row, View icon, TextView text, float weight, boolean divider) {
        if (divider) {
            View line = new View(this);
            line.setBackgroundColor(0xFF3C4A42);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(14));
            lp.setMargins(dp(3), 0, dp(3), 0);
            row.addView(line, lp);
        }
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.HORIZONTAL);
        cell.setGravity(Gravity.CENTER_VERTICAL);
        cell.addView(icon, new LinearLayout.LayoutParams(dp(16), dp(16)));
        cell.addView(text, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(cell, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight));
    }

    private LinearLayout buildStatsRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(4), dp(8), dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x99FFFFFF);
        bg.setCornerRadius(dp(14));
        row.setBackground(bg);
        statBatteryIcon = new StatIcon(this, StatIcon.BATTERY);
        statBatteryTv = statText();
        statRamTv = statText();
        statStorageTv = statText();
        statLocTv = statText();
        addStatCell(row, statBatteryIcon, statBatteryTv, 0.8f, false);
        addStatCell(row, new StatIcon(this, StatIcon.CHIP), statRamTv, 1.15f, true);
        addStatCell(row, new StatIcon(this, StatIcon.STORAGE), statStorageTv, 1.3f, true);
        addStatCell(row, new StatIcon(this, StatIcon.PIN), statLocTv, 1.15f, true);
        return row;
    }

    private static String orDash(String value) {
        return TextUtils.isEmpty(value) ? "--" : value;
    }

    private static void setTextIfChanged(TextView tv, CharSequence text) {
        if (!TextUtils.equals(tv.getText(), text)) tv.setText(text);
    }

    private void updateStatsRow(Slot info) {
        setTextIfChanged(statBatteryTv, orDash(info.statBattery));
        float level = 1f;
        try {
            level = Integer.parseInt(info.statBattery.replaceAll("[^0-9]", "")) / 100f;
        } catch (Exception ignored) {
            // 没读到电量：保持满格显示
        }
        int color = level <= 0.2f ? 0xFFFF453A : (level <= 0.4f ? 0xFFFF9F0A : 0xFF34C759);
        statBatteryIcon.setLevel(level, color);
        setTextIfChanged(statRamTv, orDash(info.statRam));
        setTextIfChanged(statStorageTv, orDash(info.statStorage));
        String loc = info.statLocation;
        if (TextUtils.isEmpty(loc)) loc = "--";
        else if (loc.contains("已关闭")) loc = "已关闭";
        else if (loc.contains("暂无")) loc = "暂无";
        else if (loc.contains("°")) loc = "已定位";
        setTextIfChanged(statLocTv, loc);
    }

    private void updatePageDots(boolean details) {
        if (pageDots == null) return;
        android.text.SpannableString dots = new android.text.SpannableString("●  ●");
        dots.setSpan(new android.text.style.ForegroundColorSpan(details ? 0xFF3C4A42 : COLOR_FOCUS),
                0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        dots.setSpan(new android.text.style.ForegroundColorSpan(details ? COLOR_FOCUS : 0xFF3C4A42),
                3, 4, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        pageDots.setText(dots);
    }

    /** 标题前面的小圆点表示连接状态：绿色已连接，橙色连接中，红色断开或失败。 */
    private CharSequence titleWithDot(Slot f) {
        int dotColor;
        if (isConnected(f)) dotColor = 0xFF34C759;
        else if (f.state == 2) dotColor = 0xFFD64545;
        else dotColor = 0xFFFF9F0A;
        String name = slotTitle(f);
        boolean connected = isConnected(f);
        String suffix = connected ? "" : "   " + stateText(f);
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder("● " + name + suffix);
        sb.setSpan(new android.text.style.ForegroundColorSpan(dotColor), 0, 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new android.text.style.RelativeSizeSpan(0.8f), 0, 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!connected) {
            int start = 2 + name.length();
            sb.setSpan(new android.text.style.ForegroundColorSpan(COLOR_MUTED), start, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new android.text.style.RelativeSizeSpan(0.7f), start, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    /** 信息栏第二行：电量、运存、内存（存储）、定位。 */
    private String statsLine(Slot f) {
        List<String> parts = new ArrayList<>();
        if (!TextUtils.isEmpty(f.statBattery)) parts.add("电量 " + f.statBattery);
        if (!TextUtils.isEmpty(f.statRam)) parts.add("运存 " + f.statRam);
        if (!TextUtils.isEmpty(f.statStorage)) parts.add("内存 " + f.statStorage);
        if (!TextUtils.isEmpty(f.statLocation)) parts.add("定位 " + f.statLocation);
        if (parts.isEmpty()) {
            return isConnected(f) ? "正在读取设备信息…" : "等待连接…";
        }
        return TextUtils.join("  ·  ", parts);
    }

    private List<String[]> composeInfoItems(Slot slot) {
        List<String[]> list = new ArrayList<>();
        if (slot.infoItems != null) {
            for (String[] row : slot.infoItems) {
                if (row.length >= 3 && !TextUtils.isEmpty(row[2])) {
                    // 系统版本和 CPU 合在一格：版本 · 芯片型号 · 架构
                    String cpu = TextUtils.isEmpty(slot.statCpu) ? row[2] : slot.statCpu + " · " + row[2];
                    list.add(new String[]{row[0], row[1] + " · " + cpu});
                } else {
                    list.add(row);
                }
            }
        }
        if (list.isEmpty()) return list;
        if (!TextUtils.isEmpty(slot.statRam)) list.add(new String[]{"运存（已用 / 总量）", slot.statRam});
        if (!TextUtils.isEmpty(slot.statStorage)) list.add(new String[]{"内存（已用 / 总量）", slot.statStorage});
        list.add(new String[]{"定位", TextUtils.isEmpty(slot.statLocation) ? "正在读取…" : slot.statLocation});
        if (!TextUtils.isEmpty(slot.statCoords)) list.add(new String[]{"坐标", slot.statCoords});
        if (!TextUtils.isEmpty(slot.statUptime)) list.add(new String[]{"已运行", slot.statUptime});
        if (!TextUtils.isEmpty(slot.statIp)) list.add(new String[]{"局域网 IP", slot.statIp});
        return list;
    }

    // 上一次显示的内容；内容没变就不重建格子，否则滚动字幕每秒都会被打断重来
    private String lastInfoSignature = null;

    private void refreshInfoGrid(Slot slot) {
        if (infoGrid == null) return;
        List<String[]> items = composeInfoItems(slot);
        StringBuilder sig = new StringBuilder(slot.active ? "1" : "0");
        for (String[] row : items) sig.append('\u0001').append(row[0]).append('\u0002').append(row[1]);
        String signature = sig.toString();
        if (signature.equals(lastInfoSignature) && infoGrid.getChildCount() > 0) return;
        lastInfoSignature = signature;
        infoGrid.removeAllViews();
        infoCellIndex = 0;
        if (items.isEmpty()) {
            addInfoGridCellRow("状态", slot.active ? "正在读取设备参数…" : "请先添加一台手机", "提示", "左滑查看详细信息");
            return;
        }
        for (int i = 0; i < items.size(); i += 2) {
            String[] left = items.get(i);
            String[] right = i + 1 < items.size() ? items.get(i + 1) : new String[]{"", ""};
            addInfoGridCellRow(left[0], left[1], right[0], right[1]);
        }
    }

    private void addInfoGridCellRow(String l1, String v1, String l2, String v2) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40));
        rowLp.bottomMargin = dp(3);
        infoGrid.addView(row, rowLp);
        row.addView(infoGridCell(l1, v1), new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        View gap = new View(this);
        row.addView(gap, new LinearLayout.LayoutParams(dp(5), 1));
        row.addView(infoGridCell(l2, v2), new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f));
    }

    private View infoGridCell(String label, String value) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_VERTICAL);
        cell.setPadding(dp(8), dp(2), dp(6), dp(2));
        infoCellIndex++;
        // 第二页所有信息格统一使用 Android / API 格子的暖白渐变配色。
        GradientDrawable cellBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF1A211D, 0xFF1A211D});
        cellBg.setCornerRadius(dp(14));
        cellBg.setStroke(dp(1), 0xFF3C4A42);
        cell.setBackground(cellBg);
        TextView key = new TextView(this);
        key.setText(label);
        key.setTextColor(COLOR_MUTED);
        key.setTextSize(barTextUnit(), 8);
        key.setSingleLine(true);
        TextView val = new TextView(this);
        val.setText(value);
        val.setTextColor(COLOR_INK);
        val.setTextSize(barTextUnit(), 10);
        val.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        // 放不下的内容横向滚动显示（跑马灯），放得下的保持不动
        val.setSingleLine(true);
        val.setHorizontallyScrolling(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.MARQUEE);
        val.setMarqueeRepeatLimit(-1);
        val.setSelected(true);
        cell.addView(key);
        cell.addView(val);
        return cell;
    }

    /** 在后台读取主窗口手机的名称、电量、系统版本。 */
    private void fetchInfo(final Slot slot) {
        final String serial = slot.serial;
        if (serial == null || slot.infoLoading) return;
        slot.infoLoading = true;
        new Thread(() -> {
            try {
                AdbHelper.ensureAlive(App.mContext, serial);
                slot.latency = measureLatency(serial);
                String model = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.product.model"));
                String brand = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.product.brand"));
                String release = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.build.version.release"));
                String sdk = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.build.version.sdk"));
                try {
                    slot.sdkInt = Integer.parseInt(sdk.trim());
                } catch (NumberFormatException ignored) {
                    // 读不到就保持未知
                }
                String abi = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.product.cpu.abi"));
                String device = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.product.device"));
                String resolution = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "wm", "size"));
                String density = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "wm", "density"));
                String battery = AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "dumpsys", "battery");
                String level = "未知", health = "未知", temperature = "未知";
                if (battery != null) for (String line : battery.split("\\r?\\n")) {
                    String t = line.trim();
                    if (t.startsWith("level:")) level = t.substring(6).trim() + "%";
                    else if (t.startsWith("health:")) health = t.substring(7).trim();
                    else if (t.startsWith("temperature:")) {
                        try { temperature = String.format(java.util.Locale.US, "%.1f °C", Integer.parseInt(t.substring(12).trim()) / 10f); }
                        catch (Exception ignored) { }
                    }
                }
                // 运存、内存（存储）、运行时间、局域网 IP：一条命令一次读完
                String extras = AdbHelper.adbCmd(App.mContext, "-s", serial, "shell",
                        "cat /proc/meminfo; echo @@SEP; df /data; echo @@SEP; cat /proc/uptime; "
                                + "echo @@SEP; ip -4 addr show wlan0; echo @@SEP; "
                                + "getprop ro.soc.manufacturer; getprop ro.soc.model; "
                                + "getprop ro.board.platform; getprop ro.hardware.chipname");
                parseExtraStats(slot, extras == null ? "" : extras);
                slot.statBattery = "未知".equals(level) ? "" : level;
                if (!TextUtils.isEmpty(model)) {
                    slot.infoTitle = model;
                    prefs.edit().putString("name_" + serial, model).apply();
                }
                StringBuilder sub = new StringBuilder();
                sub.append("电量 ").append(level);
                if (!TextUtils.isEmpty(release)) sub.append(" · Android ").append(release);
                slot.infoSub = sub.toString();
                StringBuilder detail = new StringBuilder();
                detail.append("连接地址：").append(emptyDash(slot.addr)).append("\n");
                detail.append("型号 / 品牌：").append(emptyDash(model)).append(" / ").append(emptyDash(brand)).append("\n");
                detail.append("Android：").append(emptyDash(release)).append(" (API ").append(emptyDash(sdk)).append(")    CPU：").append(emptyDash(abi)).append("\n");
                detail.append("屏幕：").append(emptyDash(resolution)).append("    密度：").append(emptyDash(density)).append("\n");
                detail.append("电池：").append(level).append("    温度：").append(temperature).append("    健康：").append(health);
                slot.infoDetail = detail.toString();
                slot.infoItems = new String[][]{
                        {"连接地址", emptyDash(slot.addr)},
                        {"型号 / 品牌", emptyDash(model) + " / " + emptyDash(brand)},
                        {"Android / API · CPU", emptyDash(release) + " / " + emptyDash(sdk), emptyDash(abi)},
                        {"屏幕 / 密度", emptyDash(resolution) + " / " + emptyDash(density)},
                        {"电池 / 温度", level + " / " + temperature + " · " + health}
                };
            } catch (Exception e) {
                Log.e(TAG, "[slot" + slot.index + "] fetchInfo failed: " + e);
                slot.infoDetail = "设备信息读取失败\n" + e.getMessage();
                slot.infoItems = new String[][]{{"设备信息", "读取失败"}, {"错误", String.valueOf(e.getMessage())}};
            } finally {
                slot.infoTime = SystemClock.elapsedRealtime();
                slot.infoLoading = false;
                runOnUiThread(() -> {
                    refreshStatus();
                    if (slot.index == focusIndex) refreshTopBar();
                });
            }
        }, "phone-info-" + slot.index).start();
    }

    // 常见芯片的型号对照（代号 -> 市场名称），没收录的芯片会直接显示系统给出的型号
    private static final String[][] SOC_NAMES = {
            {"SM8850", "骁龙 8 Elite Gen 5"}, {"SM8750", "骁龙 8 Elite"}, {"SM8650", "骁龙 8 Gen 3"},
            {"SM8550", "骁龙 8 Gen 2"}, {"SM8475", "骁龙 8+ Gen 1"}, {"SM8450", "骁龙 8 Gen 1"},
            {"SM8350", "骁龙 888"}, {"SM8250", "骁龙 865"}, {"SM7675", "骁龙 7+ Gen 3"},
            {"SM7550", "骁龙 7 Gen 3"}, {"SM7475", "骁龙 7+ Gen 2"},
            {"SUN", "骁龙 8 Elite"}, {"PINEAPPLE", "骁龙 8 Gen 3"}, {"KALAMA", "骁龙 8 Gen 2"},
            {"CAPE", "骁龙 8+ Gen 1"}, {"TARO", "骁龙 8 Gen 1"}, {"LAHAINA", "骁龙 888"}, {"KONA", "骁龙 865"},
            {"MT6991", "天玑 9400"}, {"MT6989", "天玑 9300"}, {"MT6985", "天玑 9200"},
            {"MT6983", "天玑 9000"}, {"MT6897", "天玑 8300"},
            {"ZUMAPRO", "Google Tensor G4"}, {"ZUMA", "Google Tensor G3"}, {"GS201", "Google Tensor G2"},
            {"GS101", "Google Tensor"},
            {"S5E9925", "Exynos 2200"}, {"S5E9945", "Exynos 2400"},
    };

    /** 把系统给出的芯片型号整理成容易看懂的名称，例如 "骁龙 8 Elite (SM8750)"。 */
    private static String socName(String manufacturer, String model, String platform, String chip) {
        String code = !TextUtils.isEmpty(model) ? model : (!TextUtils.isEmpty(chip) ? chip : platform);
        if (TextUtils.isEmpty(code)) return "";
        String upper = code.toUpperCase(Locale.US);
        for (String[] kv : SOC_NAMES) {
            if (kv[0].equals(upper)) return kv[1] + " (" + code + ")";
        }
        // 型号没收录时，再试一下平台代号（例如 ro.board.platform = pineapple）
        if (!TextUtils.isEmpty(platform)) {
            String platUpper = platform.toUpperCase(Locale.US);
            for (String[] kv : SOC_NAMES) {
                if (kv[0].equals(platUpper)) return kv[1] + " (" + code + ")";
            }
        }
        return TextUtils.isEmpty(manufacturer) || upper.startsWith(manufacturer.toUpperCase(Locale.US))
                ? code : manufacturer + " " + code;
    }

    private static long firstNumber(String text) {
        Matcher m = Pattern.compile("(\\d+)").matcher(text);
        return m.find() ? Long.parseLong(m.group(1)) : 0L;
    }

    private static String gbText(long kb) {
        return String.format(Locale.US, "%.1f", kb / 1048576.0);
    }

    private static String gbWhole(long kb) {
        return String.valueOf(Math.round(kb / 1048576.0));
    }

    /** 解析 meminfo / df / uptime / ip 的输出，得到摘要用的文字。 */
    private void parseExtraStats(Slot slot, String text) {
        String[] parts = text.split("@@SEP");
        try {
            if (parts.length > 0) {
                long total = 0;
                long avail = 0;
                for (String line : parts[0].split("\\r?\\n")) {
                    String t = line.trim();
                    if (t.startsWith("MemTotal:")) total = firstNumber(t);
                    else if (t.startsWith("MemAvailable:")) avail = firstNumber(t);
                }
                if (total > 0 && avail > 0) {
                    slot.statRam = gbText(total - avail) + "/" + gbWhole(total) + "G";
                }
            }
            if (parts.length > 1) {
                String[] lines = parts[1].trim().split("\\r?\\n");
                String[] tk = lines[lines.length - 1].trim().split("\\s+");
                if (tk.length >= 4) {
                    long totalKb = Long.parseLong(tk[1]);
                    long usedKb = Long.parseLong(tk[2]);
                    if (totalKb > 0) slot.statStorage = gbText(usedKb) + "/" + gbWhole(totalKb) + "G";
                }
            }
            if (parts.length > 2) {
                String first = parts[2].trim().split("\\s+")[0];
                long sec = (long) Double.parseDouble(first);
                long days = sec / 86400;
                long hours = (sec % 86400) / 3600;
                long mins = (sec % 3600) / 60;
                slot.statUptime = days > 0 ? days + "天" + hours + "小时" : hours + "小时" + mins + "分";
            }
            if (parts.length > 3) {
                Matcher m = Pattern.compile("inet (\\d+\\.\\d+\\.\\d+\\.\\d+)").matcher(parts[3]);
                if (m.find()) slot.statIp = m.group(1);
            }
            if (parts.length > 4) {
                String[] lines = parts[4].trim().split("\\r?\\n");
                String manu = lines.length > 0 ? lines[0].trim() : "";
                String model = lines.length > 1 ? lines[1].trim() : "";
                String platform = lines.length > 2 ? lines[2].trim() : "";
                String chip = lines.length > 3 ? lines[3].trim() : "";
                slot.statCpu = socName(manu, model, platform, chip);
            }
        } catch (Exception e) {
            Log.w(TAG, "parseExtraStats failed: " + e);
        }
    }

    // ---- 定位信息

    /** 读取被控手机最近一次的定位（需要手机开着定位）；能反查地名就显示地名，否则显示坐标。 */
    private void fetchLocation(final Slot slot) {
        final String serial = slot.serial;
        if (serial == null || slot.locLoading) return;
        slot.locLoading = true;
        new Thread(() -> {
            String text = "暂无定位";
            String coords = "";
            try {
                String mode = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial,
                        "shell", "settings", "get", "secure", "location_mode"));
                if ("0".equals(mode.trim())) {
                    text = "定位已关闭";
                } else {
                    String dump = AdbHelper.adbCmd(App.mContext, "-s", serial,
                            "shell", "dumpsys", "location");
                    Matcher m = Pattern.compile(
                            "Location\\[[A-Za-z_]+ (-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)")
                            .matcher(dump == null ? "" : dump);
                    if (m.find()) {
                        double lat = Double.parseDouble(m.group(1));
                        double lon = Double.parseDouble(m.group(2));
                        coords = String.format(Locale.US, "%.4f°%s  %.4f°%s",
                                Math.abs(lat), lat >= 0 ? "N" : "S", Math.abs(lon), lon >= 0 ? "E" : "W");
                        String place = reverseGeocode(lat, lon);
                        text = TextUtils.isEmpty(place) ? coords : place;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "fetchLocation failed: " + e);
            } finally {
                slot.statLocation = text;
                slot.statCoords = coords;
                slot.locTime = SystemClock.elapsedRealtime();
                slot.locLoading = false;
                runOnUiThread(() -> {
                    if (!isFinishing()) refreshTopBar();
                });
            }
        }, "phone-location-" + slot.index).start();
    }

    /** 用本机的地理编码服务把坐标换成地名；没有服务或没有网络时返回空。 */
    private String reverseGeocode(double lat, double lon) {
        try {
            if (!Geocoder.isPresent()) return "";
            List<Address> list = new Geocoder(this, Locale.getDefault()).getFromLocation(lat, lon, 1);
            if (list == null || list.isEmpty()) return "";
            Address a = list.get(0);
            StringBuilder sb = new StringBuilder();
            if (a.getLocality() != null) sb.append(a.getLocality());
            if (a.getSubLocality() != null) sb.append(a.getSubLocality());
            if (sb.length() == 0 && a.getAdminArea() != null) sb.append(a.getAdminArea());
            if (sb.length() == 0 && a.getMaxAddressLineIndex() >= 0) sb.append(a.getAddressLine(0));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private String emptyDash(String value) {
        return TextUtils.isEmpty(value) ? "—" : value;
    }

    static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        int nl = t.indexOf('\n');
        return (nl >= 0 ? t.substring(0, nl) : t).trim();
    }

    private void sendKeyToFocus(int keycode) {
        Session s = slots[focusIndex].session;
        if (s == null) {
            toast("主窗口还没有连上手机");
            return;
        }
        s.sendKeyevent(keycode);
    }

    // ---- 截图

    /**
     * 截取主窗口手机的屏幕，保存到本机相册（图片 / OneStep）。
     * 优先让手机用 screencap 截原始分辨率的图再拉回来；失败时退回到截取当前窗口里的画面。
     */
    private void screenshotFocus() {
        final Slot f = slots[focusIndex];
        if (!f.active || f.serial == null) {
            toast("主窗口还没有连接手机");
            return;
        }
        toast("正在截图…");
        final Bitmap frameShot = grabCurrentFrame(f);
        final String serial = f.serial;
        final String title = slotTitle(f);
        new Thread(() -> {
            Bitmap full = null;
            try {
                // 应用窗口的画面来自虚拟屏幕，系统截屏截的是手机主屏幕，所以只能截取窗口里的画面
                if (!f.isApp) full = captureRemoteScreenshot(serial);
            } catch (Throwable t) {
                Log.w(TAG, "remote screencap failed: " + t);
            }
            final boolean original = full != null;
            Bitmap result = original ? full : frameShot;
            if (result == null) {
                runOnUiThread(() -> toast("截图失败，请确认手机已连接"));
                return;
            }
            final Uri uri = saveToGallery(result, title);
            runOnUiThread(() -> toast(uri == null ? "截图保存失败"
                    : (original ? "截图已保存到相册（原始分辨率）" : "截图已保存到相册")));
        }, "screenshot").start();
    }

    /** 取窗口里当前显示的这一帧（去掉黑边）；只在 UI 线程调用，作为远程截图失败时的备用。 */
    private Bitmap grabCurrentFrame(Slot f) {
        try {
            if (f.view == null || !f.view.isAvailable() || f.view.getWidth() <= 0) return null;
            Bitmap whole = f.view.getBitmap();
            if (whole == null) return null;
            int[] r = remoteSize(f);
            Matrix m = videoMatrix(f.view.getWidth(), f.view.getHeight(), f.rotation, r[0], r[1], false);
            RectF content = new RectF(0, 0, f.view.getWidth(), f.view.getHeight());
            m.mapRect(content);
            int left = Math.max(0, Math.round(content.left));
            int top = Math.max(0, Math.round(content.top));
            int w = Math.min(whole.getWidth() - left, Math.round(content.width()));
            int h = Math.min(whole.getHeight() - top, Math.round(content.height()));
            if (w <= 0 || h <= 0) return whole;
            return Bitmap.createBitmap(whole, left, top, w, h);
        } catch (Exception e) {
            return null;
        }
    }

    private Bitmap captureRemoteScreenshot(String serial) throws IOException {
        String remote = "/data/local/tmp/onestep_shot.png";
        AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "screencap", "-p", remote);
        File local = new File(getCacheDir(), "shot_" + System.currentTimeMillis() + ".png");
        try {
            AdbHelper.adbCmd(App.mContext, "-s", serial, "pull", remote, local.getAbsolutePath());
            if (!local.exists() || local.length() == 0) return null;
            return BitmapFactory.decodeFile(local.getAbsolutePath());
        } finally {
            local.delete();
            AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "rm", "-f", remote);
        }
    }

    private Uri saveToGallery(Bitmap bmp, String title) {
        String safe = title.replaceAll("[^\\p{L}\\p{N}._-]", "_");
        String name = "OneStep_" + safe + "_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".png";
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/OneStep");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return null;
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) return null;
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
                return uri;
            }
            File dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES);
            if (dir == null) return null;
            File out = new File(dir, name);
            try (FileOutputStream fos = new FileOutputStream(out)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            return Uri.fromFile(out);
        } catch (Exception e) {
            Log.w(TAG, "saveToGallery failed: " + e);
            return null;
        }
    }

    private void rebootFocusDevice() {
        final Slot f = slots[focusIndex];
        if (f == null || !f.active || f.serial == null) {
            toast("主窗口还没有连接手机");
            return;
        }
        showConfirmDialog("重启设备", "确定重启主窗口中的手机吗？", "重启", () -> {
            toast("正在重启 " + slotTitle(f));
            new Thread(() -> AdbHelper.adbCmd(App.mContext, "-s", f.serial,
                    "shell", "reboot"), "reboot-device").start();
            return true;
        });
    }

    // ---- 常用应用

    private List<String> getApps(String serial) {
        List<String> list = new ArrayList<>();
        if (serial == null) {
            return list;
        }
        String raw = prefs.getString("apps_" + serial, "");
        for (String p : raw.split(",")) {
            if (!p.trim().isEmpty()) {
                list.add(p.trim());
            }
        }
        return list;
    }

    private void saveApps(String serial, List<String> pkgs) {
        prefs.edit().putString("apps_" + serial, TextUtils.join(",", pkgs)).apply();
    }

    private String labelFor(String pkg) {
        for (String[] kv : KNOWN_APPS) {
            if (kv[0].equals(pkg)) {
                return kv[1];
            }
        }
        int dot = pkg.lastIndexOf('.');
        return dot >= 0 && dot < pkg.length() - 1 ? pkg.substring(dot + 1) : pkg;
    }

    private int colorFor(String pkg) {
        float hue = (pkg.hashCode() & 0x7fffffff) % 360;
        return Color.HSVToColor(new float[]{hue, 0.55f, 0.72f});
    }

    private void refreshApps() {
        if (appRow == null) return;
        appRow.removeAllViews();
        Slot f = slots[focusIndex];
        if (!f.active || f.serial == null) {
            TextView hint = new TextView(this);
            hint.setText("添加手机后，这里显示它的常用应用");
            hint.setTextColor(0xFFBBCABF);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            hint.setPadding(dp(8), dp(14), dp(8), dp(14));
            appRow.addView(hint);
            return;
        }
        for (String pkg : getApps(f.serial)) {
            appRow.addView(appChip(labelFor(pkg), colorFor(pkg), pkg, v -> launchApp(pkg)));
        }
        appRow.addView(appChip("编辑", 0xFFB94A43, null, v -> showAppPicker()));
    }

    private View appChip(String label, int color, String pkg, View.OnClickListener listener) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.VERTICAL);
        chip.setGravity(Gravity.CENTER_HORIZONTAL);
        chip.setPadding(dp(5), dp(2), dp(5), dp(2));
        int iconPx = appIconPx > 0 ? Math.min(appIconPx, dp(54)) : dp(48);

        FrameLayout iconBox = new FrameLayout(this);
        GradientDrawable iconBg;
        if (pkg == null) {
            // “编辑”：白色底板加蓝色虚线框
            iconBg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0xFF1A211D, 0xFF1A211D});
            iconBg.setStroke(dp(1), 0xFF3C4A42, dp(4), dp(3));
        } else {
            // 还没拿到真实图标时：灰色底板加应用名首字
            iconBg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{COLOR_BUTTON, COLOR_BUTTON});
            iconBg.setStroke(dp(1), COLOR_LINE);
        }
        iconBg.setCornerRadius(dp(10));
        iconBox.setBackground(iconBg);
        ImageView icon = new ImageView(this);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setPadding(dp(5), dp(5), dp(5), dp(5));
        if (pkg == null) {
            TextView plus = new TextView(this);
            plus.setText("＋"); plus.setTextColor(COLOR_INK);
            plus.setTextSize(barTextUnit(), 25);
            plus.setGravity(Gravity.CENTER);
            iconBox.addView(plus, new FrameLayout.LayoutParams(-1, -1));
        } else {
            TextView fallback = new TextView(this);
            fallback.setText(label.isEmpty() ? "?" : label.substring(0, 1));
            fallback.setTextColor(COLOR_FOCUS);
            fallback.setTextSize(barTextUnit(), 19);
            fallback.setGravity(Gravity.CENTER);
            iconBox.addView(fallback, new FrameLayout.LayoutParams(-1, -1));
            iconBox.addView(icon, new FrameLayout.LayoutParams(-1, -1));
            requestRemoteAppIcon(slots[focusIndex].serial, pkg, icon);
            if (icon.getDrawable() != null) {
                // 已经有真实图标：去掉首字母和底板，让图标直接显示（圆角裁切）
                fallback.setVisibility(View.GONE);
                GradientDrawable tile = new GradientDrawable();
                tile.setColor(COLOR_BUTTON);
                tile.setStroke(dp(1), COLOR_LINE);
                tile.setCornerRadius(dp(10));
                iconBox.setBackground(tile);
                iconBox.setElevation(dp(2));
                icon.setPadding(dp(5), dp(5), dp(5), dp(5));
                roundClip(icon, dp(12));
            }
        }
        chip.addView(iconBox, new LinearLayout.LayoutParams(iconPx, iconPx));

        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(0xFFBBCABF);
        name.setTextSize(barTextUnit(), 11);
        name.setSingleLine(true);
        name.setGravity(Gravity.CENTER);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        chip.addView(name, new LinearLayout.LayoutParams(iconPx + dp(14), LinearLayout.LayoutParams.WRAP_CONTENT));
        chip.setOnClickListener(listener);
        pressable(chip);
        if (pkg != null) {
            chip.setOnLongClickListener(v -> {
                showSingleAppEditor(pkg);
                return true;
            });
        }
        return chip;
    }

    private void roundClip(View v, final int radius) {
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
        v.setClipToOutline(true);
    }

    private Slot slotBySerial(String serial) {
        Slot fallback = null;
        for (Slot slot : slots) {
            if (slot.active && serial != null && serial.equals(slot.serial)) {
                if (!slot.isApp) return slot;
                fallback = slot;
            }
        }
        return fallback;
    }

    /** 显示某个应用的图标：本地有就直接显示，没有且手机已连接才去拉取。 */
    private void requestRemoteAppIcon(final String serial, final String pkg, final ImageView target) {
        if (serial == null || pkg == null) return;
        Drawable saved = iconLoader.loadSaved(serial, pkg);
        if (saved != null) {
            target.setImageDrawable(saved);
            return;
        }
        Slot owner = slotBySerial(serial);
        if (owner == null || !isConnected(owner)) return;
        iconLoader.fetch(serial, pkg, () -> runOnUiThread(() -> {
            if (!isFinishing()) refreshApps();
        }));
    }

    /** 在主窗口手机上打开某个应用。 */
    private void launchApp(final String pkg) {
        final Slot focus = slots[focusIndex];
        final Slot phone = infoSlot(focus);
        if (!phone.active || phone.serial == null) {
            return;
        }
        if (appInWindow) {
            openAppWindow(phone, pkg);
            return;
        }
        launchOnPhone(phone, pkg, null);
    }

    /** 直接在被控手机上打开应用；message 不为空时先弹出提示（用于小窗打开失败后的退路）。 */
    private void launchOnPhone(final Slot phone, final String pkg, String message) {
        if (phone == null || phone.serial == null) return;
        if (message != null) toast(message);
        new Thread(() -> AdbHelper.adbCmd(App.mContext, "-s", phone.serial, "shell", "monkey",
                "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1"), "launch-app").start();
    }

    private int queryAndroidSdk(String serial) {
        try {
            return Integer.parseInt(firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial,
                    "shell", "getprop", "ro.build.version.sdk")).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static String androidName(int sdk) {
        switch (sdk) {
            case 28: return "9";
            case 27: return "8.1";
            case 26: return "8.0";
            case 25: return "7.1";
            case 24: return "7.0";
            default: return "（API " + sdk + "）";
        }
    }

    /**
     * 小窗打开失败（超时、或启动失败）：关掉这个黑屏小窗，记住这台手机不支持，
     * 并直接在手机上打开应用。
     */
    private void fallbackAppWindow(Slot slot) {
        if (!slot.active || !slot.isApp) return;
        if (slot.appRetries++ < 1) {
            Log.i(TAG, "[slot" + slot.index + "] app window failed, retry");
            Session old = slot.session;
            slot.session = null;
            if (old != null) old.stop();
            slot.state = 1;
            startConnection(slot);
            return;
        }
        Slot parent = slot.parent;
        String pkg = slot.appPkg;
        removePhoneNow(slot);
        launchOnPhone(parent, pkg, "小窗打开失败（连接超时或出错），已直接在手机上打开，可以再试一次");
    }

    /** 点一下按钮，在"在被控手机上打开应用"和"在独立小窗口里打开应用"之间切换。 */
    private void toggleAppMode() {
        appInWindow = !appInWindow;
        prefs.edit().putBoolean("app_in_window", appInWindow).apply();
        updateModeButton();
        toast(appInWindow ? "点应用：在独立小窗口里打开（被控手机屏幕不受影响）"
                : "点应用：直接在被控手机上打开");
    }

    private void updateModeButton() {
        if (modeBtn != null) {
            modeBtn.setType(appInWindow ? IconButton.APP_WINDOW : IconButton.APP_PHONE);
            modeBtn.setLabel(defaultLabel(appInWindow ? IconButton.APP_WINDOW : IconButton.APP_PHONE));
            setToolActive(modeBtn, appInWindow);
        }
    }

    /**
     * 在被控手机上新建一块虚拟屏幕，把应用开在上面，并把这块屏幕作为一个新的小窗口显示在侧边。
     * 需要被控手机是 Android 10 及以上。
     */
    private void openAppWindow(final Slot phone, final String pkg) {
        for (Slot other : slots) {
            if (other.active && other.isApp && other.parent == phone && pkg.equals(other.appPkg)) {
                toast("这个应用已经在小窗口里了");
                scrollColumnTo(other);
                return;
            }
        }
        // 已经确认过这台手机不支持：不再新建小窗，直接在手机上打开
        if (phone.noAppWindow) {
            launchOnPhone(phone, pkg, "这台手机不支持用小窗打开应用，已直接在手机上打开");
            return;
        }
        // 先看一下手机的安卓版本：副屏上运行应用需要 Android 10 及以上
        new Thread(() -> {
            int sdk = phone.sdkInt;
            if (sdk <= 0) {
                sdk = queryAndroidSdk(phone.serial);
                phone.sdkInt = sdk;
            }
            final int finalSdk = sdk;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (finalSdk > 0 && finalSdk < 29) {
                    phone.noAppWindow = true;
                    launchOnPhone(phone, pkg, "这台手机是 Android " + androidName(finalSdk)
                            + "，不支持小窗打开应用（需要 Android 10 及以上），已直接在手机上打开");
                    return;
                }
                createAppWindow(phone, pkg);
            });
        }, "app-window-check").start();
    }

    /**
     * 在被控手机上新建一块虚拟屏幕，把应用开在上面，并把这块屏幕作为一个新的小窗口显示在侧边。
     */
    private void createAppWindow(final Slot phone, final String pkg) {
        Slot free = null;
        for (Slot other : slots) {
            if (!other.active) {
                free = other;
                break;
            }
        }
        if (free == null) {
            toast("窗口已满（最多 " + SLOT_COUNT + " 个），请先关闭一个窗口");
            return;
        }
        free.isApp = true;
        free.parent = phone;
        free.appPkg = pkg;
        free.addr = phone.addr;
        free.serial = phone.serial;
        free.displayName = "";
        free.infoTitle = "";
        free.infoSub = "";
        free.rotation = 0;
        free.lastSize = null;
        free.active = true;
        free.state = 1;
        free.retries = 0;
        free.appRetries = 0;
        if (!slots[focusIndex].active) focusIndex = free.index;
        layoutStage();
        refreshTopBar();
        scrollColumnTo(free);
        toast("正在打开 " + labelFor(pkg) + "…");
        startConnection(free);
    }

    private boolean isKnown(String pkg) {
        for (String[] kv : KNOWN_APPS) {
            if (kv[0].equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    /** 长按单个常用应用，可直接删除或进入替换流程。 */
    private void showSingleAppEditor(final String pkg) {
        final Slot f = slots[focusIndex];
        if (f.serial == null) return;
        showMenuDialog(labelFor(pkg), new String[]{"替换此应用", "从常用应用中删除"}, which -> {
            if (which == 0) {
                showAppPicker(pkg);
            } else {
                List<String> apps = getApps(f.serial);
                apps.remove(pkg);
                saveApps(f.serial, apps);
                refreshApps();
                toast("已删除 " + labelFor(pkg));
            }
        });
    }

    /** 读取设备上所有可见已安装包，并优先合并桌面可启动应用；支持多用户/工作资料。 */
    private void showAppPicker() {
        showAppPicker(null);
    }

    /** replacePkg 不为空时是"替换这个应用"（单选，位置不变）；为空时是勾选常用应用（多选）。 */
    private void showAppPicker(final String replacePkg) {
        final Slot f = slots[focusIndex];
        if (!f.active || f.serial == null) {
            toast("先添加一台手机");
            return;
        }
        toast("正在读取手机上的全部应用…");
        new Thread(() -> {
            Set<String> found = new LinkedHashSet<>();
            // 先读取桌面可启动应用。不同 Android 厂商的输出格式略有差异，
            // 因此组件名解析尽量宽松，不因某一行格式不同而漏掉整批应用。
            String out = AdbHelper.adbCmd(App.mContext, "-s", f.serial, "shell", "cmd", "package",
                    "query-activities", "--brief", "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER");
            if (out != null) {
                Pattern comp = Pattern.compile("^([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+)/\\S+$");
                for (String line : out.split("\\r?\\n")) {
                    Matcher m = comp.matcher(line.trim());
                    if (m.matches()) found.add(m.group(1));
                }
            }

            // 再合并所有用户/工作资料中的已安装包，而不是只显示带桌面图标的应用。
            // 这样设置类应用、部分厂商应用以及没有标准 Launcher category 的应用也能被选中。
            Set<String> userIds = new LinkedHashSet<>();
            userIds.add("0");
            String users = AdbHelper.adbCmd(App.mContext, "-s", f.serial, "shell", "pm", "list", "users");
            if (users != null) {
                Pattern userPattern = Pattern.compile("UserInfo\\{(\\d+):");
                for (String line : users.split("\\r?\\n")) {
                    Matcher um = userPattern.matcher(line);
                    if (um.find()) userIds.add(um.group(1));
                }
            }
            for (String userId : userIds) {
                String all = AdbHelper.adbCmd(App.mContext, "-s", f.serial, "shell", "pm",
                        "list", "packages", "--user", userId);
                addPackagesFromOutput(found, all);
                // 某些系统版本对 --user 参数支持不完整，额外尝试默认用户列表。
                if (all == null || all.trim().isEmpty()) {
                    all = AdbHelper.adbCmd(App.mContext, "-s", f.serial,
                            "shell", "pm", "list", "packages");
                    addPackagesFromOutput(found, all);
                }
                String disabled = AdbHelper.adbCmd(App.mContext, "-s", f.serial, "shell", "pm",
                        "list", "packages", "-d", "--user", userId);
                addPackagesFromOutput(found, disabled);
            }
            final List<String> pkgs = new ArrayList<>(found);
            runOnUiThread(() -> {
                if (isFinishing()) {
                    return;
                }
                if (pkgs.isEmpty()) {
                    toast("没有读到应用列表，请确认这台手机已连接");
                    return;
                }
                if (replacePkg != null) presentReplacePicker(f, replacePkg, pkgs);
                else presentAppPicker(f, pkgs);
            });
        }, "app-list").start();
    }

    private void addPackagesFromOutput(Set<String> target, String output) {
        if (output == null) return;
        for (String line : output.split("\\r?\\n")) {
            String value = line.trim();
            if (value.startsWith("package:")) {
                String pkg = value.substring(8).trim();
                if (!pkg.isEmpty()) target.add(pkg);
            }
        }
    }

    /** 把常用应用里的 oldPkg 换成另一个应用，位置不变（单选）。 */
    private void presentReplacePicker(final Slot f, final String oldPkg, List<String> found) {
        final List<String> all = new ArrayList<>(found);
        all.remove(oldPkg);
        Collections.sort(all, (a, b) -> {
            boolean ka = isKnown(a);
            boolean kb = isKnown(b);
            if (ka != kb) {
                return ka ? -1 : 1;
            }
            return ka ? labelFor(a).compareToIgnoreCase(labelFor(b)) : a.compareToIgnoreCase(b);
        });
        final List<String> shown = new ArrayList<>();
        final String[] chosen = new String[1];

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        final EditText search = styledEdit("搜索应用名或包名");
        final ListView lv = new ListView(this);
        lv.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        final ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_list_item_single_choice, new ArrayList<String>()) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View row = super.getView(position, convertView, parent);
                if (row instanceof TextView) {
                    TextView tv = (TextView) row;
                    tv.setTextColor(COLOR_INK);
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                }
                return row;
            }
        };
        lv.setAdapter(adapter);
        box.addView(search, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        box.addView(lv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(380)));

        final Runnable refresh = () -> {
            String q = search.getText().toString().trim().toLowerCase();
            shown.clear();
            adapter.clear();
            for (String pkg : all) {
                String disp = labelFor(pkg) + "  (" + pkg + ")";
                if (q.isEmpty() || disp.toLowerCase().contains(q)) {
                    shown.add(pkg);
                    adapter.add(disp);
                }
            }
            adapter.notifyDataSetChanged();
            lv.clearChoices();
            for (int i = 0; i < shown.size(); i++) {
                if (shown.get(i).equals(chosen[0])) lv.setItemChecked(i, true);
            }
        };
        refresh.run();
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence cs, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence cs, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable e) {
                refresh.run();
            }
        });
        lv.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < shown.size()) {
                chosen[0] = shown.get(position);
                lv.setItemChecked(position, true);
            }
        });

        showCardDialog("把「" + labelFor(oldPkg) + "」换成…", box, "替换", () -> {
            if (chosen[0] == null) {
                toast("请先选一个要换成的应用");
                return false;
            }
            List<String> apps = getApps(f.serial);
            apps.remove(chosen[0]); // 新应用如果已经在列表里，先去掉，避免出现两个
            int idx = apps.indexOf(oldPkg);
            if (idx >= 0) apps.set(idx, chosen[0]);
            else apps.add(chosen[0]);
            saveApps(f.serial, apps);
            refreshApps();
            toast("已把 " + labelFor(oldPkg) + " 换成 " + labelFor(chosen[0]));
            return true;
        });
    }

    private void presentAppPicker(final Slot f, List<String> found) {
        final List<String> all = new ArrayList<>(found);
        // 有中文名的常见应用排前面，其余按包名排
        Collections.sort(all, (a, b) -> {
            boolean ka = isKnown(a);
            boolean kb = isKnown(b);
            if (ka != kb) {
                return ka ? -1 : 1;
            }
            return ka ? labelFor(a).compareToIgnoreCase(labelFor(b)) : a.compareToIgnoreCase(b);
        });
        final List<String> shown = new ArrayList<>();
        final android.app.Dialog sheet = new android.app.Dialog(this);
        sheet.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(8), dp(12), dp(12));
        GradientDrawable bg = roundedBg(COLOR_BUTTON);
        bg.setCornerRadii(new float[]{dp(24), dp(24), dp(24), dp(24), 0, 0, 0, 0});
        box.setBackground(bg);

        View grip = new View(this);
        grip.setBackground(roundedBg(COLOR_LINE));
        LinearLayout.LayoutParams gripLp = new LinearLayout.LayoutParams(dp(40), dp(4));
        gripLp.gravity = Gravity.CENTER_HORIZONTAL;
        gripLp.bottomMargin = dp(10);
        box.addView(grip, gripLp);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(label("编辑快捷应用", 18, COLOR_INK, true));
        TextView badge = label(slotTitle(f), 12, COLOR_FOCUS, false);
        badge.setSingleLine(true);
        badge.setEllipsize(TextUtils.TruncateAt.END);
        badge.setBackground(roundedBg(COLOR_EMPTY));
        badge.setPadding(dp(8), dp(2), dp(8), dp(2));
        LinearLayout badgeBox = new LinearLayout(this);
        badgeBox.setPadding(dp(8), 0, dp(8), 0);
        badgeBox.addView(badge);
        header.addView(badgeBox, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView done = pill("完成", true);
        done.setOnClickListener(v -> sheet.dismiss());
        header.addView(done);
        box.addView(header);

        TextView pinnedTitle = label("", 13, COLOR_MUTED, false);
        pinnedTitle.setPadding(0, dp(12), 0, dp(6));
        box.addView(pinnedTitle);
        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chipScroll.addView(chips);
        box.addView(chipScroll);

        final EditText search = styledEdit("搜索设备已安装应用或包名…");
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        searchLp.topMargin = dp(12);
        searchLp.bottomMargin = dp(8);
        box.addView(search, searchLp);

        final ListView list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(0);
        box.addView(list, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        final Runnable[] refresh = new Runnable[1];
        final ArrayAdapter<String> adapter = new ArrayAdapter<String>(this, 0, shown) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                final String pkg = shown.get(position);
                LinearLayout card = new LinearLayout(MultiActivity.this);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setPadding(dp(10), dp(8), dp(10), dp(8));
                card.setBackground(outlinedBg(COLOR_CARD, COLOR_LINE));
                FrameLayout iconBox = new FrameLayout(MultiActivity.this);
                iconBox.setBackground(roundedBg(COLOR_BUTTON));
                Drawable saved = iconLoader.loadSaved(f.serial, pkg);
                if (saved != null) {
                    ImageView icon = new ImageView(MultiActivity.this);
                    icon.setImageDrawable(saved);
                    iconBox.addView(icon, new FrameLayout.LayoutParams(-1, -1));
                } else {
                    TextView letter = label(labelFor(pkg).substring(0, 1), 16, COLOR_FOCUS, true);
                    letter.setGravity(Gravity.CENTER);
                    iconBox.addView(letter, new FrameLayout.LayoutParams(-1, -1));
                }
                card.addView(iconBox, new LinearLayout.LayoutParams(dp(36), dp(36)));
                LinearLayout names = new LinearLayout(MultiActivity.this);
                names.setOrientation(LinearLayout.VERTICAL);
                names.setPadding(dp(10), 0, dp(8), 0);
                TextView name = label(labelFor(pkg), 14, COLOR_INK, false);
                name.setSingleLine(true);
                TextView id = label(pkg, 11, COLOR_MUTED, false);
                id.setTypeface(Typeface.MONOSPACE);
                id.setSingleLine(true);
                id.setEllipsize(TextUtils.TruncateAt.END);
                names.addView(name);
                names.addView(id);
                card.addView(names, new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                TextView add = pill("添加", true);
                add.setOnClickListener(v -> {
                    List<String> apps = getApps(f.serial);
                    if (!apps.contains(pkg)) apps.add(pkg);
                    saveApps(f.serial, apps);
                    refresh[0].run();
                });
                card.addView(add);
                FrameLayout wrap = new FrameLayout(MultiActivity.this);
                wrap.setPadding(0, 0, 0, dp(6));
                wrap.addView(card);
                return wrap;
            }
        };
        list.setAdapter(adapter);

        refresh[0] = () -> {
            final List<String> pinned = getApps(f.serial);
            pinnedTitle.setText("已固定到顶栏 (" + pinned.size() + ")    点击移除");
            chips.removeAllViews();
            for (String pkg : pinned) {
                TextView chip = pill(labelFor(pkg) + "  ✕", false);
                chip.setOnClickListener(v -> {
                    List<String> apps = getApps(f.serial);
                    apps.remove(pkg);
                    saveApps(f.serial, apps);
                    refresh[0].run();
                });
                LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                chipLp.rightMargin = dp(6);
                chips.addView(chip, chipLp);
            }
            String q = search.getText().toString().trim().toLowerCase();
            shown.clear();
            for (String pkg : all) {
                if (pinned.contains(pkg)) continue;
                if (q.isEmpty() || (labelFor(pkg) + " " + pkg).toLowerCase().contains(q)) shown.add(pkg);
            }
            adapter.notifyDataSetChanged();
        };
        refresh[0].run();
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence cs, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence cs, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable e) {
                refresh[0].run();
            }
        });

        sheet.setContentView(box);
        sheet.setOnDismissListener(d -> refreshApps());
        sheet.show();
        Window window = sheet.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.getDecorView().setPadding(0, 0, 0, 0);
            window.setGravity(Gravity.BOTTOM);
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    Math.round(getResources().getDisplayMetrics().heightPixels * 0.72f));
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
    }

    // ------------------------------------------------------------ 添加/移除手机

    /** 把 "IP:端口" 规范成 adb 用的设备序列号；格式不对返回 null。 */
    private String computeSerial(String addr) {
        try {
            String[] info = Util.getServerHostAndPort(addr);
            Integer.parseInt(info[1]);
            return info[0] + ":" + info[1];
        } catch (Exception e) {
            return null;
        }
    }

    private EditText styledEdit(String hint) {
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        edit.setTextColor(COLOR_INK);
        edit.setHintTextColor(0xFF86948A);
        edit.setHint(hint);
        edit.setPadding(dp(12), dp(10), dp(12), dp(10));
        edit.setMinHeight(dp(44));
        edit.setBackground(outlinedBg(0xFF1A211D, 0xFF3C4A42));
        return edit;
    }

    private interface DialogAction {
        /** 返回 true 表示做完了，关闭弹窗；返回 false 表示保持打开（比如输入有误）。 */
        boolean run();
    }

    /** 限制最大高度的滚动容器：内容再多，弹窗也不会超出屏幕。 */
    private static class MaxHeightScrollView extends ScrollView {
        private final int maxHeight;

        MaxHeightScrollView(Context context, int maxHeight) {
            super(context);
            this.maxHeight = maxHeight;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int mode = MeasureSpec.getMode(heightMeasureSpec);
            int size = MeasureSpec.getSize(heightMeasureSpec);
            int cap = mode == MeasureSpec.UNSPECIFIED ? maxHeight : Math.min(maxHeight, size);
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
        }
    }

    private TextView dialogButton(String text, boolean primary) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setPadding(dp(18), dp(9), dp(18), dp(9));
        tv.setMinWidth(dp(76));
        tv.setMinHeight(dp(40));
        StateListDrawable bg = new StateListDrawable();
        if (primary) {
            tv.setTextColor(0xFF003824);
            bg.addState(new int[]{android.R.attr.state_pressed}, roundedBg(0xFF10B981));
            bg.addState(new int[]{}, roundedBg(COLOR_FOCUS));
        } else {
            tv.setTextColor(COLOR_INK);
            bg.addState(new int[]{android.R.attr.state_pressed}, outlinedBg(0xFF242C27, COLOR_LINE));
            bg.addState(new int[]{}, outlinedBg(COLOR_BUTTON, COLOR_LINE));
        }
        tv.setBackground(bg);
        return tv;
    }

    /**
     * 统一的卡片式弹窗：标题、内容、"取消 / 确定"按钮全部画在同一张卡片里，
     * 不再使用系统弹窗自带的按钮栏（它会跑到卡片外面）。
     */
    private AlertDialog showCardDialog(String title, View content, String positiveText,
                                       final DialogAction positive) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(14));
        GradientDrawable cardBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF1A211D, 0xFF1A211D});
        cardBg.setCornerRadius(dp(18));
        cardBg.setStroke(dp(1), 0xFF3C4A42);
        card.setBackground(cardBg);
        card.setElevation(dp(8));
        card.setAlpha(0f);
        card.setScaleX(0.95f);
        card.setScaleY(0.95f);
        card.post(() -> card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start());

        TextView heading = new TextView(this);
        heading.setText(title);
        heading.setTextColor(COLOR_INK);
        heading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setPadding(dp(2), 0, dp(2), dp(7));
        card.addView(heading);
        // 标题下的红色短横线：所有弹窗统一的标识
        View accent = new View(this);
        accent.setBackground(roundedBg(COLOR_FOCUS));
        LinearLayout.LayoutParams accentLp = new LinearLayout.LayoutParams(dp(30), dp(3));
        accentLp.leftMargin = dp(2);
        accentLp.bottomMargin = dp(12);
        card.addView(accent, accentLp);
        card.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView cancel = dialogButton(positiveText == null ? "关闭" : "取消", false);
        TextView ok = positiveText == null ? null : dialogButton(positiveText, true);
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (ok != null) cancelLp.rightMargin = dp(10);
        buttons.addView(cancel, cancelLp);
        if (ok != null) {
            buttons.addView(ok, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        LinearLayout.LayoutParams buttonsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        buttonsLp.topMargin = dp(14);
        card.addView(buttons, buttonsLp);

        // 外面留一点边距，卡片的阴影才不会被裁掉
        FrameLayout holder = new FrameLayout(this);
        holder.setPadding(dp(6), dp(6), dp(6), dp(6));
        holder.addView(card, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        final AlertDialog dialog = new AlertDialog.Builder(this).setView(holder).create();
        cancel.setOnClickListener(v -> dialog.dismiss());
        if (ok != null) {
            ok.setOnClickListener(v -> {
                if (positive == null || positive.run()) {
                    dialog.dismiss();
                }
            });
        }
        dialog.setOnShowListener(d -> {
            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawableResource(android.R.color.transparent);
                int width = Math.min(getResources().getDisplayMetrics().widthPixels - dp(20), dp(480));
                window.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
        });
        dialog.show();
        return dialog;
    }

    private interface MenuAction {
        void pick(int which);
    }

    private TextView menuRow(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));
        tv.setMinHeight(dp(48));
        boolean danger = text.contains("移除") || text.contains("删除");
        tv.setTextColor(danger ? 0xFFFFB4AB : COLOR_INK);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_pressed}, outlinedBg(0xFF242C27, COLOR_LINE));
        bg.addState(new int[]{}, outlinedBg(0xFF1A211D, 0xFF3C4A42));
        tv.setBackground(bg);
        return tv;
    }

    /** 菜单类弹窗：每个选项一行，和其他弹窗用同一套卡片样式。 */
    private AlertDialog showMenuDialog(String title, String[] items, final MenuAction action) {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        final AlertDialog[] ref = new AlertDialog[1];
        for (int i = 0; i < items.length; i++) {
            final int which = i;
            TextView row = menuRow(items[i]);
            row.setOnClickListener(v -> {
                if (ref[0] != null) ref[0].dismiss();
                action.pick(which);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = dp(8);
            list.addView(row, lp);
        }
        MaxHeightScrollView scroll = new MaxHeightScrollView(this,
                (int) (getResources().getDisplayMetrics().heightPixels * 0.55f));
        scroll.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        ref[0] = showCardDialog(title, scroll, null, null);
        return ref[0];
    }

    /** 确认类弹窗：一段说明文字 + 取消 / 确认。 */
    private AlertDialog showConfirmDialog(String title, String message, String positiveText,
                                          DialogAction action) {
        TextView body = new TextView(this);
        body.setText(message);
        body.setTextColor(COLOR_INK);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        body.setLineSpacing(0, 1.2f);
        body.setPadding(dp(2), dp(2), dp(2), dp(2));
        return showCardDialog(title, body, positiveText, action);
    }

    private void showAddDialog(final Slot slot) {
        final EditText edit = styledEdit("IP:端口，例如 192.168.1.20:5555");
        edit.setText(prefs.getString("last_addr", ""));
        edit.setSelection(edit.getText().length());

        // 局域网、Tailscale、历史设备是三个独立区域，可同时展开并上下排列。
        final LinearLayout details = new LinearLayout(this);
        details.setOrientation(LinearLayout.VERTICAL);

        final LinearLayout lanSection = createAddDeviceSection("局域网");
        final LinearLayout lanPanel = (LinearLayout) lanSection.getTag();
        final LinearLayout tsSection = createAddDeviceSection("Tailscale");
        final LinearLayout tsPanel = (LinearLayout) tsSection.getTag();
        final LinearLayout historySection = createAddDeviceSection("历史设备");
        final LinearLayout historyPanel = (LinearLayout) historySection.getTag();

        // Tailscale 分区的标题右边放一个"设置密钥"入口
        View tsHeading = tsSection.getChildAt(0);
        tsSection.removeViewAt(0);
        LinearLayout tsHead = new LinearLayout(this);
        tsHead.setOrientation(LinearLayout.HORIZONTAL);
        tsHead.setGravity(Gravity.CENTER_VERTICAL);
        tsHead.addView(tsHeading, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView keyBtn = new TextView(this);
        keyBtn.setText("设置密钥");
        keyBtn.setTextColor(COLOR_FOCUS);
        keyBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        keyBtn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        keyBtn.setPadding(dp(10), dp(4), dp(4), dp(6));
        keyBtn.setOnClickListener(v -> showTailscaleKeyDialog(() -> {
            tsSection.setVisibility(View.VISIBLE);
            scanTailscale(edit, tsPanel);
        }));
        tsHead.addView(keyBtn);
        tsSection.addView(tsHead, 0);

        lanSection.setVisibility(View.GONE);
        tsSection.setVisibility(View.GONE);
        historySection.setVisibility(View.GONE);
        details.addView(lanSection, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams tsParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tsParams.topMargin = dp(8);
        details.addView(tsSection, tsParams);
        LinearLayout.LayoutParams historySectionParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        historySectionParams.topMargin = dp(8);
        details.addView(historySection, historySectionParams);

        // "扫描"同时扫局域网和 Tailscale
        final TextView scan = toolButton("扫描", v -> {
            lanSection.setVisibility(View.VISIBLE);
            tsSection.setVisibility(View.VISIBLE);
            scanLanDevices(edit, lanPanel);
            scanTailscale(edit, tsPanel);
        });
        scan.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        scan.setTextColor(COLOR_INK);
        scan.setPadding(dp(12), dp(8), dp(12), dp(8));
        scan.setMinHeight(dp(44));
        scan.setElevation(dp(2));
        scan.setTranslationZ(dp(1));
        scan.setContentDescription("扫描局域网和 Tailscale 里可连接的 ADB 设备");

        final TextView arrow = toolButton("▾", v -> {
            historySection.setVisibility(historySection.getVisibility() == View.VISIBLE
                    ? View.GONE : View.VISIBLE);
            if (historySection.getVisibility() == View.VISIBLE) {
                showHistoryPanel(edit, historyPanel);
            }
        });
        arrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        arrow.setPadding(dp(10), dp(4), dp(10), dp(4));
        arrow.setMinWidth(dp(42));
        arrow.setMinHeight(dp(44));
        arrow.setContentDescription("展开历史连接设备");

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(edit, new LinearLayout.LayoutParams(0, dp(46), 1f));
        LinearLayout.LayoutParams scanParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(46));
        scanParams.leftMargin = dp(8);
        scanParams.rightMargin = dp(6);
        row.addView(scan, scanParams);
        row.addView(arrow, new LinearLayout.LayoutParams(dp(44), dp(46)));

        TextView caption = new TextView(this);
        caption.setText("输入设备地址，或扫描并选择可连接的手机");
        caption.setTextColor(COLOR_MUTED);
        caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        caption.setPadding(dp(2), 0, dp(2), dp(10));

        // 扫描结果可能很长：放进限高的滚动区域，"取消 / 连接"按钮永远留在卡片底部
        MaxHeightScrollView scroll = new MaxHeightScrollView(this,
                (int) (getResources().getDisplayMetrics().heightPixels * 0.36f));
        scroll.addView(details, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.addView(caption);
        content.addView(row);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        scrollParams.topMargin = dp(10);
        content.addView(scroll, scrollParams);

        // 高级设置默认收起，不改就沿用这台设备上次的设置
        final int[] values = loadDeviceSettings(edit.getText().toString().trim());
        final boolean[] changed = {false};
        final String[] encoder = {deviceEncoder(edit.getText().toString().trim())};
        final LinearLayout advanced = deviceSettingsPanel(values, changed, encoder);
        advanced.setVisibility(View.GONE);
        TextView advancedToggle = toolButton("高级设置 ▾", v -> advanced.setVisibility(
                advanced.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        advancedToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        advancedToggle.setMinHeight(dp(46));
        details.addView(advancedToggle, 0, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));
        details.addView(advanced, 1);

        showCardDialog("添加手机", content, "连接", () -> {
            String addr = edit.getText().toString().trim();
            if (changed[0]) {
                saveDeviceSettings(addr, values);
                prefs.edit().putString("encoder_" + addr, encoder[0]).apply();
            }
            return addPhone(slot, addr);
        });
    }

    // ---- Tailscale

    private static String hostOf(String addr) {
        int colon = addr.lastIndexOf(':');
        return colon > 0 ? addr.substring(0, colon) : addr;
    }

    private String historyDisplayName(String addr) {
        String serial = computeSerial(addr);
        if (serial != null) {
            String name = prefs.getString("display_name_" + serial, "");
            if (name.isEmpty()) name = prefs.getString("name_" + serial, "");
            if (!name.isEmpty()) return name;
        }
        return "历史设备";
    }

    private void scanTailscale(final EditText target, final LinearLayout panel) {
        setInlinePanelMessage(panel, "正在查找 Tailscale 设备…");
        new Thread(() -> {
            final List<String> localIps = DeviceScanner.tailscaleLocalIps();
            final boolean vpnUp = !localIps.isEmpty();
            final String apiKey = prefs.getString("ts_api_key", "").trim();
            final List<DeviceScanner.TsPeer> peers = new ArrayList<>();
            String error = null;
            if (!apiKey.isEmpty()) {
                try {
                    peers.addAll(DeviceScanner.fetchTailnetDevices(apiKey));
                } catch (Exception e) {
                    error = "读取 Tailscale 设备列表失败：" + e.getMessage();
                }
            }
            // 去掉本机自己；再把历史记录里的 Tailscale 地址补进来（没有密钥时靠这个）
            Set<String> seen = new HashSet<>(localIps);
            List<DeviceScanner.TsPeer> unique = new ArrayList<>();
            for (DeviceScanner.TsPeer p : peers) {
                if (seen.add(p.ip)) unique.add(p);
            }
            for (String h : getHistory()) {
                String host = hostOf(h);
                if (DeviceScanner.isTailscaleIp(host) && seen.add(host)) {
                    unique.add(new DeviceScanner.TsPeer(historyDisplayName(h), host, ""));
                }
            }
            if (vpnUp) DeviceScanner.probePeers(unique);
            final String finalError = error;
            runOnUiThread(() -> showTailscaleResults(target, panel, unique, vpnUp,
                    apiKey.isEmpty(), finalError));
        }, "tailscale-scan").start();
    }

    private void addPanelNote(LinearLayout panel, String text, int color) {
        TextView note = new TextView(this);
        note.setText(text);
        note.setTextColor(color);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        note.setPadding(dp(2), dp(2), dp(2), dp(6));
        panel.addView(note);
    }

    private void showTailscaleResults(final EditText target, final LinearLayout panel,
                                      List<DeviceScanner.TsPeer> peers, boolean vpnUp, boolean noKey, String error) {
        if (isFinishing()) return;
        panel.removeAllViews();
        panel.setVisibility(View.VISIBLE);
        if (!vpnUp) {
            addPanelNote(panel, "没有检测到 Tailscale 连接。请先打开 Tailscale（VPN 开关）再扫描。", COLOR_MUTED);
            return;
        }
        if (error != null) {
            addPanelNote(panel, error, 0xFFD64545);
        }
        if (noKey) {
            addPanelNote(panel, "还没有设置 Tailscale 密钥，目前只检查了历史记录里的 Tailscale 设备。"
                    + "点右上角“设置密钥”，就能列出整个 tailnet 里的设备。", COLOR_MUTED);
        }
        List<DeviceScanner.TsPeer> open = new ArrayList<>();
        List<String> closed = new ArrayList<>();
        for (DeviceScanner.TsPeer p : peers) {
            if (p.open) open.add(p);
            else closed.add(TextUtils.isEmpty(p.name) ? p.ip : p.name);
        }
        if (open.isEmpty()) {
            addPanelNote(panel, "没有发现开放 ADB " + ADB_PORT + " 端口的 Tailscale 设备。", COLOR_MUTED);
        } else {
            addPanelNote(panel, "发现 " + open.size() + " 台 Tailscale 设备，点击填入地址", COLOR_MUTED);
            for (DeviceScanner.TsPeer p : open) {
                final String address = p.ip + ":" + ADB_PORT;
                String name = TextUtils.isEmpty(p.name) ? "Tailscale 设备" : p.name;
                TextView item = inlineChoice(name + "    " + address, v -> {
                    target.setText(address);
                    target.setSelection(target.getText().length());
                    panel.setVisibility(View.GONE);
                });
                panel.addView(item);
            }
        }
        if (!closed.isEmpty()) {
            List<String> shown = closed.subList(0, Math.min(8, closed.size()));
            addPanelNote(panel, "另有 " + closed.size() + " 台设备没有开放 " + ADB_PORT + " 端口："
                    + TextUtils.join("、", shown) + (closed.size() > shown.size() ? "…" : ""), COLOR_MUTED);
        }
    }

    private void showTailscaleKeyDialog(final Runnable onSaved) {
        TextView help = new TextView(this);
        help.setText("Android 版 Tailscale 不提供设备列表，所以要用 API 密钥读取你的 tailnet 设备：\n"
                + "1. 在电脑浏览器打开 login.tailscale.com/admin/settings/keys\n"
                + "2. 生成一个 API access token（有效期建议设短一点）\n"
                + "3. 粘贴到下面。密钥只保存在这台手机里，只用来读取设备列表。\n"
                + "留空并保存，会清除已保存的密钥。");
        help.setTextColor(COLOR_MUTED);
        help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        help.setLineSpacing(0, 1.15f);
        help.setPadding(dp(2), 0, dp(2), dp(10));

        final EditText keyEdit = styledEdit("tskey-api-…");
        keyEdit.setText(prefs.getString("ts_api_key", ""));
        keyEdit.setSelection(keyEdit.getText().length());

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.addView(help);
        content.addView(keyEdit, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));

        showCardDialog("Tailscale 密钥", content, "保存", () -> {
            String key = keyEdit.getText().toString().trim();
            prefs.edit().putString("ts_api_key", key).apply();
            toast(key.isEmpty() ? "已清除密钥" : "密钥已保存");
            if (onSaved != null) onSaved.run();
            return true;
        });
    }

    /** 创建添加手机弹窗内的独立分区，标题固定显示，内容可单独展开。 */
    private LinearLayout createAddDeviceSection(String title) {
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);
        section.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF1A211D, 0xFF242C27});
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), 0xFF3C4A42);
        section.setBackground(bg);
        section.setElevation(dp(2));

        TextView heading = new TextView(this);
        heading.setText(title);
        heading.setTextColor(COLOR_INK);
        heading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setPadding(dp(2), 0, dp(2), dp(5));
        section.addView(heading);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        section.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        section.setTag(content);
        return section;
    }

    private void setInlinePanelMessage(LinearLayout panel, String message) {
        panel.removeAllViews();
        panel.setVisibility(View.VISIBLE);
        TextView label = new TextView(this);
        label.setText(message);
        label.setTextColor(COLOR_MUTED);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setGravity(Gravity.CENTER);
        label.setPadding(dp(8), dp(10), dp(8), dp(10));
        panel.addView(label, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private TextView inlineChoice(String text, View.OnClickListener listener) {
        TextView item = toolButton(text, listener);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        item.setPadding(dp(10), dp(9), dp(10), dp(9));
        item.setMinHeight(dp(40));
        item.setElevation(dp(1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        return item;
    }

    /** 在添加手机弹窗内展开历史设备，不再另开对话框。 */
    private void showHistoryPanel(final EditText target, final LinearLayout panel) {
        final List<String> hist = getHistory();
        panel.removeAllViews();
        panel.setVisibility(View.VISIBLE);
        if (hist.isEmpty()) {
            setInlinePanelMessage(panel, "还没有连接过的手机");
            return;
        }
        for (String address : hist) {
            final String selectedAddress = address;
            TextView item = inlineChoice(historyLabel(address), v -> {
                target.setText(selectedAddress);
                target.setSelection(target.getText().length());
                panel.setVisibility(View.GONE);
            });
            item.setOnLongClickListener(v -> {
                removeHistory(selectedAddress);
                showHistoryPanel(target, panel);
                toast("已从列表中删除");
                return true;
            });
            panel.addView(item);
        }
    }

    /** 扫描结果、进度和错误信息均在添加手机弹窗内部向下展开。 */
    private void scanLanDevices(final EditText target, final LinearLayout panel) {
        setInlinePanelMessage(panel, "正在扫描…请稍候");
        final Thread scanThread = new Thread(() -> {
            final List<DeviceScanner.LanDevice> found = DeviceScanner.scanLan();
            runOnUiThread(() -> {
                if (isFinishing()) return;
                panel.removeAllViews();
                panel.setVisibility(View.VISIBLE);
                if (found.isEmpty()) {
                    setInlinePanelMessage(panel,
                            "没有发现可连接的设备。请确认手机处于同一局域网，并已开启 ADB TCP/IP（5555 端口）。");
                    return;
                }
                TextView summary = new TextView(this);
                summary.setText("发现 " + found.size() + " 台设备，点击填入地址");
                summary.setTextColor(COLOR_MUTED);
                summary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                summary.setPadding(dp(2), 0, dp(2), dp(4));
                panel.addView(summary);
                for (DeviceScanner.LanDevice device : found) {
                    final String address = device.address;
                    TextView item = inlineChoice(device.name + "    " + device.address, v -> {
                        target.setText(address);
                        target.setSelection(target.getText().length());
                        panel.setVisibility(View.GONE);
                    });
                    panel.addView(item);
                }
            });
        }, "lan-adb-scan");
        scanThread.start();
    }

    // ---- 连接过的手机（历史记录）

    private List<String> getHistory() {
        List<String> list = new ArrayList<>();
        for (String line : prefs.getString("history", "").split("\n")) {
            String t = line.trim();
            if (!t.isEmpty() && !list.contains(t)) {
                list.add(t);
            }
        }
        return list;
    }

    private void saveHistory(List<String> list) {
        prefs.edit().putString("history", TextUtils.join("\n", list)).apply();
    }

    /** 连接成功的地址放到历史记录最前面。 */
    private void addHistory(String addr) {
        List<String> list = getHistory();
        list.remove(addr);
        list.add(0, addr);
        while (list.size() > HISTORY_MAX) {
            list.remove(list.size() - 1);
        }
        saveHistory(list);
    }

    /** 以前保存的地址（旧版本只记了最近一台）补进历史记录，不改变顺序。 */
    private void ensureInHistory(String addr) {
        if (TextUtils.isEmpty(addr)) {
            return;
        }
        List<String> list = getHistory();
        if (!list.contains(addr)) {
            list.add(addr);
            saveHistory(list);
        }
    }

    private void removeHistory(String addr) {
        List<String> list = getHistory();
        list.remove(addr);
        saveHistory(list);
    }

    private String historyLabel(String addr) {
        String serial = computeSerial(addr);
        String name = serial == null ? "" : prefs.getString("name_" + serial, "");
        StringBuilder sb = new StringBuilder();
        if (!name.isEmpty()) {
            sb.append(name).append("   ");
        }
        sb.append(addr);
        if (serial != null) {
            for (Slot other : slots) {
                if (other.active && serial.equals(other.serial)) {
                    sb.append("   （已在窗口").append(other.index + 1).append("）");
                    break;
                }
            }
        }
        return sb.toString();
    }

    private boolean addPhone(Slot slot, String addr) {
        if (TextUtils.isEmpty(addr)) {
            toast("请输入手机地址");
            return false;
        }
        String serial = computeSerial(addr);
        if (serial == null) {
            toast("地址格式不对，应该像 192.168.1.20:5555");
            return false;
        }
        for (Slot other : slots) {
            if (other != slot && other.active && serial.equals(other.serial)) {
                toast("这台手机已经在窗口 " + (other.index + 1) + " 里了");
                return false;
            }
        }
        slot.addr = addr;
        slot.serial = serial;
        slot.displayName = prefs.getString("display_name_" + serial, "");
        slot.active = true;
        slot.rotation = prefs.getInt("rot_" + serial, 0);
        slot.state = 1;
        slot.retries = 0;
        slot.lastSize = null;
        slot.infoTitle = "";
        slot.infoSub = "";
        slot.infoDetail = "";
        slot.infoTime = 0;
        prefs.edit().putString("addr" + slot.index, addr).putString("last_addr", addr).apply();
        addHistory(addr);

        // 主窗口还是空的，就让新加的手机成为主窗口
        if (!slots[focusIndex].active) {
            focusIndex = slot.index;
        }
        layoutStage();
        refreshTopBar();
        refreshApps();
        startConnection(slot);
        return true;
    }

    /** 移除前二次确认；主窗口设置菜单和设备长按菜单共用此入口。 */
    private void removePhone(final Slot slot) {
        if (!slot.active) return;
        if (slot.isApp) {
            showConfirmDialog("关闭应用窗口？", "确定关闭“" + slotTitle(slot) + "”吗？\n\n"
                    + "窗口里的应用会随虚拟屏幕一起关闭，被控手机本身的屏幕不受影响。", "关闭", () -> {
                removePhoneNow(slot);
                return true;
            });
            return;
        }
        showConfirmDialog("移除设备？",
                "确定从当前控制界面移除“" + slotTitle(slot) + "”吗？\n\n"
                        + "这会停止该设备的 Scrcpy 连接，但不会删除已保存的设备名称和常用应用设置。",
                "移除", () -> {
                    removePhoneNow(slot);
                    return true;
                });
    }

    private void removePhoneNow(Slot slot) {
        // 移除一台手机时，它名下的应用窗口一起关闭
        if (!slot.isApp) {
            for (Slot other : slots) {
                if (other.active && other.isApp && other.parent == slot) removePhoneNow(other);
            }
        }
        Session s = slot.session;
        slot.session = null;
        if (s != null) s.stop();
        // 即使仍处于连接阶段、尚未创建 Session，也清理该窗口使用的 ADB forward。
        final int port = slot.localPort;
        final String serial = slot.serial;
        if (serial != null) {
            new Thread(() -> AdbHelper.adbCmd(App.mContext, "-s", serial, "forward", "--remove", "tcp:" + port),
                    "multi-cleanup").start();
        }
        slot.active = false;
        slot.isApp = false;
        slot.parent = null;
        slot.appPkg = null;
        slot.rotation = 0;
        slot.state = 0;
        slot.addr = "";
        slot.displayName = "";
        slot.serial = null;
        slot.lastSize = null;
        slot.infoTitle = "";
        slot.infoSub = "";
        slot.infoDetail = "";
        resetInfoCardFace();
        prefs.edit().remove("addr" + slot.index).apply();
        if (focusIndex == slot.index) {
            focusIndex = firstActiveIndex();
        }
        layoutStage();
        refreshTopBar();
        refreshApps();
    }

    private void reconnect(Slot slot) {
        if (!slot.active) {
            return;
        }
        Session s = slot.session;
        slot.session = null;
        if (s != null) {
            s.stop();
        }
        slot.state = 1;
        slot.retries = 0;
        slot.infoTime = 0;
        startConnection(slot);
    }

    private void showSlotMenu(final Slot slot) {
        if (!slot.active) {
            showAddDialog(slot);
            return;
        }
        if (slot.isApp) {
            showMenuDialog(slotTitle(slot), new String[]{"重新打开应用", "关闭此窗口"}, which -> {
                if (which == 0) reconnect(slot);
                else removePhone(slot);
            });
            return;
        }
        showMenuDialog(slotTitle(slot) + "  ·  " + slot.addr,
                new String[]{"修改设备名称", "设备设置", "重新连接", "移除这台手机"}, which -> {
                    if (which == 0) editSlotName(slot);
                    else if (which == 1) showDeviceSettings(slot);
                    else if (which == 2) reconnect(slot);
                    else removePhone(slot);
                });
    }

    private void editSlotName(final Slot slot) {
        final EditText input = styledEdit("留空则恢复显示设备型号");
        input.setText(slotTitle(slot));
        input.setSelection(input.getText().length());
        TextView help = new TextView(this);
        help.setText("名称会显示在该手机窗口左上角，并按设备保存。");
        help.setTextColor(COLOR_MUTED);
        help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        help.setPadding(dp(2), 0, dp(2), dp(10));
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.addView(help);
        content.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));
        showCardDialog("自定义窗口名称", content, "保存", () -> {
            String name = input.getText().toString().trim();
            // 空名称表示不使用自定义名称，自动回退到设备型号。
            slot.displayName = name;
            if (slot.serial != null) {
                if (TextUtils.isEmpty(name)) prefs.edit().remove("display_name_" + slot.serial).apply();
                else prefs.edit().putString("display_name_" + slot.serial, name).apply();
            }
            refreshStatus();
            refreshTopBar();
            return true;
        });
    }

    /** 齿轮菜单：改名、重连、移除在窗口的名称栏长按菜单里，编辑应用在应用栏里，这里不再重复。 */
    private void showMainMenu() {
        final Slot f = phoneOf(slots[focusIndex]);
        if (f == null || !f.active) {
            showMenuDialog("设置", new String[]{"设备管理与配对", "复制运行日志（反馈问题用）", "单设备连接设置"}, which -> {
                if (which == 0) showDeviceManager();
                else if (which == 1) copyRuntimeLog();
                else openSingleDevicePage();
            });
            return;
        }
        showMenuDialog("设置", new String[]{"设备管理与配对", "当前设备设置", "重新连接全部手机",
                "复制运行日志（反馈问题用）", "单设备连接设置"}, which -> {
            if (which == 0) showDeviceManager();
            else if (which == 1) showDeviceSettings(f);
            else if (which == 2) {
                for (Slot other : slots) reconnect(other);
            } else if (which == 3) copyRuntimeLog();
            else openSingleDevicePage();
        });
    }

    // ------------------------------------------------------------- 通用小控件

    private TextView label(String text, float size, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        if (bold) tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return tv;
    }

    private TextView pill(String text, boolean primary) {
        TextView tv = label(text, 12, primary ? 0xFF003824 : COLOR_INK, primary);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(14), dp(7), dp(14), dp(7));
        tv.setBackground(primary ? roundedBg(COLOR_FOCUS) : outlinedBg(0xE61A211D, COLOR_LINE));
        pressable(tv);
        if (primary) outerGlow(tv);
        return tv;
    }

    // ------------------------------------------------------------- 发光效果
    /** 几层越往里越淡的描边叠出微弱的内发光。 */
    private static final int[] STRONG_GLOW = {0xE0, 0x55, 0x30, 0x18, 0x0A};
    private static final int[] SOFT_GLOW = {0x4D, 0x1C, 0x0D};

    private android.graphics.drawable.Drawable glow(int radiusDp) {
        return glow(radiusDp, STRONG_GLOW);
    }

    private android.graphics.drawable.Drawable glow(int radiusDp, int[] alpha) {
        android.graphics.drawable.Drawable[] layers = new android.graphics.drawable.Drawable[alpha.length];
        for (int i = 0; i < alpha.length; i++) {
            GradientDrawable ring = new GradientDrawable();
            ring.setColor(Color.TRANSPARENT);
            ring.setCornerRadius(Math.max(0, dp(radiusDp) - i * dp(2)));
            ring.setStroke(dp(2), (COLOR_FOCUS & 0x00FFFFFF) | (alpha[i] << 24));
            layers[i] = ring;
        }
        android.graphics.drawable.LayerDrawable result = new android.graphics.drawable.LayerDrawable(layers);
        for (int i = 1; i < alpha.length; i++) {
            int inset = i * dp(2) - dp(1);
            result.setLayerInset(i, inset, inset, inset, inset);
        }
        return result;
    }

    /** 带颜色的投影，Android 9 起支持。 */
    private void outerGlow(View v) {
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            v.setElevation(dp(8));
            v.setOutlineAmbientShadowColor(COLOR_FOCUS);
            v.setOutlineSpotShadowColor(COLOR_FOCUS);
        }
    }

    // ------------------------------------------------------------- 全屏悬浮控件

    private void buildFullscreenControls() {
        fsInfo = pill("", false);
        fsInfo.setOnLongClickListener(v -> {
            showSlotMenu(slots[focusIndex]);
            return true;
        });
        fsInfo.setContentDescription("长按打开设备管理菜单");
        fsSwitch = pill("", false);
        fsSwitch.setOnClickListener(v -> switchToNextPhone());
        fsExit = iconButton(IconButton.RESTORE, v -> setMaximized(false));
        fsExit.setLabel("");
        fsExit.setContentDescription("退出全屏");
        GradientDrawable circle = outlinedBg(0xE61A211D, COLOR_LINE);
        circle.setShape(GradientDrawable.OVAL);
        fsExit.setBackground(circle);

        fsDock = new LinearLayout(this);
        fsDock.setGravity(Gravity.CENTER_VERTICAL);
        fsDock.setPadding(dp(8), dp(4), dp(8), dp(4));
        GradientDrawable dockBg = outlinedBg(0xE61A211D, COLOR_LINE);
        dockBg.setCornerRadius(dp(28));
        fsDock.setBackground(dockBg);
        fsKeys = new LinearLayout(this);
        addFloatingKey(IconButton.BACK, v -> sendKeyToFocus(KEY_BACK));
        addFloatingKey(IconButton.HOME, v -> sendKeyToFocus(KEY_HOME));
        addFloatingKey(IconButton.RECENTS, v -> sendKeyToFocus(KEY_APP_SWITCH));
        addFloatingKey(IconButton.VOL_UP, v -> sendKeyToFocus(24));
        addFloatingKey(IconButton.VOL_DOWN, v -> sendKeyToFocus(25));
        addFloatingKey(IconButton.ROTATE, v -> rotateMainContent());
        fsDock.addView(fsKeys);
        TextView fold = label("›", 22, COLOR_INK, false);
        fold.setGravity(Gravity.CENTER);
        fold.setBackground(roundedBg(COLOR_BUTTON));
        fold.setContentDescription("收起或展开按键");
        fold.setOnClickListener(v -> {
            boolean hide = fsKeys.getVisibility() == View.VISIBLE;
            fsKeys.setVisibility(hide ? View.GONE : View.VISIBLE);
            fold.setText(hide ? "‹" : "›");
        });
        fsDock.addView(fold, new LinearLayout.LayoutParams(dp(32), dp(32)));

        fsModes = new LinearLayout(this);
        fsFit = pill("适应屏幕", false);
        fsCrop = pill("铺满裁切", false);
        fsLock = pill("锁定横屏", false);
        fsFit.setOnClickListener(v -> {
            cropFill = false;
            layoutStage();
        });
        fsCrop.setOnClickListener(v -> {
            cropFill = true;
            layoutStage();
        });
        fsLock.setOnClickListener(v -> {
            setLandscapeLocked(!landscapeLocked);
            layoutStage();
        });
        for (TextView mode : new TextView[]{fsFit, fsCrop, fsLock}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(4), 0, dp(4), 0);
            fsModes.addView(mode, lp);
        }

        for (View v : new View[]{fsInfo, fsSwitch, fsExit, fsDock, fsModes}) {
            v.setElevation(dp(20));
            v.setVisibility(View.GONE);
        }
        stage.addView(fsInfo, floatingLp(Gravity.TOP | Gravity.START, -2, -2));
        stage.addView(fsSwitch, floatingLp(Gravity.TOP | Gravity.END, -2, -2));
        stage.addView(fsExit, floatingLp(Gravity.TOP | Gravity.END, dp(40), dp(40)));
        stage.addView(fsDock, floatingLp(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, -2, -2));
        stage.addView(fsModes, floatingLp(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, -2, -2));
    }

    private void addFloatingKey(int type, View.OnClickListener listener) {
        IconButton key = iconButton(type, listener);
        key.setContentDescription(defaultLabel(type));
        key.setLabel("");
        fsKeys.addView(key, new LinearLayout.LayoutParams(dp(44), dp(44)));
    }

    private FrameLayout.LayoutParams floatingLp(int gravity, int width, int height) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(width, height);
        lp.gravity = gravity;
        return lp;
    }

    private void setMargins(View v, int left, int top, int right, int bottom) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
        lp.setMargins(left, top, right, bottom);
        v.setLayoutParams(lp);
    }

    private void updateFullscreenControls(Slot focus) {
        if (fsDock == null) return;
        int visibility = maximized ? View.VISIBLE : View.GONE;
        fsInfo.setVisibility(visibility);
        fsSwitch.setVisibility(visibility);
        fsExit.setVisibility(visibility);
        fsDock.setVisibility(visibility);
        if (!maximized) {
            fsModes.setVisibility(View.GONE);
            return;
        }
        Slot info = infoSlot(focus);
        StringBuilder text = new StringBuilder("● ").append(slotTitle(focus));
        if (!TextUtils.isEmpty(info.latency)) text.append("  ").append(info.latency);
        if (!TextUtils.isEmpty(info.statBattery)) text.append(" · ").append(info.statBattery);
        setTextIfChanged(fsInfo, text);
        int count = 0;
        for (Slot slot : slots) {
            if (slot.active) count++;
        }
        setTextIfChanged(fsSwitch, "切换 (" + count + ")");
        if (count < 2) fsSwitch.setVisibility(View.GONE);

        // 避开挖孔和手势条
        int top = systemPadding[1] + dp(8);
        int bottom = systemPadding[3] + dp(16);
        setMargins(fsInfo, dp(12), top + dp(4), 0, 0);
        setMargins(fsExit, 0, top, dp(12), 0);
        setMargins(fsSwitch, 0, top + dp(4), dp(60), 0);
        setMargins(fsDock, 0, 0, 0, bottom);
        setMargins(fsModes, 0, 0, 0, bottom + dp(60));

        int[] r = remoteSize(focus);
        boolean wide = landscapeLocked || ((focus.rotation % 180 == 0) ? r[0] > r[1] : r[1] > r[0]);
        fsModes.setVisibility(wide ? View.VISIBLE : View.GONE);
        fsFit.setTextColor(cropFill ? COLOR_INK : COLOR_FOCUS);
        fsCrop.setTextColor(cropFill ? COLOR_FOCUS : COLOR_INK);
        fsLock.setTextColor(landscapeLocked ? COLOR_FOCUS : COLOR_INK);
    }

    private void setLandscapeLocked(boolean locked) {
        landscapeLocked = locked;
        setRequestedOrientation(locked
                ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    private void switchToNextPhone() {
        for (int step = 1; step < SLOT_COUNT; step++) {
            int index = (focusIndex + step) % SLOT_COUNT;
            if (slots[index].active) {
                setFocus(index);
                return;
            }
        }
    }

    // ------------------------------------------------------------- 设备管理与无线配对

    /** 连一下被控端的 adb 端口，用耗时当作网络延迟。连不上返回空串。 */
    private static String measureLatency(String serial) {
        int colon = serial.lastIndexOf(':');
        if (colon < 0) return "";
        try (java.net.Socket socket = new java.net.Socket()) {
            java.net.InetSocketAddress address = new java.net.InetSocketAddress(
                    serial.substring(0, colon), Integer.parseInt(serial.substring(colon + 1)));
            long start = SystemClock.elapsedRealtime();
            socket.connect(address, 2000);
            return Math.max(1, SystemClock.elapsedRealtime() - start) + "ms";
        } catch (Exception e) {
            return "";
        }
    }

    private Slot freeSlot() {
        for (Slot slot : slots) {
            if (!slot.active) return slot;
        }
        return null;
    }

    private void showDeviceManager() {
        final android.app.Dialog page = new android.app.Dialog(this,
                android.R.style.Theme_DeviceDefault_NoActionBar);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(12), dp(12), dp(24));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = pill("←", false);
        back.setOnClickListener(v -> page.dismiss());
        header.addView(back);
        TextView title = label("设备管理与无线配对", 18, COLOR_INK, true);
        title.setPadding(dp(12), 0, 0, 0);
        header.addView(title);
        root.addView(header);

        final LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        final Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> fillDeviceList(list, page, refresh[0]);
        root.addView(buildAddCard(refresh[0]), cardLp());
        root.addView(list);
        refresh[0].run();

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(COLOR_BG);
        scroll.setFitsSystemWindows(true);
        scroll.addView(root);
        page.setContentView(scroll);
        managerPage = page;
        page.show();
        // 从“扫描 / 设置”弹窗回来时刷新设备列表
        scroll.getViewTreeObserver().addOnWindowFocusChangeListener(hasFocus -> {
            if (hasFocus) refresh[0].run();
        });
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        return lp;
    }

    private View buildAddCard(final Runnable changed) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(12), dp(12), dp(12));
        card.setBackground(outlinedBg(COLOR_CARD, COLOR_LINE));
        card.addView(label("新增无线 ADB 设备", 15, COLOR_INK, true));

        LinearLayout tabs = new LinearLayout(this);
        tabs.setPadding(0, dp(10), 0, dp(10));
        final TextView direct = pill("IP 直连", true);
        final TextView pairing = pill("配对码 (Android 11+)", false);
        tabs.addView(direct, new LinearLayout.LayoutParams(0, -2, 1f));
        tabs.addView(pairing, new LinearLayout.LayoutParams(0, -2, 1f));
        card.addView(tabs);

        final LinearLayout directBox = new LinearLayout(this);
        directBox.setOrientation(LinearLayout.VERTICAL);
        final EditText address = styledEdit("设备 IP:端口，例如 192.168.1.20:5555");
        directBox.addView(address);
        TextView connect = pill("连接设备", true);
        connect.setOnClickListener(v -> {
            Slot slot = freeSlot();
            if (slot == null) {
                toast("窗口已经满了，请先断开一台");
                return;
            }
            if (addPhone(slot, address.getText().toString().trim())) {
                address.setText("");
                changed.run();
            }
        });
        directBox.addView(connect, cardLp());
        TextView more = pill("扫描局域网 / 历史设备", false);
        more.setOnClickListener(v -> {
            Slot slot = freeSlot();
            if (slot == null) toast("窗口已经满了，请先断开一台");
            else showAddDialog(slot);
        });
        directBox.addView(more, cardLp());
        card.addView(directBox);

        final LinearLayout pairBox = new LinearLayout(this);
        pairBox.setOrientation(LinearLayout.VERTICAL);
        pairBox.setVisibility(View.GONE);
        final EditText pairAddress = styledEdit("配对用的 IP:端口（手机配对弹窗里显示的）");
        final EditText code = styledEdit("6 位配对码");
        code.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        pairBox.addView(pairAddress);
        pairBox.addView(code, cardLp());
        TextView pair = pill("开始配对", true);
        pair.setOnClickListener(v -> {
            final String target = pairAddress.getText().toString().trim();
            final String secret = code.getText().toString().trim();
            if (computeSerial(target) == null || secret.length() != 6) {
                toast("请填写配对地址和 6 位配对码");
                return;
            }
            toast("正在配对…");
            new Thread(() -> {
                final String out = AdbHelper.adbCmd(App.mContext, "pair", target, secret);
                runOnUiThread(() -> {
                    if (out != null && out.contains("Successfully paired")) {
                        toast("配对成功，请用无线调试页面上的 IP:端口 连接");
                        direct.performClick();
                    } else {
                        toast("配对失败，请检查地址和配对码");
                    }
                });
            }, "adb-pair").start();
        });
        pairBox.addView(pair, cardLp());
        card.addView(pairBox);

        direct.setOnClickListener(v -> selectTab(direct, pairing, directBox, pairBox));
        pairing.setOnClickListener(v -> selectTab(pairing, direct, pairBox, directBox));
        return card;
    }

    private void selectTab(TextView on, TextView off, View show, View hide) {
        on.setBackground(roundedBg(COLOR_FOCUS));
        outerGlow(on);
        off.setElevation(0);
        on.setTextColor(0xFF003824);
        off.setBackground(outlinedBg(COLOR_CARD, COLOR_LINE));
        off.setTextColor(COLOR_INK);
        show.setVisibility(View.VISIBLE);
        hide.setVisibility(View.GONE);
    }

    private void fillDeviceList(LinearLayout list, final android.app.Dialog page, final Runnable refresh) {
        list.removeAllViews();
        List<Slot> phones = new ArrayList<>();
        for (Slot slot : slots) {
            if (slot.active && !slot.isApp) phones.add(slot);
        }
        TextView count = label("已连接设备 (" + phones.size() + ")", 13, COLOR_MUTED, false);
        count.setPadding(dp(4), dp(14), 0, 0);
        list.addView(count);
        int side = 0;
        for (final Slot slot : phones) {
            final boolean main = slot.index == focusIndex;
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(12), dp(10), dp(12), dp(10));
            card.setBackground(outlinedBg(COLOR_CARD, main ? COLOR_FOCUS : COLOR_LINE));
            card.setForeground(main ? glow(16) : null);

            LinearLayout top = new LinearLayout(this);
            top.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = label("", 15, COLOR_INK, true);
            name.setText(titleWithDot(slot));
            name.setSingleLine(true);
            top.addView(name);
            TextView role = label(main ? "当前主屏" : "副屏 " + (++side), 11,
                    main ? COLOR_FOCUS : COLOR_MUTED, false);
            role.setBackground(roundedBg(COLOR_BUTTON));
            role.setPadding(dp(8), dp(1), dp(8), dp(1));
            LinearLayout roleBox = new LinearLayout(this);
            roleBox.setPadding(dp(8), 0, dp(8), 0);
            roleBox.addView(role);
            top.addView(roleBox, new LinearLayout.LayoutParams(0, -2, 1f));
            top.addView(label(slot.latency, 12, COLOR_FOCUS, false));
            card.addView(top);

            String detail = slot.addr + (TextUtils.isEmpty(slot.infoSub) ? "" : " · " + slot.infoSub);
            TextView info = label(detail, 12, COLOR_MUTED, false);
            info.setTypeface(Typeface.MONOSPACE);
            info.setPadding(0, dp(4), 0, dp(6));
            card.addView(info);

            LinearLayout actions = new LinearLayout(this);
            actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            TextView settings = pill("画面设置", false);
            settings.setOnClickListener(v -> showDeviceSettings(slot));
            actions.addView(settings);
            actions.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
            TextView remove = pill("断开", false);
            remove.setTextColor(0xFFFFB4AB);
            remove.setOnClickListener(v -> showConfirmDialog("断开设备",
                    "确定断开 " + slotTitle(slot) + " 吗？", "断开", () -> {
                        removePhoneNow(slot);
                        refresh.run();
                        return true;
                    }));
            actions.addView(remove);
            if (!main) {
                TextView promote = pill("设为主屏", true);
                promote.setOnClickListener(v -> {
                    setFocus(slot.index);
                    page.dismiss();
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.leftMargin = dp(8);
                actions.addView(promote, lp);
            }
            card.addView(actions);
            list.addView(card, cardLp());
        }
    }

    private void openSingleDevicePage() {
        startActivity(new android.content.Intent(this, MainActivity.class));
    }

    private Slot phoneOf(Slot slot) {
        return slot.isApp && slot.parent != null ? slot.parent : slot;
    }

    // ------------------------------------------------------------- 每台设备的设置
    private static final String[] SETTING_KEYS = {"size_", "bitrate_", "fps_", "view_only_", "codec_", "audio_"};
    private static final String[] SETTING_NAMES = {"分辨率（最长边）", "码率", "帧率", "仅观看，不控制", "编码格式", "声音"};
    private static final int[][] SETTING_VALUES = {
            {800, MAX_SIZE, 1920, 2400},
            {1024 * 1024, BIT_RATE, 4 * 1024 * 1024, 8 * 1024 * 1024},
            {15, FRAME_RATE, 60},
            {0, 1},
            {0, 1},
            {0, 1}};
    private static final String[][] SETTING_LABELS = {
            {"800", "1280", "1920", "2400"},
            {"1 Mbps", "2 Mbps", "4 Mbps", "8 Mbps"},
            {"15", "30", "60"},
            {"关", "开"},
            {"H.264", "H.265"},
            {"关", "开"}};
    private static final int[] SETTING_DEFAULTS = {MAX_SIZE, BIT_RATE, FRAME_RATE, 0, 0, 0};

    private String deviceCodec(String addr) {
        return deviceSetting(addr, 4) == 1 ? Options.CODEC_H265 : Options.CODEC_H264;
    }

    private String deviceEncoder(String addr) {
        return prefs.getString("encoder_" + addr, "");
    }

    /** 声音只在手机主画面上转发，应用小窗不出声，避免重复播放。 */
    private boolean deviceAudio(Slot slot) {
        return !slot.isApp && deviceSetting(slot.addr, 5) == 1;
    }

    private int deviceSetting(String addr, int key) {
        return prefs.getInt(SETTING_KEYS[key] + addr, SETTING_DEFAULTS[key]);
    }

    private void saveDeviceSettings(String addr, int[] values) {
        android.content.SharedPreferences.Editor editor = prefs.edit();
        for (int i = 0; i < SETTING_KEYS.length; i++) {
            editor.putInt(SETTING_KEYS[i] + addr, values[i]);
        }
        editor.apply();
    }

    private int[] loadDeviceSettings(String addr) {
        int[] values = new int[SETTING_KEYS.length];
        for (int i = 0; i < values.length; i++) {
            values[i] = deviceSetting(addr, i);
        }
        return values;
    }

    /** 每项一个按钮，点一下切换到下一个值；改过时 changed[0] 置为 true。 */
    private LinearLayout deviceSettingsPanel(int[] values, boolean[] changed, String[] encoder) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < SETTING_KEYS.length; i++) {
            final int key = i;
            final TextView row = toolButton("", null);
            row.setTextColor(COLOR_INK);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            row.setText(settingText(key, values[key]));
            row.setOnClickListener(v -> {
                int next = 0;
                for (int j = 0; j < SETTING_VALUES[key].length; j++) {
                    if (SETTING_VALUES[key][j] == values[key]) next = (j + 1) % SETTING_VALUES[key].length;
                }
                values[key] = SETTING_VALUES[key][next];
                changed[0] = true;
                row.setText(settingText(key, values[key]));
            });
            panel.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        }
        final EditText encoderEdit = styledEdit("指定编码器（留空为默认）");
        encoderEdit.setText(encoder[0]);
        encoderEdit.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                encoder[0] = text.toString().trim();
                changed[0] = true;
            }

            @Override
            public void afterTextChanged(android.text.Editable text) {
            }
        });
        panel.addView(encoderEdit, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return panel;
    }

    private String settingText(int key, int value) {
        String label = String.valueOf(value);
        for (int j = 0; j < SETTING_VALUES[key].length; j++) {
            if (SETTING_VALUES[key][j] == value) label = SETTING_LABELS[key][j];
        }
        return SETTING_NAMES[key] + "：" + label;
    }

    private void showDeviceSettings(final Slot phone) {
        final int[] values = loadDeviceSettings(phone.addr);
        final boolean[] changed = {false};
        final String[] encoder = {deviceEncoder(phone.addr)};
        showCardDialog("设备设置", deviceSettingsPanel(values, changed, encoder), "应用", () -> {
            if (!changed[0]) return true;
            saveDeviceSettings(phone.addr, values);
            prefs.edit().putString("encoder_" + phone.addr, encoder[0]).apply();
            for (Slot other : slots) {
                if (other == phone || (other.isApp && other.parent == phone)) reconnect(other);
            }
            return true;
        });
    }

    // ------------------------------------------------------------- 连接逻辑

    /** 打开界面时，自动连接上次保存的手机。 */
    private void autoStart() {
        for (Slot slot : slots) {
            if (slot.active) {
                slot.state = 1;
                startConnection(slot);
            }
        }
    }

    /** server jar 只需要从 assets 写一次，多路同时连接时不能重复写。 */
    private synchronized void ensureJar() {
        if (!jarReady) {
            AdbHelper.writeAssetsJarServer(App.mContext);
            jarReady = true;
        }
    }

    private void startConnection(final Slot slot) {
        slot.connectStart = SystemClock.elapsedRealtime();
        new Thread(() -> {
            ensureJar();
            connectSlot(slot);
        }, "connect-" + slot.index).start();
    }

    private void connectSlot(final Slot slot) {
        try {
            String[] info = Util.getServerHostAndPort(slot.addr);
            String host = info[0];
            int port = Integer.parseInt(info[1]);

            Options options = new Options();
            options.setIp(Scrcpy.LOCAL_IP);
            options.setMaxSize(deviceSetting(slot.addr, 0));
            options.setBitRate(deviceSetting(slot.addr, 1));
            options.setTunnelForward(true);
            options.setEnableAudioForward(deviceAudio(slot));
            options.setVideoCodec(deviceCodec(slot.addr));
            options.setVideoEncoder(deviceEncoder(slot.addr));
            options.setFrameRate(deviceSetting(slot.addr, 2));
            if (slot.isApp) {
                // 应用窗口：被控手机上新建一块虚拟屏幕，把应用开在上面，只镜像这块虚拟屏幕
                options.setDevicePort(APP_WINDOW_BASE_PORT + slot.index);
                options.setVirtualDisplay(true);
                options.setStartApp(slot.appPkg);
                options.setMaxSize(2400);                // K40S 上即原生 1080x2400
                options.setBitRate(deviceSetting(slot.addr, 1) * 2);        // 分辨率变大，码率一起提高
            }

            SendCommands send = new SendCommands();
            SendCommands.CmdStatus status = send.SendAdbCommands(
                    App.mContext, host, port, slot.localPort, options);
            Log.i(TAG, "[slot" + slot.index + "] SendAdbCommands -> " + status);

            if (status != SendCommands.CmdStatus.SUCCESS) {
                slot.state = 2;
                if (slot.isApp) runOnUiThread(() -> fallbackAppWindow(slot));
                return;
            }
            runOnUiThread(() -> beginSession(slot));
        } catch (Exception e) {
            Log.e(TAG, "[slot" + slot.index + "] connect failed: " + e);
            slot.state = 2;
        }
    }

    private void beginSession(final Slot slot) {
        if (isFinishing() || !slot.active) {
            return;
        }
        Surface surface = slot.surface;
        if (surface == null || !surface.isValid()) {
            if (slot.retries++ < 20) {
                // Surface 还没创建好，稍等再试
                stage.postDelayed(() -> beginSession(slot), 300);
            } else {
                Log.e(TAG, "[slot" + slot.index + "] surface not ready");
                slot.state = 2;
            }
            return;
        }
        Session session = new Session("phone" + (slot.index + 1));
        session.setCallbacks(new Session.Callbacks() {
            @Override
            public void loadNewRotation() {
                // 被控手机旋转了：Session 已经交换了分辨率，这里重新摆放画面
                runOnUiThread(MultiActivity.this::layoutStage);
            }

            @Override
            public void errorDisconnect() {
                slot.state = 2;
                slot.session = null;
            }
        });
        slot.session = session;
        slot.state = 1;
        String target = videoTarget(slot);
        Log.i(TAG, "[slot" + slot.index + "] video socket -> " + target);
        session.start(surface, target, slot.surfaceH, slot.surfaceW, 50,
                deviceAudio(slot), deviceCodec(slot.addr));
    }

    /**
     * 局域网和 Tailscale 地址直接连被控端的端口，画面和触摸不经过本机 adb 转发；
     * 其他地址仍走 adb。注意：局域网直连没有加密，只应在可信任的网络里使用。
     */
    private String videoTarget(Slot slot) {
        if (slot.addr != null) {
            String host = slot.addr.split(":")[0];
            boolean lan = host.matches("(10\\.\\d+|192\\.168|172\\.(1[6-9]|2\\d|3[01]))\\.\\d+\\.\\d+");
            boolean tailscale = DeviceScanner.isTailscaleIp(host);
            if (lan || tailscale) {
                return host + ":" + (slot.isApp ? APP_WINDOW_BASE_PORT + slot.index : 7007);
            }
        }
        return Scrcpy.LOCAL_IP + ":" + slot.localPort;
    }

    /** 画面是否经由本机 adb 转发。 */
    private boolean usesAdbForward(Slot slot) {
        return videoTarget(slot).startsWith(Scrcpy.LOCAL_IP + ":");
    }

    private void stopAll() {
        boolean hadAny = false;
        for (Slot slot : slots) {
            Session s = slot.session;
            slot.session = null;
            if (s != null) {
                hadAny = true;
                s.stop();
            }
        }
        if (hadAny) {
            // 只移除本界面用到的端口转发，不影响别的连接
            new Thread(() -> {
                for (Slot slot : slots) {
                    AdbHelper.adbCmd(App.mContext, "forward", "--remove", "tcp:" + slot.localPort);
                }
            }, "multi-cleanup").start();
        }
    }
}
