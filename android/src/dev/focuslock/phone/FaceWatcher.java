package dev.focuslock.phone;

import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

// The face check's camera service (see Face). Checks every 3 s which app is
// in front; only while a watched app is in front and the screen is on does
// it open the front camera and look at a frame every 2 s.
//
// Android lets a service use the camera only if it was started while the app
// was on screen. So it's started through Kick, an invisible screen that opens
// and closes at once (a Device Owner may open screens from the background).
public class FaceWatcher extends Service {
    static final int NOTIFICATION = 2;
    static final long FRAME_MS = 2_000, TICK_MS = 3_000, HIT_WINDOW_MS = 15_000, KICK_EVERY_MS = 10 * 60_000L;
    static volatile boolean running;
    static long lastKick;

    private final Handler main = new Handler(Looper.getMainLooper());
    private FaceCamera camera;
    private FaceModel model;           // camera thread only
    private List<float[]> enrolled;    // camera thread only
    private final ArrayDeque<Long> hits = new ArrayDeque<>();
    private volatile boolean cameraFailed;
    private final Runnable tick = new Runnable() {
        @Override public void run() { step(); main.postDelayed(this, TICK_MS); }
    };

    static void start(Context c) {
        if (!Face.active(c)) {
            if (running) c.stopService(new Intent(c, FaceWatcher.class));
            return;
        }
        // Not twice in a row while the first start is still on its way.
        if (!running && (lastKick == 0 || SystemClock.elapsedRealtime() - lastKick > 5_000)) Kick.launch(c);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(UsageWatcher.CHANNEL, "Time limits", NotificationManager.IMPORTANCE_MIN));
        try {
            startForeground(NOTIFICATION, UsageWatcher.notification(this, "Face check is on"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } catch (Exception e) {
            // Android 14+: not allowed from the background. Kick restarts it.
            Log.w(Policy.TAG, "face check: can't start the camera service", e);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!Face.active(this)) { stopSelf(); return START_NOT_STICKY; }
        running = true;
        if (camera == null) camera = new FaceCamera(this, FRAME_MS, new FaceCamera.Frames() {
            @Override public boolean onFrame(Bitmap b) { return frame(b); }
            @Override public void onError(String why) { cameraFailed = true; }
        });
        camera.handler.post(() -> enrolled = Face.enrolled(this));
        main.removeCallbacks(tick);
        main.post(tick);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        main.removeCallbacks(tick);
        if (camera != null) {
            camera.handler.post(() -> { if (model != null) { model.close(); model = null; } });
            camera.quit();
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void step() {
        if (!Face.active(this)) { stopSelf(); return; }
        Face.check(this);
        String front = getSystemService(PowerManager.class).isInteractive() ? front(this) : null;
        Set<String> watched = Face.packages(this);
        boolean look = front != null && watched.contains(front) && !Face.blocks(this, front);
        if (look && cameraFailed) {
            // Probably started from the background, so no camera: restart it
            // from a screen, but not over and over.
            cameraFailed = false;
            if (SystemClock.elapsedRealtime() - lastKick > KICK_EVERY_MS || lastKick == 0) { Kick.launch(this); return; }
        }
        camera.handler.post(() -> {
            if (look && !camera.isOpen()) { hits.clear(); camera.start(); }
            else if (!look && camera.isOpen()) camera.stop();
        });
    }

    // Camera thread.
    private boolean frame(Bitmap b) {
        if (model == null) {
            try { model = new FaceModel(this); }
            catch (Exception e) { Log.e(Policy.TAG, "face check: can't load the models", e); return false; }
        }
        if (enrolled == null || enrolled.isEmpty()) return false;
        List<FaceModel.Face> faces = model.detect(b);
        if (faces.isEmpty()) return false;
        float best = -1;
        for (FaceModel.Face f : faces) {
            if (f.size() < 40) continue;   // too far away to tell
            best = Math.max(best, Face.best(enrolled, model.embed(b, f)));
        }
        float threshold = Face.threshold(this);
        Log.i(Policy.TAG, String.format("face check: %d face(s), closest to enrolled %.2f (closes at %.2f)",
                faces.size(), best, threshold));
        if (best >= threshold) {
            long now = SystemClock.elapsedRealtime();
            hits.addLast(now);
            while (!hits.isEmpty() && now - hits.peekFirst() > HIT_WINDOW_MS) hits.removeFirst();
            if (hits.size() >= 2) {
                hits.clear();
                camera.stop();
                final float sim = best;
                main.post(() -> Face.block(this, sim));
            }
        }
        return true;
    }

    // The app in front: the last one resumed that still has a screen open.
    static String front(Context c) {
        long now = System.currentTimeMillis();
        UsageEvents ev = c.getSystemService(UsageStatsManager.class).queryEvents(now - 6 * 3600_000L, now);
        if (ev == null) return null;
        Map<String, Integer> open = new HashMap<>();
        Map<String, Long> resumed = new HashMap<>();
        UsageEvents.Event e = new UsageEvents.Event();
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e);
            int t = e.getEventType();
            if (t == UsageEvents.Event.SCREEN_NON_INTERACTIVE || t == UsageEvents.Event.DEVICE_SHUTDOWN
                    || t == UsageEvents.Event.DEVICE_STARTUP) { open.clear(); continue; }
            String screen = e.getPackageName() + "/" + e.getClassName();
            int n = open.containsKey(screen) ? open.get(screen) : 0;
            if (t == UsageEvents.Event.ACTIVITY_RESUMED) { open.put(screen, n + 1); resumed.put(e.getPackageName(), e.getTimeStamp()); }
            else if (t == UsageEvents.Event.ACTIVITY_PAUSED) { if (n > 1) open.put(screen, n - 1); else open.remove(screen); }
        }
        String best = null;
        long latest = -1;
        for (String screen : open.keySet()) {
            String p = screen.substring(0, screen.indexOf('/'));
            Long ts = resumed.get(p);
            if (ts != null && ts > latest) { latest = ts; best = p; }
        }
        return best;
    }

    // Invisible screen that (re)starts the service while the app counts as
    // being on screen, which is what gives the service the camera.
    public static class Kick extends Activity {
        static void launch(Context c) {
            lastKick = SystemClock.elapsedRealtime();
            try {
                c.startActivity(new Intent(c, Kick.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS));
            } catch (Exception e) {
                Log.w(Policy.TAG, "face check: can't open the start screen", e);
            }
        }

        // onResume: by now the app counts as on screen.
        @Override protected void onResume() {
            super.onResume();
            Policy.grantCamera(this);
            if (running) stopService(new Intent(this, FaceWatcher.class));
            if (Face.active(this)) {
                try { startForegroundService(new Intent(this, FaceWatcher.class)); }
                catch (Exception e) { Log.w(Policy.TAG, "face check: can't start", e); }
            }
            finish();
            overridePendingTransition(0, 0);
        }
    }
}
