package dev.focuslock.phone;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.Log;

import java.util.Arrays;
import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// Night mode (NIGHT --ei from 22 --ei to 6): between those hours every app
// with an icon is suspended except calls, WhatsApp, payments and rides, plus
// what the phone needs to work (launcher, keyboard, clock for alarms).
final class Night {
    static final String[] ALLOWED = {
        // calls and messages (OTPs)
        "com.google.android.dialer", "com.android.dialer", "com.google.android.contacts",
        "com.google.android.apps.messaging", "com.truecaller", "com.whatsapp", "com.whatsapp.w4b",
        // payments, banks, codes for logging in
        "com.google.android.apps.nbu.paisa.user", "com.phonepe.app", "net.one97.paytm",
        "com.google.android.apps.walletnfcrel", "in.org.npci.upiapp", "com.hdfcbank.android.now",
        "com.hdfcbank.payzapp", "com.sbi.lotusintouch", "com.sbi.SBIFreedomPlus",
        "com.google.android.apps.authenticator2", "com.azure.authenticator",
        // rides
        "com.ubercab", "com.olacabs.customer", "com.rapido.passenger", "in.juspay.nammayatri",
        "com.disha.quickride",
        // the phone itself: alarms, emergency, settings
        "com.google.android.deskclock", "com.google.android.apps.safetyhub", "com.android.settings",
        "com.android.stk",
    };

    static int from(Context c) { return Policy.prefs(c).getInt("night_from", -1); }
    static int to(Context c) { return Policy.prefs(c).getInt("night_to", -1); }
    static boolean enabled(Context c) { return from(c) >= 0 && to(c) >= 0 && from(c) != to(c); }

    static boolean active(Context c) {
        if (!enabled(c)) return false;
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY), f = from(c), t = to(c);
        return f < t ? h >= f && h < t : h >= f || h < t;   // 22 -> 6 wraps midnight
    }

    // Apps that night mode is holding closed right now.
    static boolean blocks(Context c, String pkg) {
        return Policy.prefs(c).getStringSet("night_pkgs", java.util.Collections.<String>emptySet()).contains(pkg);
    }

    // Runs every watcher tick, before the other limits.
    static String check(Context c, boolean owner) {
        if (!owner) return null;
        Set<String> held = Policy.prefs(c).getStringSet("night_pkgs", java.util.Collections.<String>emptySet());
        if (active(c)) {
            Set<String> pkgs = held.isEmpty() ? toBlock(c) : held;
            // Every tick, not just at the start: nothing else may lift it.
            String[] failed = Policy.dpm(c).setPackagesSuspended(Policy.admin(c), pkgs.toArray(new String[0]), true);
            if (held.isEmpty()) {
                Set<String> done = new HashSet<>(pkgs);
                if (failed != null) done.removeAll(Arrays.asList(failed));
                Policy.prefs(c).edit().putStringSet("night_pkgs", done).commit();
                Log.i(Policy.TAG, "night mode on: " + done.size() + " apps suspended");
            }
            return "Night mode until " + to(c) + ":00 · calls, WhatsApp, payments and rides only";
        }
        if (!held.isEmpty()) end(c, held);
        return enabled(c) ? "Night mode " + from(c) + ":00–" + to(c) + ":00" : null;
    }

    // Lift it, except where a stretch break holds an app. The daily limits
    // run after this and suspend their apps again if they're over.
    static void end(Context c, Set<String> held) {
        Policy.prefs(c).edit().remove("night_pkgs").commit();
        for (String p : held) if (!Stretch.cooling(c, p) && !Face.blocks(c, p)) Stretch.setSuspended(c, p, false);
        Log.i(Policy.TAG, "night mode off");
    }

    static Set<String> toBlock(Context c) {
        Set<String> keep = new HashSet<>(Arrays.asList(ALLOWED));
        keep.addAll(Stretch.essentials(c));   // launcher, keyboard, default dialer and SMS
        Set<String> out = new HashSet<>();
        List<ResolveInfo> apps = c.getPackageManager().queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        for (ResolveInfo ri : apps) {
            String p = ri.activityInfo.packageName;
            if (!keep.contains(p)) out.add(p);
        }
        return out;
    }

    static String set(Context c, int from, int to) {
        if (Policy.isFinal(c) && enabled(c)) return "Refused: final lock is on; night mode can't be changed.";
        boolean off = from < 0 || to < 0 || from == to;
        if (!off && (from > 23 || to > 23)) return "Hours are 0-23, e.g. --ei from 22 --ei to 6";
        Policy.prefs(c).edit().putInt("night_from", off ? -1 : from).putInt("night_to", off ? -1 : to).commit();
        // A changed window starts over with a fresh list of apps.
        Set<String> held = Policy.prefs(c).getStringSet("night_pkgs", java.util.Collections.<String>emptySet());
        if (!held.isEmpty()) end(c, held);
        UsageWatcher.start(c);
        UsageWatcher.check(c);
        return "Night mode: " + (off ? "off" : from + ":00 to " + to + ":00") + "\n" + Policy.apply(c);
    }

    static void release(Context c) {
        Set<String> held = Policy.prefs(c).getStringSet("night_pkgs", java.util.Collections.<String>emptySet());
        if (!held.isEmpty()) end(c, held);
    }
}
