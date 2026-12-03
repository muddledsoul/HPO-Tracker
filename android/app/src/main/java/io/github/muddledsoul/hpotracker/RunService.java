package io.github.muddledsoul.hpotracker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.Locale;

/**
 * Keeps a GPS run going while the screen is off.
 *
 * It holds the GPS open, keeps the processor awake, and passes each fix to the page together with a
 * once-a-second tick, so the route, the guided timer and the pace cues carry on in a pocket.
 * It records nothing itself: the run lives in the page and is saved in the app's own storage.
 */
public class RunService extends Service implements LocationListener {

    static final String CHANNEL = "run";
    private static final int NOTE_ID = 41;

    private static volatile RunService self;

    private final Handler main = new Handler(Looper.getMainLooper());
    private LocationManager locations;
    private PowerManager.WakeLock wake;
    private String noteText = "Tracking your run";
    private long noteAt;

    private final Runnable beat = new Runnable() {
        @Override
        public void run() {
            MainActivity.js("window.hpoBeat&&hpoBeat()");
            main.postDelayed(this, 1000);
        }
    };

    static boolean isRunning() {
        return self != null;
    }

    /** Text for the ongoing notification (distance, time, pace status). */
    static void note(String text) {
        final RunService s = self;
        if (s == null || text == null) return;
        s.main.post(() -> {
            long now = System.currentTimeMillis();
            if (text.equals(s.noteText) || now - s.noteAt < 3000) return;
            s.noteText = text.length() > 80 ? text.substring(0, 80) : text;
            s.noteAt = now;
            try {
                s.getSystemService(NotificationManager.class).notify(NOTE_ID, s.build());
            } catch (Exception ignored) {
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Run tracking", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while a GPS run is being tracked");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            startForeground(NOTE_ID, build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            if (self == this) return START_NOT_STICKY; // already tracking

            PowerManager pm = getSystemService(PowerManager.class);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hpotracker:run");
            wake.setReferenceCounted(false);
            wake.acquire(8L * 60L * 60L * 1000L); // released when the run ends; 8 h is only a backstop

            locations = getSystemService(LocationManager.class);
            if (!locations.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                MainActivity.js("window.hpoFixErr&&hpoFixErr(2)");
            }
            locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper());
            self = this;
            main.postDelayed(beat, 1000);
        } catch (SecurityException e) {
            MainActivity.js("window.hpoFixErr&&hpoFixErr(1)");
            stopSelf();
        } catch (Exception e) {
            MainActivity.js("window.hpoFixErr&&hpoFixErr(2)");
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private Notification build() {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("Run in progress")
                .setContentText(noteText)
                .setContentIntent(tap)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_WORKOUT)
                .build();
    }

    @Override
    public void onLocationChanged(Location l) {
        // Stamped with the phone's clock on arrival, so fixes line up with the page's own timing
        // even when they are handed over late.
        MainActivity.js(String.format(Locale.US,
                "window.hpoFix&&hpoFix({la:%.7f,lo:%.7f,ac:%.1f,al:%s,sp:%s,t:%d})",
                l.getLatitude(), l.getLongitude(),
                l.hasAccuracy() ? l.getAccuracy() : 999f,
                l.hasAltitude() ? String.format(Locale.US, "%.1f", l.getAltitude()) : "null",
                l.hasSpeed() ? String.format(Locale.US, "%.2f", l.getSpeed()) : "null",
                System.currentTimeMillis()));
    }

    @Override
    public void onProviderDisabled(String provider) {
        MainActivity.js("window.hpoFixErr&&hpoFixErr(2)");
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        stopSelf(); // the app was swiped away: without the page there is nothing to deliver to
    }

    @Override
    public void onDestroy() {
        if (self == this) self = null;
        main.removeCallbacks(beat);
        try {
            if (locations != null) locations.removeUpdates(this);
        } catch (Exception ignored) {
        }
        try {
            if (wake != null && wake.isHeld()) wake.release();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
