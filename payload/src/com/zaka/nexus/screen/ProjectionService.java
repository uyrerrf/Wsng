package com.zaka.nexus.screen;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;

import com.zaka.nexus.R;
import com.zaka.nexus.util.U;

/** Hosts the MediaProjection session in a correctly typed foreground service. */
public class ProjectionService extends Service {

    public static final String CHANNEL = "nexus-screen";
    public static final int NOTIF_ID = 0x4E59;
    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_DATA = "data";

    private static volatile boolean running;

    /** True while the projection foreground service is alive. */
    public static boolean isRunning() {
        return running;
    }

    public static void start(Context ctx, int resultCode, Intent data) {
        try {
            Intent i = new Intent(ctx, ProjectionService.class)
                    .putExtra(EXTRA_CODE, resultCode)
                    .putExtra(EXTRA_DATA, data);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            U.w("screen", "projection start: " + t.getMessage());
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, ProjectionService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Screen sync",
                    NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText("Screen sync")
                .setOngoing(true)
                .setOnlyAlertOnce(true);

        // The typed foreground service must exist before the projection is used.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, b.build());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        int code = intent.getIntExtra(EXTRA_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        if (code != android.app.Activity.RESULT_OK || data == null) {
            U.w("screen", "projection without consent result");
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            MediaProjectionManager mgr =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            MediaProjection projection = mgr.getMediaProjection(code, data);
            if (projection == null) {
                U.w("screen", "null projection token");
                stopSelf();
                return START_NOT_STICKY;
            }
            ScreenSource.stopAll();
            ScreenSource.start(projection);
            running = true;
        } catch (Throwable t) {
            U.w("screen", "projection init: " + t.getMessage());
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        ScreenSource.stopAll();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
