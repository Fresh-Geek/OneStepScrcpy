package org.client.scrcpy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * 离开投屏界面（例如打开文件选择器）期间运行的前台服务：
 * 防止系统冻结进程，导致所有连接断开。
 */
public class KeepAliveService extends Service {

    private static final String CHANNEL = "keep_alive";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= 26) {
                getSystemService(NotificationManager.class).createNotificationChannel(
                        new NotificationChannel(CHANNEL, "保持连接", NotificationManager.IMPORTANCE_LOW));
                builder = new Notification.Builder(this, CHANNEL);
            } else {
                builder = new Notification.Builder(this);
            }
            Intent back = new Intent(this, MultiActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            Notification notification = builder
                    .setSmallIcon(R.mipmap.ic_multideck)
                    .setContentTitle("MultiDeck 正在保持连接")
                    .setContentIntent(PendingIntent.getActivity(this, 0, back,
                            PendingIntent.FLAG_IMMUTABLE))
                    .setOngoing(true)
                    .build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(1, notification);
            }
        } catch (RuntimeException e) {
            // 系统不允许时放弃保活，回到界面后仍会自动重连
            Log.w("Scrcpy", "keep alive failed: " + e);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
