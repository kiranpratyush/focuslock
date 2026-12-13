package dev.focuslock.phone;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.provider.Settings;
import android.provider.Telephony;
import android.telecom.TelecomManager;
import android.util.Log;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

// Stretch limit (LIMIT --ei stretch_minutes N): no app stays in front for
// more than N minutes at a time. At N the app is suspended, which closes it,
// and it comes back after a 2 min break. Leaving an app for less than 2 min
// (a notification, a locked screen) doesn't restart its stretch.
final class Stretch {
    static final long COOLDOWN_MS = 2 * 60_000L;
    static final long GRACE_MS = 2 * 60_000L;
    static final long WINDOW_MS = 4 * 60 * 60_000L;

    // Never cut off: the phone's own plumbing, and what's needed in a hurry.
    // The default launcher, dialer, SMS app, keyboard and camera are added too.
    static final String[] EXEMPT = {
        "android", "com.android.systemui", "com.android.settings",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller",
        "com.android.dialer", "com.google.android.dialer", "com.android.server.telecom",
        "com.android.mms", "com.google.android.apps.messaging",
        "com.android.camera", "com.google.android.GoogleCamera", "com.sec.android.app.camera",
        "com.google.android.apps.maps", "com.google.android.apps.authenticator2",
        "com.anthropic.claude", "com.google.android.apps.bard", "org.kde.kdeconnect_tp",
    };

    static int limitMinutes(Context c) { return Policy.prefs(c).getInt("stretch_limit", 0); }

    // "until:<pkg>" = end of its break, "reset:<pkg>" = its stretch starts after this.
    static SharedPreferences state(Context c) { return c.getSharedPreferences("stretch", Context.MODE_PRIVATE); }

    static boolean cooling(Context c, String pkg) {
        return limitMinutes(c) > 0 && state(c).getLong("until:" + pkg, 0) > System.currentTimeMillis();
    }

    // One pass: end the breaks that are over, then close the app in front if
    // it has been there too long. Returns a line for the notification, or null.
    static String check(Context c, boolean owner, boolean counting) {
        int limit = limitMinutes(c);
        long now = System.currentTimeMillis();
        SharedPreferences st = state(c);
        SharedPreferences.Editor ed = st.edit();
        List<String> resting = new ArrayList<>();
        for (Map.Entry<String, ?> e : st.getAll().entrySet()) {
            String k = e.getKey();
            if (!(e.getValue() instanceof Long)) { ed.remove(k); continue; }
            long v = (Long) e.getValue();
            if (k.startsWith("reset:")) {
                if (v < now - WINDOW_MS) ed.remove(k);
            } else if (k.startsWith("until:")) {
                String p = k.substring(6);
                if (limit > 0 && v > now) { resting.add(label(c, p) + " until " + clock(c, v)); continue; }
                // The daily limits run after this and suspend it again if they must.
                ed.remove(k).putLong("reset:" + p, now);
                if (owner && !Night.blocks(c, p) && !Face.blocks(c, p)) setSuspended(c, p, false);
            }
        }
        ed.commit();
        if (limit <= 0) return null;
        if (!counting) return "Stretch limit is off: FocusLock has no usage access.";

        long limitMs = limit * 60_000L;
        String front = null;
        long used = 0;
        Front f = front(c, now);
        if (f != null) { front = f.pkg; used = f.used; }

        if (front != null && inCall(c)) {
            // A long call isn't a stretch: start fresh once it's over.
            st.edit().putLong("reset:" + front, now).commit();
            used = 0;
        } else if (front != null && used >= limitMs && owner) {
            if (setSuspended(c, front, true)) {
                long until = now + COOLDOWN_MS;
                st.edit().putLong("until:" + front, until).commit();
                Log.i(Policy.TAG, "stretch limit: " + front + " paused until " + clock(c, until));
                resting.add(label(c, front) + " until " + clock(c, until));
                front = null;
            }
        }

        StringBuilder out = new StringBuilder("Stretch limit: " + limit + " min per app");
        if (front != null && used > 0) out.append(" · ").append(label(c, front)).append(' ')
                .append(used / 60_000).append(" of ").append(limit).append(" min");
        if (!resting.isEmpty()) out.append("\nBreak: ").append(String.join(", ", resting));
        return out.toString();
    }

    static final class Front { String pkg; long used; }

    private static final class Run {
        int screens; long fgSince = -1, acc, lastBg = -1, lastResume;
    }

