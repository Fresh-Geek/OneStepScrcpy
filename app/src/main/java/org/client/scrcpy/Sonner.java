package org.client.scrcpy;

import android.app.Activity;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

/** Sonner 风格的底部提示卡片；非 Activity 环境退回系统 Toast。 */
public final class Sonner {
    private static final String TAG = "sonner";

    private Sonner() {
    }

    public static void show(Context context, int resId) {
        show(context, context.getText(resId));
    }

    public static void show(Context context, CharSequence msg) {
        if (!(context instanceof Activity) || ((Activity) context).isFinishing()) {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show();
            return;
        }
        Activity activity = (Activity) context;
        activity.runOnUiThread(() -> attach(activity, msg));
    }

    private static void attach(Activity activity, CharSequence msg) {
        ViewGroup root = (ViewGroup) activity.getWindow().getDecorView();
        View old = root.findViewWithTag(TAG);
        if (old != null) {
            root.removeView(old);
        }
        float d = activity.getResources().getDisplayMetrics().density;
        TextView card = new TextView(activity);
        card.setTag(TAG);
        card.setText(msg);
        card.setTextSize(14);
        card.setTextColor(0xFF16253B);
        card.setPadding((int) (16 * d), (int) (14 * d), (int) (16 * d), (int) (14 * d));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(12 * d);
        bg.setStroke((int) d, 0xFFD3E0F3);
        card.setBackground(bg);
        card.setElevation(8 * d);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        lp.setMargins((int) (16 * d), 0, (int) (16 * d), (int) (64 * d));
        root.addView(card, lp);
        card.setAlpha(0f);
        card.setTranslationY(24 * d);
        card.animate().alpha(1f).translationY(0f).setDuration(220).start();
        card.postDelayed(() -> card.animate().alpha(0f).translationY(24 * d).setDuration(180)
                .withEndAction(() -> root.removeView(card)).start(), 2600);
    }
}
