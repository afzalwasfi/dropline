package com.dropline.autodj;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

/**
 * Foreground "mediaPlayback" service: starts the embedded Python HTTP server
 * (server.py via Chaquopy) once per process, keeps a partial wake lock and shows
 * the persistent "DropLine is mixing" notification so audio keeps playing in the
 * background.
 */
public class DropLineService extends Service {
    private static final String TAG = "DropLineService";
    public static final String ACTION_QUIT = "com.dropline.autodj.QUIT";
    private static final String CHANNEL_ID = "dropline_playback";
    private static final int NOTIFICATION_ID = 1;
    public static final int PREFERRED_PORT = 8765;

    // Shared with MainActivity (same process).
    public static volatile int port = 0;
    public static volatile String error = null;
    private static volatile boolean starting = false;

    private PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DropLine::mixing");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
        startServer(getApplicationContext());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_QUIT.equals(intent.getAction())) {
            quit();
            return START_NOT_STICKY;
        }
        startServer(getApplicationContext());  // no-op if already running/starting
        // Not sticky: without the Activity's WebView there is nothing to play.
        return START_NOT_STICKY;
    }

    /** Starts Python + the HTTP server on a background thread (once per process). */
    private static synchronized void startServer(final Context ctx) {
        if (port > 0 || starting) return;
        starting = true;
        error = null;
        new Thread(() -> {
            try {
                if (!Python.isStarted()) {
                    Python.start(new AndroidPlatform(ctx));
                }
                PyObject mod = Python.getInstance().getModule("dropline_android");
                int p = mod.callAttr("start", ctx.getCacheDir().getAbsolutePath(), PREFERRED_PORT).toInt();
                Log.i(TAG, "DropLine server listening on 127.0.0.1:" + p);
                port = p;
            } catch (Throwable t) {
                Log.e(TAG, "Python server failed to start", t);
                error = String.valueOf(t);
            } finally {
                starting = false;
            }
        }, "dropline-python-start").start();
    }

    /** Stop everything: playback lives in the WebView, so the process is ended. */
    private void quit() {
        MainActivity.finishIfRunning();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        new Handler(Looper.getMainLooper()).postDelayed(
                () -> android.os.Process.killProcess(android.os.Process.myPid()), 300);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // App swiped away from recents: the WebView (and the music) is gone, so shut down.
        quit();
    }

    @Override
    public void onDestroy() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
        ch.setDescription(getString(R.string.channel_desc));
        ch.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent quit = new Intent(this, DropLineService.class).setAction(ACTION_QUIT);
        PendingIntent quitPi = PendingIntent.getService(this, 1, quit,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(getString(R.string.notif_text))
                .setContentIntent(openPi)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null,getString(R.string.notif_quit), quitPi).build())
                .build();
    }
}