    // The app in front now and how long its current stretch is: foreground
    // time, with gaps under GRACE_MS bridged and longer ones starting over.
    // Screens are counted per activity, as in UsageWatcher.usedTodayMs.
    static Front front(Context c, long now) {
        UsageEvents events = c.getSystemService(UsageStatsManager.class).queryEvents(now - WINDOW_MS, now);
        if (events == null) return null;
        Set<String> exempt = exempt(c);
        SharedPreferences st = state(c);
        Map<String, Long> resetAt = new HashMap<>();
        Map<String, Integer> screens = new HashMap<>();
        Map<String, Run> runs = new HashMap<>();
        UsageEvents.Event e = new UsageEvents.Event();
        while (events.hasNextEvent()) {
            events.getNextEvent(e);
            int t = e.getEventType();
            long ts = e.getTimeStamp();
            if (t == UsageEvents.Event.SCREEN_NON_INTERACTIVE || t == UsageEvents.Event.DEVICE_SHUTDOWN
                    || t == UsageEvents.Event.DEVICE_STARTUP) {
                for (Run r : runs.values()) if (r.screens > 0) background(r, ts);
                screens.clear();
                continue;
            }
            if (t != UsageEvents.Event.ACTIVITY_RESUMED && t != UsageEvents.Event.ACTIVITY_PAUSED) continue;
            String p = e.getPackageName();
            if (exempt.contains(p)) continue;
            Long reset = resetAt.get(p);
            if (reset == null) { reset = st.getLong("reset:" + p, 0); resetAt.put(p, reset); }
            if (ts < reset) continue;
            Run r = runs.get(p);
            if (r == null) { r = new Run(); runs.put(p, r); }
            String screen = p + "/" + e.getClassName();
            int n = screens.containsKey(screen) ? screens.get(screen) : 0;
            if (t == UsageEvents.Event.ACTIVITY_RESUMED) {
                screens.put(screen, n + 1);
                r.lastResume = ts;
                if (r.screens++ == 0) {
                    if (r.lastBg >= 0 && ts - r.lastBg >= GRACE_MS) r.acc = 0;
                    r.fgSince = ts;
                }
            } else if (n > 0) {
                if (n > 1) screens.put(screen, n - 1); else screens.remove(screen);
                if (--r.screens == 0) background(r, ts);
            }
        }
        // Several "open" apps happen with split screen or a crashed app: the
        // most recently resumed one is the one in front.
        Front f = null;
        long latest = -1;
        for (Map.Entry<String, Run> en : runs.entrySet()) {
            Run r = en.getValue();
            if (r.screens <= 0 || r.lastResume <= latest) continue;
            latest = r.lastResume;
            f = new Front();
            f.pkg = en.getKey();
            f.used = r.acc + (now - r.fgSince);
        }
        return f;
    }

    private static void background(Run r, long ts) {
        if (r.fgSince >= 0) r.acc += ts - r.fgSince;
        r.fgSince = -1;
        r.screens = 0;
        r.lastBg = ts;
    }

    static Set<String> exempt(Context c) {
        Set<String> s = essentials(c);
        s.addAll(Arrays.asList(EXEMPT));
        PackageManager pm = c.getPackageManager();
        try {
            ResolveInfo ri = pm.resolveActivity(new Intent("android.media.action.STILL_IMAGE_CAMERA"), PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) s.add(ri.activityInfo.packageName);
        } catch (Exception ignored) { }
        return s;
    }

    // What the phone can't work without: this app, the launcher, the default
    // dialer and SMS app, and the keyboard. Night mode keeps these too.
    static Set<String> essentials(Context c) {
        Set<String> s = new HashSet<>();
        s.add(c.getPackageName());
        PackageManager pm = c.getPackageManager();
        try {
            ResolveInfo ri = pm.resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                    PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) s.add(ri.activityInfo.packageName);
        } catch (Exception ignored) { }
        try { s.add(c.getSystemService(TelecomManager.class).getDefaultDialerPackage()); } catch (Exception ignored) { }
        try { s.add(Telephony.Sms.getDefaultSmsPackage(c)); } catch (Exception ignored) { }
        try {
            String ime = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            if (ime != null) s.add(ime.split("/")[0]);
        } catch (Exception ignored) { }
        s.remove(null);
        return s;
    }

    // Phone calls and VoIP calls (WhatsApp, Meet) put audio in a call mode.
    static boolean inCall(Context c) {
        int mode = c.getSystemService(AudioManager.class).getMode();
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
    }

    static boolean setSuspended(Context c, String pkg, boolean on) {
        try {
            String[] failed = Policy.dpm(c).setPackagesSuspended(Policy.admin(c), new String[] { pkg }, on);
            return failed == null || failed.length == 0;
        } catch (Exception e) {
            return false;
        }
    }

    static String label(Context c, String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    static String clock(Context c, long ms) {
        return DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(ms));
    }

    // Test mode: end every break now.
    static void release(Context c) {
        for (String k : state(c).getAll().keySet())
            if (k.startsWith("until:") && !Night.blocks(c, k.substring(6)) && !Face.blocks(c, k.substring(6))) setSuspended(c, k.substring(6), false);
        state(c).edit().clear().commit();
    }
}
